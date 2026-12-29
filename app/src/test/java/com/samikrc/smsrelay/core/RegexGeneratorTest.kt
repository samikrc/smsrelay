package com.samikrc.smsrelay.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `card last 4 digits are detected from card-ending phrasing`() {
        assertEquals("8089", RegexGenerator.detectCardLast4(listOf(hdfcSample1, hdfcSample2)))
    }

    @Test
    fun `card last 4 detection handles ending with, ending in and xx forms`() {
        assertEquals("4321", RegexGenerator.detectCardLast4(listOf("OTP 111111 for card ending with 4321")))
        assertEquals("4321", RegexGenerator.detectCardLast4(listOf("OTP 111111 for card ending in 4321")))
        assertEquals("4321", RegexGenerator.detectCardLast4(listOf("OTP 111111 for card xx4321")))
    }

    @Test
    fun `card last 4 detection returns null when samples disagree or lack context`() {
        assertNull(RegexGenerator.detectCardLast4(listOf("OTP 111111 ending 4321", "OTP 222222 ending 9999")))
        assertNull(RegexGenerator.detectCardLast4(listOf("OTP 111111 for txn of INR 212")))
    }

    @Test
    fun `generation surfaces the detected card last 4 digits`() {
        val result = RegexGenerator.generate(positives = listOf(hdfcSample1, hdfcSample2))
        assertEquals("8089", result.cardLast4)
    }

    @Test
    fun `with card last 4 narrows the pattern to that card only`() {
        val base = RegexGenerator.generate(positives = listOf(hdfcSample1, hdfcSample2)).selected!!.pattern
        val narrowed = RegexGenerator.withCardLast4(base, "8089")
        val regex = Regex(narrowed)
        assertTrue(regex.containsMatchIn(hdfcSample1))
        assertTrue(regex.containsMatchIn(hdfcSample2))
        // Same bank wording, different card: base matches, narrowed does not.
        val otherCard = hdfcSample1.replace("8089", "1234")
        assertTrue(Regex(base).containsMatchIn(otherCard))
        assertFalse(regex.containsMatchIn(otherCard))
        assertFalse(regex.containsMatchIn(txnAlert))
    }

    @Test
    fun `without card last 4 restores the base pattern`() {
        val base = "(?i)(?=.*\\botp\\b)(?=.*\\b\\d{6}\\b).*"
        val narrowed = RegexGenerator.withCardLast4(base, "8089")
        assertEquals(base, RegexGenerator.withoutCardLast4(narrowed, "8089"))
        assertEquals(narrowed, RegexGenerator.withCardLast4(narrowed, "8089"))
    }

    @Test
    fun `parseSamples splits blank-line separated multi-line messages`() {
        val text = "Your OTP for DigiYatra is\n123456\nValid for 5 minutes\n\nYour OTP for DigiYatra is\n654321\nValid for 5 minutes"
        val samples = RegexGenerator.parseSamples(text)
        assertEquals(2, samples.size)
        assertEquals("Your OTP for DigiYatra is\n123456\nValid for 5 minutes", samples[0])
        assertEquals("Your OTP for DigiYatra is\n654321\nValid for 5 minutes", samples[1])
    }

    @Test
    fun `parseSamples falls back to one message per line without blank lines`() {
        val samples = RegexGenerator.parseSamples("OTP 111111\nOTP 222222")
        assertEquals(listOf("OTP 111111", "OTP 222222"), samples)
    }

    @Test
    fun `parseSamples ignores trailing blank lines when choosing the split mode`() {
        // A blank line at the very end must not flip single-line samples into
        // blank-line mode: input is trimmed before the check.
        val samples = RegexGenerator.parseSamples("OTP 111111\nOTP 222222\n\n")
        assertEquals(listOf("OTP 111111", "OTP 222222"), samples)
    }

    @Test
    fun `parseSamples ignores leading and trailing blank lines in blank-line mode`() {
        val samples = RegexGenerator.parseSamples(
            "\n\nYour OTP is\n123456\n\nYour OTP is\n654321\n\n\n",
        )
        assertEquals(listOf("Your OTP is\n123456", "Your OTP is\n654321"), samples)
    }

    @Test
    fun `parseSamples drops blank input`() {
        assertTrue(RegexGenerator.parseSamples("   \n\n  ").isEmpty())
    }

    @Test
    fun `multi-line samples generate a pattern that matches across line breaks`() {
        val result = RegexGenerator.generate(
            positives = listOf(
                "Your OTP for DigiYatra is\n123456\nValid for 5 minutes",
                "Your OTP for DigiYatra is\n654321\nValid for 5 minutes",
            ),
        )
        val selected = result.selected ?: error("expected a pattern")
        val regex = Regex(selected.pattern, RegexOption.DOT_MATCHES_ALL)
        assertTrue(regex.containsMatchIn("Your OTP for DigiYatra is\n123456\nValid for 5 minutes"))
    }

    @Test
    fun `default regex matches a multi-line otp message with DOTALL`() {
        val regex = Regex(RelayEngine.DEFAULT_OTP_REGEX.pattern, RegexOption.DOT_MATCHES_ALL)
        assertTrue(regex.containsMatchIn("Your OTP for DigiYatra is\n123456"))
    }

    @Test
    fun `with card last 4 handles the DOTALL flag prefix`() {
        val base = "(?is)(?=.*\\botp\\b)(?=.*\\b\\d{6}\\b).*"
        val narrowed = RegexGenerator.withCardLast4(base, "8089")
        assertEquals("(?is)(?=.*\\b8089\\b)(?=.*\\botp\\b)(?=.*\\b\\d{6}\\b).*", narrowed)
        assertEquals(base, RegexGenerator.withoutCardLast4(narrowed, "8089"))
    }
}
