package jp.co.kosku.dynamicisland.audio

/**
 * Tracks whether playback capture has been digitally silent while media is
 * reportedly playing. Some apps disallow audio playback capture even though the
 * MediaSession still reports playback; after the grace period the capture
 * service can enable the Visualizer output-mix fallback.
 */
class PlaybackSilenceTracker(
    private val fallbackAfterMs: Long = DEFAULT_FALLBACK_AFTER_MS
) {
    private var silentSinceMs: Long? = null

    /**
     * Call once per audio read. Returns true when media has been playing but no
     * captured signal has been observed for at least [fallbackAfterMs].
     */
    fun observe(hasSignal: Boolean, mediaPlaying: Boolean, nowMs: Long): Boolean {
        if (!mediaPlaying || hasSignal) {
            silentSinceMs = null
            return false
        }
        val startedAt = silentSinceMs ?: nowMs.also { silentSinceMs = it }
        return nowMs - startedAt >= fallbackAfterMs
    }

    fun reset() {
        silentSinceMs = null
    }

    companion object {
        const val DEFAULT_FALLBACK_AFTER_MS = 1_500L
    }
}
