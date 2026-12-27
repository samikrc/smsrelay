package com.samikrc.smsrelay

import com.samikrc.smsrelay.core.RelayEngine
import org.junit.Assert.assertEquals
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
        val settings = Settings(otpPatterns = listOf(OTPPattern(pattern = "")))
        assertTrue(settings.compiledOtpPatterns().isEmpty())
    }

    @Test
    fun `malformed patterns are skipped at compile time`() {
        val settings = Settings(otpPatterns = listOf(OTPPattern(pattern = "(?i)(?=.*otp")))
        assertTrue(settings.compiledOtpPatterns().isEmpty())
    }

    @Test
    fun `invalid entries never reach the engine but valid siblings do`() {
        val settings = Settings(
            otpPatterns = listOf(
                OTPPattern(label = "broken", pattern = "(?!"),
                OTPPattern(label = "HDFC", pattern = "(?i)hdfc"),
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
        assertEquals(listOf(RelayEngine.DEFAULT_OTP_REGEX.pattern), config.otpPatterns.map { it.pattern })
    }

    @Test
    fun `whitelist entries reach the engine config as bare numbers`() {
        val config = Settings(
            whitelist = setOf(WhitelistEntry(name = "Mom", number = "919876543210")),
        ).toEngineConfig()
        assertEquals(setOf("919876543210"), config.whitelist)
    }
}
