package jp.co.kosku.dynamicisland.domain

import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.IslandContent
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        headsUp: AppNotificationItem? = null,
        notifications: List<AppNotificationItem> = emptyList()
    ) = IslandInput(
        media = media,
        notifications = notifications,
        headsUp = headsUp,
        nowElapsedMs = 1_000L
    )

    @Test
    fun playingMediaWithHeadsUpShowsOnlySourceAppUntilHeadsUpClears() {
        val source = notification("source")
        val state = StateCoordinator.resolve(
            input(
                media = media(isPlaying = true),
                headsUp = source,
                notifications = listOf(notification("other"))
            )
        )

        val primary = state.primary as? IslandContent.Notifications
        assertTrue(primary != null)
        assertTrue(primary!!.sourceOnly)
        assertEquals(source.key, primary.headsUpAlert?.key)
        assertTrue(state.secondary.isEmpty())

        val restored = StateCoordinator.resolve(input(media = media(isPlaying = true)))
        assertTrue(restored.primary is IslandContent.Media)
    }

    @Test
    fun playingMediaWithoutHeadsUpRemainsPrimary() {
        val state = StateCoordinator.resolve(input(media = media(isPlaying = true)))

        assertTrue(state.primary is IslandContent.Media)
    }

    @Test
    fun headsUpWithoutActivePlaybackKeepsNormalNotificationBehavior() {
        val source = notification("source")
        val state = StateCoordinator.resolve(
            input(media = media(isPlaying = false), headsUp = source)
        )

        val primary = state.primary as? IslandContent.Notifications
        assertTrue(primary != null)
        assertFalse(primary!!.sourceOnly)
        assertEquals(source.key, primary.headsUpAlert?.key)
    }
}
