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
    val offsetXDp: Int = 0,
    val offsetYDp: Int = 8,
    val hideWhenSelectedAppOpen: Boolean = false,
    val hiddenAppPackages: Set<String> = emptySet()
)

/**
 * SharedPreferences-backed settings with a hot [StateFlow] for Compose.
 * Defaults match the README.
 */
class IslandSettings(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(read())
    val state: StateFlow<IslandSettingsState> = _state.asStateFlow()

    private fun read(): IslandSettingsState = IslandSettingsState(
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
        offsetXDp = prefs.getInt(KEY_OFFSET_X, 0).coerceIn(-80, 80),
        offsetYDp = prefs.getInt(KEY_OFFSET_Y, 8).coerceIn(0, 64),
        hideWhenSelectedAppOpen = prefs.getBoolean(KEY_HIDE_WHEN_SELECTED_APP_OPEN, false),
        hiddenAppPackages = prefs.getStringSet(KEY_HIDDEN_APP_PACKAGES, emptySet())?.toSet().orEmpty()
    )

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
    fun setOffsetXDp(value: Int) = update { it.copy(offsetXDp = value.coerceIn(-80, 80)) }
    fun setOffsetYDp(value: Int) = update { it.copy(offsetYDp = value.coerceIn(0, 64)) }
    fun setHideWhenSelectedAppOpen(enabled: Boolean) = update { it.copy(hideWhenSelectedAppOpen = enabled) }
    fun setHiddenAppPackages(packages: Set<String>) = update { it.copy(hiddenAppPackages = packages.toSet()) }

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
            .putInt(KEY_OFFSET_X, next.offsetXDp)
            .putInt(KEY_OFFSET_Y, next.offsetYDp)
            .putBoolean(KEY_HIDE_WHEN_SELECTED_APP_OPEN, next.hideWhenSelectedAppOpen)
            .putStringSet(KEY_HIDDEN_APP_PACKAGES, next.hiddenAppPackages.toSet())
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
        private const val KEY_OFFSET_X = "offset_x"
        private const val KEY_OFFSET_Y = "offset_y"
        private const val KEY_HIDE_WHEN_SELECTED_APP_OPEN = "hide_when_selected_app_open"
        private const val KEY_HIDDEN_APP_PACKAGES = "hidden_app_packages"
    }
}
