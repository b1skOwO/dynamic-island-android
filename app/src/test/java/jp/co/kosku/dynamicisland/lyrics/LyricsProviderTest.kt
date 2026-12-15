package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.provider.HttpResponse
import jp.co.kosku.dynamicisland.lyrics.provider.LrcLibProvider
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsHttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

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
            url.contains("/api/get") && !url.contains("album_name=") &&
                url.contains("artist_name=Artist") && url.contains("track_name=Song") && url.contains("duration=180")
        }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track)

        assertTrue((result as FetchResult.Found).lyrics.isSynced)
        assertEquals(2, fake.requestedUrls.size)
        assertTrue(fake.requestedUrls[0].contains("album_name="))
        assertFalse(fake.requestedUrls[1].contains("album_name="))
        assertFalse(fake.requestedUrls.any { it.contains("/api/search") })
    }

    @Test
    fun instrumentalReturnsMissWithoutSearch() = runBlocking {
        val fake = FakeLyricsHttpClient()
        fake.reserve("exact lookup", HttpResponse(200, """{"instrumental":true}""")) { url ->
            url.contains("/api/get") && !url.contains("album_name=")
        }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track(album = ""))

        assertEquals("Instrumental", (result as FetchResult.Miss).reason)
        assertEquals(1, fake.requestedUrls.size)
        assertFalse(fake.requestedUrls.any { it.contains("/api/search") })
    }

    @Test
    fun searchFallbackFindsSyncedCandidate() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val searchBody = """[{"trackName":"Song","artistName":"Artist","duration":180,"syncedLyrics":"[00:00.00]Hello\n[00:01.00]World"}]"""
        fake.reserve("direct lookup without album", HttpResponse(404, "")) { it.contains("/api/get") }
        fake.reserve("query search", HttpResponse(200, searchBody)) { it.contains("/api/search?q=") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track(album = ""))

        assertTrue((result as FetchResult.Found).lyrics.isSynced)
        assertEquals(2, fake.requestedUrls.size)
        assertTrue(fake.requestedUrls[1].contains("/api/search?q="))
    }

    @Test
    fun titleMatchWithFeatureSuffixSurvivesArtistSpellingMismatch() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val searchBody = """[{"trackName":"Song feat. Guest","artistName":"Different Singer","duration":180,"syncedLyrics":"[00:00.00]Found by title"}]"""
        fake.reserve("exact lookup miss", HttpResponse(404, "")) { it.contains("/api/get") }
        fake.reserve("title match with mismatched artist", HttpResponse(200, searchBody)) { it.contains("/api/search?q=") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track(album = ""))

        assertTrue("artist mismatch is a score penalty, not a hard rejection", result is FetchResult.Found)
        assertEquals("Found by title", (result as FetchResult.Found).lyrics.syncedLines.first().text)
    }

    @Test
    fun exactArtistCandidateOutranksSameTitleCandidateWithDifferentArtist() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val searchBody = """
            [
              {"trackName":"Song","artistName":"Different Singer","duration":180,"syncedLyrics":"[00:00.00]Wrong artist"},
              {"trackName":"Song","artistName":"Artist","duration":180,"syncedLyrics":"[00:00.00]Correct artist"}
            ]
        """.trimIndent()
        fake.reserve("exact lookup miss", HttpResponse(404, "")) { it.contains("/api/get") }
        fake.reserve("rank title matches", HttpResponse(200, searchBody)) { it.contains("/api/search?q=") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track(album = ""))

        assertEquals("Correct artist", (result as FetchResult.Found).lyrics.syncedLines.first().text)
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
                      {"trackName":"Song","artistName":"Artist","duration":250.0,"syncedLyrics":"[00:12.34]First line\n[00:15.67]Second line"},
                      {"trackName":"Song","artistName":"Artist","duration":200.0,"plainLyrics":"plain fallback"}
                    ]
                """.trimIndent()
            )
        ) { it.contains("/api/search?q=") }
        fake.reserve("named search after plain result", HttpResponse(404, "")) { it.contains("track_name=") }
        fake.reserve("title-only search after named miss", HttpResponse(404, "")) { it.contains("/api/search?q=Song") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(
            track(album = "").copy(durationMs = 200_000L)
        )

        assertTrue(result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertFalse(found.lyrics.isSynced)
        assertEquals("plain fallback", found.lyrics.plainText)
        assertEquals(4, fake.requestedUrls.size)
    }

    @Test
    fun plainLyricsRestoresEscapedQuotesAndNewline() = runBlocking {
        val fake = FakeLyricsHttpClient()
        val plainBody = """{"plainLyrics":"He said \"hello\"\nnext line"}"""
        val expectedPlainText = "He said \"hello\"\nnext line"
        fake.reserve("direct lookup with escaped plain lyrics", HttpResponse(200, plainBody)) { it.contains("/api/get") }
        fake.reserve("query search after plain result", HttpResponse(404, "")) { it.contains("/api/search?q=") }
        fake.reserve("named search after query miss", HttpResponse(404, "")) { it.contains("track_name=") }
        fake.reserve("title-only search after named miss", HttpResponse(404, "")) { it.contains("/api/search?q=Song") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track(album = ""))
        val found = result as FetchResult.Found

        assertFalse(found.lyrics.isSynced)
        assertEquals(expectedPlainText, found.lyrics.plainText)
        assertEquals(4, fake.requestedUrls.size)
    }

    @Test
    fun searchUsesNamedFallbackBeforeTitleOnlyAndWaitsBetweenRequests() = runTest {
        val fake = FakeLyricsHttpClient { testScheduler.currentTime }
        val searchBody = """[{"trackName":"Song","artistName":"Artist","duration":180,"syncedLyrics":"[00:00.00]Hello\n[00:01.00]World"}]"""
        fake.reserve("exact lookup", HttpResponse(404, "")) { it.contains("/api/get") }
        fake.reserve("query search", HttpResponse(404, "")) { it.contains("/api/search?q=song+artist") }
        fake.reserve("named search", HttpResponse(200, searchBody)) { it.contains("track_name=Song") && it.contains("artist_name=Artist") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 250L).fetch(track(album = ""))

        assertTrue(result is FetchResult.Found)
        assertEquals(listOf(0L, 250L, 500L), fake.requestTimesMs)
        assertTrue(fake.requestedUrls[2].contains("track_name=Song"))
    }

    @Test
    fun slowExactStillFallsBackToSynchronizedSearchResult() = runTest {
        var callCount = 0
        val requestTimes = mutableListOf<Long>()
        val fake = LyricsHttpClient { _, _ ->
            callCount++
            requestTimes += testScheduler.currentTime
            if (callCount == 1) {
                delay(3_500L)
                HttpResponse(404, "")
            } else {
                HttpResponse(
                    200,
                    """[{"trackName":"Song","artistName":"Artist","duration":180,"syncedLyrics":"[00:00.00]Found after slow exact"}]"""
                )
            }
        }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 250L)
            .fetch(track(album = ""))

        assertTrue("Expected synchronized search fallback, got $result", result is FetchResult.Found)
        assertTrue((result as FetchResult.Found).lyrics.isSynced)
        assertEquals(2, callCount)
        assertEquals(listOf(0L, 3_750L), requestTimes)
    }

    @Test
    fun rateLimitIsMissWithRetryAfterAndDoesNotTryAnotherQuery() = runBlocking {
        val fake = FakeLyricsHttpClient()
        fake.reserve("429 exact", HttpResponse(429, "", mapOf("Retry-After" to "17"))) { it.contains("/api/get") }

        val result = LrcLibProvider(httpClient = fake, interRequestDelayMs = 0L).fetch(track(album = ""))

        assertTrue(result is FetchResult.Miss)
        val miss = result as FetchResult.Miss
        assertEquals("RateLimited", miss.reason)
        assertEquals(17_000L, miss.retryAfterMs)
        assertEquals(1, fake.requestedUrls.size)
    }

    private fun track(album: String = ""): LyricsTrack = LyricsTrack(
        title = "Song",
        artist = "Artist",
        album = album,
        durationMs = 180_000L
    )

    private class FakeLyricsHttpClient(private val nowMs: () -> Long = { 0L }) : LyricsHttpClient {
        private data class Reservation(
            val expected: String,
            val response: HttpResponse,
            val matcher: (String) -> Boolean
        )

        private val reservations = mutableListOf<Reservation>()
        val requestedUrls = mutableListOf<String>()
        val requestTimesMs = mutableListOf<Long>()

        fun reserve(expected: String, response: HttpResponse, matcher: (String) -> Boolean) {
            reservations += Reservation(expected, response, matcher)
        }

        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            requestedUrls += url
            requestTimesMs += nowMs()
            if (reservations.isEmpty()) throw AssertionError("Unexpected HTTP call: $url")
            val reservation = reservations.removeAt(0)
            if (!reservation.matcher(url)) throw AssertionError("Expected ${reservation.expected} but was $url")
            return reservation.response
        }
    }
}
