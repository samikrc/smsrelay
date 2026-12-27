package com.samikrc.smsrelay.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Wording rules for the trigger acknowledgment SMS (spec §3.4): first-name
 * addressing, single-word names, nameless fallback, and random variation.
 */
class AckMessageTest {

    private fun expectedVariant(seed: Int): AckMessage.Variant =
        AckMessage.variants[Random(seed).nextInt(AckMessage.variants.size)]

    @Test
    fun `two-word name uses only the first name`() {
        val text = AckMessage.compose("Priya Sharma", Random(0))
        assertEquals(expectedVariant(0).withName.format("Priya"), text)
    }

    @Test
    fun `single-word name is used as the full name`() {
        val text = AckMessage.compose("Priya", Random(1))
        assertEquals(expectedVariant(1).withName.format("Priya"), text)
    }

    @Test
    fun `blank name falls back to the nameless variant`() {
        val text = AckMessage.compose("", Random(0))
        assertEquals(expectedVariant(0).withoutName, text)
    }

    @Test
    fun `whitespace-only name falls back to the nameless variant`() {
        val text = AckMessage.compose("   ", Random(2))
        assertEquals(expectedVariant(2).withoutName, text)
    }

    @Test
    fun `all four variations are reachable through the random pick`() {
        val random = Random(42)
        val seen = (0 until 200).map { AckMessage.compose("Priya", random) }.toSet()
        assertEquals(4, seen.size)
        assertTrue(seen.all { it.contains("Priya") })
    }
}
