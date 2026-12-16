package jp.co.kosku.dynamicisland.service

/** Window coordinates for a window using Gravity.TOP | Gravity.CENTER_HORIZONTAL. */
data class IslandWindowPosition(val x: Int, val y: Int)

/**
 * Pure position helper for moving the island window around the display.
 * [IslandWindowPosition.x] is relative to the horizontally centered position
 * and [IslandWindowPosition.y] is the top edge. Unknown dimensions (0) skip
 * clamping, so callers can resolve them once the overlay is measured.
 */
object IslandOverlayPosition {
    fun clamp(
        x: Int,
        y: Int,
        windowWidth: Int,
        windowHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): IslandWindowPosition {
        val clampedX = if (windowWidth > 0 && screenWidth > 0) {
            val maxOffset = ((screenWidth - windowWidth) / 2).coerceAtLeast(0)
            x.coerceIn(-maxOffset, maxOffset)
        } else {
            x
        }
        val clampedY = if (windowHeight > 0 && screenHeight > 0) {
            val maxTop = (screenHeight - windowHeight).coerceAtLeast(0)
            y.coerceIn(0, maxTop)
        } else {
            y
        }
        return IslandWindowPosition(clampedX, clampedY)
    }
}
