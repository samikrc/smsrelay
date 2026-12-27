package com.samikrc.smsrelay.core

import kotlin.random.Random

/**
 * Composes the trigger acknowledgment SMS (spec §3.4).
 *
 * Pure and Android-free so the wording logic is unit-testable. Four variations
 * are chosen at random to keep the repeated acks from feeling robotic; each is
 * addressed to the requester's first name and degrades gracefully to a nameless
 * phrasing when the whitelist entry has no contact name.
 */
object AckMessage {

    /**
     * One acknowledgment wording in both forms.
     *
     * @property withName template with a single `%s` placeholder for the first name
     * @property withoutName the same variant phrased for a nameless entry
     */
    data class Variant(val withName: String, val withoutName: String)

    /** The four acknowledgment variations of spec §3.4. */
    val variants: List<Variant> = listOf(
        Variant(
            withName = "Hi %s, OTP relay is active. I'll forward the next OTP SMS to you.",
            withoutName = "Hi, OTP relay is active. I'll forward the next OTP SMS to you.",
        ),
        Variant(
            withName = "Ack — %s, your OTP window is open. The next OTP SMS comes straight to you.",
            withoutName = "Ack — your OTP window is open. The next OTP SMS comes straight to you.",
        ),
        Variant(
            withName = "Got it, %s. The next OTP SMS will be forwarded to you automatically.",
            withoutName = "Got it. The next OTP SMS will be forwarded to you automatically.",
        ),
        Variant(
            withName = "Noted, %s. I'll pass along the next OTP SMS the moment it arrives.",
            withoutName = "Noted. I'll pass along the next OTP SMS the moment it arrives.",
        ),
    )

    /**
     * Builds the ack text for a requester.
     *
     * The first name is the first whitespace-separated word of the contact
     * name — which is also the full name when it is a single word.
     *
     * @param contactName the whitelist entry's contact name; blank when none
     * @param random source of the variation choice — injectable for tests
     * @return the ack SMS body
     */
    fun compose(contactName: String, random: Random = Random.Default): String {
        val firstName = contactName.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        val variant = variants[random.nextInt(variants.size)]
        return if (firstName.isEmpty()) variant.withoutName else variant.withName.format(firstName)
    }
}
