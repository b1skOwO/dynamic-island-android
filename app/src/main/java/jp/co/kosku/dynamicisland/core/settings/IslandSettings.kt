package jp.co.kosku.dynamicisland.core.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class IslandSettingsState(
    val lyricsEnabled: Boolean = true,
    val wordSyncEnabled: Boolean = true,
    val hideWhenIdle: Boolean = false,
    val providerPriority: List<String> = listOf("petitlyrics", "lyricsplus", "unison", "lrclib", "netease"),
    val providerTimeoutMs: Long = 15_000L,
    val cacheSize: Int = 256,
    val rateLimitEnabled: Boolean = true,
    val maxVisibleLines: Int = 3,
    val fontSizeSp: Int = 12,
    val headsUpDurationMs: Long = 3_000L,
    /** Absolute island window anchor: x relative to horizontal center, y from top. */
    val islandXDp: Int = 0,
    val islandYDp: Int = 14,
    val hideWhenSelectedAppOpen: Boolean = false,
    val hiddenAppPackages: Set<String> = emptySet(),
    val kickBounceEnabled: Boolean = false,
    val kickBounceHeightDp: Int = 6,
    val kickSensitivity: Float = 1.0F
)

/**
 * SharedPreferences-backed settings with a hot [StateFlow] for Compose.
 * Defaults match the README.
 */
class IslandSettings(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(read())
    val state: StateFlow<IslandSettingsState> = _state.asStateFlow()

    private fun read(): IslandSettingsState {
        val legacyXDp = prefs.getInt(KEY_LEGACY_OFFSET_X, 0)
        val legacyYDp = prefs.getInt(KEY_LEGACY_OFFSET_Y, 8) + LEGACY_TOP_OFFSET_DP
        return IslandSettingsState(
            lyricsEnabled = prefs.getBoolean(KEY_LYRICS_ENABLED, true),
            wordSyncEnabled = prefs.getBoolean(KEY_WORD_SYNC, true),
            hideWhenIdle = prefs.getBoolean(KEY_HIDE_WHEN_IDLE, false),
            providerPriority = readProviderPriority(),
            providerTimeoutMs = prefs.getLong(KEY_TIMEOUT, 15_000L).coerceIn(2_000L, 20_000L),
            cacheSize = prefs.getInt(KEY_CACHE_SIZE, 256).coerceIn(16, 512),
            rateLimitEnabled = prefs.getBoolean(KEY_RATE_LIMIT, true),
            maxVisibleLines = prefs.getInt(KEY_MAX_LINES, 3).coerceIn(1, 5),
            fontSizeSp = prefs.getInt(KEY_FONT_SIZE, 12).coerceIn(9, 20),
            headsUpDurationMs = prefs.getLong(KEY_HEADSUP, 3_000L).coerceIn(1_000L, 8_000L),
            islandXDp = prefs.getInt(KEY_ISLAND_X, legacyXDp)
                .coerceIn(-MAX_ISLAND_COORDINATE_DP, MAX_ISLAND_COORDINATE_DP),
            islandYDp = prefs.getInt(KEY_ISLAND_Y, legacyYDp)
                .coerceIn(0, MAX_ISLAND_COORDINATE_DP),
            hideWhenSelectedAppOpen = prefs.getBoolean(KEY_HIDE_WHEN_SELECTED_APP_OPEN, false),
            hiddenAppPackages = prefs.getStringSet(KEY_HIDDEN_APP_PACKAGES, emptySet())?.toSet().orEmpty(),
            kickBounceEnabled = prefs.getBoolean(KEY_KICK_BOUNCE_ENABLED, false),
            kickBounceHeightDp = prefs.getInt(KEY_KICK_BOUNCE_HEIGHT, 6).coerceIn(2, 14),
            kickSensitivity = prefs.getFloat(KEY_KICK_SENSITIVITY, 1.0F).coerceIn(0.5F, 2.0F)
        )
    }

    fun setLyricsEnabled(enabled: Boolean) = update { it.copy(lyricsEnabled = enabled) }
    fun setWordSyncEnabled(enabled: Boolean) = update { it.copy(wordSyncEnabled = enabled) }
    fun setHideWhenIdle(hide: Boolean) = update { it.copy(hideWhenIdle = hide) }
    fun setRateLimitEnabled(enabled: Boolean) = update { it.copy(rateLimitEnabled = enabled) }
    fun setProviderPriority(priority: List<String>) = update {
        val normalized = priority.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        it.copy(providerPriority = normalized + DEFAULT_PROVIDER_PRIORITY.filterNot(normalized::contains))
    }
    fun setProviderTimeoutMs(value: Long) = update { it.copy(providerTimeoutMs = value.coerceIn(2_000L, 20_000L)) }
    fun setMaxVisibleLines(value: Int) = update { it.copy(maxVisibleLines = value.coerceIn(1, 5)) }
    fun setFontSizeSp(value: Int) = update { it.copy(fontSizeSp = value.coerceIn(9, 20)) }
    fun setHeadsUpDurationMs(value: Long) = update { it.copy(headsUpDurationMs = value.coerceIn(1_000L, 8_000L)) }

    /** Persists the island's window anchor after a long-press drag. */
    fun setIslandPosition(xDp: Int, yDp: Int) = update {
        it.copy(
            islandXDp = xDp.coerceIn(-MAX_ISLAND_COORDINATE_DP, MAX_ISLAND_COORDINATE_DP),
            islandYDp = yDp.coerceIn(0, MAX_ISLAND_COORDINATE_DP)
        )
    }

    fun setHideWhenSelectedAppOpen(enabled: Boolean) = update { it.copy(hideWhenSelectedAppOpen = enabled) }
    fun setHiddenAppPackages(packages: Set<String>) = update { it.copy(hiddenAppPackages = packages.toSet()) }
    fun setKickBounceEnabled(enabled: Boolean) = update { it.copy(kickBounceEnabled = enabled) }
    fun setKickBounceHeightDp(value: Int) = update { it.copy(kickBounceHeightDp = value.coerceIn(2, 14)) }
    fun setKickSensitivity(value: Float) = update { it.copy(kickSensitivity = value.coerceIn(0.5F, 2.0F)) }

    private fun readProviderPriority(): List<String> {
        val saved = prefs.getString(KEY_PROVIDER_PRIORITY, null)
            ?.split(',')
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val migrated = if (saved.isEmpty() || saved == LEGACY_PROVIDER_PRIORITY || saved == listOf("lrclib")) {
            DEFAULT_PROVIDER_PRIORITY
        } else {
            saved + DEFAULT_PROVIDER_PRIORITY.filterNot(saved::contains)
        }
        return migrated.distinct()
    }

    private inline fun update(transform: (IslandSettingsState) -> IslandSettingsState) {
        val next = transform(_state.value)
        prefs.edit()
            .putBoolean(KEY_LYRICS_ENABLED, next.lyricsEnabled)
            .putBoolean(KEY_WORD_SYNC, next.wordSyncEnabled)
            .putBoolean(KEY_HIDE_WHEN_IDLE, next.hideWhenIdle)
            .putString(KEY_PROVIDER_PRIORITY, next.providerPriority.joinToString(","))
            .putLong(KEY_TIMEOUT, next.providerTimeoutMs)
            .putInt(KEY_CACHE_SIZE, next.cacheSize)
            .putBoolean(KEY_RATE_LIMIT, next.rateLimitEnabled)
            .putInt(KEY_MAX_LINES, next.maxVisibleLines)
            .putInt(KEY_FONT_SIZE, next.fontSizeSp)
            .putLong(KEY_HEADSUP, next.headsUpDurationMs)
            .putInt(KEY_ISLAND_X, next.islandXDp)
            .putInt(KEY_ISLAND_Y, next.islandYDp)
            .putBoolean(KEY_HIDE_WHEN_SELECTED_APP_OPEN, next.hideWhenSelectedAppOpen)
            .putStringSet(KEY_HIDDEN_APP_PACKAGES, next.hiddenAppPackages.toSet())
            .putBoolean(KEY_KICK_BOUNCE_ENABLED, next.kickBounceEnabled)
            .putInt(KEY_KICK_BOUNCE_HEIGHT, next.kickBounceHeightDp)
            .putFloat(KEY_KICK_SENSITIVITY, next.kickSensitivity)
            .apply()
        _state.value = next
    }

    companion object {
        private val DEFAULT_PROVIDER_PRIORITY =
            listOf("petitlyrics", "lyricsplus", "unison", "lrclib", "netease")
        private val LEGACY_PROVIDER_PRIORITY = listOf("petitlyrics", "lrclib", "netease")
        private const val PREFS_NAME = "island_settings"
        private const val KEY_LYRICS_ENABLED = "lyrics_enabled"
        private const val KEY_WORD_SYNC = "word_sync"
        private const val KEY_HIDE_WHEN_IDLE = "hide_when_idle"
        private const val KEY_PROVIDER_PRIORITY = "provider_priority"
        private const val KEY_TIMEOUT = "provider_timeout"
        private const val KEY_CACHE_SIZE = "cache_size"
        private const val KEY_RATE_LIMIT = "rate_limit"
        private const val KEY_MAX_LINES = "max_lines"
        private const val KEY_FONT_SIZE = "font_size"
        private const val KEY_HEADSUP = "headsup_duration"
        private const val KEY_ISLAND_X = "island_x"
        private const val KEY_ISLAND_Y = "island_y"
        // Old settings-based position: x relative to center, y from top + 6dp offset.
        private const val KEY_LEGACY_OFFSET_X = "offset_x"
        private const val KEY_LEGACY_OFFSET_Y = "offset_y"
        private const val LEGACY_TOP_OFFSET_DP = 6
        private const val MAX_ISLAND_COORDINATE_DP = 10_000
        private const val KEY_HIDE_WHEN_SELECTED_APP_OPEN = "hide_when_selected_app_open"
        private const val KEY_HIDDEN_APP_PACKAGES = "hidden_app_packages"
        private const val KEY_KICK_BOUNCE_ENABLED = "kick_bounce_enabled"
        private const val KEY_KICK_BOUNCE_HEIGHT = "kick_bounce_height_dp"
        private const val KEY_KICK_SENSITIVITY = "kick_sensitivity"
    }
}
