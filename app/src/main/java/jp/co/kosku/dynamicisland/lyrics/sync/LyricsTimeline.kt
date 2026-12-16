package jp.co.kosku.dynamicisland.lyrics.sync

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine

/**
 * Immutable, background-vocal-free timeline using upper_bound binary search.
 * Selecting the current line is O(log n) and allocation free.
 */
class LyricsTimeline private constructor(
    private val lines: List<SyncedLine>
) {

    data class At(
        val index: Int,
        val current: SyncedLine?,
        val previous: SyncedLine?,
        val next: SyncedLine?,
        val remainingMs: Long,
        val lineProgress: Float,
        val isInterlude: Boolean
    )

    val isEmpty: Boolean get() = lines.isEmpty()

    fun size(): Int = lines.size

    fun at(positionMs: Long): At {
        if (lines.isEmpty()) {
            return At(-1, null, null, null, 0L, 0f, true)
        }
        val index = upperBoundIndex(positionMs)
        if (index < 0) {
            val first = lines.first()
            return At(-1, null, null, first, (first.startMs - positionMs).coerceAtLeast(0L), 0f, true)
        }
        val current = lines[index]
        val next = lines.getOrNull(index + 1)
        val previous = lines.getOrNull(index - 1)
        val remaining = when {
            next != null -> (next.startMs - positionMs).coerceAtLeast(0L)
            current.endMs > positionMs -> current.endMs - positionMs
            else -> 0L
        }
        val span = (current.endMs - current.startMs).coerceAtLeast(1L)
        val progress = ((positionMs - current.startMs).toFloat() / span).coerceIn(0f, 1f)
        return At(
            index = index,
            current = current,
            previous = previous,
            next = next,
            remainingMs = remaining,
            lineProgress = progress,
            isInterlude = current.text.isBlank()
        )
    }

    /** Largest index whose startMs <= positionMs, or -1. */
    private fun upperBoundIndex(positionMs: Long): Int {
        var low = 0
        var high = lines.size - 1
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].startMs <= positionMs) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    companion object {
        /**
         * Builds a display timeline, optionally shifting every line and word by
         * [offsetMs]. A positive offset delays the lyrics relative to playback.
         */
        fun from(lyrics: Lyrics?, offsetMs: Long = 0L): LyricsTimeline {
            val filtered = lyrics?.syncedLines
                ?.asSequence()
                ?.filterNot { it.isBackground }
                ?.sortedBy { it.startMs }
                ?.map { line ->
                    if (offsetMs == 0L) line else line.copy(
                        startMs = line.startMs + offsetMs,
                        endMs = line.endMs + offsetMs,
                        words = line.words.map { word ->
                            word.copy(
                                startMs = word.startMs + offsetMs,
                                endMs = word.endMs + offsetMs
                            )
                        }
                    )
                }
                ?.toList()
                .orEmpty()
            return LyricsTimeline(filtered)
        }

        fun ofLines(lines: List<SyncedLine>): LyricsTimeline =
            LyricsTimeline(lines.filterNot { it.isBackground }.sortedBy { it.startMs })
    }
}
