package jp.co.kosku.dynamicisland.lyrics.sync

import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import kotlin.math.roundToLong

/**
 * Interpolates playback position from a sample taken at [MediaSnapshot.sampledAtMs].
 * The media player's reported speed is applied; paused/invalid-speed snapshots never advance.
 */
object PositionResolver {
    fun resolve(snapshot: MediaSnapshot, nowMs: Long): Long {
        var position = snapshot.positionMs
        if (snapshot.isPlaying) {
            val deltaMs = (nowMs - snapshot.sampledAtMs).coerceAtLeast(0L)
            val speed = snapshot.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
            position += (deltaMs * speed).roundToLong()
        }
        if (position < 0L) position = 0L
        val duration = snapshot.durationMs
        if (duration > 0L && position > duration) position = duration
        return position
    }

    /** Remaining time of the track; zero when the duration is unknown or the track has ended. */
    fun remainingMs(snapshot: MediaSnapshot, nowMs: Long): Long {
        val duration = snapshot.durationMs
        if (duration <= 0L) return 0L
        val position = resolve(snapshot, nowMs).coerceIn(0L, duration)
        return (duration - position).coerceAtLeast(0L)
    }

    /** Remaining share of the track: 1 at the start, 0 at the end (or when duration is unknown). */
    fun remainingFraction(snapshot: MediaSnapshot, nowMs: Long): Float {
        val duration = snapshot.durationMs
        if (duration <= 0L) return 0f
        return (remainingMs(snapshot, nowMs).toDouble() / duration.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }

    /** Elapsed share of the track: 0 at the start, 1 at the end (or when duration is unknown). */
    fun elapsedFraction(snapshot: MediaSnapshot, nowMs: Long): Float {
        val duration = snapshot.durationMs
        if (duration <= 0L) return 0f
        val position = resolve(snapshot, nowMs).coerceIn(0L, duration)
        return (position.toDouble() / duration.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }
}
