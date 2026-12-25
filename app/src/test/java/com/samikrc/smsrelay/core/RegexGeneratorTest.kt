package com.samikrc.smsrelay.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavior of the sample-derived pattern generator (spec §4.4): strictest-first
 * candidate ordering, all-positives/zero-negatives validation, fallbacks for
 * heterogeneous samples, and graceful handling of unusable input.
 *
 * Test method names are the executable spec of each rule.
 */
class RegexGeneratorTest {

    private val hdfcSample1 = "OTP is 049518 for txn of INR 212.00 at Swiggy Inst on HDFC Bank card ending 8089. Valid till 06:45. Do not share OTP for security reasons"
    private val hdfcSample2 = "OTP is 842748 for txn of INR 953.00 at INDIAN OIL  on HDFC Bank card ending 8089. Valid till  09:04. Do not share OTP for security reasons"
    private val txnAlert = "INR 500.00 spent on your HDFC Bank card ending 8089 at Amazon"

    @Test
    fun `hdfc samples select a literal anchor that rejects a txn alert`() {
        val result = RegexGenerator.generate(
            positives = listOf(hdfcSample1, hdfcSample2),
            negatives = listOf(txnAlert),
        )
        val selected = result.selected
        assertNotNull(selected)
        assertTrue(selected!!.strategy.startsWith("Literal phrase"))
        val regex = Regex(selected.pattern)
        assertTrue(regex.containsMatchIn(hdfcSample1))
        assertTrue(regex.containsMatchIn(hdfcSample2))
        assertTrue(!regex.containsMatchIn(txnAlert))
    }

    @Test
    fun `verification code wording without the word otp is handled`() {
        val result = RegexGenerator.generate(
            positives = listOf(
                "Your verification code is 482910",
                "Your verification code is 119283",
            ),
            negatives = listOf("Your order has shipped"),
        )
        val selected = result.selected
        assertNotNull(selected)
        val regex = Regex(selected!!.pattern)
        assertTrue(regex.containsMatchIn("Your verification code is 482910"))
        assertTrue(!regex.containsMatchIn("Your order has shipped"))
    }

    @Test
    fun `heterogeneous samples fall back to keyword plus digits`() {
        val result = RegexGenerator.generate(
            positives = listOf(
                "OTP is 049518 for txn at Swiggy",
                "123456 is your OTP for login",
            ),
            negatives = listOf("OTP helpline is 1800"),
        )
        val selected = result.selected
        assertNotNull(selected)
        assertTrue(selected!!.strategy.contains("Keyword"))
        val regex = Regex(selected.pattern)
        assertTrue(regex.containsMatchIn("OTP is 049518 for txn at Swiggy"))
        assertTrue(regex.containsMatchIn("123456 is your OTP for login"))
    }

    @Test
    fun `empty input yields no pattern and a warning`() {
        val result = RegexGenerator.generate(positives = listOf("", "  "))
        assertNull(result.selected)
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun `samples without any code yield no pattern and a warning`() {
        val result = RegexGenerator.generate(positives = listOf("Hello there", "Meeting moved"))
        assertNull(result.selected)
        assertTrue(result.warnings.any { it.contains("No 4-8 digit code") })
    }

    @Test
    fun `candidates are attempted strictest first`() {
        val result = RegexGenerator.generate(
            positives = listOf(hdfcSample1, hdfcSample2),
            negatives = listOf(txnAlert),
        )
        assertTrue(result.attempted.isNotEmpty())
        assertTrue(result.attempted.first().strategy.startsWith("Literal phrase"))
        assertEquals(result.attempted.first(), result.selected)
    }

    @Test
    fun `all positives match the selected pattern`() {
        val result = RegexGenerator.generate(
            positives = listOf(hdfcSample1, hdfcSample2),
        )
        val selected = result.selected ?: error("expected a pattern")
        assertEquals(selected.positivesTotal, selected.positivesMatched)
        assertEquals(0, selected.falsePositives)
    }

    @Test
    fun `amount and time digits are not mistaken for code lengths`() {
        val result = RegexGenerator.generate(
            positives = listOf(
                "OTP is 049518 for txn of INR 212.00 valid till 06:45",
                "OTP is 842748 for txn of INR 953.00 valid till 09:04",
            ),
        )
        // The amount (INR 212.00) and time (06:45) digit groups must not pollute
        // the derived code length — the keyword candidate must say exactly 6.
        assertTrue(
            result.attempted.any { it.strategy.contains("exact code length (6)") },
        )
    }
}
