package com.samikrc.smsrelay.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Detection rules for the default OTP regex, validated against real redacted
 * samples (spec §4). Documents both what must match and the known-miss cases
 * accepted by the strict-bias design.
 */
class OTPDetectionTest {

    private val regex = RelayEngine.DEFAULT_OTP_REGEX

    @Test
    fun `hdfc sample messages match`() {
        val samples = listOf(
            "OTP is 049518 for txn of INR 212.00 at Swiggy Inst on HDFC Bank card ending 8089. Valid till 06:45. Do not share OTP for security reasons",
            "OTP is 842748 for txn of INR 953.00 at INDIAN OIL  on HDFC Bank card ending 8089. Valid till  09:04. Do not share OTP for security reasons",
        )
        samples.forEach { assertTrue("should match: $it", regex.containsMatchIn(it)) }
    }

    @Test
    fun `common otp phrasings match`() {
        assertTrue(regex.containsMatchIn("123456 is your OTP for login"))
        assertTrue(regex.containsMatchIn("Your otp: 4829"))
        assertTrue(regex.containsMatchIn("OTP 58291034 valid for 10 minutes"))
    }

    @Test
    fun `non-otp messages do not match`() {
        val negatives = listOf(
            "call me at 5",
            "INR 500.00 spent on your card at Amazon",
            "Your account statement is ready",
            "Meeting moved to 1545 tomorrow",
        )
        negatives.forEach { assertFalse("should not match: $it", regex.containsMatchIn(it)) }
    }

    @Test
    fun `verification code without the word otp is a known miss`() {
        assertFalse(regex.containsMatchIn("Your verification code is 482910"))
    }
}
