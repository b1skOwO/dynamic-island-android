package jp.co.kosku.dynamicisland.lyrics

import java.util.Base64
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.provider.HttpResponse
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsHttpClient
import jp.co.kosku.dynamicisland.lyrics.provider.PetitLyricsProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PetitLyricsProviderTest {
    private val track = LyricsTrack("Song", "Artist", "Album", 180_000L)
    private val unusedHttp = LyricsHttpClient { _, _ -> error("GET must not be used") }
    private val provider = PetitLyricsProvider(unusedHttp)

    @Test
    fun wordSyncFixtureParsesLineAndWordTimes() {
        val result = provider.parseResponse(wordSyncResponse(), track)

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertTrue(found.lyrics.hasWordSync)
        assertEquals(180_000L, found.durationMs)
        assertEquals(2, found.lyrics.syncedLines.size)
        assertEquals("やさしい夜", found.lyrics.syncedLines[0].text)
        assertEquals(0L, found.lyrics.syncedLines[0].startMs)
        assertEquals(1_200L, found.lyrics.syncedLines[1].startMs)
        assertEquals(listOf(0L, 400L), found.lyrics.syncedLines[0].words.map { it.startMs })
    }

    @Test
    fun durationRemainsMillisecondsForLiveScalePetitLyricsValue() {
        val durationMs = 197_328L
        val response = wordSyncResponse()
            .replace("<duration>180000</duration>", "<duration>$durationMs</duration>")

        val result = provider.parseResponse(response, track.copy(durationMs = durationMs))

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        assertEquals(durationMs, (result as FetchResult.Found).durationMs)
    }

    @Test
    fun normalizedEmptyTrackArtistIsRejectedWithoutSendingRequest() = runBlocking {
        val fake = RecordingHttpClient(HttpResponse(200, wordSyncResponse()))
        val invalidTrack = LyricsTrack("Song", "(Official Video)", "Album", 180_000L)
        val fetchProvider = PetitLyricsProvider(fake)

        val fetched = fetchProvider.fetch(invalidTrack)
        val parsed = provider.parseResponse(wordSyncResponse(), invalidTrack)

        assertTrue(fetched is FetchResult.Miss)
        assertEquals("InvalidIdentity", (fetched as FetchResult.Miss).reason)
        assertTrue(parsed is FetchResult.Miss)
        assertEquals("InvalidIdentity", (parsed as FetchResult.Miss).reason)
        assertEquals("invalid identity should not trigger an API request", 0, fake.postCalls)
    }

    @Test
    fun lrcTextFixtureIsConvertedToSynchronizedLyrics() {
        val result = provider.parseResponse(fixture("lrc_text_response.xml"), track)

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        val found = result as FetchResult.Found
        assertTrue(found.lyrics.isSynced)
        assertFalse(found.lyrics.hasWordSync)
        assertEquals("こんにちは", found.lyrics.syncedLines[0].text)
        assertEquals(1_200L, found.lyrics.syncedLines[1].startMs)
    }

    @Test
    fun emptySongListIsARegularMissAndExternalEntityXmlIsRejected() {
        val empty = provider.parseResponse("<response><songs/></response>", track)
        assertTrue(empty is FetchResult.Miss)
        assertEquals("NoSongs", (empty as FetchResult.Miss).reason)

        val malicious = """<!DOCTYPE x [<!ENTITY leak SYSTEM "file:///etc/passwd">]><response><songs>&leak;</songs></response>"""
        val rejected = provider.parseResponse(malicious, track)
        assertTrue(rejected is FetchResult.Failed)
        assertEquals("InvalidXml", (rejected as FetchResult.Failed).error)
    }

    @Test
    fun fetchMakesExactlyOneTierThreeFormPost() = runBlocking {
        val fake = RecordingHttpClient(HttpResponse(200, wordSyncResponse()))
        val result = PetitLyricsProvider(fake).fetch(track)

        assertTrue("Expected Found but was $result", result is FetchResult.Found)
        assertEquals(0, fake.getCalls)
        assertEquals(1, fake.postCalls)
        assertEquals("https://p0.petitlyrics.com/api/GetPetitLyricsData.php", fake.url)
        assertEquals("p1110417", fake.form["clientAppId"])
        assertEquals("10", fake.form["terminalType"])
        assertEquals("3", fake.form["lyricsType"])
        assertEquals("Song", fake.form["key_title"])
        assertEquals("Artist", fake.form["key_artist"])
        assertEquals("Album", fake.form["key_album"])
    }

    private fun wordSyncResponse(): String {
        val payload = Base64.getEncoder().encodeToString(
            fixture("word_sync_payload.xml").toByteArray(Charsets.UTF_8)
        )
        return fixture("word_sync_response.xml").replace("__WSY_BASE64__", payload)
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/petitlyrics/$name")!!.readText()

    private class RecordingHttpClient(private val response: HttpResponse) : LyricsHttpClient {
        var getCalls = 0
        var postCalls = 0
        var url: String? = null
        var form: Map<String, String> = emptyMap()

        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            getCalls++
            error("unexpected GET: $url")
        }

        override suspend fun postForm(
            url: String,
            headers: Map<String, String>,
            form: Map<String, String>
        ): HttpResponse {
            postCalls++
            this.url = url
            this.form = form
            return response
        }
    }
}
