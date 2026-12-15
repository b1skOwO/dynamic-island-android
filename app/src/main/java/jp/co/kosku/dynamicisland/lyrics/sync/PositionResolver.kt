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
}
