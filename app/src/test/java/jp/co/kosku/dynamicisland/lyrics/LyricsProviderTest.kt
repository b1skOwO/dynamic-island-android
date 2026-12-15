package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.provider.HttpResponse
import jp.co.kosku.dynamicisland.lyrics.provider.LrcLibProvider
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsHttpClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import org.junit.Before
import org.junit.Assume.assumeTrue

class LyricsProviderTest {
    @Before
    fun requireFunctionalOrgJson() {
        val available = runCatching {
            JSONObject("""{"value":"ok"}""").optString("value") == "ok"
        }.getOrDefault(false)
        assumeTrue("Android framework org.json is unavailable in this local unit-test stub", available)
    }

    @Test
    fun albumFallbackFindsSyncedLyricsWithoutSearch() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val track = track(album = "Album")
        val syncedBody = """{"duration":180,"syncedLyrics":"[00:00.00]Hello\n[00:01.00]World"}"""
        fake.reserve("first exact lookup with album", HttpResponse(404, "")) { url ->
            url.contains("/api/get") && url.contains("album_name=Album")
        }
        fake.reserve("second exact lookup without album", HttpResponse(200, syncedBody)) { url ->
            url.contains("/api/get") &&
                !url.contains("album_name=") &&
                url.contains("artist_name=Artist") &&
                url.contains("track_name=Song") &&
                url.contains("duration=180")
        }

        val result = LrcLibProvider(httpClient = fake).fetch(track)
        val found = result as FetchResult.Found

        assertTrue(found.lyrics.isSynced)
        assertEquals(2, fake.requestedUrls.size)
        assertTrue(fake.requestedUrls[0].contains("album_name="))
        assertFalse(fake.requestedUrls[1].contains("album_name="))
        assertFalse(fake.requestedUrls.any { it.contains("/api/search") })
    }

    @Test
    fun instrumentalReturnsMissWithoutSearch() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val track = track(album = "")
        fake.reserve("exact lookup", HttpResponse(200, """{"instrumental":true}""")) { url ->
            url.contains("/api/get") && !url.contains("album_name=")
        }

        val result = LrcLibProvider(httpClient = fake).fetch(track)
        val miss = result as FetchResult.Miss

        assertEquals("Instrumental", miss.reason)
        assertEquals(1, fake.requestedUrls.size)
        assertFalse(fake.requestedUrls.any { it.contains("/api/search") })
    }

    @Test
    fun searchFallbackFindsSyncedCandidate() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val track = track(album = "")
        val searchBody = """[{"duration":180,"syncedLyrics":"[00:00.00]Hello\n[00:01.00]World"}]"""
        fake.reserve("direct lookup without album", HttpResponse(404, "")) { url ->
            url.contains("/api/get") && !url.contains("album_name=")
        }
        fake.reserve("search fallback", HttpResponse(200, searchBody)) { url ->
            url.contains("/api/search?q=")
        }

        val result = LrcLibProvider(httpClient = fake).fetch(track)
        val found = result as FetchResult.Found

        assertTrue(found.lyrics.isSynced)
        assertEquals(2, fake.requestedUrls.size)
        assertTrue(fake.requestedUrls[1].contains("/api/search"))
    }

    @Test
    fun searchFallbackUsesPlainCandidateWhenSyncedCandidateIsInvalid() = runBlocking {
        val fake = FakeLyricsHttpClient()
        fake.reserve("exact lookup miss", HttpResponse(404, "")) { it.contains("/api/get") }
        fake.reserve(
            "search returns mismatched synced and matching plain results",
            HttpResponse(
                200,
                """
                    [
                      {
                        "duration": 250.0,
                        "syncedLyrics": "[00:12.34]First line\n[00:15.67]Second line"
                      },
                      {
                        "duration": 200.0,
                        "plainLyrics": "plain fallback"
                      }
                    ]
                """.trimIndent()
            )
        ) { it.contains("/api/search") }

        val result = LrcLibProvider(httpClient = fake).fetch(
            track(album = "").copy(durationMs = 200_000L)
        )

        assertTrue(result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertFalse(found.lyrics.isSynced)
        assertEquals("plain fallback", found.lyrics.plainText)
        assertEquals(2, fake.requestedUrls.size)
        assertTrue(fake.requestedUrls[1].contains("/api/search"))
    }

    @Test
    fun plainLyricsRestoresEscapedQuotesAndNewline() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val track = track(album = "")
        val plainBody = """{"plainLyrics":"He said \"hello\"\nnext line"}"""
        val expectedPlainText = "He said \"hello\"\nnext line"
        fake.reserve("direct lookup with escaped plain lyrics", HttpResponse(200, plainBody)) { url ->
            url.contains("/api/get") && !url.contains("album_name=")
        }
        fake.reserve("optional search after plain result", HttpResponse(404, "")) { url ->
            url.contains("/api/search?q=")
        }

        val result = LrcLibProvider(httpClient = fake).fetch(track)
        val found = result as FetchResult.Found

        assertFalse(found.lyrics.isSynced)
        assertEquals(expectedPlainText, found.lyrics.plainText)
        assertEquals(2, fake.requestedUrls.size)
        assertTrue(fake.requestedUrls[1].contains("/api/search"))
    }

    private fun track(album: String = ""): LyricsTrack = LyricsTrack(
        title = "Song",
        artist = "Artist",
        album = album,
        durationMs = 180_000L
    )

    private class FakeLyricsHttpClient : LyricsHttpClient {
        private data class Reservation(
            val expected: String,
            val response: HttpResponse,
            val matcher: (String) -> Boolean
        )

        private val reservations = mutableListOf<Reservation>()
        val requestedUrls = mutableListOf<String>()

        fun reserve(expected: String, response: HttpResponse, matcher: (String) -> Boolean) {
            reservations += Reservation(expected, response, matcher)
        }

        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            requestedUrls += url
            if (reservations.isEmpty()) throw AssertionError("Unexpected HTTP call: $url")
            val reservation = reservations.removeAt(0)
            if (!reservation.matcher(url)) {
                throw AssertionError("Expected ${reservation.expected} but was $url")
            }
            return reservation.response
        }
    }
}
