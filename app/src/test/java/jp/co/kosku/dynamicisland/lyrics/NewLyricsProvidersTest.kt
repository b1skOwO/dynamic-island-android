package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.provider.HttpResponse
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsHttpClient
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsPlusProvider
import jp.co.kosku.dynamicisland.lyrics.provider.UnisonProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewLyricsProvidersTest {

    private val track = LyricsTrack("Song", "Artist", "Album", 180_000L)

    @Test
    fun unisonParsesTtmlAndBuildsTheExpectedQuery() = runBlocking {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body dur="00:03:00.000"><div>
                <p begin="1.0" end="3.0">
                  <span begin="1.0" end="1.5">Hello</span>
                  <span ttm:role="x-bg" begin="1.2" end="1.4">echo</span>
                  <span begin="1.5" end="2.0">world</span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()
        val body = JSONObject()
            .put("success", true)
            .put("data", JSONObject().put("lyrics", ttml).put("format", "ttml"))
            .toString()
        val client = FakeHttpClient(HttpResponse(200, body))

        val result = UnisonProvider(client).fetch(track)

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertEquals("Hello world", found.lyrics.syncedLines.single().text)
        assertEquals(listOf("Hello", "world"), found.lyrics.syncedLines.single().words.map { it.text })
        assertEquals(180_000L, found.durationMs)
        assertTrue(client.urls.single().contains("song=Song"))
        assertTrue(client.urls.single().contains("artist=Artist"))
        assertTrue(client.urls.single().contains("album=Album"))
        assertTrue(client.urls.single().contains("duration=180"))
    }

    @Test
    fun unisonUsesLrcWhenFormatIsNotTtml() = runBlocking {
        val body = JSONObject()
            .put("success", true)
            .put("data", JSONObject().put("lyrics", "[00:01.00]Hello\n[00:03.00]World").put("format", "lrc"))
            .toString()

        val result = UnisonProvider(FakeHttpClient(HttpResponse(200, body))).fetch(track)

        assertTrue(result is FetchResult.Found)
        assertEquals(2, (result as FetchResult.Found).lyrics.syncedLines.size)
    }

    @Test
    fun unisonRateLimitCarriesRetryAfter() = runBlocking {
        val result = UnisonProvider(
            FakeHttpClient(HttpResponse(429, "", mapOf("Retry-After" to "12")))
        ).fetch(track)

        val miss = result as FetchResult.Miss
        assertEquals("RateLimited", miss.reason)
        assertEquals(12_000L, miss.retryAfterMs)
    }

    @Test
    fun lyricsPlusParsesLineAndWordTimingAndDuration() = runBlocking {
        val line = JSONObject()
            .put("time", 1_000)
            .put("duration", 2_000)
            .put("text", "Hello world")
            .put(
                "syllabus",
                JSONArray()
                    .put(JSONObject().put("time", 1_000).put("duration", 500).put("text", "Hello"))
                    .put(JSONObject().put("time", 1_500).put("duration", 100).put("text", " "))
                    .put(JSONObject().put("time", 1_600).put("duration", 400).put("text", "world"))
            )
        val body = JSONObject()
            .put("type", "Word")
            .put(
                "metadata",
                JSONObject().put("totalDuration", "00:03:00.000")
            )
            .put("lyrics", JSONArray().put(line))
            .toString()
        val client = FakeHttpClient(HttpResponse(200, body))

        val result = LyricsPlusProvider(client).fetch(track)

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        val found = result as FetchResult.Found
        val synced = found.lyrics.syncedLines.single()
        assertEquals(1_000L, synced.startMs)
        assertEquals(3_000L, synced.endMs)
        assertEquals("Hello world", synced.text)
        assertEquals(listOf("Hello", " ", "world"), synced.words.map { it.text })
        assertEquals(180_000L, found.durationMs)
        assertTrue(client.urls.single().contains("title=Song"))
        assertTrue(client.urls.single().contains("artist=Artist"))
        assertTrue(client.urls.single().contains("album=Album"))
        assertTrue(client.urls.single().contains("duration=180"))
    }

    @Test
    fun lyricsPlusDoesNotUseSongPartsAsTrackDuration() = runBlocking {
        val line = JSONObject()
            .put("time", 1_000)
            .put("duration", 2_000)
            .put("text", "Hello world")
        // Lemon-style response: no totalDuration, and songParts end well before
        // the real track length. This must not become the candidate duration.
        val body = JSONObject()
            .put("type", "Line")
            .put(
                "metadata",
                JSONObject().put(
                    "songParts",
                    JSONArray().put(JSONObject().put("time", 0).put("duration", 244_766))
                )
            )
            .put("lyrics", JSONArray().put(line))
            .toString()

        val result = LyricsPlusProvider(FakeHttpClient(HttpResponse(200, body))).fetch(track)

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertEquals("Hello world", found.lyrics.syncedLines.single().text)
        assertEquals(null, found.durationMs)
    }

    @Test
    fun lyricsPlusSplitsLeadAndBackgroundSyllables() = runBlocking {
        val line = JSONObject()
            .put("time", 1_000)
            .put("duration", 2_000)
            .put("text", "Lead echo")
            .put(
                "syllabus",
                JSONArray()
                    .put(JSONObject().put("time", 1_000).put("duration", 500).put("text", "Lead"))
                    .put(JSONObject().put("time", 1_500).put("duration", 50).put("text", " ").put("isBackground", true))
                    .put(JSONObject().put("time", 1_550).put("duration", 450).put("text", "echo").put("isBackground", true))
            )
        val body = JSONObject()
            .put("type", "Word")
            .put("lyrics", JSONArray().put(line))
            .toString()

        val result = LyricsPlusProvider(FakeHttpClient(HttpResponse(200, body))).fetch(track)

        val lines = (result as FetchResult.Found).lyrics.syncedLines
        assertEquals(2, lines.size)
        assertEquals("Lead", lines[0].text)
        assertFalse(lines[0].isBackground)
        assertEquals("echo", lines[1].text)
        assertTrue(lines[1].isBackground)
        assertEquals(listOf("Lead"), lines[0].words.map { it.text })
        assertEquals(listOf("echo"), lines[1].words.map { it.text })
    }

    @Test
    fun lyricsPlusKeepsTimedLineWhenSyllablesCannotBeTrusted() = runBlocking {
        val line = JSONObject()
            .put("time", 1_000)
            .put("duration", 2_000)
            .put("text", "Hello world")
            .put(
                "syllabus",
                JSONArray().put(JSONObject().put("time", 1_000).put("duration", 500).put("text", "Different"))
            )
        val body = JSONObject()
            .put("type", "Word")
            .put("lyrics", JSONArray().put(line))
            .toString()

        val result = LyricsPlusProvider(FakeHttpClient(HttpResponse(200, body))).fetch(track)

        val synced = (result as FetchResult.Found).lyrics.syncedLines.single()
        assertEquals("Hello world", synced.text)
        assertTrue(synced.words.isEmpty())
    }

    @Test
    fun lyricsPlusWithoutTimingReturnsPlainLyrics() = runBlocking {
        val line = JSONObject().put("text", "Just plain words")
        val body = JSONObject()
            .put("type", "Plain")
            .put("lyrics", JSONArray().put(line))
            .toString()

        val result = LyricsPlusProvider(FakeHttpClient(HttpResponse(200, body))).fetch(track)

        val found = result as FetchResult.Found
        assertTrue(found.lyrics.syncedLines.isEmpty())
        assertNotNull(found.lyrics.plainText)
        assertEquals("Just plain words", found.lyrics.plainText)
    }

    private class FakeHttpClient(private val response: HttpResponse) : LyricsHttpClient {
        val urls = mutableListOf<String>()

        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            urls += url
            return response
        }
    }
}
