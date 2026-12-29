package com.samikrc.smsrelay.core

import com.samikrc.smsrelay.core.RelayEngine.Effect
import com.samikrc.smsrelay.core.RelayEngine.Outcome
import com.samikrc.smsrelay.core.RelayEngine.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full behavior matrix for [RelayEngine] per spec §3.1 and §3.6: trigger
 * validation, window lifecycle (open/replace/expire/close), relay semantics,
 * send-failure retry rules, state restoration, and number normalization.
 *
 * Test method names are written as sentences and serve as the executable
 * specification of each rule.
 */
class RelayEngineTest {

    private val wife = "+919876543210"
    private val wifeNormalized = "919876543210"
    private val bank = "AX-HDFCBK"

    private fun engine(
        whitelist: Set<String> = setOf(wife),
        windowMillis: Long = 10 * 60 * 1000L,
    ) = RelayEngine(
        RelayEngine.Config(
            whitelist = whitelist,
            windowDurationMillis = windowMillis,
            // Test default: every whitelisted contact subscribed to the default pattern.
            // Keys must be normalized, exactly like the engine's window owner.
            subscriptions = whitelist.associate { PhoneNumber.normalize(it) to setOf(RelayEngine.DEFAULT_OTP_ID) },
        )
    )

    private val otpSms = "OTP is 049518 for txn of INR 212.00 at Swiggy Inst on HDFC Bank card ending 8089. Valid till 06:45. Do not share OTP for security reasons"

    @Test
    fun `trigger from whitelisted number opens window`() {
        val e = engine()
        val r = e.onSmsReceived(wife, "OTP", now = 1000)
        assertEquals(Outcome.TRIGGER_ACCEPTED, r.outcome)
        assertTrue(r.effects.contains(Effect.WindowOpened))
        val s = e.state as State.WindowOpen
        assertEquals(wifeNormalized, s.window.owner)
        assertEquals(1000 + 10 * 60 * 1000L, s.window.expiresAt)
    }

    @Test
    fun `accepted trigger sends ack to requester`() {
        val e = engine()
        val r = e.onSmsReceived(wife, "OTP", now = 1000)
        val ack = r.effects.filterIsInstance<Effect.SendAck>().single()
        assertEquals(wifeNormalized, ack.to)
    }

    @Test
    fun `non-trigger messages never send ack`() {
        val e = engine()
        val r = e.onSmsReceived(wife, "hello", now = 1000)
        assertTrue(r.effects.none { it is Effect.SendAck })
    }

    @Test
    fun `a message matching any subscribed pattern is relayed`() {
        val e = RelayEngine(
            RelayEngine.Config(
                whitelist = setOf(wife),
                otpPatterns = listOf(
                    RelayEngine.OTPRule("hdfc", Regex("(?i)hdfc")),
                    RelayEngine.OTPRule("icici", Regex("(?i)icici")),
                ),
                subscriptions = mapOf(wifeNormalized to setOf("hdfc", "icici")),
            )
        )
        e.onSmsReceived(wife, "OTP", now = 1000)
        val r = e.onSmsReceived(bank, "Your ICICI transaction code is 4321", now = 2000)
        assertEquals(Outcome.OTP_MATCHED_RELAYING, r.outcome)
    }

    @Test
    fun `a match on a pattern the owner is not subscribed to is ignored`() {
        val e = RelayEngine(
            RelayEngine.Config(
                whitelist = setOf(wife),
                otpPatterns = listOf(
                    RelayEngine.OTPRule("hdfc", Regex("(?i)hdfc")),
                    RelayEngine.OTPRule("icici", Regex("(?i)icici")),
                ),
                subscriptions = mapOf(wifeNormalized to setOf("hdfc")),
            )
        )
        e.onSmsReceived(wife, "OTP", now = 1000)
        val r = e.onSmsReceived(bank, "Your ICICI transaction code is 4321", now = 2000)
        assertEquals(Outcome.IGNORED_NOT_SUBSCRIBED, r.outcome)
        assertTrue(r.effects.none { it is Effect.SendSms })
        assertTrue(e.state is State.WindowOpen)
    }

    @Test
    fun `subscriptions are per owner - one contact receiving does not affect another`() {
        val other = "+919000000001"
        val e = RelayEngine(
            RelayEngine.Config(
                whitelist = setOf(wife, other),
                otpPatterns = listOf(
                    RelayEngine.OTPRule("hdfc", Regex("(?i)hdfc")),
                    RelayEngine.OTPRule("icici", Regex("(?i)icici")),
                ),
                subscriptions = mapOf(
                    wifeNormalized to setOf("hdfc", "icici"),
                    "919000000001" to setOf("icici"),
                ),
            )
        )
        // The other contact triggers, then an HDFC message arrives: they are
        // subscribed to ICICI only, so it must not be relayed to them.
        e.onSmsReceived(other, "OTP", now = 1000)
        val hdfc = e.onSmsReceived("AX-HDFCBK", "OTP 123456 for HDFC Bank card", now = 2000)
        assertEquals(Outcome.IGNORED_NOT_SUBSCRIBED, hdfc.outcome)
        val icici = e.onSmsReceived("AX-ICICIB", "ICICI OTP 654321 for txn", now = 3000)
        assertEquals(Outcome.OTP_MATCHED_RELAYING, icici.outcome)
        val send = icici.effects.filterIsInstance<Effect.SendSms>().single()
        assertEquals("919000000001", send.to)
    }

    @Test
    fun `owner absent from the subscriptions map receives nothing`() {
        val e = RelayEngine(
            RelayEngine.Config(
                whitelist = setOf(wife),
                otpPatterns = listOf(RelayEngine.OTPRule("hdfc", Regex("(?i)hdfc"))),
                subscriptions = emptyMap(),
            )
        )
        val trigger = e.onSmsReceived(wife, "OTP", now = 1000)
        assertEquals(Outcome.TRIGGER_ACCEPTED, trigger.outcome)
        val r = e.onSmsReceived(bank, "HDFC OTP 123456", now = 2000)
        assertEquals(Outcome.IGNORED_NOT_SUBSCRIBED, r.outcome)
        assertTrue(e.state is State.WindowOpen)
    }

    @Test
    fun `empty pattern list never matches but windows still open`() {
        val e = RelayEngine(
            RelayEngine.Config(
                whitelist = setOf(wife),
                otpPatterns = emptyList(),
            )
        )
        val trigger = e.onSmsReceived(wife, "OTP", now = 1000)
        assertEquals(Outcome.TRIGGER_ACCEPTED, trigger.outcome)
        val r = e.onSmsReceived(bank, otpSms, now = 2000)
        assertEquals(Outcome.IGNORED_NOT_OTP, r.outcome)
        assertTrue(e.state is State.WindowOpen)
    }

    @Test
    fun `trigger is case-insensitive and trims whitespace`() {
        val e = engine()
        assertEquals(Outcome.TRIGGER_ACCEPTED, e.onSmsReceived(wife, "otp", 0).outcome)
        assertEquals(Outcome.TRIGGER_ACCEPTED, e.onSmsReceived(wife, "  Otp \n", 0).outcome)
    }

    @Test
    fun `trigger embedded in longer message is not a trigger`() {
        val e = engine()
        assertEquals(
            Outcome.IGNORED_WHITELISTED_NON_TRIGGER,
            e.onSmsReceived(wife, "send otp pls", 0).outcome,
        )
        assertEquals(State.Idle, e.state)
    }

    @Test
    fun `sms from unknown number with no window is ignored`() {
        val e = engine()
        val r = e.onSmsReceived(bank, otpSms, 0)
        assertEquals(Outcome.IGNORED_NOT_WHITELISTED_NO_WINDOW, r.outcome)
        assertTrue(r.effects.none { it is Effect.SendSms })
    }

    @Test
    fun `otp during open window is forwarded verbatim to window owner`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 1000)
        val r = e.onSmsReceived(bank, otpSms, now = 2000)
        assertEquals(Outcome.OTP_MATCHED_RELAYING, r.outcome)
        val send = r.effects.filterIsInstance<Effect.SendSms>().single()
        assertEquals(wifeNormalized, send.to)
        assertEquals(otpSms, send.body)
    }

    @Test
    fun `non-otp sms during open window is ignored and window stays open`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        val r = e.onSmsReceived(bank, "Your account statement is ready", now = 1000)
        assertEquals(Outcome.IGNORED_NOT_OTP, r.outcome)
        assertTrue(e.state is State.WindowOpen)
    }

    @Test
    fun `window closes after successful relay and further otps are ignored`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val closeEffects = e.onSendSuccess(now = 2000)
        assertTrue(closeEffects.contains(Effect.WindowClosedByRelay))
        assertEquals(State.Idle, e.state)

        val r = e.onSmsReceived(bank, otpSms, now = 3000)
        assertEquals(Outcome.IGNORED_NOT_WHITELISTED_NO_WINDOW, r.outcome)
    }

    @Test
    fun `window expires silently without relay`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        val effects = e.expireIfNeeded(now = 10 * 60 * 1000L + 1)
        assertTrue(effects.contains(Effect.WindowExpired))
        assertEquals(State.Idle, e.state)
    }

    @Test
    fun `retrigger during open window resets timer`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(wife, "OTP", now = 5 * 60 * 1000L)
        val s = e.state as State.WindowOpen
        assertEquals(5 * 60 * 1000L + 10 * 60 * 1000L, s.window.expiresAt)
    }

    @Test
    fun `trigger from second whitelisted person retargets window`() {
        val kid = "+919123456789"
        val e = engine(whitelist = setOf(wife, kid))
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(kid, "otp", now = 1000)
        val s = e.state as State.WindowOpen
        assertEquals(PhoneNumber.normalize(kid), s.window.owner)
    }

    @Test
    fun `whitelisted non-trigger message never relays even during window`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        val r = e.onSmsReceived(wife, "call me at 54321", now = 1000)
        assertEquals(Outcome.IGNORED_WHITELISTED_NON_TRIGGER, r.outcome)
        assertTrue(r.effects.none { it is Effect.SendSms })
        assertTrue(e.state is State.WindowOpen)
    }

    @Test
    fun `send failure schedules retry and window survives`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val effects = e.onSendFailure(now = 2000)
        assertTrue(effects.contains(Effect.RetryScheduled))
        val s = e.state as State.Relaying
        assertEquals(1, s.pending.attempts)
    }

    @Test
    fun `send failure after expiry drops relay`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val effects = e.onSendFailure(now = 11 * 60 * 1000L)
        assertTrue(effects.contains(Effect.RelayDropped))
        assertTrue(effects.contains(Effect.WindowExpired))
        assertEquals(State.Idle, e.state)
    }

    @Test
    fun `additional otp during relaying is ignored`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val r = e.onSmsReceived(bank, otpSms, now = 2000)
        assertEquals(Outcome.IGNORED_OTP_WHILE_RELAYING, r.outcome)
        assertTrue(r.effects.none { it is Effect.SendSms })
    }

    @Test
    fun `expired window is lazily closed when next sms arrives`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        val r = e.onSmsReceived(bank, otpSms, now = 11 * 60 * 1000L)
        assertTrue(r.effects.contains(Effect.WindowExpired))
        assertTrue(r.effects.none { it is Effect.SendSms })
    }

    @Test
    fun `restore discards expired state`() {
        val e = engine()
        val expired = State.WindowOpen(RelayEngine.Window(wifeNormalized, expiresAt = 500))
        val effects = e.restore(expired, now = 1000)
        assertEquals(State.Idle, e.state)
        assertTrue(effects.contains(Effect.WindowExpired))
    }

    @Test
    fun `restore keeps unexpired window`() {
        val e = engine()
        val open = State.WindowOpen(RelayEngine.Window(wifeNormalized, expiresAt = 5000))
        e.restore(open, now = 1000)
        assertTrue(e.state is State.WindowOpen)
    }

    @Test
    fun `number normalization matches indian format variants`() {
        assertTrue(PhoneNumber.matches("+91 98765 43210", "919876543210"))
        assertTrue(PhoneNumber.matches("09876543210", "+919876543210"))
        assertTrue(PhoneNumber.matches("9876543210", "+91-9876543210"))
        assertTrue(!PhoneNumber.matches("9876543210", "9876543211"))
    }

    @Test
    fun `same owner re-trigger during relay extends deadline and keeps the captured otp`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val r = e.onSmsReceived(wife, "otp", now = 2 * 60 * 1000L)
        assertEquals(Outcome.TRIGGER_EXTENDED, r.outcome)
        assertTrue(r.effects.contains(Effect.WindowExtended))
        val s = e.state as State.Relaying
        assertEquals(otpSms, s.pending.body)
        assertEquals(2 * 60 * 1000L + 10 * 60 * 1000L, s.pending.expiresAt)
    }

    @Test
    fun `trigger from another whitelisted number during relay is ignored`() {
        val kid = "+919123456789"
        val e = engine(whitelist = setOf(wife, kid))
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val r = e.onSmsReceived(kid, "OTP", now = 2000)
        assertEquals(Outcome.IGNORED_TRIGGER_WHILE_RELAYING, r.outcome)
        val s = e.state as State.Relaying
        assertEquals(wifeNormalized, s.pending.owner)
        assertEquals(otpSms, s.pending.body)
    }

    @Test
    fun `send attempt counter increments without discarding the pending relay`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        e.onSendAttempt()
        val s = e.state as State.Relaying
        assertEquals(1, s.pending.attempts)
        assertEquals(otpSms, s.pending.body)
    }

    @Test
    fun `disabling the service drops a pending relay`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        e.onSmsReceived(bank, otpSms, now = 1000)
        val effects = e.onServiceDisabled()
        assertTrue(effects.contains(Effect.RelayDropped))
        assertTrue(effects.contains(Effect.WindowExpired))
        assertEquals(State.Idle, e.state)
    }

    @Test
    fun `disabling the service closes an open window`() {
        val e = engine()
        e.onSmsReceived(wife, "OTP", now = 0)
        val effects = e.onServiceDisabled()
        assertTrue(effects.contains(Effect.WindowExpired))
        assertEquals(State.Idle, e.state)
    }

    @Test
    fun `disabling an idle service is a no-op`() {
        val e = engine()
        assertTrue(e.onServiceDisabled().isEmpty())
        assertEquals(State.Idle, e.state)
    }

    @Test
    fun `restore keeps an unexpired pending relay so it can be re-sent`() {
        val e = engine()
        val pending = RelayEngine.PendingRelay(wifeNormalized, expiresAt = 5000, body = otpSms)
        e.restore(State.Relaying(pending), now = 1000)
        val s = e.state as State.Relaying
        assertEquals(otpSms, s.pending.body)
    }
}
