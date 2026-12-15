package jp.co.kosku.dynamicisland.core.foreground

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundAppTrackerTest {

    @Test
    fun consumeUsesLatestResumedEventInUnorderedBatch() {
        val tracker = ForegroundAppTracker()

        tracker.consume(
            listOf(
                ForegroundEvent("jp.co.kosku.game", 200L, true),
                ForegroundEvent("com.example.browser", 100L, true),
                ForegroundEvent("com.example.paused", 300L, false)
            )
        )

        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
    }

    @Test
    fun consumeUsesLatestResumedEventInOrderedBatch() {
        val tracker = ForegroundAppTracker()

        tracker.consume(
            listOf(
                ForegroundEvent("com.example.browser", 100L, true),
                ForegroundEvent("jp.co.kosku.game", 200L, true)
            )
        )

        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
    }

    @Test
    fun olderEventInLaterPollDoesNotReplaceNewerPackage() {
        val tracker = ForegroundAppTracker()
        tracker.consume(listOf(ForegroundEvent("jp.co.kosku.game", 200L, true)))
        tracker.consume(listOf(ForegroundEvent("com.example.browser", 100L, true)))
        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
    }

    @Test
    fun emptyPollRetainsCurrentPackage() {
        val tracker = ForegroundAppTracker()
        tracker.consume(listOf(ForegroundEvent("jp.co.kosku.game", 100L, true)))
        tracker.consume(emptyList())
        tracker.consume(emptyList())
        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
    }

    @Test
    fun pausedEventsDoNotReplaceCurrentPackage() {
        val tracker = ForegroundAppTracker()
        tracker.consume(listOf(ForegroundEvent("jp.co.kosku.game", 100L, true)))
        tracker.consume(listOf(ForegroundEvent("com.example.browser", 200L, false)))
        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
    }

    @Test
    fun systemUiResumedEventIsIgnored() {
        val tracker = ForegroundAppTracker()
        tracker.consume(listOf(ForegroundEvent("jp.co.kosku.game", 100L, true)))
        tracker.consume(listOf(ForegroundEvent("com.android.systemui", 200L, true)))
        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
    }

    @Test
    fun resetClearsCacheAndOrderingState() {
        val tracker = ForegroundAppTracker()
        tracker.consume(listOf(ForegroundEvent("jp.co.kosku.game", 200L, true)))
        tracker.reset()
        assertNull(tracker.currentForegroundPackage)
        tracker.consume(listOf(ForegroundEvent("com.example.browser", 100L, true)))
        assertEquals("com.example.browser", tracker.currentForegroundPackage)
    }

    @Test
    fun shouldHideOverlayRequiresEveryGate() {
        val selected = setOf("jp.co.kosku.game")

        assertFalse(shouldHideOverlay())
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = false,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = "jp.co.kosku.game"
            )
        )
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = false,
                hiddenAppPackages = selected,
                currentForegroundPackage = "jp.co.kosku.game"
            )
        )
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = emptySet(),
                currentForegroundPackage = "jp.co.kosku.game"
            )
        )
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = null
            )
        )
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = "com.example.browser"
            )
        )
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = " "
            )
        )
        assertTrue(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = "jp.co.kosku.game"
            )
        )
    }
}
