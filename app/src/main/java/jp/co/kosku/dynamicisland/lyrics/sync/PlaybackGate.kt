package jp.co.kosku.dynamicisland.lyrics.sync

/**
 * Suppresses lyric rendering while the OS reports stale / stuck playback
 * positions (common right after a track change, or when the session is idle).
 *
 * Opens after raw playback samples show continuous forward progress for
 * [requiredAdvanceMs]. Closes on pause, identity change, seeks, or a stall.
 */
class PlaybackGate(
    private val requiredAdvanceMs: Long = 2_000L,
    private val stallTimeoutMs: Long = 5_000L
) {

    private var identity: String? = null
    private var lastPosition: Long? = null
    private var lastSampledAtMs: Long? = null
    private var lastProgressSampledAtMs: Long? = null
    private var progressStartSampledAtMs: Long? = null
    private var open: Boolean = false

    val isOpen: Boolean get() = open

    fun reset() {
        identity = null
        lastPosition = null
        lastSampledAtMs = null
        lastProgressSampledAtMs = null
        progressStartSampledAtMs = null
        open = false
    }

    fun update(
        identity: String?,
        positionMs: Long,
        sampledAtMs: Long,
        nowMs: Long,
        isPlaying: Boolean
    ): Boolean {
        if (identity == null) {
            reset()
            return false
        }
        if (identity != this.identity) {
            reset()
            this.identity = identity
            lastPosition = positionMs
            lastSampledAtMs = sampledAtMs
            return false
        }
        if (!isPlaying) {
            open = false
            progressStartSampledAtMs = null
            lastProgressSampledAtMs = null
            lastPosition = positionMs
            lastSampledAtMs = sampledAtMs
            return false
        }

        // A tick may repeat the same OS sample many times. It cannot count as
        // progress, but a stale open gate still closes on wall-clock time.
        evaluateStall(nowMs)

        val previousSampledAtMs = lastSampledAtMs
        if (previousSampledAtMs == null || sampledAtMs <= previousSampledAtMs) return open

        val previousPositionMs = lastPosition
        if (previousPositionMs == null) {
            lastPosition = positionMs
            lastSampledAtMs = sampledAtMs
            return false
        }

        val deltaPositionMs = positionMs - previousPositionMs
        val deltaSampledAtMs = sampledAtMs - previousSampledAtMs
        lastPosition = positionMs
        lastSampledAtMs = sampledAtMs

        when {
            deltaPositionMs < 0L -> {
                // A backward seek restarts the progress measurement.
                open = false
                progressStartSampledAtMs = null
                lastProgressSampledAtMs = null
            }
            deltaPositionMs == 0L -> {
                // A fresh sample with an unchanged position breaks the advance streak.
                progressStartSampledAtMs = null
            }
            deltaPositionMs > maxPlausibleAdvance(deltaSampledAtMs) -> {
                // A large forward jump is a seek, not sustained playback progress.
                open = false
                progressStartSampledAtMs = null
                lastProgressSampledAtMs = null
            }
            else -> {
                if (progressStartSampledAtMs == null) progressStartSampledAtMs = sampledAtMs
                lastProgressSampledAtMs = sampledAtMs
                if (sampledAtMs - (progressStartSampledAtMs ?: sampledAtMs) >= requiredAdvanceMs) {
                    open = true
                }
            }
        }

        // A newly delivered but already stale sample must not reopen the gate.
        evaluateStall(nowMs)
        return open
    }

    private fun maxPlausibleAdvance(deltaSampledAtMs: Long): Long =
        if (deltaSampledAtMs > (Long.MAX_VALUE - POSITION_JUMP_TOLERANCE_MS) / MAX_POSITION_ADVANCE_MULTIPLIER) {
            Long.MAX_VALUE
        } else {
            deltaSampledAtMs * MAX_POSITION_ADVANCE_MULTIPLIER + POSITION_JUMP_TOLERANCE_MS
        }

    private fun evaluateStall(nowMs: Long) {
        val lastProgressAtMs = lastProgressSampledAtMs ?: return
        if (nowMs - lastProgressAtMs >= stallTimeoutMs) {
            open = false
            progressStartSampledAtMs = null
        }
    }

    private companion object {
        const val MAX_POSITION_ADVANCE_MULTIPLIER = 4L
        const val POSITION_JUMP_TOLERANCE_MS = 1_000L
    }
}
