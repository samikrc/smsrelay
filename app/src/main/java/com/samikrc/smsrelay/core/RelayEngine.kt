package com.samikrc.smsrelay.core

/**
 * Pure state machine implementing the relay behavior of spec §3.
 *
 * The engine has no Android dependencies and is fully unit-testable. It decides
 * WHAT should happen; the caller ([com.samikrc.smsrelay.RelayController])
 * executes the emitted [Effect]s (sending SMS, scheduling retries) and persists
 * state across process death and reboots.
 *
 * States: Idle -> WindowOpen -> Relaying -> Idle.
 *
 * @property config the active relay configuration; replace it when settings change
 */
class RelayEngine(
    var config: Config,
) {

    /**
     * One OTP detection pattern with its stable identity (spec §4.3).
     *
     * @property id stable pattern id — contact subscriptions reference this, never the label
     * @property regex compiled detection regex
     */
    data class OTPRule(
        val id: String,
        val regex: Regex,
    )

    /**
     * Runtime configuration of the engine, derived from user settings.
     *
     * @property whitelist normalized phone numbers allowed to trigger relays
     * @property triggerKeyword exact message body (trimmed, case-insensitive) that opens a window
     * @property windowDurationMillis how long a window stays open, in milliseconds
     * @property otpPatterns classification patterns deciding whether an SMS is OTP-looking;
     *           a match by ANY entry the window owner is subscribed to suffices (spec §4.3).
     *           An empty list — or an owner with no subscribed patterns — matches nothing:
     *           windows still open but no SMS is ever relayed.
     * @property subscriptions normalized owner number -> ids of patterns they subscribed to;
     *           owners absent from the map (or with an empty set) are subscribed to nothing
     */
    data class Config(
        val whitelist: Set<String> = emptySet(),
        val triggerKeyword: String = DEFAULT_TRIGGER,
        val windowDurationMillis: Long = DEFAULT_WINDOW_MILLIS,
        val otpPatterns: List<OTPRule> = listOf(OTPRule(DEFAULT_OTP_ID, DEFAULT_OTP_REGEX)),
        val subscriptions: Map<String, Set<String>> = emptyMap(),
    )

    /**
     * An open relay window.
     *
     * @property owner normalized number of the requester who triggered the window
     * @property expiresAt epoch millis at which the window silently closes
     */
    data class Window(
        val owner: String,
        val expiresAt: Long,
    )

    /**
     * A matched OTP message that is being sent or retried.
     *
     * @property owner normalized number the OTP is being forwarded to
     * @property expiresAt epoch millis of the originating window's expiry — the retry deadline
     * @property body verbatim SMS body being forwarded
     * @property originalSender sender of the OTP message (bank shortcode etc.) — needed for history
     * @property attempts number of failed send attempts so far
     */
    data class PendingRelay(
        val owner: String,
        val expiresAt: Long,
        val body: String,
        val originalSender: String = "",
        val attempts: Int = 0,
    )

    /**
     * The engine's state hierarchy.
     */
    sealed interface State {
        /** No window open; all non-trigger SMS are ignored. */
        data object Idle : State

        /**
         * Window open, waiting for the first OTP-looking SMS.
         * @property window the open window
         */
        data class WindowOpen(val window: Window) : State

        /**
         * An OTP matched and is being sent/retried. Additional OTPs arriving in
         * this state are ignored — the first match wins (spec §3.6).
         * @property pending the relay in progress
         */
        data class Relaying(val pending: PendingRelay) : State
    }

    /**
     * Side effects the engine asks its caller to perform.
     */
    sealed interface Effect {
        /**
         * Forward [body] verbatim via SMS to [to].
         * @property to normalized destination number (the window owner)
         * @property body verbatim message body, may be long/multipart
         */
        data class SendSms(val to: String, val body: String) : Effect

        /** A window was opened or replaced by a valid trigger. Informational — log/persist. */
        data object WindowOpened : Effect

        /**
         * Send the trigger acknowledgment back to the requester (spec §3.4).
         * Best-effort: the caller makes one attempt and ignores failure.
         * @property to normalized number of the requester who triggered the window
         */
        data class SendAck(val to: String) : Effect

        /**
         * The owner re-triggered while their OTP was in flight; the retry deadline
         * was extended and the pending relay kept. Informational.
         */
        data object WindowExtended : Effect

        /** The relay SMS was sent successfully and the window closed. Informational. */
        data object WindowClosedByRelay : Effect

        /** The window expired without a successful relay. Informational. */
        data object WindowExpired : Effect

        /** A send attempt failed but the window is still alive — schedule a retry. */
        data object RetryScheduled : Effect

        /** A pending relay was dropped because its window expired. Informational. */
        data object RelayDropped : Effect
    }

    /**
     * Classification outcomes for incoming SMS, for diagnostics/logging.
     */
    enum class Outcome {
        /** Valid trigger; window opened or replaced. */
        TRIGGER_ACCEPTED,

        /** Valid trigger from the in-flight relay's owner; retry deadline extended. */
        TRIGGER_EXTENDED,

        /** Non-whitelisted sender and no window open; nothing happened. */
        IGNORED_NOT_WHITELISTED_NO_WINDOW,

        /** Whitelisted sender but not an exact trigger; never relayed. */
        IGNORED_WHITELISTED_NON_TRIGGER,

        /** Window open but message doesn't match any OTP pattern; window stays open. */
        IGNORED_NOT_OTP,

        /** Window open, message matches a pattern, but none the owner is subscribed to; window stays open. */
        IGNORED_NOT_SUBSCRIBED,

        /** OTP-ish message arrived while another relay is pending; first match wins. */
        IGNORED_OTP_WHILE_RELAYING,

        /** Trigger from a whitelisted number that does not own the in-flight relay. */
        IGNORED_TRIGGER_WHILE_RELAYING,

        /** Message matched the OTP regex during an open window; relay started. */
        OTP_MATCHED_RELAYING,
    }

    /**
     * Result of processing one incoming SMS.
     *
     * @property outcome how the message was classified, for logging
     * @property effects effects for the caller to execute, in order
     */
    data class Result(
        val outcome: Outcome,
        val effects: List<Effect>,
    )

    /** Current engine state. Mutated only internally; use [restore] to rehydrate. */
    var state: State = State.Idle
        private set

    /**
     * Restores persisted state after process death or reboot.
     *
     * Per spec §3.6, an unexpired window is restored; an expired one is discarded
     * (emitting the expiry effects so the caller can log it).
     *
     * @param state the previously persisted state
     * @param now current epoch millis
     * @return expiry effects if the restored state was already expired, empty otherwise
     */
    fun restore(state: State, now: Long): List<Effect> {
        this.state = state
        return expireIfNeeded(now)
    }

    /**
     * Processes one incoming SMS according to the classification pipeline of
     * spec §3.1: whitelisted trigger -> open/replace window (or extend the
     * deadline of an in-flight relay); whitelisted non-trigger -> ignore;
     * non-whitelisted during open window + OTP match on a pattern the owner is
     * subscribed to -> relay; everything else -> ignore.
     *
     * @param sender originating number or alphanumeric sender ID as received
     * @param body full message body
     * @param now current epoch millis
     * @return classification outcome plus effects to execute
     */
    fun onSmsReceived(sender: String, body: String, now: Long): Result {
        val expiryEffects = expireIfNeeded(now)

        if (PhoneNumber.matchesAny(sender, config.whitelist)) {
            if (isTrigger(body)) {
                val owner = PhoneNumber.normalize(sender)
                val inFlight = (state as? State.Relaying)?.pending
                if (inFlight != null) {
                    // A relay is already sending: never discard the captured OTP
                    // (spec §2.3). The owner may extend its retry deadline; anyone
                    // else waits until it resolves.
                    return if (PhoneNumber.matches(owner, inFlight.owner)) {
                        state = State.Relaying(
                            inFlight.copy(expiresAt = now + config.windowDurationMillis),
                        )
                        Result(Outcome.TRIGGER_EXTENDED, expiryEffects + Effect.WindowExtended)
                    } else {
                        Result(Outcome.IGNORED_TRIGGER_WHILE_RELAYING, expiryEffects)
                    }
                }
                val window = Window(
                    owner = owner,
                    expiresAt = now + config.windowDurationMillis,
                )
                state = State.WindowOpen(window)
                return Result(
                    Outcome.TRIGGER_ACCEPTED,
                    expiryEffects + Effect.WindowOpened + Effect.SendAck(window.owner),
                )
            }
            return Result(Outcome.IGNORED_WHITELISTED_NON_TRIGGER, expiryEffects)
        }

        return when (val s = state) {
            is State.Idle -> Result(Outcome.IGNORED_NOT_WHITELISTED_NO_WINDOW, expiryEffects)
            is State.WindowOpen -> {
                val matching = config.otpPatterns.filter { it.regex.containsMatchIn(body) }
                if (matching.isEmpty()) {
                    Result(Outcome.IGNORED_NOT_OTP, expiryEffects)
                } else if (matching.none { it.id in config.subscriptions[s.window.owner].orEmpty() }) {
                    Result(Outcome.IGNORED_NOT_SUBSCRIBED, expiryEffects)
                } else {
                    state = State.Relaying(
                        PendingRelay(
                            owner = s.window.owner,
                            expiresAt = s.window.expiresAt,
                            body = body,
                            originalSender = sender,
                        )
                    )
                    Result(
                        Outcome.OTP_MATCHED_RELAYING,
                        expiryEffects + Effect.SendSms(to = s.window.owner, body = body),
                    )
                }
            }
            is State.Relaying -> Result(Outcome.IGNORED_OTP_WHILE_RELAYING, expiryEffects)
        }
    }

    /**
     * Reports successful delivery of the pending relay's SMS parts.
     *
     * @param now current epoch millis
     * @return [Effect.WindowClosedByRelay] if a relay was pending, empty otherwise
     */
    fun onSendSuccess(now: Long): List<Effect> {
        if (state !is State.Relaying) return emptyList()
        state = State.Idle
        return listOf(Effect.WindowClosedByRelay)
    }

    /**
     * Reports failure of a send attempt. The window survives the failure per
     * spec §3.3: if it is still unexpired, a retry is scheduled; otherwise the
     * relay is dropped.
     *
     * @param now current epoch millis
     * @return [Effect.RetryScheduled], or [Effect.RelayDropped] + [Effect.WindowExpired]
     *         if the retry deadline has passed
     */
    fun onSendFailure(now: Long): List<Effect> {
        val pending = (state as? State.Relaying)?.pending ?: return emptyList()
        if (now >= pending.expiresAt) {
            state = State.Idle
            return listOf(Effect.RelayDropped, Effect.WindowExpired)
        }
        state = State.Relaying(pending.copy(attempts = pending.attempts + 1))
        return listOf(Effect.RetryScheduled)
    }

    /**
     * Records that one more send attempt is starting for the pending relay.
     *
     * Called by the caller immediately before re-sending, so [PendingRelay.attempts]
     * counts every attempt rather than only the reported failures — the in-app
     * status line shows it. Bookkeeping only; no state transition.
     */
    fun onSendAttempt() {
        val pending = (state as? State.Relaying)?.pending ?: return
        state = State.Relaying(pending.copy(attempts = pending.attempts + 1))
    }

    /**
     * Abandons all relay state when the user disables the service (spec §5).
     *
     * A disabled service must not deliver an OTP, even one captured before the
     * toggle was flipped, so the window and any pending relay are dropped without
     * sending.
     *
     * @return [Effect.RelayDropped] + [Effect.WindowExpired] if a relay was
     *         pending, [Effect.WindowExpired] for an open window, empty if idle
     */
    fun onServiceDisabled(): List<Effect> = when (state) {
        is State.WindowOpen -> {
            state = State.Idle
            listOf(Effect.WindowExpired)
        }
        is State.Relaying -> {
            state = State.Idle
            listOf(Effect.RelayDropped, Effect.WindowExpired)
        }
        is State.Idle -> emptyList()
    }

    /**
     * Closes the window if its expiry time has passed. Called before processing
     * any event (and periodically by the service) so expiry is never missed.
     *
     * @param now current epoch millis
     * @return expiry effects if a window or pending relay just expired, empty otherwise
     */
    fun expireIfNeeded(now: Long): List<Effect> {
        return when (val s = state) {
            is State.WindowOpen ->
                if (now >= s.window.expiresAt) {
                    state = State.Idle
                    listOf(Effect.WindowExpired)
                } else emptyList()
            is State.Relaying ->
                if (now >= s.pending.expiresAt) {
                    state = State.Idle
                    listOf(Effect.RelayDropped, Effect.WindowExpired)
                } else emptyList()
            is State.Idle -> emptyList()
        }
    }

    /**
     * Tests whether a message body is an exact trigger: the keyword alone,
     * case-insensitive, with surrounding whitespace ignored (spec §3.6).
     *
     * @param body raw SMS body
     * @return true if the body is exactly the trigger keyword
     */
    private fun isTrigger(body: String): Boolean =
        body.trim().equals(config.triggerKeyword, ignoreCase = true)

    companion object {
        /** Default trigger keyword, per spec §5. */
        const val DEFAULT_TRIGGER = "OTP"

        /** Default window duration: 10 minutes, per spec §5. */
        const val DEFAULT_WINDOW_MILLIS = 10 * 60 * 1000L

        /** Interval between send retries after a failure, per spec §3.3. */
        const val RETRY_INTERVAL_MILLIS = 60 * 1000L

        /**
         * Strict default OTP detection regex (spec §4.1): message must contain
         * the standalone word "otp" (any case) and a standalone 4-8 digit number.
         * DOTALL (`s`) lets the wildcards cross line breaks for multi-line SMSes.
         */
        val DEFAULT_OTP_REGEX = Regex("(?is)(?=.*\\botp\\b)(?=.*\\b\\d{4,8}\\b).*")

        /** Stable id of the seeded default pattern (spec §4.3). */
        const val DEFAULT_OTP_ID = "default"
    }
}
