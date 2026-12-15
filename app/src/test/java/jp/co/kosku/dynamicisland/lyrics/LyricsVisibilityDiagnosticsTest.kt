package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.identityKey
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsDisplayReason
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsVisibilityDiagnostics
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGateStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsVisibilityDiagnosticsTest {
    private val snapshot = MediaSnapshot(
        title = "Song",
        artist = "Artist",
        album = "Album",
        positionMs = 1_000L,
        durationMs = 200_000L,
        sampledAtMs = 0L,
        isPlaying = true
    )
    private val synced = Lyrics(syncedLines = listOf(SyncedLine(0L, 10_000L, "line")))
    private val timeline = LyricsTimeline.from(synced)

    private fun reason(
        lyricsEnabled: Boolean = true,
        media: MediaSnapshot? = snapshot,
        lookupState: LookupState = LookupState.Found(snapshot.track.identityKey, synced),
        usableTimeline: LyricsTimeline? = timeline,
        gateOpen: Boolean = true,
        gateStatus: PlaybackGateStatus = PlaybackGateStatus.Open
    ): LyricsDisplayReason = LyricsVisibilityDiagnostics.resolve(
        lyricsEnabled = lyricsEnabled,
        snapshot = media,
        lookupState = lookupState,
        timeline = usableTimeline,
        playbackGateOpen = gateOpen,
        playbackGateStatus = gateStatus
    )

    @Test
    fun distingishesDisabledLyricsFromFoundLyrics() {
        assertEquals(LyricsDisplayReason.Disabled, reason(lyricsEnabled = false))
    }

    @Test
    fun distinguishesLookupIdentityMismatchAndLookupStates() {
        assertEquals(
            LyricsDisplayReason.IdentityMismatch,
            reason(lookupState = LookupState.Found("other|song", synced))
        )
        assertEquals(
            LyricsDisplayReason.LookingUp,
            reason(lookupState = LookupState.Searching(snapshot.track.identityKey, 1L))
        )
        assertEquals(
            LyricsDisplayReason.Unavailable,
            reason(lookupState = LookupState.NotFound(snapshot.track.identityKey))
        )
        assertEquals(
            LyricsDisplayReason.NotSynced,
            reason(lookupState = LookupState.Found(
                snapshot.track.identityKey,
                Lyrics(plainText = "plain")
            ))
        )
    }

    @Test
    fun distinguishesPausedPlayback() {
        assertEquals(
            LyricsDisplayReason.Paused,
            reason(media = snapshot.copy(isPlaying = false))
        )
    }

    @Test
    fun distinguishesAwaitingProgressFromStaleOrStalledSample() {
        assertEquals(
            LyricsDisplayReason.AwaitingPlaybackProgress,
            reason(gateOpen = false, gateStatus = PlaybackGateStatus.AwaitingProgress)
        )
        assertEquals(
            LyricsDisplayReason.StaleOrStalledSample,
            reason(gateOpen = false, gateStatus = PlaybackGateStatus.Stale)
        )
        assertEquals(
            LyricsDisplayReason.StaleOrStalledSample,
            reason(gateOpen = false, gateStatus = PlaybackGateStatus.Stalled)
        )
    }

    @Test
    fun distinguishesEmptyUsableTimeline() {
        val backgroundOnly = Lyrics(
            syncedLines = listOf(SyncedLine(0L, 1_000L, "bg", isBackground = true))
        )
        assertEquals(
            LyricsDisplayReason.EmptyTimeline,
            reason(
                lookupState = LookupState.Found(snapshot.track.identityKey, backgroundOnly),
                usableTimeline = LyricsTimeline.from(backgroundOnly)
            )
        )
    }

    @Test
    fun reportsCurrentlyVisibleWhenAllGatesPass() {
        assertEquals(LyricsDisplayReason.Visible, reason())
    }
}
