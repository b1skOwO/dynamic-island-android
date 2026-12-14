package jp.co.kosku.dynamicisland.lyrics.sync

/**
 * Suppresses lyric rendering while the OS reports stale / stuck playback
 * positions (common right after a track change, or when the session is idle).
 *
 * Opens after the position has progressed for [requiredAdvanceMs].
 * Closes on pause, identity change, or when the position stops changing for
 * [stallTimeoutMs].
 */
class PlaybackGate(
    private val requiredAdvanceMs: Long = 2_000L,
    private val stallTimeoutMs: Long = 5_000L
) {

    private var identity: String? = null
    private var lastPosition: Long? = null
    private var lastChangeAtMs: Long = 0L
    private var firstAdvanceAtMs: Long? = null
    private var open: Boolean = false

    val isOpen: Boolean get() = open

    fun reset() {
        identity = null
        lastPosition = null
        firstAdvanceAtMs = null
        lastChangeAtMs = 0L
        open = false
    }

    fun update(identity: String?, positionMs: Long, nowMs: Long, isPlaying: Boolean): Boolean {
        if (identity == null) {
            reset()
            return false
        }
        if (identity != this.identity) {
            reset()
            this.identity = identity
            lastPosition = positionMs
            lastChangeAtMs = nowMs
            firstAdvanceAtMs = nowMs
            open = false
            return false
        }
        if (!isPlaying) {
            open = false
            firstAdvanceAtMs = null
            lastPosition = positionMs
            lastChangeAtMs = nowMs
            return false
        }
        val previous = lastPosition
        lastPosition = positionMs
        if (previous == null || positionMs > previous) {
            lastChangeAtMs = nowMs
            if (firstAdvanceAtMs == null) firstAdvanceAtMs = nowMs
            val sinceFirst = nowMs - (firstAdvanceAtMs ?: nowMs)
            if (sinceFirst >= requiredAdvanceMs) open = true
        } else if (positionMs < previous) {
            // seek backwards: restart measurement
            firstAdvanceAtMs = nowMs
            lastChangeAtMs = nowMs
            open = false
        } else {
            val stalledFor = nowMs - lastChangeAtMs
            if (stalledFor >= stallTimeoutMs) {
                open = false
                firstAdvanceAtMs = null
            }
        }
        return open
    }
}
