package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsTrackIdentityTest {
    @Test
    fun fullWidthAndHalfWidthMusicMetadataShareIdentity() {
        val fullWidth = LyricsTrack("ＡＢＣ　(Instrumental) - Remastered", "Ａｒｔｉｓｔ", "Album A", 180_000L)
        val halfWidth = LyricsTrack("abc", "artist", "Album B", 210_000L)

        assertEquals("abc", LyricsTrack.normalizeMusicIdentity(fullWidth.title))
        assertEquals(fullWidth.identity, halfWidth.identity)
    }
}
