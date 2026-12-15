package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import jp.co.kosku.dynamicisland.lyrics.text.LyricsTextCleaner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LyricsTextCleanerTest {

    @Test
    fun stripsMarkupDecodesEntitiesAndSpacesCommas() {
        assertEquals(
            "Hello, world & friends",
            LyricsTextCleaner.cleanLineText("<i>Hello</i>,world &amp; friends")
        )
        assertEquals("1,000 commas", LyricsTextCleaner.cleanLineText("1,000 commas"))
        assertEquals("你好， 世界", LyricsTextCleaner.cleanLineText("你好，世界"))
        assertEquals("a, b", LyricsTextCleaner.cleanLineText("a, b"))
    }

    @Test
    fun cleanKeepsWordTimingsAndSpacesButRemovesTags() {
        val lyrics = Lyrics(
            syncedLines = listOf(
                SyncedLine(
                    startMs = 1_000L,
                    endMs = 3_000L,
                    text = "<b>Hello</b>,world",
                    words = listOf(
                        WordSegment(1_000L, 1_500L, "Hello,"),
                        WordSegment(1_500L, 2_000L, " world")
                    )
                )
            ),
            plainText = "<i>plain</i> &amp; text"
        )

        val cleaned = LyricsTextCleaner.clean(lyrics)

        val line = cleaned.syncedLines.single()
        assertEquals("Hello, world", line.text)
        assertEquals(2, line.words.size)
        assertEquals("Hello,", line.words[0].text)
        assertEquals(" world", line.words[1].text)
        assertEquals(1_000L, line.words[0].startMs)
        assertEquals("plain & text", cleaned.plainText)
        assertFalse(line.words.any { it.text.contains('<') })
    }
}
