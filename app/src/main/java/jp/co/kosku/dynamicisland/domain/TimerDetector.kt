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
    private val timerMarkers = listOf("clock", "timer", "alarm", "stopwatch", "時計", "タイマー", "アラーム", "ストップウォッチ")

    fun detect(
        notifications: List<AppNotificationItem>,
        nowWallMs: Long,
        nowElapsedMs: Long
    ): TimerInfo? {
        if (notifications.isEmpty()) return null
        val candidates = notifications.filter { item ->
            val alarmOnly = !item.hasChronometer && item.category?.lowercase() == "alarm"
            isTimerCandidate(item) && (!alarmOnly || effectiveWhen(item) > nowWallMs)
        }
        if (candidates.isEmpty()) return null

        val selected = candidates.maxWithOrNull(
            compareBy<AppNotificationItem> { score(it) }
                .thenBy { it.postedAtMs }
        ) ?: return null

        val countDown = selected.chronometerCountDown || selected.category?.lowercase() in setOf("alarm", "timer")
        val isCountUp = selected.hasChronometer && !countDown
        val selectedWhen = effectiveWhen(selected)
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

    private fun effectiveWhen(item: AppNotificationItem): Long =
        if (item.timestampMs > 0L) item.timestampMs else item.postedAtMs

    fun isTimerCandidate(item: AppNotificationItem): Boolean {
        if (item.isMediaStyle) return false
        val category = item.category?.lowercase().orEmpty()
        val source = "${item.packageName} ${item.appLabel}".lowercase()
        val message = buildString {
            append(item.title).append(' ').append(item.text).append(' ')
            item.actions.forEach { append(it.title).append(' ') }
        }.lowercase()
        val clockSource = timerMarkers.any(source::contains)
        val timerContent = timerMarkers.any(message::contains)
        // Chronometers are used by many unrelated notifications; require an
        // identifiable clock/timer source or explicit timer wording as well.
        return (item.hasChronometer || category in timerCategories) && (clockSource || timerContent)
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
