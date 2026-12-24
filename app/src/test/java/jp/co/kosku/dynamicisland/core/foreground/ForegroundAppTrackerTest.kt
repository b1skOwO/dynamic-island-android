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
    fun popupOverHiddenAppKeepsUnderlyingAppResumedAndHidesAfterPopupCloses() {
        val selected = setOf("jp.co.kosku.game")
        val tracker = ForegroundAppTracker()

        tracker.consume(
            listOf(
                ForegroundEvent("jp.co.kosku.game", 100L, true),
                ForegroundEvent("com.example.chat", 200L, true)
            )
        )

        assertEquals("com.example.chat", tracker.currentForegroundPackage)
        assertEquals(setOf("jp.co.kosku.game", "com.example.chat"), tracker.resumedPackages)
        assertTrue(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = tracker.currentForegroundPackage,
                resumedPackages = tracker.resumedPackages
            )
        )

        // Closing the popup does not need a fresh resume event for the game:
        // only the popup's pause/stop is recorded, and the underlying app remains resumed.
        tracker.consume(listOf(ForegroundEvent("com.example.chat", 300L, false)))

        assertEquals("jp.co.kosku.game", tracker.currentForegroundPackage)
        assertEquals(setOf("jp.co.kosku.game"), tracker.resumedPackages)
        assertTrue(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = tracker.currentForegroundPackage,
                resumedPackages = tracker.resumedPackages
            )
        )
    }

    @Test
    fun pausedUnderlyingAppDoesNotHideWhileAnotherAppIsForeground() {
        val selected = setOf("jp.co.kosku.game")
        val tracker = ForegroundAppTracker()

        tracker.consume(
            listOf(
                ForegroundEvent("jp.co.kosku.game", 100L, true),
                ForegroundEvent("jp.co.kosku.game", 200L, false),
                ForegroundEvent("com.example.browser", 300L, true)
            )
        )

        assertEquals("com.example.browser", tracker.currentForegroundPackage)
        assertEquals(setOf("com.example.browser"), tracker.resumedPackages)
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = tracker.currentForegroundPackage,
                resumedPackages = tracker.resumedPackages
            )
        )
    }

    @Test
    fun pausingOneActivityKeepsAnotherActivityOfSamePackageResumed() {
        val tracker = ForegroundAppTracker()

        tracker.consume(
            listOf(
                ForegroundEvent("com.example.browser", 100L, true, ".MainActivity"),
                ForegroundEvent("com.example.browser", 200L, true, ".PopupActivity"),
                ForegroundEvent("com.example.browser", 300L, false, ".PopupActivity")
            )
        )

        assertEquals("com.example.browser", tracker.currentForegroundPackage)
        assertEquals(setOf("com.example.browser"), tracker.resumedPackages)
    }

    @Test
    fun olderPauseEventInLaterPollIsIgnored() {
        val tracker = ForegroundAppTracker()
        tracker.consume(
            listOf(
                ForegroundEvent("jp.co.kosku.game", 100L, true),
                ForegroundEvent("com.example.chat", 200L, true)
            )
        )
        tracker.consume(listOf(ForegroundEvent("jp.co.kosku.game", 50L, false)))

        assertEquals("com.example.chat", tracker.currentForegroundPackage)
        assertEquals(setOf("jp.co.kosku.game", "com.example.chat"), tracker.resumedPackages)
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
        assertTrue(
            "a hidden app still resumed below a popup keeps the island hidden",
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = "com.example.chat",
                resumedPackages = setOf("jp.co.kosku.game", "com.example.chat")
            )
        )
        assertTrue(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = null,
                resumedPackages = selected
            )
        )
        assertFalse(
            shouldHideOverlay(
                hideWhenSelectedAppOpen = true,
                hasUsageAccess = true,
                hiddenAppPackages = selected,
                currentForegroundPackage = "com.example.chat",
                resumedPackages = setOf("com.example.chat")
            )
        )
    }
}
