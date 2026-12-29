package com.samikrc.smsrelay

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.samikrc.smsrelay.core.PhoneNumber
import com.samikrc.smsrelay.core.RelayEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.dataStore by preferencesDataStore(name = "settings")

/**
 * One whitelisted requester (spec §5).
 *
 * @property name contact display name captured from the system picker at pick
 *           time, for list display only; blank for entries migrated from before
 *           names were stored
 * @property number normalized phone number — the only value matching logic uses
 * @property subscribedPatternIds ids of the OTP patterns this contact may
 *           receive (spec §4.3); empty means nothing is ever relayed to them
 */
data class WhitelistEntry(
    val name: String = "",
    val number: String,
    val subscribedPatternIds: Set<String> = emptySet(),
)

/**
 * One OTP detection pattern (spec §4.3).
 *
 * @property id stable internal identity — subscriptions reference this, so
 *           editing the label or regex never drops assignments
 * @property label mandatory user-facing name (e.g. "HDFC")
 * @property pattern regex source; a message matching any subscribed entry is OTP-looking
 */
data class OTPPattern(
    val id: String,
    val label: String = "",
    val pattern: String,
)

/**
 * Immutable snapshot of all user-configurable settings (spec §5).
 *
 * @property whitelist requesters allowed to trigger relays; empty means the
 *           app never relays anything
 * @property triggerKeyword exact message body that opens a relay window
 * @property windowDurationMillis how long a relay window stays open
 * @property otpPatterns detection pattern list (spec §4.3); an empty list is
 *           strict — nothing ever matches
 * @property serviceEnabled master toggle for the relay service
 * @property rcsWarningDismissed whether the user has acknowledged the RCS
 *           warning by confirming they switched this phone to non-RCS mode
 */
data class Settings(
    val whitelist: Set<WhitelistEntry> = emptySet(),
    val triggerKeyword: String = RelayEngine.DEFAULT_TRIGGER,
    val windowDurationMillis: Long = RelayEngine.DEFAULT_WINDOW_MILLIS,
    val otpPatterns: List<OTPPattern> = listOf(
        OTPPattern(
            id = RelayEngine.DEFAULT_OTP_ID,
            label = SettingsRepository.DEFAULT_PATTERN_LABEL,
            pattern = RelayEngine.DEFAULT_OTP_REGEX.pattern,
        ),
    ),
    val serviceEnabled: Boolean = true,
    val rcsWarningDismissed: Boolean = false,
) {
    /**
     * Compiles the stored patterns defensively.
     *
     * Blank patterns are dropped rather than compiled: `Regex("")` matches every
     * message, which would invert the strict-detection bias of spec §4.2.
     * Entries are validated before saving, so a compile failure here means the
     * storage was corrupted — skipping is the safe fallback.
     *
     * @return compiled regexes for all valid entries, possibly empty
     */
    fun compiledOtpPatterns(): List<Regex> = otpPatterns.mapNotNull { entry ->
        if (entry.pattern.isBlank()) null
        else runCatching { Regex(entry.pattern, RegexOption.DOT_MATCHES_ALL) }.getOrNull()
    }

    /**
     * Builds an engine configuration from these settings.
     *
     * Never null: an empty or fully-invalid pattern list compiles to an empty
     * regex list, which the engine treats as strict no-match (spec §4.3) while
     * triggers, windows and acks keep working.
     *
     * @return the engine config
     */
    fun toEngineConfig(): RelayEngine.Config = RelayEngine.Config(
        whitelist = whitelist.map { it.number }.toSet(),
        triggerKeyword = triggerKeyword,
        windowDurationMillis = windowDurationMillis,
        otpPatterns = otpPatterns.mapNotNull { entry ->
            if (entry.pattern.isBlank()) null
            else runCatching {
                RelayEngine.OTPRule(entry.id, Regex(entry.pattern, RegexOption.DOT_MATCHES_ALL))
            }.getOrNull()
        },
        subscriptions = whitelist.associate { it.number to it.subscribedPatternIds },
    )
}

/**
 * Persistence layer for user settings, backed by DataStore preferences.
 *
 * All writes are suspending and immediately consistent; the [settings] flow
 * emits on every change so the UI and controller can observe updates.
 *
 * Storage format: the whitelist and the pattern list are JSON-array strings.
 * Reads transparently migrate the legacy single-regex and plain-number-set
 * keys in memory; the first write to each list makes the new key authoritative.
 *
 * @property context application context used to locate the DataStore file
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val WHITELIST_ENTRIES = stringPreferencesKey("whitelist_entries")
        val OTP_PATTERNS = stringPreferencesKey("otp_patterns")
        val TRIGGER = stringPreferencesKey("trigger_keyword")
        val WINDOW_MS = longPreferencesKey("window_duration_ms")
        val ENABLED = booleanPreferencesKey("service_enabled")
        val RCS_WARNING_DISMISSED = booleanPreferencesKey("rcs_warning_dismissed")
        val PROVEN_SENDERS = stringSetPreferencesKey("proven_senders")

        // Pre-multi-pattern, pre-contact-picker storage — read-only migration sources.
        val LEGACY_WHITELIST = stringSetPreferencesKey("whitelist")
        val LEGACY_REGEX = stringPreferencesKey("otp_regex")
    }

    /**
     * Normalized numbers whose triggers have actually been observed by the app
     * (spec §5, trigger verification). Written by the controller, read by the
     * UI to decide which entries still need the Verify action. Not a user
     * setting — observed fact, persisted so proof survives process death.
     */
    val provenSenders: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.PROVEN_SENDERS] ?: emptySet()
    }

    /** Stream of settings, re-emitting on every change. */
    val settings: Flow<Settings> = context.dataStore.data.map { prefs ->
        Settings(
            whitelist = decodeWhitelist(prefs[Keys.WHITELIST_ENTRIES])
                ?: (prefs[Keys.LEGACY_WHITELIST] ?: emptySet())
                    .map { WhitelistEntry(number = it) }.toSet(),
            triggerKeyword = prefs[Keys.TRIGGER] ?: RelayEngine.DEFAULT_TRIGGER,
            windowDurationMillis = prefs[Keys.WINDOW_MS] ?: RelayEngine.DEFAULT_WINDOW_MILLIS,
            otpPatterns = decodePatterns(prefs[Keys.OTP_PATTERNS])
                ?: prefs[Keys.LEGACY_REGEX]?.let {
                    listOf(
                        OTPPattern(
                            id = RelayEngine.DEFAULT_OTP_ID,
                            label = DEFAULT_PATTERN_LABEL,
                            pattern = it,
                        ),
                    )
                }
                ?: listOf(
                    OTPPattern(
                        id = RelayEngine.DEFAULT_OTP_ID,
                        label = DEFAULT_PATTERN_LABEL,
                        pattern = RelayEngine.DEFAULT_OTP_REGEX.pattern,
                    ),
                ),
            serviceEnabled = prefs[Keys.ENABLED] ?: true,
            rcsWarningDismissed = prefs[Keys.RCS_WARNING_DISMISSED] ?: false,
        )
    }

    /**
     * Reads the current settings snapshot once.
     *
     * @return the latest persisted settings, with defaults for unset values
     */
    suspend fun current(): Settings = settings.first()

    /**
     * Adds a contact to the whitelist, normalizing the number first. If the
     * number is already whitelisted, the entry is replaced so a newly picked
     * contact name updates the display. Empty-after-normalization input is
     * silently rejected.
     *
     * @param number the number as returned by the contact picker, any format
     * @param name contact display name from the picker, blank if unavailable
     */
    suspend fun addToWhitelist(number: String, name: String = "") {
        val normalized = PhoneNumber.normalize(number)
        if (normalized.isEmpty()) return
        context.dataStore.edit { prefs ->
            val current = decodeWhitelist(prefs[Keys.WHITELIST_ENTRIES])
                ?: (prefs[Keys.LEGACY_WHITELIST] ?: emptySet())
                    .map { WhitelistEntry(number = it) }.toSet()
            val existing = current.firstOrNull { it.number == normalized }
            val entry = WhitelistEntry(
                name = name.ifBlank { existing?.name.orEmpty() },
                number = normalized,
                // Re-picking a known contact must not wipe its subscriptions.
                subscribedPatternIds = existing?.subscribedPatternIds.orEmpty(),
            )
            val without = if (existing != null) current - existing else current
            prefs[Keys.WHITELIST_ENTRIES] = encodeWhitelist(without + entry)
        }
    }

    /**
     * Removes a number from the whitelist.
     *
     * @param number the normalized number as stored (exact string match)
     */
    suspend fun removeFromWhitelist(number: String) {
        context.dataStore.edit { prefs ->
            val current = decodeWhitelist(prefs[Keys.WHITELIST_ENTRIES])
                ?: (prefs[Keys.LEGACY_WHITELIST] ?: emptySet())
                    .map { WhitelistEntry(number = it) }.toSet()
            prefs[Keys.WHITELIST_ENTRIES] = encodeWhitelist(current.filterNot { it.number == number }.toSet())
        }
    }

    /**
     * Appends a detection pattern. Blank or non-compiling input is rejected
     * silently — the UI validates interactively, so this is the defensive net
     * (spec §4.3).
     *
     * @param label optional display label, stored trimmed
     * @param pattern regex source
     */
    suspend fun addOtpPattern(label: String, pattern: String) {
        if (!isValidLabel(label) || !isValidPattern(pattern)) return
        context.dataStore.edit { prefs ->
            val current = decodePatterns(prefs[Keys.OTP_PATTERNS])
                ?: prefs[Keys.LEGACY_REGEX]?.let {
                    listOf(
                        OTPPattern(
                            id = RelayEngine.DEFAULT_OTP_ID,
                            label = DEFAULT_PATTERN_LABEL,
                            pattern = it,
                        ),
                    )
                }
                ?: listOf(
                    OTPPattern(
                        id = RelayEngine.DEFAULT_OTP_ID,
                        label = DEFAULT_PATTERN_LABEL,
                        pattern = RelayEngine.DEFAULT_OTP_REGEX.pattern,
                    ),
                )
            prefs[Keys.OTP_PATTERNS] = encodePatterns(
                current + OTPPattern(java.util.UUID.randomUUID().toString(), label.trim(), pattern),
            )
        }
    }

    /**
     * Replaces the pattern entry at [index] (position in the list as displayed).
     * Blank or non-compiling input is rejected silently.
     *
     * @param index zero-based position of the entry being edited
     * @param label new optional display label, stored trimmed
     * @param pattern new regex source
     */
    suspend fun updateOtpPattern(index: Int, label: String, pattern: String) {
        if (!isValidLabel(label) || !isValidPattern(pattern)) return
        context.dataStore.edit { prefs ->
            val current = decodePatterns(prefs[Keys.OTP_PATTERNS]) ?: return@edit
            if (index !in current.indices) return@edit
            prefs[Keys.OTP_PATTERNS] = encodePatterns(
                current.toMutableList().apply {
                    // The id survives the edit — subscriptions reference it, not the label.
                    set(index, current[index].copy(label = label.trim(), pattern = pattern))
                },
            )
        }
    }

    /**
     * Removes the pattern entry at [index]. Removing the last entry is allowed:
     * an empty list is the strict no-match configuration of spec §4.3.
     *
     * @param index zero-based position of the entry being removed
     */
    suspend fun removeOtpPattern(index: Int) {
        context.dataStore.edit { prefs ->
            val current = decodePatterns(prefs[Keys.OTP_PATTERNS]) ?: return@edit
            if (index !in current.indices) return@edit
            val removedId = current[index].id
            prefs[Keys.OTP_PATTERNS] = encodePatterns(current.toMutableList().apply { removeAt(index) })
            // Deleting a pattern implicitly unassigns it from every contact (spec §4.3).
            decodeWhitelist(prefs[Keys.WHITELIST_ENTRIES])?.let { entries ->
                if (entries.any { removedId in it.subscribedPatternIds }) {
                    prefs[Keys.WHITELIST_ENTRIES] = encodeWhitelist(
                        entries.map { it.copy(subscribedPatternIds = it.subscribedPatternIds - removedId) }.toSet(),
                    )
                }
            }
        }
    }

    /**
     * Replaces a contact's pattern subscriptions (spec §4.3).
     *
     * @param number normalized number of the contact (exact match as stored)
     * @param patternIds ids of the patterns the contact may receive
     */
    suspend fun setSubscriptions(number: String, patternIds: Set<String>) {
        context.dataStore.edit { prefs ->
            val current = decodeWhitelist(prefs[Keys.WHITELIST_ENTRIES])
                ?: (prefs[Keys.LEGACY_WHITELIST] ?: emptySet())
                    .map { WhitelistEntry(number = it) }.toSet()
            if (current.none { it.number == number }) return@edit
            prefs[Keys.WHITELIST_ENTRIES] = encodeWhitelist(
                current.map { if (it.number == number) it.copy(subscribedPatternIds = patternIds) else it }.toSet(),
            )
        }
    }

    /**
     * Updates the trigger keyword. Blank input is rejected.
     *
     * @param keyword new trigger keyword; stored trimmed
     */
    suspend fun setTriggerKeyword(keyword: String) {
        if (!isValidTriggerKeyword(keyword)) return
        context.dataStore.edit { it[Keys.TRIGGER] = keyword.trim() }
    }

    /**
     * Updates the relay window duration.
     *
     * @param millis window duration in milliseconds
     */
    suspend fun setWindowDuration(millis: Long) {
        if (!isValidWindowDuration(millis)) return
        context.dataStore.edit { it[Keys.WINDOW_MS] = millis }
    }

    /**
     * Records that a trigger from [normalizedNumber] was actually observed,
     * proving triggers from it reach the app as SMS (spec §5).
     *
     * @param normalizedNumber the window owner exactly as the engine stores it
     */
    suspend fun markSenderProven(normalizedNumber: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.PROVEN_SENDERS] = (prefs[Keys.PROVEN_SENDERS] ?: emptySet()) + normalizedNumber
        }
    }

    /**
     * Records that the user confirmed switching this phone to non-RCS mode,
     * hiding the warning in the settings screen. One-way: there is no API to
     * verify the claim, and re-showing serves no purpose.
     */
    suspend fun dismissRcsWarning() {
        context.dataStore.edit { it[Keys.RCS_WARNING_DISMISSED] = true }
    }

    /**
     * Toggles the relay service master switch.
     *
     * @param enabled true to run the relay service, false to stop it entirely
     */
    suspend fun setServiceEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ENABLED] = enabled }
    }

    companion object {
        /**
         * Tests whether a pattern is acceptable to save (spec §4.3): non-blank
         * and compiles. Shared by the repository's defensive checks and the UI's
         * interactive validation.
         *
         * @param pattern regex source to test
         * @return true if the pattern may be stored
         */
        fun isValidPattern(pattern: String): Boolean =
            pattern.isNotBlank() && runCatching { Regex(pattern) }.isSuccess

        /**
         * Tests whether a trigger keyword is acceptable (spec §5): non-blank
         * and a single word — no internal whitespace, so a phrase cannot
         * silently become the trigger.
         *
         * @param keyword candidate keyword
         * @return true if the trimmed keyword is one word
         */
        fun isValidTriggerKeyword(keyword: String): Boolean {
            val trimmed = keyword.trim()
            return trimmed.isNotEmpty() && trimmed.none { it.isWhitespace() }
        }

        /**
         * Tests whether a window duration is acceptable (spec §5): strictly
         * between 1 and 15 minutes, in whole minutes (i.e. 2–14).
         *
         * @param millis candidate duration in milliseconds
         * @return true if the duration is a whole-minute value in 2..14 minutes
         */
        fun isValidWindowDuration(millis: Long): Boolean =
            millis % 60_000L == 0L && (millis / 60_000L) in MIN_WINDOW_MINUTES..MAX_WINDOW_MINUTES

        /** Minimum allowed window duration in whole minutes (strictly > 1, spec §5). */
        const val MIN_WINDOW_MINUTES = 2L

        /** Maximum allowed window duration in whole minutes (strictly < 15, spec §5). */
        const val MAX_WINDOW_MINUTES = 14L

        /**
         * Tests whether a label is acceptable to save — labels are mandatory
         * since contacts subscribe by pattern label (spec §4.3).
         *
         * @param label candidate label
         * @return true if the label is non-blank
         */
        fun isValidLabel(label: String): Boolean = label.isNotBlank()

        /** Label seeded onto the default pattern and migrated pre-label entries. */
        const val DEFAULT_PATTERN_LABEL = "Default OTP"

        private fun encodeWhitelist(entries: Set<WhitelistEntry>): String {
            val array = JSONArray()
            entries.forEach { entry ->
                array.put(
                    JSONObject()
                        .put("name", entry.name)
                        .put("number", entry.number)
                        .put("subscribed", JSONArray(entry.subscribedPatternIds.toList())),
                )
            }
            return array.toString()
        }

        private fun decodeWhitelist(json: String?): Set<WhitelistEntry>? {
            if (json == null) return null
            return runCatching {
                val array = JSONArray(json)
                (0 until array.length()).map { i ->
                    val obj = array.getJSONObject(i)
                    val subscribed = obj.optJSONArray("subscribed")
                    WhitelistEntry(
                        name = obj.optString("name", ""),
                        number = obj.getString("number"),
                        subscribedPatternIds = if (subscribed == null) emptySet() else
                            (0 until subscribed.length()).map { subscribed.getString(it) }.toSet(),
                    )
                }.toSet()
            }.getOrNull()
        }

        private fun encodePatterns(entries: List<OTPPattern>): String {
            val array = JSONArray()
            entries.forEach { entry ->
                array.put(
                    JSONObject()
                        .put("id", entry.id)
                        .put("label", entry.label)
                        .put("pattern", entry.pattern),
                )
            }
            return array.toString()
        }

        private fun decodePatterns(json: String?): List<OTPPattern>? {
            if (json == null) return null
            return runCatching {
                val array = JSONArray(json)
                (0 until array.length()).map { i ->
                    val obj = array.getJSONObject(i)
                    // Pre-id data gets a deterministic id so subscriptions stay
                    // consistent across reads until the next write persists it.
                    OTPPattern(
                        id = obj.optString("id", "legacy-$i"),
                        label = obj.optString("label", ""),
                        pattern = obj.getString("pattern"),
                    )
                }
            }.getOrNull()
        }
    }
}
