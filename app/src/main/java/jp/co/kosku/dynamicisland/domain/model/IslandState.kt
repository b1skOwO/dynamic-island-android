package jp.co.kosku.dynamicisland.domain.model

import jp.co.kosku.dynamicisland.lyrics.model.LyricsUiState
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline

/** A notification surfaced inside the island. */
data class AppNotificationItem(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
    val timestampMs: Long,
    val category: String? = null,
    val isOngoing: Boolean = false,
    val hasChronometer: Boolean = false,
    val chronometerCountDown: Boolean = false,
    val actions: List<NotificationActionItem> = emptyList(),
    /** True for MediaStyle / transport notifications (kept out of the app icon strip). */
    val isMediaStyle: Boolean = false
)

data class NotificationActionItem(
    val index: Int,
    val title: String,
    val isPause: Boolean = false
)

data class TimerActionUi(
    val index: Int,
    val title: String
)

/** A running timer detected from a notification. Times are monotonic. */
data class TimerInfo(
    val key: String,
    val title: String,
    val targetAtElapsedMs: Long,
    val remainingMsAtDetection: Long,
    val isPaused: Boolean,
    val isCountUp: Boolean,
    val actions: List<TimerActionUi>
) {
    fun remainingAt(nowElapsedMs: Long): Long = when {
        isCountUp -> (nowElapsedMs - targetAtElapsedMs).coerceAtLeast(0L)
        isPaused -> remainingMsAtDetection.coerceAtLeast(0L)
        else -> (targetAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
    }

    /** Count-up timers run from zero; count-down timers stop once they reach zero. */
    fun isRunningAt(nowElapsedMs: Long): Boolean =
        !isPaused && (isCountUp || remainingAt(nowElapsedMs) > 0L)
}

/** Media control availability for the expanded island. */
data class MediaActions(
    val canPlayPause: Boolean = true,
    val canSkipNext: Boolean = false,
    val canSkipPrevious: Boolean = false,
    val canSeek: Boolean = false,
    val isPlaying: Boolean = true
)

sealed interface IslandContent {
    /** Lower value = higher display priority: Media 1 > Timer 2 > Notifications 3 > Idle 4. */
    val priority: Int

    data class Media(
        val snapshot: MediaSnapshot,
        val lyricsUiState: LyricsUiState,
        val actions: MediaActions = MediaActions(),
        val hasArtwork: Boolean = false,
        val timeline: LyricsTimeline? = null
    ) : IslandContent {
        override val priority: Int
            get() = if (snapshot.isPlaying) 1 else 3
    }

    data class Timer(
        val key: String,
        val title: String,
        val baseTimeMs: Long,
        val remainingMs: Long,
        val isPaused: Boolean,
        val isCountUp: Boolean = false,
        val actions: List<TimerActionUi> = emptyList()
    ) : IslandContent {
        override val priority: Int = 2
    }

    data class Notifications(
        val items: List<AppNotificationItem>,
        val headsUpAlert: AppNotificationItem? = null,
        val overflowCount: Int = 0,
        val sourceOnly: Boolean = false
    ) : IslandContent {
        override val priority: Int = 3
    }

    data class Idle(
        val hideCompletely: Boolean = false
    ) : IslandContent {
        override val priority: Int = 4
    }
}

data class IslandUiState(
    val primary: IslandContent = IslandContent.Idle(),
    val secondary: List<IslandContent> = emptyList(),
    val isExpanded: Boolean = false,
    val dragOffsetX: Float = 0f
) {
    val isIdle: Boolean get() = primary is IslandContent.Idle
}
