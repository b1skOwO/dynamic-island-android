package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.parser.KrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.LrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.ParserLimits
import jp.co.kosku.dynamicisland.lyrics.parser.TtmlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Requirements 1, 2, 3: LRC / KRC / TTML parsing. */
class LyricsParserTest {

    private fun success(result: ParseResult): Lyrics {
        assertTrue("expected success but was $result", result is ParseResult.Success)
        return (result as ParseResult.Success).lyrics
    }

    @Test
    fun lrc_parsesLinesMultipleStampsOffsetAndWordTags() {
        val source = """
            [ti:Test]
            [offset:500]
            [length:03:45]
            [00:10.00][00:30.50]Hello world
            [00:20.00]<00:20.00>Hello <00:20.50>world
        """.trimIndent()

        val lyrics = success(LrcParser.parse(source))
        assertEquals(3, lyrics.syncedLines.size)

        // offset 500 applied and lines sorted by time: 10.00s -> 9.5s
        assertEquals(9_500L, lyrics.syncedLines[0].startMs)
        assertEquals("Hello world", lyrics.syncedLines[0].text)
        // 20.00s -> 19.5s with word tags shifted by the same offset
        assertEquals(19_500L, lyrics.syncedLines[1].startMs)
        // 30.50s -> 30.0s
        assertEquals(30_000L, lyrics.syncedLines[2].startMs)

        val wordLine = lyrics.syncedLines[1]
        assertEquals("Hello world", wordLine.text)
        assertEquals(2, wordLine.words.size)
        assertEquals("Hello", wordLine.words[0].text)
        assertEquals(19_500L, wordLine.words[0].startMs)
        assertEquals("world", wordLine.words[1].text)
        assertEquals(20_000L, wordLine.words[1].startMs)
        assertEquals(500L, lyrics.offsetMs)
        assertEquals(225_000L, lyrics.trackDurationMs)
    }

    @Test
    fun lrc_offsetTagAppliesToEarlierLinesToo() {
        val source = """
            [00:10.00]First
            [00:20.00]<00:20.00>Second <00:20.50>line
            [offset:500]
        """.trimIndent()

        val lyrics = success(LrcParser.parse(source))

        assertEquals(9_500L, lyrics.syncedLines[0].startMs)
        assertEquals(19_500L, lyrics.syncedLines[1].startMs)
        assertEquals(19_500L, lyrics.syncedLines[1].words[0].startMs)
        assertEquals(20_000L, lyrics.syncedLines[1].words[1].startMs)
    }

    @Test
    fun lrc_multipleStampsKeepWordTimingForEachOccurrence() {
        val source = "[00:10.00][00:30.00]<00:10.00>Hello <00:10.50>world"

        val lyrics = success(LrcParser.parse(source))

        assertEquals(2, lyrics.syncedLines.size)
        assertEquals(10_000L, lyrics.syncedLines[0].startMs)
        assertEquals(listOf(10_000L, 10_500L), lyrics.syncedLines[0].words.map { it.startMs })
        assertEquals(30_000L, lyrics.syncedLines[1].startMs)
        assertEquals(listOf(30_000L, 30_500L), lyrics.syncedLines[1].words.map { it.startMs })
    }

    @Test
    fun lrc_plainTextAndErrorValues() {
        val plain = success(LrcParser.parse("just a plain lyric\nsecond line"))
        assertEquals(2, plain.plainText?.lines()?.size)
        assertTrue(plain.syncedLines.isEmpty())
        assertTrue(LrcParser.parse("") is ParseResult.Error)
        // Invalid seconds value must yield an error value, never an exception.
        assertTrue(LrcParser.parse("[00:99.00]bad") is ParseResult.Error)
    }

    @Test
    fun lrc_tooManyLinesIsError() {
        val builder = StringBuilder()
        repeat(ParserLimits.MAX_LINES + 5) { i ->
            builder.append("[00:").append(i % 60).append(".00] line").append(i).append('\n')
        }
        assertTrue(LrcParser.parse(builder.toString()) is ParseResult.Error)
    }

    @Test
    fun krc_decodesXorAndInflate() {
        val payload = "[ti:Test]\n[1000,2000]<0,500,0>Hello<500,1500,0>World\n[3000,1000]<0,1000,0>Again"
        val bytes = KrcParser.encodeForTesting(payload)
        val lyrics = success(KrcParser.parse(bytes))
        assertEquals(2, lyrics.syncedLines.size)
        assertEquals(1000L, lyrics.syncedLines[0].startMs)
        // KRC line header is [startMs, durationMs] -> end = start + duration.
        assertEquals(3000L, lyrics.syncedLines[0].endMs)
        assertEquals("HelloWorld", lyrics.syncedLines[0].text)
        assertEquals(2, lyrics.syncedLines[0].words.size)
        assertEquals(1000L, lyrics.syncedLines[0].words[0].startMs)
        assertEquals(1500L, lyrics.syncedLines[0].words[0].endMs)
        assertEquals(1500L, lyrics.syncedLines[0].words[1].startMs)
        assertEquals(3000L, lyrics.syncedLines[0].words[1].endMs)
        assertEquals(3000L, lyrics.syncedLines[1].startMs)
        assertEquals(4000L, lyrics.syncedLines[1].endMs)
    }

    @Test
    fun krc_invalidHeaderAndCorruptBodyReturnError() {
        val bad = "krc2".toByteArray() + ByteArray(32)
        assertTrue(KrcParser.parse(bad) is ParseResult.Error)
        val short = "krc".toByteArray()
        assertTrue(KrcParser.parse(short) is ParseResult.Error)
        val garbage = "krc1".toByteArray() + ByteArray(64) { 7 }
        assertTrue(KrcParser.parse(garbage) is ParseResult.Error)
    }

    @Test
    fun krc_rejectsPayloadLargerThanDecompressedLimit() {
        // Highly compressible payload whose inflated size exceeds the 2 MB guard.
        val oversized = "[0,1000]<0,1000,0>" + "a".repeat(ParserLimits.MAX_DECOMPRESSED_BYTES + 4_096)
        val bytes = KrcParser.encodeForTesting(oversized)
        assertTrue(KrcParser.parse(bytes) is ParseResult.Error)
    }

    @Test
    fun ttml_parsesLinesWordsBackgroundAndRejectsBadXml() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div>
                <p begin="00:00:05.000" end="00:00:09.000">
                  <span begin="00:00:05.000" end="00:00:06.000">Hello</span>
                  <span begin="00:00:06.000" end="00:00:07.000">world</span>
                </p>
                <p begin="00:00:09.000" end="00:00:12.000" ttm:role="x-bg">background voice</p>
                <p begin="12.5" end="15.0">plain line</p>
              </div></body>
            </tt>
        """.trimIndent()

        val lyrics = success(TtmlParser.parse(xml))
        assertEquals(3, lyrics.syncedLines.size)
        assertEquals(5_000L, lyrics.syncedLines[0].startMs)
        assertEquals(9_000L, lyrics.syncedLines[0].endMs)
        assertEquals(2, lyrics.syncedLines[0].words.size)
        assertEquals("Hello", lyrics.syncedLines[0].words[0].text)
        assertEquals(6_000L, lyrics.syncedLines[0].words[1].startMs)
        assertTrue(lyrics.syncedLines[1].isBackground)
        assertEquals(12_500L, lyrics.syncedLines[2].startMs)
        assertEquals(15_000L, lyrics.syncedLines[2].endMs)
    }

    @Test
    fun ttml_skipsInlineBackgroundAndTranslationAndSupportsDurAndBr() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body dur="3.5"><div>
                <p begin="1.0" dur="2.5">
                  <span begin="1.0" dur="0.5">Hello</span>
                  <span ttm:role="x-bg"><span begin="1.2" end="1.6">echo</span></span>
                  <span begin="1.5" end="2.0">world</span>
                  <span ttm:role="x-translation">こんにちは</span>
                  <br/>
                  <span begin="2.0" end="2.5">again</span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()

        val lyrics = success(TtmlParser.parse(xml))

        val line = lyrics.syncedLines.single()
        assertEquals(1_000L, line.startMs)
        assertEquals(3_500L, line.endMs)
        assertEquals("Hello world again", line.text)
        assertEquals(listOf("Hello", "world", "again"), line.words.map { it.text })
        assertEquals(listOf(1_000L, 1_500L, 2_000L), line.words.map { it.startMs })
        assertEquals(1_500L, line.words[0].endMs)
        assertEquals(3_500L, lyrics.trackDurationMs)
    }

    @Test
    fun ttml_rejectsMalformedXmlAndDeepNesting() {
        assertTrue(TtmlParser.parse("<tt><body><p begin='1.0'>unclosed</body></tt>") is ParseResult.Error)
        assertTrue(TtmlParser.parse("<tt></tt>") is ParseResult.Error)

        val deep = StringBuilder("<tt><body>")
        repeat(ParserLimits.MAX_XML_DEPTH + 5) { deep.append("<div>") }
        deep.append("<p begin=\"1.0\">deep</p>")
        repeat(ParserLimits.MAX_XML_DEPTH + 5) { deep.append("</div>") }
        deep.append("</body></tt>")
        assertTrue(TtmlParser.parse(deep.toString()) is ParseResult.Error)
    }

    @Test
    fun ttml_rejectsDoctypeAndExternalEntities() {
        val xxe = """
            <?xml version="1.0"?>
            <!DOCTYPE tt [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <tt><body><p begin="1.0">leak &xxe; here</p></body></tt>
        """.trimIndent()
        assertTrue(TtmlParser.parse(xxe) is ParseResult.Error)
    }
}
