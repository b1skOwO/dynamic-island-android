package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.provider.HttpResponse
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsHttpClient
import jp.co.kosku.dynamicisland.lyrics.provider.NetEaseProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetEaseProviderTest {
    @Test
    fun strictlySelectsMatchingCandidateAndIgnoresTranslationLyrics() = runBlocking {
        val http = FakeHttpClient(
            HttpResponse(200, fixture("search_candidates.json")),
            HttpResponse(200, fixture("lyrics_with_translation.json"))
        )
        val provider = NetEaseProvider(http)

        val result = provider.fetch(LyricsTrack("Song", "Artist", "Album", 200_000L))

        assertTrue("Expected synced Found, got $result", result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertTrue(found.lyrics.isSynced)
        assertEquals("Original line", found.lyrics.syncedLines.first().text)
        assertFalse(found.lyrics.syncedLines.any { it.text.contains("翻訳") })
        assertEquals(200_000L, found.durationMs)
        assertEquals(2, http.urls.size)
        assertTrue(http.urls[0].contains("/api/search/get/?s=Song+Artist"))
        assertTrue(http.urls[1].contains("id=123"))
        assertFalse(http.urls[1].contains("id=456"))
        assertEquals("https://music.163.com/", http.headersSeen.first()["Referer"])
        assertEquals(2, provider.priority)
    }

    @Test
    fun rejectsMismatchedMetadataAndDurationOverEightSeconds() = runBlocking {
        val http = FakeHttpClient(
            HttpResponse(
                200,
                """{"code":200,"result":{"songs":[
                    {"name":"Completely Different","id":1,"duration":180000,"artists":[{"name":"Artist"}]},
                    {"name":"Song","id":2,"duration":180000,"artists":[{"name":"Other"}]},
                    {"name":"Song","id":3,"duration":188001,"artists":[{"name":"Artist"}]}
                ]}}"""
            )
        )

        val result = NetEaseProvider(http).fetch(LyricsTrack("Song", "Artist", album = "", durationMs = 180_000L))

        assertTrue(result is FetchResult.Miss)
        assertEquals(1, http.urls.size)
    }

    @Test
    fun emptyLyricsAndMalformedSearchFixturesAreHandled() = runBlocking {
        val emptyLyricsHttp = FakeHttpClient(
            HttpResponse(200, fixture("search_candidates.json")),
            HttpResponse(200, fixture("lyrics_empty.json"))
        )
        val emptyResult = NetEaseProvider(emptyLyricsHttp)
            .fetch(LyricsTrack("Song", "Artist", "Album", 200_000L))
        assertTrue(emptyResult is FetchResult.Miss)

        val malformedHttp = FakeHttpClient(HttpResponse(200, fixture("malformed_search.json")))
        val malformedResult = NetEaseProvider(malformedHttp)
            .fetch(LyricsTrack("Song", "Artist", "Album", 200_000L))
        assertTrue(malformedResult is FetchResult.Failed)
    }

    @Test
    fun rateLimitIsMissWithRetryAfterAndNoRetry() = runBlocking {
        val http = FakeHttpClient(HttpResponse(429, "", mapOf("Retry-After" to "12")))

        val result = NetEaseProvider(http).fetch(LyricsTrack("Song", "Artist", album = "", durationMs = 0L))

        assertTrue(result is FetchResult.Miss)
        val miss = result as FetchResult.Miss
        assertEquals("RateLimited", miss.reason)
        assertEquals(12_000L, miss.retryAfterMs)
        assertEquals(1, http.urls.size)
    }

    @Test
    fun emptyTrackMetadataDoesNotCallTheApi() = runBlocking {
        val http = FakeHttpClient()

        val result = NetEaseProvider(http).fetch(LyricsTrack("Song", "", album = "", durationMs = 180_000L))

        assertTrue(result is FetchResult.Miss)
        assertTrue(http.urls.isEmpty())
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/netease/$name")!!.readText()

    private class FakeHttpClient(vararg responses: HttpResponse) : LyricsHttpClient {
        private val queuedResponses = responses.toMutableList()
        val urls = mutableListOf<String>()
        val headersSeen = mutableListOf<Map<String, String>>()

        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            urls += url
            headersSeen += headers
            if (queuedResponses.isEmpty()) throw AssertionError("Unexpected HTTP request: $url")
            return queuedResponses.removeAt(0)
        }
    }
}
