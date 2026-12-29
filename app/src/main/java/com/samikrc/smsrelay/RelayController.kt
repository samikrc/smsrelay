package com.samikrc.smsrelay

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.samikrc.smsrelay.core.AckMessage
import com.samikrc.smsrelay.core.PhoneNumber
import com.samikrc.smsrelay.core.RelayEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

private val Context.stateStore by preferencesDataStore(name = "engine_state")

/**
 * Central glue between the pure [RelayEngine] and the Android world.
 *
 * Responsibilities: load settings into the engine, persist/restore engine state
 * across process death, execute effects (SMS sending), aggregate multipart send
 * results, and drive the retry watchdog. All engine access is serialized through
 * a mutex; callers may invoke any method from any thread.
 *
 * Because the design has a single global window (spec §2.3), at most one send
 * operation is in flight at any time, so result aggregation needs no token map —
 * just the latest token plus counters.
 */
class RelayController private constructor() {

    private object StateKeys {
        val TYPE = stringPreferencesKey("type")           // idle | open | relaying
        val OWNER = stringPreferencesKey("owner")
        val EXPIRES_AT = longPreferencesKey("expires_at")
        val BODY = stringPreferencesKey("body")
        val ORIGINAL_SENDER = stringPreferencesKey("original_sender")
        val ATTEMPTS = intPreferencesKey("attempts")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private var engine: RelayEngine? = null
    private var retryJob: Job? = null
    private var activeToken: String? = null
    private var expectedParts = 0
    private var failedParts = 0
    private var reportedParts = 0
    private var lastAttemptAt = 0L

    private val _stateFlow = MutableStateFlow<RelayEngine.State>(RelayEngine.State.Idle)

    /**
     * Observable engine state for the UI. Emits on every engine mutation
     * (SMS processed, window opened/closed/expired, relay progress) so the
     * status card updates instantly instead of polling.
     */
    val stateFlow: StateFlow<RelayEngine.State> = _stateFlow.asStateFlow()

    /**
     * Main entry point for every incoming SMS, called by [SMSReceiver].
     *
     * Reloads settings, refreshes engine config, runs the classification
     * pipeline, executes the resulting effects and persists state. Does nothing
     * if the service is disabled.
     *
     * @param context any context
     * @param sender originating address exactly as delivered by the framework
     * @param body full message body (multipart messages are already concatenated)
     * @param onComplete invoked once processing finished, successfully or not —
     *        the receiver's `goAsync()` handshake is finished here
     */
    fun onSmsReceived(context: Context, sender: String, body: String, onComplete: () -> Unit = {}) {
        scope.launch {
            try {
                mutex.withLock {
                    val appContext = context.applicationContext
                    val settingsRepo = SettingsRepository(appContext)
                    val settings = settingsRepo.current()
                    if (!settings.serviceEnabled) {
                        disable(appContext)
                        return@withLock
                    }
                    val engine = ensureEngine(appContext, settings.toEngineConfig())
                    val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                    val now = System.currentTimeMillis()
                    val result = engine.onSmsReceived(sender, body, now)
                    RelayLog.log(appContext, "sms from ...${sender.takeLast(4)}: ${result.outcome}")
                    // Proof is proof however obtained (spec §5): any observed trigger
                    // permanently retires the Verify action for that number.
                    if (result.outcome == RelayEngine.Outcome.TRIGGER_ACCEPTED ||
                        result.outcome == RelayEngine.Outcome.TRIGGER_EXTENDED
                    ) {
                        settingsRepo.markSenderProven(PhoneNumber.normalize(sender))
                    }
                    executeEffects(appContext, engine, result.effects, pendingBefore)
                    persistState(appContext, engine)
                }
            } finally {
                onComplete()
            }
        }
    }

    /**
     * Handles one multipart segment's send result, aggregating success/failure
     * across all parts of the active token.
     *
     * Overall success requires every part to succeed; the first failure
     * resolves the whole send as failed (remaining parts are ignored once
     * resolved). Results for stale or unknown tokens are dropped.
     *
     * @param context any context
     * @param token correlation token originally passed to [SMSSender.send]
     * @param part zero-based segment index (unused beyond validation)
     * @param partCount total segments expected for this token
     * @param success whether this segment was accepted for sending
     */
    fun onSendPartResult(context: Context, token: String, part: Int, partCount: Int, success: Boolean) {
        scope.launch {
            mutex.withLock {
                if (token != activeToken) return@withLock
                if (expectedParts == -1) {
                    expectedParts = partCount
                } else if (partCount != expectedParts) {
                    return@withLock
                }
                reportedParts++
                if (!success) failedParts++

                if (failedParts > 0 || reportedParts == expectedParts) {
                    val appContext = context.applicationContext
                    val engine = engine ?: return@withLock
                    val now = System.currentTimeMillis()
                    val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                    val effects = if (failedParts > 0) {
                        RelayLog.log(appContext, "send FAILED (token ...${token.takeLast(4)})")
                        engine.onSendFailure(now)
                    } else {
                        RelayLog.log(appContext, "send success (token ...${token.takeLast(4)})")
                        engine.onSendSuccess(now)
                    }
                    activeToken = null
                    executeEffects(appContext, engine, effects, pendingBefore)
                    persistState(appContext, engine)
                }
            }
        }
    }

    /**
     * Periodic watchdog, driven by [RelayService] roughly once per minute.
     *
     * Duties: enforce the master toggle, close expired windows even when no SMS
     * arrives, and re-attempt pending relays whose last send attempt is older
     * than the retry interval (covers results lost without process death — a
     * duplicate OTP SMS is harmless compared to a silently dropped one).
     *
     * @param context any context
     */
    fun tick(context: Context) {
        scope.launch {
            mutex.withLock {
                val appContext = context.applicationContext
                val settings = SettingsRepository(appContext).current()
                if (!settings.serviceEnabled) {
                    disable(appContext)
                    return@withLock
                }
                val engine = ensureEngine(appContext, settings.toEngineConfig())
                val now = System.currentTimeMillis()
                val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                executeEffects(appContext, engine, engine.expireIfNeeded(now), pendingBefore)
                maybeRetry(appContext, engine, now)
                persistState(appContext, engine)
            }
        }
    }

    /**
     * Restores persisted engine state after service (re)start or reboot.
     *
     * Expired state is discarded by the engine itself; a surviving
     * [RelayEngine.State.Relaying] state triggers an immediate re-attempt since
     * any in-flight result callbacks died with the previous process.
     *
     * @param context any context
     */
    fun restoreIfNeeded(context: Context) {
        scope.launch {
            mutex.withLock {
                val appContext = context.applicationContext
                val settings = SettingsRepository(appContext).current()
                if (!settings.serviceEnabled) {
                    disable(appContext)
                    return@withLock
                }
                val engine = ensureEngine(appContext, settings.toEngineConfig())
                val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                executeEffects(appContext, engine, engine.expireIfNeeded(System.currentTimeMillis()), pendingBefore)
                persistState(appContext, engine)
            }
        }
    }

    /**
     * Abandons any open window or pending relay because the user disabled the
     * service (spec §5). Called by the settings toggle; the watchdog and the SMS
     * path also enforce the toggle defensively.
     *
     * @param context any context
     */
    fun onServiceDisabled(context: Context) {
        scope.launch {
            mutex.withLock { disable(context.applicationContext) }
        }
    }

    /**
     * Reads the live engine state for UI display.
     *
     * @return current engine state, or null if the engine is not initialized yet
     */
    fun currentState(): RelayEngine.State? = engine?.state

    // Must only be called while holding [mutex] — restoration mutates the engine.
    private suspend fun ensureEngine(
        context: Context,
        config: RelayEngine.Config,
    ): RelayEngine {
        val existing = engine
        if (existing != null) {
            existing.config = config
            return existing
        }
        val created = RelayEngine(config)
        engine = created
        val restored = readPersistedState(context) ?: return created
        // Restore effects are executed, not dropped: a pending relay that expired
        // while the process was dead still deserves its DROPPED history entry.
        val pendingBefore = (restored as? RelayEngine.State.Relaying)?.pending
        executeEffects(context, created, created.restore(restored, System.currentTimeMillis()), pendingBefore)
        val pending = (created.state as? RelayEngine.State.Relaying)?.pending
        if (pending != null) {
            RelayLog.log(context, "restored pending relay, re-attempting send")
            executeSend(context, pending.owner, pending.body)
        }
        persistState(context, created)
        return created
    }

    private suspend fun readPersistedState(context: Context): RelayEngine.State? {
        val prefs = context.stateStore.data.first()
        val type = prefs[StateKeys.TYPE] ?: return null
        val owner = prefs[StateKeys.OWNER] ?: return null
        val expiresAt = prefs[StateKeys.EXPIRES_AT] ?: return null
        return when (type) {
            "open" -> RelayEngine.State.WindowOpen(RelayEngine.Window(owner, expiresAt))
            "relaying" -> RelayEngine.State.Relaying(
                RelayEngine.PendingRelay(
                    owner = owner,
                    expiresAt = expiresAt,
                    body = prefs[StateKeys.BODY] ?: return null,
                    originalSender = prefs[StateKeys.ORIGINAL_SENDER] ?: "",
                    attempts = prefs[StateKeys.ATTEMPTS] ?: 0,
                )
            )
            else -> null
        }
    }

    // Tears down relay state for a disabled service (spec §5). Safe to call
    // repeatedly: an idle engine emits no effects and is not persisted again.
    private suspend fun disable(context: Context) {
        retryJob?.cancel()
        val engine = engine
        if (engine == null) {
            clearPersistedState(context)
            return
        }
        val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
        val effects = engine.onServiceDisabled()
        if (effects.isEmpty()) return
        executeEffects(context, engine, effects, pendingBefore)
        persistState(context, engine)
    }

    private suspend fun clearPersistedState(context: Context) {
        if (context.stateStore.data.first().asMap().isEmpty()) return
        context.stateStore.edit { it.clear() }
    }

    // Re-sends the pending relay once its last attempt is older than the retry
    // interval (spec §3.3). Guarded by [lastAttemptAt] so the watchdog tick and
    // the scheduled retry cannot both fire within one interval.
    private suspend fun maybeRetry(context: Context, engine: RelayEngine, now: Long) {
        val pending = (engine.state as? RelayEngine.State.Relaying)?.pending ?: return
        if (now - lastAttemptAt < RelayEngine.RETRY_INTERVAL_MILLIS) return
        RelayLog.log(context, "retrying pending relay (attempt ${pending.attempts + 1})")
        engine.onSendAttempt()
        executeSend(context, pending.owner, pending.body)
    }

    // Precise ~1/minute retry cadence; the watchdog tick remains the safety net
    // for results that never come back.
    private fun scheduleRetry(context: Context) {
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(RelayEngine.RETRY_INTERVAL_MILLIS)
            mutex.withLock {
                val engine = engine ?: return@withLock
                if (!SettingsRepository(context).current().serviceEnabled) return@withLock
                maybeRetry(context, engine, System.currentTimeMillis())
                persistState(context, engine)
            }
        }
    }

    private suspend fun persistState(context: Context, engine: RelayEngine) {
        _stateFlow.value = engine.state
        context.stateStore.edit { prefs ->
            when (val s = engine.state) {
                is RelayEngine.State.Idle -> prefs.clear()
                is RelayEngine.State.WindowOpen -> {
                    prefs[StateKeys.TYPE] = "open"
                    prefs[StateKeys.OWNER] = s.window.owner
                    prefs[StateKeys.EXPIRES_AT] = s.window.expiresAt
                }
                is RelayEngine.State.Relaying -> {
                    prefs[StateKeys.TYPE] = "relaying"
                    prefs[StateKeys.OWNER] = s.pending.owner
                    prefs[StateKeys.EXPIRES_AT] = s.pending.expiresAt
                    prefs[StateKeys.BODY] = s.pending.body
                    prefs[StateKeys.ORIGINAL_SENDER] = s.pending.originalSender
                    prefs[StateKeys.ATTEMPTS] = s.pending.attempts
                }
            }
        }
    }

    // Writes a history entry when a pending relay resolves, based on the emitted effects.
    private suspend fun recordHistory(
        context: Context,
        pendingBefore: RelayEngine.PendingRelay?,
        effects: List<RelayEngine.Effect>,
    ) {
        if (pendingBefore == null) return
        val outcome = when {
            effects.contains(RelayEngine.Effect.WindowClosedByRelay) -> HistoryStore.Outcome.SENT
            effects.contains(RelayEngine.Effect.RelayDropped) -> HistoryStore.Outcome.DROPPED
            else -> return
        }
        HistoryStore.append(
            context,
            HistoryStore.Entry(
                timestamp = System.currentTimeMillis(),
                recipient = pendingBefore.owner,
                originalSender = pendingBefore.originalSender,
                body = pendingBefore.body,
                outcome = outcome.name,
            ),
        )
    }

    // [pendingBefore] must be captured by the caller BEFORE invoking whatever engine
    // call produced [effects] — resolution effects (WindowClosedByRelay / RelayDropped)
    // transition the engine to Idle, so the details history needs are gone by the time
    // we get here.
    //
    // History/log writes are disk I/O performed while the caller holds [mutex]. Volume
    // is a handful of events per relay, so the serialization cost is not a concern.
    private suspend fun executeEffects(
        context: Context,
        engine: RelayEngine,
        effects: List<RelayEngine.Effect>,
        pendingBefore: RelayEngine.PendingRelay? = null,
    ) {
        recordHistory(context, pendingBefore, effects)
        for (effect in effects) {
            when (effect) {
                is RelayEngine.Effect.SendSms -> executeSend(context, effect.to, effect.body)
                is RelayEngine.Effect.WindowOpened ->
                    RelayLog.log(context, "window opened for ...${ownerSuffix(engine)}")
                is RelayEngine.Effect.SendAck -> sendAck(context, effect.to)
                is RelayEngine.Effect.WindowExtended ->
                    RelayLog.log(context, "window extended for ...${ownerSuffix(engine)}")
                is RelayEngine.Effect.WindowClosedByRelay ->
                    RelayLog.log(context, "window closed by relay")
                is RelayEngine.Effect.WindowExpired ->
                    RelayLog.log(context, "window expired")
                is RelayEngine.Effect.RetryScheduled -> {
                    RelayLog.log(context, "retry scheduled")
                    scheduleRetry(context)
                }
                is RelayEngine.Effect.RelayDropped ->
                    RelayLog.log(context, "pending relay dropped")
            }
        }
    }

    // Best-effort ack (spec §3.4): one attempt, own token so its send-result
    // callbacks never touch the relay's activeToken aggregation, no retry.
    // Normal acks are one of four variations addressed to the requester's first
    // name from their whitelist entry; the fixed warning variant is sent when no
    // detection patterns are configured — the requester must not wait for a
    // relay that can never happen.
    private suspend fun sendAck(context: Context, to: String) {
        val settings = SettingsRepository(context).current()
        val entry = settings.whitelist.firstOrNull { PhoneNumber.matches(it.number, to) }
        val hasAssignedPattern = entry != null &&
            settings.otpPatterns.any { it.id in entry.subscribedPatternIds }
        val message = when {
            settings.compiledOtpPatterns().isEmpty() -> ACK_MESSAGE_NO_PATTERNS
            !hasAssignedPattern -> ACK_MESSAGE_NO_ASSIGNED_PATTERNS
            else -> AckMessage.compose(entry.name)
        }
        runCatching {
            SMSSender.send(context, to, message, UUID.randomUUID().toString())
        }.onFailure {
            scope.launch { RelayLog.log(context, "ack send threw: ${it.javaClass.simpleName}") }
        }
    }

    private fun ownerSuffix(engine: RelayEngine): String = when (val s = engine.state) {
        is RelayEngine.State.WindowOpen -> s.window.owner.takeLast(4)
        is RelayEngine.State.Relaying -> s.pending.owner.takeLast(4)
        is RelayEngine.State.Idle -> "????"
    }

    private fun executeSend(context: Context, to: String, body: String) {
        val token = UUID.randomUUID().toString()
        activeToken = token
        reportedParts = 0
        failedParts = 0
        lastAttemptAt = System.currentTimeMillis()
        // Part count is determined inside SMSSender; expectedParts is set lazily
        // by the first result callback. Single-part messages dominate OTP traffic.
        expectedParts = -1
        runCatching {
            SMSSender.send(context, to, body, token)
        }.onFailure {
            activeToken = null
            scope.launch {
                RelayLog.log(context, "send threw: ${it.javaClass.simpleName}")
                mutex.withLock {
                    engine?.let { e ->
                        val pendingBefore = (e.state as? RelayEngine.State.Relaying)?.pending
                        executeEffects(context, e, e.onSendFailure(System.currentTimeMillis()), pendingBefore)
                        persistState(context, e)
                    }
                }
            }
        }
    }

    companion object {
        /** Ack variant sent when no OTP detection patterns are configured (spec §3.4). */
        const val ACK_MESSAGE_NO_PATTERNS = "Ack: however no SMS would be sent - no matching rule"

        /** Ack variant sent when patterns exist but the requester is subscribed to none (spec §3.4). */
        const val ACK_MESSAGE_NO_ASSIGNED_PATTERNS = "Ack: no OTP banks assigned to you - no SMS would be sent"

        /** Process-wide singleton instance. */
        val instance: RelayController by lazy { RelayController() }
    }
}
