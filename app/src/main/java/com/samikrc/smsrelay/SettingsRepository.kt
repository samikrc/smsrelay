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

private val Context.dataStore by preferencesDataStore(name = "settings")

/**
 * Immutable snapshot of all user-configurable settings (spec §5).
 *
 * @property whitelist normalized phone numbers allowed to trigger relays;
 *           empty means the app never relays anything
 * @property triggerKeyword exact message body that opens a relay window
 * @property windowDurationMillis how long a relay window stays open
 * @property otpRegexPattern user-editable OTP detection regex (spec §4)
 * @property serviceEnabled master toggle for the relay service
 */
data class Settings(
    val whitelist: Set<String> = emptySet(),
    val triggerKeyword: String = RelayEngine.DEFAULT_TRIGGER,
    val windowDurationMillis: Long = RelayEngine.DEFAULT_WINDOW_MILLIS,
    val otpRegexPattern: String = RelayEngine.DEFAULT_OTP_REGEX.pattern,
    val serviceEnabled: Boolean = true,
) {
    /**
     * Compiles the user's regex pattern defensively.
     *
     * A blank pattern is rejected as if it were invalid: an empty regex matches
     * every message, which would invert the strict-detection bias of spec §4.2.
     *
     * @return the compiled [Regex], or null if the pattern is blank or invalid
     */
    fun otpRegexOrNull(): Regex? {
        if (otpRegexPattern.isBlank()) return null
        return runCatching { Regex(otpRegexPattern) }.getOrNull()
    }

    /**
     * Builds an engine configuration from these settings.
     *
     * @return the engine config, or null if the stored regex is blank or fails to
     *         compile — callers must treat null as "relaying impossible" rather
     *         than crash
     */
    fun toEngineConfig(): RelayEngine.Config? {
        val regex = otpRegexOrNull() ?: return null
        return RelayEngine.Config(
            whitelist = whitelist,
            triggerKeyword = triggerKeyword,
            windowDurationMillis = windowDurationMillis,
            otpRegex = regex,
        )
    }
}

/**
 * Persistence layer for user settings, backed by DataStore preferences.
 *
 * All writes are suspending and immediately consistent; the [settings] flow
 * emits on every change so the UI and controller can observe updates.
 *
 * @property context application context used to locate the DataStore file
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val WHITELIST = stringSetPreferencesKey("whitelist")
        val TRIGGER = stringPreferencesKey("trigger_keyword")
        val WINDOW_MS = longPreferencesKey("window_duration_ms")
        val REGEX = stringPreferencesKey("otp_regex")
        val ENABLED = booleanPreferencesKey("service_enabled")
    }

    /** Stream of settings, re-emitting on every change. */
    val settings: Flow<Settings> = context.dataStore.data.map { prefs ->
        Settings(
            whitelist = prefs[Keys.WHITELIST] ?: emptySet(),
            triggerKeyword = prefs[Keys.TRIGGER] ?: RelayEngine.DEFAULT_TRIGGER,
            windowDurationMillis = prefs[Keys.WINDOW_MS] ?: RelayEngine.DEFAULT_WINDOW_MILLIS,
            otpRegexPattern = prefs[Keys.REGEX] ?: RelayEngine.DEFAULT_OTP_REGEX.pattern,
            serviceEnabled = prefs[Keys.ENABLED] ?: true,
        )
    }

    /**
     * Reads the current settings snapshot once.
     *
     * @return the latest persisted settings, with defaults for unset values
     */
    suspend fun current(): Settings = settings.first()

    /**
     * Adds a number to the whitelist, normalizing it first. Empty-after-
     * normalization input is silently rejected.
     *
     * @param number the number as typed by the user, any format
     */
    suspend fun addToWhitelist(number: String) {
        val normalized = PhoneNumber.normalize(number)
        if (normalized.isEmpty()) return
        context.dataStore.edit { prefs ->
            prefs[Keys.WHITELIST] = (prefs[Keys.WHITELIST] ?: emptySet()) + normalized
        }
    }

    /**
     * Removes a number from the whitelist.
     *
     * @param number the normalized number as stored (exact string match)
     */
    suspend fun removeFromWhitelist(number: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WHITELIST] = (prefs[Keys.WHITELIST] ?: emptySet()) - number
        }
    }

    /**
     * Updates the trigger keyword. Blank input is rejected.
     *
     * @param keyword new trigger keyword; stored trimmed
     */
    suspend fun setTriggerKeyword(keyword: String) {
        if (keyword.isBlank()) return
        context.dataStore.edit { it[Keys.TRIGGER] = keyword.trim() }
    }

    /**
     * Updates the relay window duration.
     *
     * @param millis window duration in milliseconds
     */
    suspend fun setWindowDuration(millis: Long) {
        context.dataStore.edit { it[Keys.WINDOW_MS] = millis }
    }

    /**
     * Updates the OTP detection regex pattern. Callers should validate the
     * pattern compiles before saving; a blank or invalid stored pattern disables
     * relaying rather than crashing the receiver path (spec §4.3).
     *
     * @param pattern new regex pattern string
     */
    suspend fun setOtpRegex(pattern: String) {
        context.dataStore.edit { it[Keys.REGEX] = pattern }
    }

    /**
     * Toggles the relay service master switch.
     *
     * @param enabled true to run the relay service, false to stop it entirely
     */
    suspend fun setServiceEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ENABLED] = enabled }
    }
}
