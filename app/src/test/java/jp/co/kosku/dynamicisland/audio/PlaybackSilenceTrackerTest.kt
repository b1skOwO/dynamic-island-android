package jp.co.kosku.dynamicisland.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSilenceTrackerTest {

    @Test
    fun silentPlaybackWhileMediaPlaysTriggersAfterGracePeriod() {
        val tracker = PlaybackSilenceTracker(fallbackAfterMs = 1_000L)

        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 0L))
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 999L))
        assertTrue(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 1_000L))
    }

    @Test
    fun signalAndPausedMediaRestartTheSilenceWindow() {
        val tracker = PlaybackSilenceTracker(fallbackAfterMs = 1_000L)

        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 0L))
        assertFalse(tracker.observe(hasSignal = true, mediaPlaying = true, nowMs = 500L))
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 600L))
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = false, nowMs = 1_000L))
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 1_100L))
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 2_099L))
        assertTrue(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 2_100L))
    }

    @Test
    fun resetClearsTheSilenceWindow() {
        val tracker = PlaybackSilenceTracker(fallbackAfterMs = 1_000L)
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 0L))
        tracker.reset()
        assertFalse(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 999L))
        assertTrue(tracker.observe(hasSignal = false, mediaPlaying = true, nowMs = 1_999L))
    }
}
