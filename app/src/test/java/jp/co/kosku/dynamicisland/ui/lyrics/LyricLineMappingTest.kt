package jp.co.kosku.dynamicisland.ui.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LyricLineMappingTest {

    @Test
    fun exactWordsKeepTheWholeLineAndSpaces() {
        val words = listOf(
            WordSegment(100L, 200L, "Hello "),
            WordSegment(200L, 300L, "world")
        )

        val display = LyricLineMapper.build("Hello world", words)

        assertEquals("Hello world", display.text)
        assertEquals(2, display.spans?.size)
        assertEquals("Hello ", display.pieces().first().text)
        assertEquals("world", display.pieces().last().text)
        assertEquals("Hello world", display.pieces().joinToString("") { it.text })
    }

    @Test
    fun trimmedWordsMapToTokensAndSpacesLeadTheNextPiece() {
        val words = listOf(
            WordSegment(100L, 200L, "Hello"),
            WordSegment(200L, 300L, "world")
        )

        val display = LyricLineMapper.build("Hello world", words)

        assertEquals("Hello world", display.text)
        assertEquals(2, display.spans?.size)
        assertEquals(listOf("Hello", " world"), display.pieces().map { it.text })
        assertEquals(100L, display.pieces()[0].startMs)
        assertEquals(200L, display.pieces()[1].startMs)
    }

    @Test
    fun appleStyleSyllablesWithoutSpacesStillCarryTiming() {
        val words = listOf(
            WordSegment(1_000L, 1_100L, "The"),
            WordSegment(1_100L, 1_200L, "club"),
            WordSegment(1_200L, 1_300L, "conver"),
            WordSegment(1_300L, 1_400L, "sation")
        )

        val display = LyricLineMapper.build("The club conversation", words)

        assertEquals("The club conversation", display.text)
        assertNotNull(display.spans)
        assertEquals(4, display.spans?.size)
        val pieces = display.pieces()
        assertEquals("The", pieces[0].text)
        assertEquals(" club", pieces[1].text)
        assertEquals(" conver", pieces[2].text)
        assertEquals("sation", pieces[3].text)
        assertEquals("The club conversation", pieces.joinToString("") { it.text })
        assertEquals(1_200L, pieces[2].startMs)
        assertEquals(1_400L, pieces[3].endMs)
    }

    @Test
    fun unmatchedWordsDoNotRewriteTheVisibleLine() {
        val display = LyricLineMapper.build(
            "The club",
            listOf(WordSegment(100L, 200L, "Different"))
        )

        assertEquals("The club", display.text)
        assertNull(display.spans)
        assertEquals("The club", display.pieces().joinToString("") { it.text })
    }

    @Test
    fun animationSegmentsSplitLatinWordsAndCjkCharacters() {
        assertEquals(
            listOf("Hold", " on", " to", " the", " light"),
            LyricLineMapper.animationSegments("Hold on to the light").map { range ->
                "Hold on to the light".substring(range.first, range.last + 1)
            }
        )
        assertEquals(
            listOf("夜", "明", "け", "前", "ABC"),
            LyricLineMapper.animationSegments("夜明け前ABC").map { range ->
                "夜明け前ABC".substring(range.first, range.last + 1)
            }
        )
        assertEquals(
            listOf("   "),
            LyricLineMapper.animationSegments("   ").map { range -> "   ".substring(range.first, range.last + 1) }
        )
    }
}
