package jp.co.kosku.dynamicisland.domain

import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.IslandContent
import jp.co.kosku.dynamicisland.domain.model.TimerInfo
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsUiState
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.identityKey
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsDisplayReason
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsVisibilityDiagnostics
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGateStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StateCoordinatorTest {

    private fun media(isPlaying: Boolean): MediaSnapshot = MediaSnapshot(
        title = "Song",
        artist = "Artist",
        album = "Album",
        positionMs = 1_000L,
        durationMs = 200_000L,
        sampledAtMs = 0L,
        isPlaying = isPlaying
    )

    private fun notification(key: String = "notification") = AppNotificationItem(
        key = key,
        packageName = "com.example.app",
        appLabel = "Example",
        title = "Title",
        text = "Text",
        postedAtMs = 100L,
        timestampMs = 100L
    )

    private fun input(
        media: MediaSnapshot? = null,
        timer: TimerInfo? = null,
        headsUp: AppNotificationItem? = null,
        notifications: List<AppNotificationItem> = emptyList()
    ) = IslandInput(
        media = media,
        timer = timer,
        notifications = notifications,
        headsUp = headsUp,
        nowElapsedMs = 1_000L
    )

    @Test
    fun playingMediaWithHeadsUpKeepsMediaAndCarriesAlertInSecondary() {
        val source = notification("source")
        val state = StateCoordinator.resolve(
            input(
                media = media(isPlaying = true),
                headsUp = source,
                notifications = listOf(notification("other"))
            )
        )

        assertTrue(state.primary is IslandContent.Media)
        val notifications = state.secondary.filterIsInstance<IslandContent.Notifications>().single()
        assertEquals(source.key, notifications.headsUpAlert?.key)
        assertTrue(state.secondary.none { it is IslandContent.Media })

        val restored = StateCoordinator.resolve(input(media = media(isPlaying = true)))
        assertTrue(restored.primary is IslandContent.Media)
    }

    @Test
    fun playingMediaWithoutHeadsUpRemainsPrimary() {
        val state = StateCoordinator.resolve(input(media = media(isPlaying = true)))

        assertTrue(state.primary is IslandContent.Media)
    }

    @Test
    fun pausedMediaIsRetainedButRanksBelowAnActiveTimer() {
        val paused = media(isPlaying = false)
        val withoutTimer = StateCoordinator.resolve(input(media = paused))
        assertTrue(withoutTimer.primary is IslandContent.Media)

        val timer = TimerInfo(
            key = "timer",
            title = "Timer",
            targetAtElapsedMs = 31_000L,
            remainingMsAtDetection = 30_000L,
            isPaused = false,
            isCountUp = false,
            actions = emptyList()
        )
        val withTimer = StateCoordinator.resolve(input(media = paused, timer = timer))

        assertTrue(withTimer.primary is IslandContent.Timer)
        assertTrue(withTimer.secondary.any { it is IslandContent.Media && it.snapshot == paused })
    }

    @Test
    fun headsUpWithoutActivePlaybackKeepsNormalPriority() {
        val source = notification("source")
        val state = StateCoordinator.resolve(
            input(media = media(isPlaying = false), headsUp = source)
        )

        assertTrue(state.primary is IslandContent.Media)
        val notifications = state.secondary.filterIsInstance<IslandContent.Notifications>().single()
        assertEquals(source.key, notifications.headsUpAlert?.key)
    }

    @Test
    fun playingMediaWithHeadsUpKeepsRunningTimerAndNotificationsInSecondary() {
        val source = notification("source")
        val timer = TimerInfo(
            key = "timer",
            title = "Timer",
            targetAtElapsedMs = 31_000L,
            remainingMsAtDetection = 30_000L,
            isPaused = false,
            isCountUp = false,
            actions = emptyList()
        )
        val state = StateCoordinator.resolve(
            input(
                media = media(isPlaying = true),
                timer = timer,
                headsUp = source
            )
        )

        assertTrue(state.primary is IslandContent.Media)
        assertTrue(state.secondary.any { it is IslandContent.Timer && it.key == "timer" })
        val notifications = state.secondary.filterIsInstance<IslandContent.Notifications>().single()
        assertEquals(source.key, notifications.headsUpAlert?.key)
    }

    @Test
    fun headsUpDoesNotOverrideAnActiveTimerWithoutMedia() {
        val source = notification("source")
        val timer = TimerInfo(
            key = "timer",
            title = "Timer",
            targetAtElapsedMs = 31_000L,
            remainingMsAtDetection = 30_000L,
            isPaused = false,
            isCountUp = false,
            actions = emptyList()
        )
        val state = StateCoordinator.resolve(
            input(
                timer = timer,
                headsUp = source
            )
        )

        assertTrue(state.primary is IslandContent.Timer)
        val notifications = state.secondary.filterIsInstance<IslandContent.Notifications>().single()
        assertEquals(source.key, notifications.headsUpAlert?.key)
    }

    @Test
    fun matchingSyncedFoundReachesActiveWhenAllGatesPass() {
        val snapshot = media(isPlaying = true).copy(positionMs = 1_000L, sampledAtMs = 0L)
        val lyrics = Lyrics(syncedLines = listOf(SyncedLine(0L, 10_000L, "Hello")))
        val found = LookupState.Found(snapshot.track.identityKey, lyrics)
        val matching = LyricsVisibilityDiagnostics.matchingLyrics(snapshot, found)
        val timeline = LyricsTimeline.from(matching!!)
        val reason = LyricsVisibilityDiagnostics.resolve(
            lyricsEnabled = true,
            snapshot = snapshot,
            lookupState = found,
            timeline = timeline,
            playbackGateOpen = true,
            playbackGateStatus = PlaybackGateStatus.Open
        )

        assertEquals(LyricsDisplayReason.Visible, reason)
        val state = StateCoordinator.resolve(
            IslandInput(
                media = snapshot,
                lyrics = matching,
                timeline = timeline,
                playbackGateOpen = true,
                nowElapsedMs = 2_000L
            )
        )
        val media = state.primary as IslandContent.Media
        val active = media.lyricsUiState as LyricsUiState.Active
        assertEquals("Hello", active.currentLine?.text)
    }
}
