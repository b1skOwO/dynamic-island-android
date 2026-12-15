package jp.co.kosku.dynamicisland.lyrics.sync

import kotlin.math.roundToLong

enum class PlaybackGateStatus {
    Idle,
    AwaitingProgress,
    Open,
    Paused,
    Stale,
    Stalled
}

/**
 * Suppresses lyric rendering until a playing MediaSession shows forward progress.
 *
 * MediaSession's lastPositionUpdateTime is a position anchor, not a heartbeat:
 * it normally stays unchanged throughout playback. Interpolate from that anchor
 * while the session reports playing; an old anchor alone is not stale. A newly
 * delivered unchanged position is explicit stall evidence and blocks interpolation
 * until a later sample advances. Closes on pause, identity change, seeks, or a stall.
 */
class PlaybackGate(
    private val requiredAdvanceMs: Long = 2_000L,
    private val stallTimeoutMs: Long = 5_000L
) {

    private var identity: String? = null
    private var sourcePositionMs: Long? = null
    private var sourceSampledAtMs: Long? = null
    private var sourcePlaybackSpeed: Float = 1f
    private var lastObservedPositionMs: Long? = null
    private var lastProgressSampledAtMs: Long? = null
    private var progressStartSampledAtMs: Long? = null
    private var positionExplicitlyStalled: Boolean = false
    @Volatile private var open: Boolean = false

    @Volatile
    var status: PlaybackGateStatus = PlaybackGateStatus.Idle
        private set

    val isOpen: Boolean get() = open

    @Synchronized
    fun reset() {
        identity = null
        sourcePositionMs = null
        sourceSampledAtMs = null
        sourcePlaybackSpeed = 1f
        lastObservedPositionMs = null
        lastProgressSampledAtMs = null
        progressStartSampledAtMs = null
        positionExplicitlyStalled = false
        open = false
        status = PlaybackGateStatus.Idle
    }

    @Synchronized
    fun update(
        identity: String?,
        positionMs: Long,
        sampledAtMs: Long,
        nowMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1f
    ): Boolean {
        if (identity == null) {
            reset()
            return false
        }
        val speed = normalizeSpeed(playbackSpeed)
        if (identity != this.identity) {
            reset()
            this.identity = identity
            setSource(positionMs, sampledAtMs, speed)
            lastObservedPositionMs = if (isPlaying && !isInvalidSampleTime(sampledAtMs, nowMs)) {
                interpolatePosition(positionMs, sampledAtMs, nowMs, speed)
            } else {
                positionMs
            }
            status = when {
                !isPlaying -> PlaybackGateStatus.Paused
                isInvalidSampleTime(sampledAtMs, nowMs) -> PlaybackGateStatus.Stale
                else -> PlaybackGateStatus.AwaitingProgress
            }
            return false
        }
        if (!isPlaying) {
            open = false
            progressStartSampledAtMs = null
            lastProgressSampledAtMs = null
            positionExplicitlyStalled = false
            setSource(positionMs, sampledAtMs, speed)
            lastObservedPositionMs = positionMs
            status = PlaybackGateStatus.Paused
            return false
        }

        var sourceChanged = false
        var rawAdvanced = false
        var stalledSample = false
        var seeked = false
        var reanchored = false

        val currentSampledAtMs = sourceSampledAtMs
        val currentPositionMs = sourcePositionMs
        if (currentSampledAtMs == null || currentPositionMs == null) {
            setSource(positionMs, sampledAtMs, speed)
            sourceChanged = true
        } else if (sampledAtMs > currentSampledAtMs) {
            val expectedAtSample = interpolatePosition(
                currentPositionMs,
                currentSampledAtMs,
                sampledAtMs,
                sourcePlaybackSpeed
            )
            val deviationFromExpected = positionMs - expectedAtSample
            when {
                positionMs == currentPositionMs -> stalledSample = true
                positionMs < currentPositionMs -> seeked = true
                deviationFromExpected > POSITION_JUMP_TOLERANCE_MS -> seeked = true
                deviationFromExpected < -POSITION_JUMP_TOLERANCE_MS -> stalledSample = true
                else -> rawAdvanced = true
            }
            setSource(positionMs, sampledAtMs, speed)
            sourceChanged = true
        } else if (sampledAtMs == currentSampledAtMs && positionMs != currentPositionMs) {
            val deltaPositionMs = positionMs - currentPositionMs
            when {
                deltaPositionMs < 0L || deltaPositionMs > POSITION_JUMP_TOLERANCE_MS -> seeked = true
                deltaPositionMs > 0L -> rawAdvanced = true
                else -> stalledSample = true
            }
            setSource(positionMs, sampledAtMs, speed)
            sourceChanged = true
        } else if (sampledAtMs < currentSampledAtMs) {
            // Some sessions first expose a fallback timestamp, then re-anchor to
            // lastPositionUpdateTime. Compare both estimates at the same clock time.
            val previousEffectivePosition = interpolatePosition(
                currentPositionMs,
                currentSampledAtMs,
                nowMs,
                sourcePlaybackSpeed
            )
            val reanchoredPosition = interpolatePosition(positionMs, sampledAtMs, nowMs, speed)
            val deviationFromPrevious = reanchoredPosition - previousEffectivePosition
            when {
                deviationFromPrevious < -POSITION_JUMP_TOLERANCE_MS ||
                    deviationFromPrevious > POSITION_JUMP_TOLERANCE_MS -> seeked = true
                reanchoredPosition > previousEffectivePosition -> rawAdvanced = true
                else -> reanchored = true
            }
            setSource(positionMs, sampledAtMs, speed)
            sourceChanged = true
        }

        val activeSampledAtMs = sourceSampledAtMs ?: sampledAtMs
        val activePositionMs = sourcePositionMs ?: positionMs
        val effectivePositionMs = interpolatePosition(
            activePositionMs,
            activeSampledAtMs,
            nowMs,
            sourcePlaybackSpeed
        )

        // A timestamp in the future cannot safely anchor playback interpolation.
        // By contrast, an old timestamp is normal for a continuously playing session.
        if (isInvalidSampleTime(activeSampledAtMs, nowMs)) {
            open = false
            progressStartSampledAtMs = null
            lastProgressSampledAtMs = null
            positionExplicitlyStalled = false
            lastObservedPositionMs = activePositionMs
            status = PlaybackGateStatus.Stale
            return false
        }
        if (seeked) {
            // A seek while lyrics are already showing should move the line
            // immediately rather than blanking the island for another two
            // seconds. Keep the sample-aware protection for a closed gate and
            // let the stall timer close a seek that never starts moving.
            val wasOpen = open
            progressStartSampledAtMs = null
            lastProgressSampledAtMs = if (wasOpen) nowMs else null
            positionExplicitlyStalled = false
            lastObservedPositionMs = effectivePositionMs
            open = wasOpen
            status = if (wasOpen) PlaybackGateStatus.Open else PlaybackGateStatus.AwaitingProgress
            return open
        }
        if (stalledSample) {
            open = false
            progressStartSampledAtMs = null
            lastProgressSampledAtMs = null
            positionExplicitlyStalled = true
            lastObservedPositionMs = effectivePositionMs
            status = PlaybackGateStatus.Stalled
            return false
        }
        if (rawAdvanced) positionExplicitlyStalled = false
        if (reanchored) {
            positionExplicitlyStalled = false
            lastObservedPositionMs = effectivePositionMs
            lastProgressSampledAtMs = nowMs
            status = PlaybackGateStatus.AwaitingProgress
        }

        val stalled = positionExplicitlyStalled || evaluateStall(nowMs)
        val previousObserved = lastObservedPositionMs
        val forwardEvidence = when {
            positionExplicitlyStalled -> false
            rawAdvanced -> true
            sourceChanged -> false
            else -> previousObserved != null && effectivePositionMs > previousObserved
        }
        lastObservedPositionMs = if (positionExplicitlyStalled) {
            effectivePositionMs
        } else {
            maxOf(previousObserved ?: effectivePositionMs, effectivePositionMs)
        }

        if (forwardEvidence) {
            if (progressStartSampledAtMs == null) progressStartSampledAtMs = nowMs
            lastProgressSampledAtMs = nowMs
            if (nowMs - (progressStartSampledAtMs ?: nowMs) >= requiredAdvanceMs) {
                open = true
            }
            status = if (open) PlaybackGateStatus.Open else PlaybackGateStatus.AwaitingProgress
        } else {
            status = when {
                open -> PlaybackGateStatus.Open
                stalled || status == PlaybackGateStatus.Stalled -> PlaybackGateStatus.Stalled
                else -> PlaybackGateStatus.AwaitingProgress
            }
        }
        return open
    }

    private fun setSource(positionMs: Long, sampledAtMs: Long, playbackSpeed: Float) {
        sourcePositionMs = positionMs
        sourceSampledAtMs = sampledAtMs
        sourcePlaybackSpeed = playbackSpeed
    }

    private fun isInvalidSampleTime(sampledAtMs: Long, nowMs: Long): Boolean =
        sampledAtMs > nowMs

    private fun interpolatePosition(
        positionMs: Long,
        sampledAtMs: Long,
        nowMs: Long,
        playbackSpeed: Float
    ): Long {
        val deltaMs = (nowMs - sampledAtMs).coerceAtLeast(0L)
        val addition = (deltaMs.toDouble() * normalizeSpeed(playbackSpeed)).roundToLong()
        return if (addition > 0L && positionMs > Long.MAX_VALUE - addition) {
            Long.MAX_VALUE
        } else {
            positionMs + addition
        }
    }

    private fun normalizeSpeed(speed: Float): Float =
        speed.takeIf { it.isFinite() && it > 0f } ?: 1f

    private fun evaluateStall(nowMs: Long): Boolean {
        val lastProgressAtMs = lastProgressSampledAtMs ?: return false
        if (nowMs - lastProgressAtMs >= stallTimeoutMs) {
            open = false
            progressStartSampledAtMs = null
            status = PlaybackGateStatus.Stalled
            return true
        }
        return false
    }

    private companion object {
        const val POSITION_JUMP_TOLERANCE_MS = 1_000L
    }
}
