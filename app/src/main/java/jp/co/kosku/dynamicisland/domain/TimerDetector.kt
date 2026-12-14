package jp.co.kosku.dynamicisland.domain

import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.NotificationActionItem
import jp.co.kosku.dynamicisland.domain.model.TimerActionUi
import jp.co.kosku.dynamicisland.domain.model.TimerInfo

/**
 * Detects clock-app timers from notifications. Android-independent so it can be
 * unit tested; the Android layer maps [android.app.Notification] into
 * [AppNotificationItem] first.
 *
 * Candidates are notifications with a chronometer or an alarm/stopwatch/timer
 * category. Count-down timers use `Notification.when` as the target wall time.
 */
object TimerDetector {

    private val timerCategories = setOf(
        "alarm",
        "stopwatch",
        "timer"
    )

    fun detect(
        notifications: List<AppNotificationItem>,
        nowWallMs: Long,
        nowElapsedMs: Long
    ): TimerInfo? {
        if (notifications.isEmpty()) return null
        val candidates = notifications.filter { isTimerCandidate(it) }
        if (candidates.isEmpty()) return null

        val selected = candidates.maxWithOrNull(
            compareBy<AppNotificationItem> { score(it) }
                .thenBy { it.postedAtMs }
        ) ?: return null

        val countDown = selected.chronometerCountDown || selected.category?.lowercase() in setOf("alarm", "timer")
        val isCountUp = selected.hasChronometer && !countDown
        val selectedWhen = if (selected.timestampMs > 0L) selected.timestampMs else selected.postedAtMs
        val deltaWall = selectedWhen - nowWallMs
        // Convert the wall-clock target into the monotonic timebase used by the UI.
        val targetElapsed = nowElapsedMs + deltaWall
        val remaining = if (isCountUp) {
            (nowElapsedMs - targetElapsed).coerceAtLeast(0L)
        } else {
            (targetElapsed - nowElapsedMs).coerceAtLeast(0L)
        }
        val actions = selected.actions
            .filter { it.title.isNotBlank() }
            .map { TimerActionUi(it.index, it.title) }
        return TimerInfo(
            key = selected.key,
            title = selected.title.ifBlank { selected.appLabel },
            targetAtElapsedMs = targetElapsed,
            remainingMsAtDetection = remaining,
            isPaused = false,
            isCountUp = isCountUp,
            actions = actions
        )
    }

    fun isTimerCandidate(item: AppNotificationItem): Boolean {
        if (item.isMediaStyle) return false
        if (item.hasChronometer) return true
        val category = item.category?.lowercase() ?: return false
        return category in timerCategories
    }

    private fun score(item: AppNotificationItem): Int {
        var score = 0
        if (item.hasChronometer) score += 4
        when (item.category?.lowercase()) {
            "alarm" -> score += 3
            "timer", "stopwatch" -> score += 2
        }
        if (item.isOngoing) score += 1
        return score
    }

    /** Picks the pause/stop style action from a notification action list. */
    fun pauseAction(item: AppNotificationItem): NotificationActionItem? =
        item.actions.firstOrNull { it.isPause }
}
