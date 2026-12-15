package jp.co.kosku.dynamicisland.lyrics.sync

import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.model.identityKey

enum class LyricsDisplayReason(val label: String) {
    NoTrack("再生中の曲はありません"),
    Disabled("歌詞表示がOFFです"),
    LookingUp("歌詞を検索中です"),
    Unavailable("歌詞を取得できていません"),
    IdentityMismatch("取得済み歌詞が現在の曲と一致しません"),
    NotSynced("同期歌詞ではないため表示対象外です"),
    Paused("再生中ではないため非表示です"),
    AwaitingPlaybackProgress("再生位置の連続進行を確認中です"),
    StaleOrStalledSample("再生位置のサンプルが古い、または停止しています"),
    EmptyTimeline("表示できる同期歌詞タイムラインが空です"),
    Visible("同期歌詞を表示中です")
}

object LyricsVisibilityDiagnostics {
    fun matchingLyrics(snapshot: MediaSnapshot?, lookupState: LookupState): Lyrics? {
        val found = lookupState as? LookupState.Found ?: return null
        if (snapshot == null || found.identity != snapshot.track.identityKey) return null
        return found.lyrics
    }

    fun resolve(
        lyricsEnabled: Boolean,
        snapshot: MediaSnapshot?,
        lookupState: LookupState,
        timeline: LyricsTimeline?,
        playbackGateOpen: Boolean,
        playbackGateStatus: PlaybackGateStatus
    ): LyricsDisplayReason {
        if (snapshot == null) return LyricsDisplayReason.NoTrack
        if (!lyricsEnabled) return LyricsDisplayReason.Disabled

        val found = lookupState as? LookupState.Found
        if (found == null) {
            return when (lookupState) {
                is LookupState.Settling, is LookupState.Searching -> LyricsDisplayReason.LookingUp
                else -> LyricsDisplayReason.Unavailable
            }
        }
        if (found.identity != snapshot.track.identityKey) {
            return LyricsDisplayReason.IdentityMismatch
        }
        if (!found.lyrics.isSynced) return LyricsDisplayReason.NotSynced
        if (!snapshot.isPlaying) return LyricsDisplayReason.Paused
        if (!playbackGateOpen) {
            return when (playbackGateStatus) {
                PlaybackGateStatus.Stale,
                PlaybackGateStatus.Stalled -> LyricsDisplayReason.StaleOrStalledSample
                else -> LyricsDisplayReason.AwaitingPlaybackProgress
            }
        }
        if (timeline == null || timeline.isEmpty) {
            return LyricsDisplayReason.EmptyTimeline
        }
        return LyricsDisplayReason.Visible
    }
}
