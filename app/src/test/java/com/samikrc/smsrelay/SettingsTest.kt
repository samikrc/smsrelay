package com.samikrc.smsrelay

import com.samikrc.smsrelay.core.RelayEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Validation of user-supplied settings before they reach the engine (spec §4.3).
 *
 * The case that matters is the blank pattern: `Regex("")` compiles happily and
 * matches every message, so accepting it would relay whatever arrives during a
 * window instead of only OTP-looking traffic.
 */
class SettingsTest {

    @Test
    fun `blank regex disables relaying`() {
        val settings = Settings(otpRegexPattern = "")
        assertNull(settings.otpRegexOrNull())
        assertNull(settings.toEngineConfig())
    }

    @Test
    fun `whitespace-only regex disables relaying`() {
        assertNull(Settings(otpRegexPattern = "   ").toEngineConfig())
    }

    @Test
    fun `malformed regex disables relaying`() {
        assertNull(Settings(otpRegexPattern = "(?i)(?=.*otp").toEngineConfig())
    }

    @Test
    fun `valid regex reaches the engine config unchanged`() {
        val config = Settings(whitelist = setOf("919876543210")).toEngineConfig()
        assertTrue(config != null)
        assertEquals(RelayEngine.DEFAULT_OTP_REGEX.pattern, config!!.otpRegex.pattern)
        assertEquals(setOf("919876543210"), config.whitelist)
    }
}
