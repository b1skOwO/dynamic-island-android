package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGate
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGateStatus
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
    fun playbackFractionsFollowProgressAndPause() {
        val playing = snapshot(positionMs = 10_000, durationMs = 30_000, sampledAtMs = 1_000, isPlaying = true)

        assertEquals(17_500L, PositionResolver.remainingMs(playing, 3_500L))
        assertEquals(17_500f / 30_000f, PositionResolver.remainingFraction(playing, 3_500L), 0.0001f)
        assertEquals(12_500f / 30_000f, PositionResolver.elapsedFraction(playing, 3_500L), 0.0001f)

        val paused = playing.copy(isPlaying = false)
        assertEquals(20_000L, PositionResolver.remainingMs(paused, 99_000L))
        assertEquals(20_000f / 30_000f, PositionResolver.remainingFraction(paused, 99_000L), 0.0001f)
        assertEquals(10_000f / 30_000f, PositionResolver.elapsedFraction(paused, 99_000L), 0.0001f)

        assertEquals(0L, PositionResolver.remainingMs(playing, 100_000L))
        assertEquals(1f, PositionResolver.elapsedFraction(playing, 100_000L), 0.0001f)
        val unknownDuration = playing.copy(durationMs = 0L)
        assertEquals(0f, PositionResolver.remainingFraction(unknownDuration, 100_000L), 0.0001f)
        assertEquals(0f, PositionResolver.elapsedFraction(unknownDuration, 100_000L), 0.0001f)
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

        // A newly delivered unchanged position is explicit evidence of a stall.
        assertFalse(gate.update("id", 6_000, sampledAtMs = 12_000, nowMs = 12_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Stalled, gate.status)

        // track change closes immediately
        assertFalse(gate.update("id2", 0, sampledAtMs = 13_000, nowMs = 13_000, isPlaying = true))
        assertFalse(gate.isOpen)
    }

    @Test
    fun playbackGateIgnoresDuplicateSamplesAndClosesOnExplicitStallSample() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))

        // Position changes without a new sample timestamp are not trusted.
        assertFalse(gate.update("id", 2_000, sampledAtMs = 0, nowMs = 1_000, isPlaying = true))
        // A new sample with the same position breaks the progress streak.
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 2_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertFalse(gate.update("id", 3_000, sampledAtMs = 3_000, nowMs = 3_000, isPlaying = true))
        assertTrue(gate.update("id", 4_000, sampledAtMs = 4_000, nowMs = 4_000, isPlaying = true))

        // A newer sample that still reports the same position closes the gate.
        assertFalse(gate.update("id", 4_000, sampledAtMs = 9_000, nowMs = 9_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Stalled, gate.status)
    }

    @Test
    fun playbackGateTreatsLargeForwardAndBackwardJumpsAsSeeks() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))

        // A forward jump too large for the sample interval is a seek, not progress.
        assertFalse(gate.update("id", 60_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 61_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertTrue(gate.update("id", 63_000, sampledAtMs = 4_000, nowMs = 4_000, isPlaying = true))

        // Once lyrics are visible, a backward seek keeps them visible and moves
        // the line to the new position instead of blanking the island for 2s.
        assertTrue(gate.update("id", 20_000, sampledAtMs = 5_000, nowMs = 5_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Open, gate.status)
        assertTrue(gate.update("id", 21_000, sampledAtMs = 6_000, nowMs = 6_000, isPlaying = true))
        assertTrue(gate.update("id", 23_000, sampledAtMs = 8_000, nowMs = 8_000, isPlaying = true))
    }

    @Test
    fun playbackGateStaysOpenWhileItsValidMediaSessionAnchorAges() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 0, sampledAtMs = 0, nowMs = 0, isPlaying = true))
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 2_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true))
        assertTrue(gate.update("id", 3_000, sampledAtMs = 3_000, nowMs = 3_000, isPlaying = true))

        // MediaSession does not refresh lastPositionUpdateTime every playback tick.
        for (now in 4_000L..15_000L step 1_000L) {
            assertTrue(gate.update("id", 3_000, sampledAtMs = 3_000, nowMs = now, isPlaying = true))
        }
        assertEquals(PlaybackGateStatus.Open, gate.status)
    }

    private fun openedInterpolatedGate(): PlaybackGate {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true)
        gate.update("id", 1_000, sampledAtMs = 0, nowMs = 1_000, isPlaying = true)
        gate.update("id", 1_000, sampledAtMs = 0, nowMs = 2_000, isPlaying = true)
        assertTrue(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 3_000, isPlaying = true))
        return gate
    }

    @Test
    fun playbackGateOpensFromInterpolatedAdvanceWithConstantSourceTimestamp() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 1_000, isPlaying = true))
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 2_000, isPlaying = true))
        assertTrue(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 3_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Open, gate.status)
    }

    @Test
    fun playbackGateClosesOnAnInvalidFuturePositionTimestamp() {
        val gate = openedInterpolatedGate()
        assertFalse(gate.update("id", 5_000, sampledAtMs = 6_000, nowMs = 5_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Stale, gate.status)
        assertFalse(gate.isOpen)
    }

    @Test
    fun playbackGateClosesOpenInterpolatedPlaybackOnPause() {
        val gate = openedInterpolatedGate()
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 3_100, isPlaying = false))
        assertEquals(PlaybackGateStatus.Paused, gate.status)
        assertFalse(gate.isOpen)
    }

    @Test
    fun playbackGateKeepsOpenPlaybackAcrossSeek() {
        val gate = openedInterpolatedGate()
        // The raw anchor is 1_000ms, but interpolation expects about 4_100ms now.
        // A position below the raw anchor is an unambiguous backward seek.
        assertTrue(gate.update("id", 500, sampledAtMs = 3_100, nowMs = 3_100, isPlaying = true))
        assertEquals(PlaybackGateStatus.Open, gate.status)
        assertTrue(gate.isOpen)
        // Subsequent forward movement keeps the gate open and starts a fresh
        // progress measurement for the new position.
        assertTrue(gate.update("id", 500, sampledAtMs = 3_100, nowMs = 4_100, isPlaying = true))
    }

    @Test
    fun playbackGateKeepsOpenPlaybackWhenMediaSessionTimestampRegresses() {
        val gate = openedInterpolatedGate()
        assertTrue(gate.update("id", 1_500, sampledAtMs = 500, nowMs = 4_000, isPlaying = true))

        // A fallback timestamp can be replaced by lastPositionUpdateTime; compare
        // the re-anchored estimate with the prior estimate, not timestamp ordering.
        assertTrue(gate.update("id", 0, sampledAtMs = 400, nowMs = 4_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Open, gate.status)
        assertTrue(gate.isOpen)
    }

    @Test
    fun playbackGateReanchorsSmallTimestampRegressionWithoutFalseStall() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true, playbackSpeed = 0.1f))
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_100, isPlaying = true, playbackSpeed = 0.1f))
        assertFalse(gate.update("id", 400, sampledAtMs = 900, nowMs = 1_200, isPlaying = true, playbackSpeed = 0.1f))
        assertEquals(PlaybackGateStatus.AwaitingProgress, gate.status)

        assertFalse(gate.update("id", 400, sampledAtMs = 900, nowMs = 2_200, isPlaying = true, playbackSpeed = 0.1f))
        assertTrue(gate.update("id", 400, sampledAtMs = 900, nowMs = 3_100, isPlaying = true, playbackSpeed = 0.1f))
    }

    @Test
    fun playbackGateValidReanchorClearsExplicitStallAndResumesProgress() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true))
        assertFalse(gate.update("id", 1_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Stalled, gate.status)

        // Re-anchoring to an older timestamp yields the same effective position.
        assertFalse(gate.update("id", 800, sampledAtMs = 800, nowMs = 1_100, isPlaying = true))
        assertEquals(PlaybackGateStatus.AwaitingProgress, gate.status)
        assertFalse(gate.update("id", 800, sampledAtMs = 800, nowMs = 2_100, isPlaying = true))
        assertTrue(gate.update("id", 800, sampledAtMs = 800, nowMs = 4_100, isPlaying = true))
    }

    @Test
    fun playbackGateBlocksInterpolationAfterSlowFreshSampleUntilPositionAdvancesAgain() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        gate.update("id", 10_000, sampledAtMs = 0, nowMs = 0, isPlaying = true)
        gate.update("id", 10_000, sampledAtMs = 0, nowMs = 1_000, isPlaying = true)
        gate.update("id", 10_000, sampledAtMs = 0, nowMs = 2_000, isPlaying = true)
        assertTrue(gate.update("id", 10_000, sampledAtMs = 0, nowMs = 3_000, isPlaying = true))

        assertFalse(gate.update("id", 10_500, sampledAtMs = 8_000, nowMs = 8_000, isPlaying = true))
        assertEquals(PlaybackGateStatus.Stalled, gate.status)
        assertFalse(gate.update("id", 10_500, sampledAtMs = 8_000, nowMs = 8_500, isPlaying = true))
        assertEquals(PlaybackGateStatus.Stalled, gate.status)

        assertFalse(gate.update("id", 10_600, sampledAtMs = 9_000, nowMs = 9_000, isPlaying = true))
        assertTrue(gate.update("id", 10_600, sampledAtMs = 9_000, nowMs = 11_000, isPlaying = true))
    }

    @Test
    fun playbackGateAccountsForPlaybackSpeedInSeekProtection() {
        val gate = PlaybackGate(requiredAdvanceMs = 2_000, stallTimeoutMs = 5_000)
        assertFalse(gate.update("id", 1_000, sampledAtMs = 0, nowMs = 0, isPlaying = true, playbackSpeed = 8f))
        assertFalse(gate.update("id", 10_000, sampledAtMs = 1_000, nowMs = 1_000, isPlaying = true, playbackSpeed = 8f))
        assertFalse(gate.update("id", 18_000, sampledAtMs = 2_000, nowMs = 2_000, isPlaying = true, playbackSpeed = 8f))
        assertTrue(gate.update("id", 26_000, sampledAtMs = 3_000, nowMs = 3_000, isPlaying = true, playbackSpeed = 8f))
    }

    @Test
    fun timelineAppliesPositiveAndNegativeUserOffsetsToLinesAndWords() {
        val lyrics = Lyrics(
            syncedLines = listOf(
                SyncedLine(
                    startMs = 10_000L,
                    endMs = 12_000L,
                    text = "line",
                    words = listOf(
                        WordSegment(10_000L, 10_500L, "li"),
                        WordSegment(10_500L, 11_000L, "ne")
                    )
                )
            )
        )

        val delayed = LyricsTimeline.from(lyrics, 500L)
        val delayedAt = delayed.at(10_500L)
        assertEquals("line", delayedAt.current?.text)
        assertEquals(10_500L, delayedAt.current?.startMs)
        assertEquals(12_500L, delayedAt.current?.endMs)
        assertEquals(listOf(10_500L, 11_000L), delayedAt.current?.words?.map { it.startMs })
        assertTrue(delayed.at(10_499L).isInterlude)

        val advanced = LyricsTimeline.from(lyrics, -1_000L)
        val advancedAt = advanced.at(9_000L)
        assertEquals("line", advancedAt.current?.text)
        assertEquals(9_000L, advancedAt.current?.startMs)
        assertEquals(9_000L, advancedAt.current?.words?.first()?.startMs)
        assertTrue(advanced.at(8_999L).isInterlude)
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
