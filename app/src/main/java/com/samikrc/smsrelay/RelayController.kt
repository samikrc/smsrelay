package com.samikrc.smsrelay

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.samikrc.smsrelay.core.RelayEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    private var activeToken: String? = null
    private var expectedParts = 0
    private var failedParts = 0
    private var reportedParts = 0
    private var lastAttemptAt = 0L

    /**
     * Main entry point for every incoming SMS, called by [SmsReceiver].
     *
     * Reloads settings, refreshes engine config, runs the classification
     * pipeline, executes the resulting effects and persists state. Does nothing
     * if the service is disabled or the stored regex is invalid.
     *
     * @param context any context
     * @param sender originating address exactly as delivered by the framework
     * @param body full message body (multipart messages are already concatenated)
     */
    fun onSmsReceived(context: Context, sender: String, body: String) {
        scope.launch {
            mutex.withLock {
                val appContext = context.applicationContext
                val settings = SettingsRepository(appContext).current()
                if (!settings.serviceEnabled) return@withLock
                val config = settings.toEngineConfig() ?: run {
                    RelayLog.log(appContext, "relay impossible: invalid OTP regex in settings")
                    return@withLock
                }
                val engine = ensureEngine(appContext, config)
                val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                val now = System.currentTimeMillis()
                val result = engine.onSmsReceived(sender, body, now)
                RelayLog.log(appContext, "sms from ...${sender.takeLast(4)}: ${result.outcome}")
                executeEffects(appContext, engine, result.effects, pendingBefore)
                persistState(appContext, engine)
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
     * @param token correlation token originally passed to [SmsSender.send]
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
     * Two duties: close expired windows even when no SMS arrives, and re-attempt
     * pending relays whose last send attempt is older than the retry interval
     * (covers both failure retries and results lost to process death — the
     * latter resend is safe because a duplicate OTP SMS is harmless compared to
     * a silently dropped one).
     *
     * @param context any context
     */
    fun tick(context: Context) {
        scope.launch {
            mutex.withLock {
                val appContext = context.applicationContext
                val engine = engine ?: return@withLock
                val now = System.currentTimeMillis()
                val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                val expiryEffects = engine.expireIfNeeded(now)
                executeEffects(appContext, engine, expiryEffects, pendingBefore)

                val pending = (engine.state as? RelayEngine.State.Relaying)?.pending
                if (pending != null && now - lastAttemptAt >= RelayEngine.RETRY_INTERVAL_MILLIS) {
                    RelayLog.log(appContext, "watchdog retrying pending relay")
                    executeSend(appContext, pending.owner, pending.body)
                }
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
                val config = settings.toEngineConfig() ?: return@withLock
                val engine = ensureEngine(appContext, config)
                val now = System.currentTimeMillis()
                val pendingBefore = (engine.state as? RelayEngine.State.Relaying)?.pending
                executeEffects(appContext, engine, engine.expireIfNeeded(now), pendingBefore)
                val pending = (engine.state as? RelayEngine.State.Relaying)?.pending
                if (pending != null) {
                    RelayLog.log(appContext, "restored pending relay, re-attempting send")
                    executeSend(appContext, pending.owner, pending.body)
                }
                persistState(appContext, engine)
            }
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
        restoreState(context, created)
        return created
    }

    private suspend fun restoreState(context: Context, engine: RelayEngine) {
        val prefs = context.stateStore.data.first()
        val type = prefs[StateKeys.TYPE] ?: return
        val owner = prefs[StateKeys.OWNER] ?: return
        val expiresAt = prefs[StateKeys.EXPIRES_AT] ?: return
        val restored: RelayEngine.State = when (type) {
            "open" -> RelayEngine.State.WindowOpen(RelayEngine.Window(owner, expiresAt))
            "relaying" -> RelayEngine.State.Relaying(
                RelayEngine.PendingRelay(
                    owner = owner,
                    expiresAt = expiresAt,
                    body = prefs[StateKeys.BODY] ?: return,
                    originalSender = prefs[StateKeys.ORIGINAL_SENDER] ?: "",
                    attempts = prefs[StateKeys.ATTEMPTS] ?: 0,
                )
            )
            else -> return
        }
        engine.restore(restored, System.currentTimeMillis())
    }

    private suspend fun persistState(context: Context, engine: RelayEngine) {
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
                is RelayEngine.Effect.WindowClosedByRelay ->
                    RelayLog.log(context, "window closed by relay")
                is RelayEngine.Effect.WindowExpired ->
                    RelayLog.log(context, "window expired")
                is RelayEngine.Effect.RetryScheduled ->
                    RelayLog.log(context, "retry scheduled")
                is RelayEngine.Effect.RelayDropped ->
                    RelayLog.log(context, "pending relay dropped (window expired)")
            }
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
        // Part count is determined inside SmsSender; expectedParts is set lazily
        // by the first result callback. Single-part messages dominate OTP traffic.
        expectedParts = -1
        runCatching {
            SmsSender.send(context, to, body, token)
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
        /** Process-wide singleton instance. */
        val instance: RelayController by lazy { RelayController() }
    }
}
