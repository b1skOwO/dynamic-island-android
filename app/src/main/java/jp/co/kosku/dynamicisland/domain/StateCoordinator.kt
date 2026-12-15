package jp.co.kosku.dynamicisland.domain

import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.IslandContent
import jp.co.kosku.dynamicisland.domain.model.IslandUiState
import jp.co.kosku.dynamicisland.domain.model.MediaActions
import jp.co.kosku.dynamicisland.domain.model.TimerInfo
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsUiState
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.PositionResolver

/** Everything the coordinator needs to resolve the island content. */
data class IslandInput(
    val media: MediaSnapshot? = null,
    val mediaActions: MediaActions = MediaActions(),
    val lyrics: Lyrics? = null,
    /** Optional pre-built timeline; avoids re-sorting every frame on the hot path. */
    val timeline: LyricsTimeline? = null,
    val playbackGateOpen: Boolean = false,
    val timer: TimerInfo? = null,
    val notifications: List<AppNotificationItem> = emptyList(),
    val headsUp: AppNotificationItem? = null,
    val hideWhenIdle: Boolean = false,
    val nowElapsedMs: Long,
    val hasArtwork: Boolean = false
)

/**
 * Merges media / timer / notification state into one prioritized island state.
 * Pure function so priority + secondary state behaviour is unit-testable.
 *
 * Priority (lower value wins): Media (1) > Timer (2) > Notifications (3) > Idle (4).
 * All lower-priority states remain available in [IslandUiState.secondary] so the
 * expanded island can show them compactly.
 */
object StateCoordinator {

    private const val MAX_VISIBLE_NOTIFICATION_ICONS = 4

    fun resolve(input: IslandInput): IslandUiState {
        val mediaContent = buildMedia(input)
        val timerContent = buildTimer(input)
        val notificationContent = buildNotifications(input)
        if (input.headsUp != null && mediaContent != null && input.media?.isPlaying == true) {
            return IslandUiState(
                primary = IslandContent.Notifications(
                    items = emptyList(),
                    headsUpAlert = input.headsUp,
                    overflowCount = 0,
                    sourceOnly = true
                ),
                // The alert replaces the playing media slot, but a running timer must
                // stay available in the expanded secondary rows.
                secondary = listOfNotNull(timerContent)
            )
        }

        val available = listOfNotNull(mediaContent, timerContent, notificationContent)
        // A transient source-only alert replaces active playback only. Timers and
        // paused media keep their normal priority, with the alert carried by the
        // secondary notification content.
        val primary: IslandContent = available.minByOrNull { it.priority }
            ?: IslandContent.Idle(hideCompletely = input.hideWhenIdle)
        val secondary = available.filter { it !== primary }.sortedBy { it.priority }

        return IslandUiState(primary = primary, secondary = secondary)
    }

    fun buildMedia(input: IslandInput): IslandContent.Media? {
        val snapshot = input.media ?: return null
        return IslandContent.Media(
            snapshot = snapshot,
            lyricsUiState = buildLyricsUi(input),
            actions = input.mediaActions.copy(isPlaying = snapshot.isPlaying),
            hasArtwork = input.hasArtwork,
            timeline = input.timeline
        )
    }

    fun buildLyricsUi(input: IslandInput): LyricsUiState {
        val snapshot = input.media ?: return LyricsUiState.Hidden
        if (!snapshot.isPlaying) return LyricsUiState.Hidden
        val lyrics = input.lyrics ?: return LyricsUiState.Hidden
        if (!lyrics.isSynced) return LyricsUiState.Hidden
        if (!input.playbackGateOpen) return LyricsUiState.Hidden

        val timeline = input.timeline ?: LyricsTimeline.from(lyrics)
        if (timeline.isEmpty) return LyricsUiState.Hidden
        val position = PositionResolver.resolve(snapshot, input.nowElapsedMs)
        val at = timeline.at(position)
        // Nothing to show before the first line or during an instrumental gap.
        if (at.current == null) {
            return LyricsUiState.Active(
                currentLine = null,
                previousLine = null,
                nextLine = at.next,
                remainingMs = at.remainingMs,
                lineProgress = 0f,
                isInterlude = true
            )
        }
        return LyricsUiState.Active(
            currentLine = at.current,
            previousLine = at.previous,
            nextLine = at.next,
            remainingMs = at.remainingMs,
            lineProgress = at.lineProgress,
            isInterlude = at.isInterlude
        )
    }

    fun buildTimer(input: IslandInput): IslandContent.Timer? {
        val timer = input.timer ?: return null
        val remaining = timer.remainingAt(input.nowElapsedMs)
        return IslandContent.Timer(
            key = timer.key,
            title = timer.title,
            baseTimeMs = timer.targetAtElapsedMs,
            remainingMs = remaining,
            isPaused = timer.isPaused,
            isCountUp = timer.isCountUp,
            actions = timer.actions
        )
    }

    fun buildNotifications(input: IslandInput): IslandContent.Notifications? {
        val all = input.notifications
        if (all.isEmpty() && input.headsUp == null) return null
        val sorted = all.sortedByDescending { it.postedAtMs }
        val visible = sorted.take(MAX_VISIBLE_NOTIFICATION_ICONS)
        val overflow = (sorted.size - visible.size).coerceAtLeast(0)
        return IslandContent.Notifications(
            items = visible,
            headsUpAlert = input.headsUp,
            overflowCount = overflow
        )
    }
}
