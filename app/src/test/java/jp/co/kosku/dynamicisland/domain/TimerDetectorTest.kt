package jp.co.kosku.dynamicisland.domain

import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TimerDetectorTest {

    private val nowWallMs = 100_000L
    private val nowElapsedMs = 50_000L

    private fun alarm(
        timestampMs: Long,
        postedAtMs: Long = nowWallMs - 100L,
        hasChronometer: Boolean = false
    ) = AppNotificationItem(
        key = "alarm-$timestampMs",
        packageName = "com.android.clock",
        appLabel = "Clock",
        title = "Morning alarm",
        text = "",
        postedAtMs = postedAtMs,
        timestampMs = timestampMs,
        category = "alarm",
        hasChronometer = hasChronometer
    )

    @Test
    fun alarmWithoutChronometerRequiresStrictlyFutureWhen() {
        val future = alarm(timestampMs = nowWallMs + 1L)
        val exactlyNow = alarm(timestampMs = nowWallMs)
        val past = alarm(timestampMs = nowWallMs - 1L)
        val whenUnspecified = alarm(timestampMs = 0L, postedAtMs = nowWallMs - 2L)

        val detected = TimerDetector.detect(listOf(future), nowWallMs, nowElapsedMs)
        assertNotNull(detected)
        assertEquals(future.key, detected?.key)
        assertEquals(1L, detected?.remainingMsAtDetection)
        assertNull(TimerDetector.detect(listOf(exactlyNow), nowWallMs, nowElapsedMs))
        assertNull(TimerDetector.detect(listOf(past), nowWallMs, nowElapsedMs))
        assertNull(TimerDetector.detect(listOf(whenUnspecified), nowWallMs, nowElapsedMs))
    }

    @Test
    fun alarmWithChronometerRemainsEligibleWhenWhenIsNotFuture() {
        val notification = alarm(timestampMs = nowWallMs - 1L, hasChronometer = true)

        val detected = TimerDetector.detect(listOf(notification), nowWallMs, nowElapsedMs)

        assertNotNull(detected)
        assertEquals(notification.key, detected?.key)
    }
}
