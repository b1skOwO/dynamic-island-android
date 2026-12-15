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
        // First raw OS sample is a baseline; the same sample cannot open the gate.
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))
        assertFalse(gate.update("id", 1_500, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 2_500, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertTrue(gate.update("id", 3_500, sampledAtMs = 3_000, nowMs = 3_000, isPlaying = true))

        // pause closes
        assertFalse(gate.update("id", 3_500, sampledAtMs = 4_000, nowMs = 4_000, isPlaying = false))
        assertFalse(gate.isOpen)

        // resume: measurement restarts
        assertFalse(gate.update("id", 4_000, sampledAtMs = 5_000, nowMs = 5_000, isPlaying = true))
        assertTrue(gate.update("id", 6_000, sampledAtMs = 7_000, nowMs = 7_000, isPlaying = true))

        // stalled position for 5s closes
        assertFalse(gate.update("id", 6_000, sampledAtMs = 7_000, nowMs = 12_000, isPlaying = true))

        // track change closes immediately
        assertFalse(gate.update("id2", 0, sampledAtMs = 13_000, nowMs = 13_000, isPlaying = true))
        assertFalse(gate.isOpen)
    }

    @Test
    fun playbackGateIgnoresDuplicateAndUnchangedSamplesAndClosesOnSilentStall() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))

        // Position changes without a new sample timestamp are not trusted.
        assertFalse(gate.update("id", 2_000, sampledAtMs = 0, nowMs = 1_000, isPlaying = true))
        // A new sample with the same position breaks the progress streak.
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 2_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertFalse(gate.update("id", 3_000, sampledAtMs = 3_000, nowMs = 3_000, isPlaying = true))
        assertTrue(gate.update("id", 4_000, sampledAtMs = 4_000, nowMs = 4_000, isPlaying = true))

        // Ticker repeats the stale sample; five seconds without progress closes it.
        assertFalse(gate.update("id", 4_000, sampledAtMs = 4_000, nowMs = 9_000, isPlaying = true))
    }

    @Test
    fun playbackGateTreatsLargeForwardAndBackwardJumpsAsSeeks() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))

        // A forward jump too large for the sample interval is a seek, not progress.
        assertFalse(gate.update("id", 60_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 61_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertTrue(gate.update("id", 63_000, sampledAtMs = 4_000, nowMs = 4_000, isPlaying = true))

        // A backward seek closes immediately and requires fresh progress again.
        assertFalse(gate.update("id", 20_000, sampledAtMs = 5_000, nowMs = 5_000, isPlaying = true))
        assertFalse(gate.update("id", 21_000, sampledAtMs = 6_000, nowMs = 6_000, isPlaying = true))
        assertTrue(gate.update("id", 23_000, sampledAtMs = 8_000, nowMs = 8_000, isPlaying = true))
    }

    @Test
    fun playbackGateDoesNotReopenFromAnAlreadyStaleProgressSample() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 0, sampledAtMs = 0, nowMs = 0, isPlaying = true))
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 2_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertTrue(gate.update("id", 3_000, sampledAtMs = 3_000, nowMs = 3_000, isPlaying = true))

        // The sample itself is new, but arrives after the previous progress is stale.
        assertFalse(gate.update("id", 4_000, sampledAtMs = 3_500, nowMs = 10_000, isPlaying = true))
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
