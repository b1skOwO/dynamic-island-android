package jp.co.kosku.dynamicisland.lyrics.sync

import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot

/**
 * Interpolates the playback position from a snapshot taken at [MediaSnapshot.sampledAtMs].
 * Paused snapshots never advance.
 */
object PositionResolver {

    fun resolve(snapshot: MediaSnapshot, nowMs: Long): Long {
        var position = snapshot.positionMs
        if (snapshot.isPlaying) {
            val delta = nowMs - snapshot.sampledAtMs
            if (delta > 0) position += delta
        }
        if (position < 0L) position = 0L
        val duration = snapshot.durationMs
        if (duration > 0L && position > duration) position = duration
        return position
    }
}
