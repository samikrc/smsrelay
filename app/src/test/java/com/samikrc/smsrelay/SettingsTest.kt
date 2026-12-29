package com.samikrc.smsrelay

import com.samikrc.smsrelay.core.RelayEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Validation of user-supplied settings before they reach the engine (spec §4.3).
 *
 * Since detection moved to a pattern LIST, invalid entries no longer disable
 * relaying — they are skipped at compile time, and an empty effective list is
 * the strict no-match configuration: triggers, windows and acks keep working,
 * nothing is ever relayed.
 */
class SettingsTest {

    @Test
    fun `blank patterns are skipped at compile time`() {
        val settings = Settings(otpPatterns = listOf(OTPPattern(id = "p1", pattern = "")))
        assertTrue(settings.compiledOtpPatterns().isEmpty())
    }

    @Test
    fun `malformed patterns are skipped at compile time`() {
        val settings = Settings(otpPatterns = listOf(OTPPattern(id = "p1", pattern = "(?i)(?=.*otp")))
        assertTrue(settings.compiledOtpPatterns().isEmpty())
    }

    @Test
    fun `invalid entries never reach the engine but valid siblings do`() {
        val settings = Settings(
            otpPatterns = listOf(
                OTPPattern(id = "p1", label = "broken", pattern = "(?!"),
                OTPPattern(id = "p2", label = "HDFC", pattern = "(?i)hdfc"),
            )
        )
        val compiled = settings.compiledOtpPatterns()
        assertEquals(1, compiled.size)
        assertEquals("(?i)hdfc", compiled.single().pattern)
    }

    @Test
    fun `empty pattern list still produces an engine config`() {
        val config = Settings(otpPatterns = emptyList()).toEngineConfig()
        assertTrue(config.otpPatterns.isEmpty())
    }

    @Test
    fun `default settings seed the default detection pattern`() {
        val config = Settings().toEngineConfig()
        assertEquals(listOf(RelayEngine.DEFAULT_OTP_REGEX.pattern), config.otpPatterns.map { it.regex.pattern })
    }

    @Test
    fun `whitelist entries reach the engine config as bare numbers`() {
        val config = Settings(
            whitelist = setOf(WhitelistEntry(name = "Mom", number = "919876543210")),
        ).toEngineConfig()
        assertEquals(setOf("919876543210"), config.whitelist)
    }

    @Test
    fun `pattern subscriptions reach the engine config keyed by number`() {
        val config = Settings(
            whitelist = setOf(
                WhitelistEntry(name = "Mom", number = "919876543210", subscribedPatternIds = setOf("p2")),
            ),
        ).toEngineConfig()
        assertEquals(setOf("p2"), config.subscriptions["919876543210"])
    }

    @Test
    fun `pattern ids reach the engine config`() {
        val config = Settings(
            otpPatterns = listOf(OTPPattern(id = "bank-q", label = "Bank Q", pattern = "(?i)q")),
        ).toEngineConfig()
        assertEquals(listOf("bank-q"), config.otpPatterns.map { it.id })
    }

    @Test
    fun `compiled patterns match across line breaks`() {
        val regex = Settings().compiledOtpPatterns().single()
        assertTrue(regex.containsMatchIn("Your OTP for DigiYatra is\n123456"))
    }

    @Test
    fun `trigger keyword must be a single word`() {
        assertTrue(SettingsRepository.isValidTriggerKeyword("OTP"))
        assertTrue(SettingsRepository.isValidTriggerKeyword("  otp  "))
        assertFalse(SettingsRepository.isValidTriggerKeyword("OTP please"))
        assertFalse(SettingsRepository.isValidTriggerKeyword(""))
        assertFalse(SettingsRepository.isValidTriggerKeyword("   "))
    }

    @Test
    fun `window duration must be strictly between 1 and 15 minutes`() {
        assertFalse(SettingsRepository.isValidWindowDuration(60_000L))
        assertFalse(SettingsRepository.isValidWindowDuration(15 * 60_000L))
        assertFalse(SettingsRepository.isValidWindowDuration(20 * 60_000L))
        assertTrue(SettingsRepository.isValidWindowDuration(2 * 60_000L))
        assertTrue(SettingsRepository.isValidWindowDuration(10 * 60_000L))
        assertTrue(SettingsRepository.isValidWindowDuration(14 * 60_000L))
        assertFalse(SettingsRepository.isValidWindowDuration(150_000L))
    }
}
