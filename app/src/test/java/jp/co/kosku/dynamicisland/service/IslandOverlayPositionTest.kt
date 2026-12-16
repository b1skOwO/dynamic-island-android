package jp.co.kosku.dynamicisland.service

import org.junit.Assert.assertEquals
import org.junit.Test

class IslandOverlayPositionTest {

    @Test
    fun clampsToEveryEdgeOfTheDisplay() {
        val inside = IslandOverlayPosition.clamp(100, 100, 300, 80, 1000, 2000)
        assertEquals(IslandWindowPosition(100, 100), inside)

        assertEquals(IslandWindowPosition(350, 1920), IslandOverlayPosition.clamp(999, 9999, 300, 80, 1000, 2000))
        assertEquals(IslandWindowPosition(-350, 0), IslandOverlayPosition.clamp(-999, -999, 300, 80, 1000, 2000))
    }

    @Test
    fun centersAnOversizedWindowAndKeepsItAtTheTop() {
        val result = IslandOverlayPosition.clamp(50, 50, 1200, 2200, 1000, 2000)
        assertEquals(IslandWindowPosition(0, 0), result)
    }

    @Test
    fun unknownDimensionsLeaveThePositionUntouched() {
        assertEquals(
            IslandWindowPosition(1234, 567),
            IslandOverlayPosition.clamp(1234, 567, 0, 0, 1000, 2000)
        )
    }
}
