package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGate
import jp.co.kosku.dynamicisland.lyrics.sync.PositionResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Requirements 12, 13 and 14: position resolution, timeline and playback gate. */
class LyricsSyncTest {

    @Test
    fun positionInterpolationAndClamp() {
        val playing = snapshot(positionMs = 10_000, durationMs = 30_000, sampledAtMs = 1_000, isPlaying = true)
        assertEquals(12_500L, PositionResolver.resolve(playing, 3_500))
        // clamp to duration
        assertEquals(30_000L, PositionResolver.resolve(playing, 100_000))
        // paused never advances
        val paused = playing.copy(isPlaying = false)
        assertEquals(10_000L, PositionResolver.resolve(paused, 99_000))
        // negative deltas ignored
        assertEquals(10_000L, PositionResolver.resolve(playing, 0))
        // negative positions clamp to 0
        assertEquals(0L, PositionResolver.resolve(playing.copy(positionMs = -500), 1_000))
    }

    @Test
    fun timelineSelectsCurrentLineInterludeAndRemaining() {
        val lyrics = Lyrics(
            syncedLines = listOf(
                SyncedLine(0, 5_000, "first"),
                SyncedLine(5_000, 10_000, ""),
                SyncedLine(10_000, 15_000, "third"),
                SyncedLine(15_000, 20_000, "bg", isBackground = true)
            )
        )
        val timeline = LyricsTimeline.from(lyrics)
        assertEquals(3, timeline.size())

        // A position before the first line is an interlude pointing at "first".
        val before = timeline.at(-1L)
        assertEquals(-1, before.index)
        assertTrue(before.isInterlude)
        assertEquals("first", before.next?.text)

        val first = timeline.at(1_000)
        assertEquals("first", first.current?.text)
        assertEquals(4_000L, first.remainingMs)
        assertEquals(0.2f, first.lineProgress, 0.001f)

        val interlude = timeline.at(6_000)
        assertTrue(interlude.isInterlude)
        assertEquals("third", interlude.next?.text)
        assertEquals(4_000L, interlude.remainingMs)

        // After the last line the last non-background line is kept.
        val last = timeline.at(18_000)
        assertNull(last.next)
        assertEquals("third", last.current?.text)

        // Boundary picks the line whose start == position (upper bound).
        assertEquals("first", timeline.at(0).current?.text)
        assertEquals("", timeline.at(5_000).current?.text)
        assertEquals("third", timeline.at(10_000).current?.text)
    }

    @Test
    fun playbackGateOpensAfterContinuousAdvanceAndClosesOnPauseChangeOrStall() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        // first sighting: baseline only
        assertFalse(gate.update("id", 1_000, 0, true))
        // advancing but < 2s
        assertFalse(gate.update("id", 1_500, 1_000, true))
        // 2s of continuous progress
        assertTrue(gate.update("id", 2_500, 2_000, true))

        // pause closes
        assertFalse(gate.update("id", 2_500, 3_000, false))
        assertFalse(gate.isOpen)

        // resume: measurement restarts
        assertFalse(gate.update("id", 3_000, 4_000, true))
        assertTrue(gate.update("id", 5_000, 6_000, true))

        // stalled position for 5s closes
        assertFalse(gate.update("id", 5_000, 12_000, true))

        // track change closes immediately
        assertFalse(gate.update("id2", 0, 13_000, true))
        assertFalse(gate.isOpen)
    }

    @Test
    fun timelineIgnoresBackgroundLines() {
        val lyrics = Lyrics(
            syncedLines = listOf(
                SyncedLine(0, 1_000, "bg only", isBackground = true),
                SyncedLine(1_000, 2_000, "main")
            )
        )
        val timeline = LyricsTimeline.from(lyrics)
        assertEquals(1, timeline.size())
        assertEquals("main", timeline.at(1_200).current?.text)
        // Before the only main line: interlude, background line never surfaces.
        assertTrue(timeline.at(200).isInterlude)
        assertNull(timeline.at(200).current)
    }
}
