package com.samikrc.smsrelay.core

/**
 * Phone number normalization and comparison utilities.
 *
 * Incoming SMS senders and whitelist entries may differ in formatting
 * (`+91 98765 43210` vs `09876543210` vs `919876543210`). Comparison is done on
 * trailing significant digits rather than full strings, which smooths out
 * country-code prefixes, leading zeros, spaces and dashes (spec §3.5).
 */
object PhoneNumber {

    /**
     * Strips everything except digits from a raw phone number string.
     *
     * @param raw the number as received from the SMS framework or typed by the user
     * @return digits-only form of the number (may be empty if input had no digits)
     */
    fun normalize(raw: String): String = raw.filter { it.isDigit() }

    /**
     * Compares two phone numbers for equality after normalization.
     *
     * Comparison uses the last 10 significant digits of each normalized number,
     * so country-code and trunk-prefix differences do not affect the result.
     *
     * @param a first number, any format
     * @param b second number, any format
     * @return true if both numbers refer to the same line; false if either is empty
     *         or they differ
     */
    fun matches(a: String, b: String): Boolean {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        val significant = 10
        val ta = na.takeLast(significant)
        val tb = nb.takeLast(significant)
        return ta == tb
    }

    /**
     * Checks whether a number matches any entry in the whitelist.
     *
     * @param number the number to test, any format
     * @param whitelist collection of whitelisted numbers, any format
     * @return true if [number] matches at least one whitelist entry
     */
    fun matchesAny(number: String, whitelist: Collection<String>): Boolean =
        whitelist.any { matches(number, it) }
}
