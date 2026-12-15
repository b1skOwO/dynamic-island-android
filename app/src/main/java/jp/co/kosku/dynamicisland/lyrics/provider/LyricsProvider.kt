package jp.co.kosku.dynamicisland.lyrics.provider

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.parser.KrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.LrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.ParserLimits
import jp.co.kosku.dynamicisland.lyrics.parser.TtmlParser
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsCandidate
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsRanker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToLong

/** A lyrics source safe to call from a background coroutine. */
interface LyricsProvider {
    val id: String
    /** Lower value = higher preference. */
    val priority: Int
    suspend fun fetch(track: LyricsTrack): FetchResult
}

/** HTTP client indirection so providers are testable without a network. */
fun interface LyricsHttpClient {
    suspend fun get(url: String, headers: Map<String, String>): HttpResponse
}

data class HttpResponse(val statusCode: Int, val body: String)

/** Minimal HttpURLConnection implementation (no extra dependency). */
class UrlConnectionHttpClient(
    private val connectTimeoutMs: Int = 6_000,
    private val readTimeoutMs: Int = 8_000,
    private val userAgent: String = "DynamicIslandAndroid/1.0 (jp.co.kosku.dynamicisland)"
) : LyricsHttpClient {
    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "application/json")
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            HttpResponse(status, stream?.use(::readLimited).orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(stream: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_BODY_BYTES) break
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object { const val MAX_BODY_BYTES = 2 * 1024 * 1024 }
}

/** LRCLIB exact lookup followed by a ranked search fallback. */
class LrcLibProvider(
    private val httpClient: LyricsHttpClient = UrlConnectionHttpClient(),
    override val priority: Int = 0,
    private val baseUrl: String = "https://lrclib.net/api/get",
    private val searchUrl: String = "https://lrclib.net/api/search"
) : LyricsProvider {
    override val id: String = "lrclib"

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        if (track.title.isBlank() || track.artist.isBlank()) return FetchResult.Miss(id, "EmptyMetadata")
        val firstDirect = fetchExact(track)
        val direct = if (firstDirect is FetchResult.Miss && track.album.isNotBlank()) {
            fetchExact(track.copy(album = ""))
        } else {
            firstDirect
        }
        val directFound = direct as? FetchResult.Found
        if (directFound?.lyrics?.isSynced == true) return directFound
        if (direct is FetchResult.Miss && direct.reason == "Instrumental") return direct

        val searched = fetchSearch(track)
        val searchFound = searched as? FetchResult.Found
        if (searchFound?.lyrics?.isSynced == true) return searchFound
        if (searchFound != null) return searchFound
        if (directFound != null) return directFound
        return when {
            searched is FetchResult.Failed -> searched
            direct is FetchResult.Failed -> direct
            else -> searched
        }
    }

    private suspend fun fetchExact(track: LyricsTrack): FetchResult {
        val durationSec = if (track.durationMs > 0L) (track.durationMs / 1000.0).roundToLong() else 0L
        val url = buildString {
            append(baseUrl)
            append("?artist_name=").append(encode(track.artist.trim()))
            append("&track_name=").append(encode(track.title.trim()))
            if (track.album.isNotBlank()) append("&album_name=").append(encode(track.album.trim()))
            if (durationSec > 0L) append("&duration=").append(durationSec)
        }
        val response = try {
            httpClient.get(url, emptyMap())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return FetchResult.Failed(id, "Http:${error.message ?: error.javaClass.simpleName}")
        }
        if (response.statusCode == 404) return FetchResult.Miss(id, "NotFound")
        if (response.statusCode !in 200..299) return FetchResult.Failed(id, "Http${response.statusCode}")
        if (response.body.isBlank()) return FetchResult.Miss(id, "EmptyBody")
        return parseObject(response.body)
    }

    private suspend fun fetchSearch(track: LyricsTrack): FetchResult {
        val query = listOf(track.title, track.artist)
            .joinToString(" ") { LyricsTrack.normalizeMusicIdentity(it) }
            .trim()
        if (query.isBlank()) return FetchResult.Miss(id, "EmptyQuery")
        val response = try {
            httpClient.get("$searchUrl?q=${encode(query)}", emptyMap())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return FetchResult.Failed(id, "SearchHttp:${error.message ?: error.javaClass.simpleName}")
        }
        if (response.statusCode == 404) return FetchResult.Miss(id, "SearchNotFound")
        if (response.statusCode !in 200..299) return FetchResult.Failed(id, "SearchHttp${response.statusCode}")
        if (response.body.isBlank()) return FetchResult.Miss(id, "EmptySearch")
        return parseSearchResults(response.body, track)
    }

    private fun parseObject(body: String): FetchResult = try {
        parseCandidate(JSONObject(body), fallbackDurationMs = null)
    } catch (error: Exception) {
        FetchResult.Failed(id, "Json:${error.message ?: error.javaClass.simpleName}")
    }

    private fun parseSearchResults(body: String, track: LyricsTrack): FetchResult {
        val candidates: List<Pair<LyricsCandidate, FetchResult.Found>> = try {
            val array = JSONArray(body)
            val parsed = mutableListOf<Pair<LyricsCandidate, FetchResult.Found>>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val result = parseCandidate(item, fallbackDurationMs = null) as? FetchResult.Found ?: continue
                parsed += LyricsCandidate(
                    providerId = "$id-$index",
                    priority = priority,
                    lyrics = result.lyrics,
                    durationMs = result.durationMs
                ) to result
            }
            parsed
        } catch (error: Exception) {
            return FetchResult.Failed(id, "SearchJson:${error.message ?: error.javaClass.simpleName}")
        }
        if (candidates.isEmpty()) return FetchResult.Miss(id, "NoLyricsInSearchResults")

        val synced = candidates.filter { it.second.lyrics.isSynced }
        val chosen = chooseCandidate(track, synced)
            ?: chooseCandidate(track, candidates)
            ?: return FetchResult.Miss(id, "NoValidSearchCandidate")
        return chosen.second
    }

    private fun chooseCandidate(
        track: LyricsTrack,
        candidates: List<Pair<LyricsCandidate, FetchResult.Found>>
    ): Pair<LyricsCandidate, FetchResult.Found>? {
        val best = LyricsRanker.selectBest(track, candidates.map { it.first }) ?: return null
        return candidates.firstOrNull { it.first.providerId == best.providerId }
    }

    private fun parseCandidate(json: JSONObject, fallbackDurationMs: Long?): FetchResult {
        if (json.optBoolean("instrumental", false)) return FetchResult.Miss(id, "Instrumental")
        val synced = jsonString(json, "syncedLyrics")?.takeIf { it.isNotBlank() }
        val plain = jsonString(json, "plainLyrics")?.takeIf { it.isNotBlank() }
        if (synced == null && plain == null) return FetchResult.Miss(id, "NoLyricsInResponse")
        val durationMs = json.optDouble("duration", Double.NaN)
            .takeIf { it.isFinite() && it > 0.0 }
            ?.let { (it * 1000.0).roundToLong() }
            ?: fallbackDurationMs
        if (synced != null) {
            when (val parsed = LrcParser.parse(synced)) {
                is ParseResult.Success -> return FetchResult.Found(id, parsed.lyrics, durationMs)
                is ParseResult.Error -> if (plain != null) return FetchResult.Found(id, Lyrics(plainText = plain), durationMs)
                    else return FetchResult.Failed(id, "Parse:${parsed.message}")
            }
        }
        return FetchResult.Found(id, Lyrics(plainText = plain), durationMs)
    }

    private fun jsonString(json: JSONObject, key: String): String? = when {
        !json.has(key) || json.isNull(key) -> null
        else -> json.optString(key).takeUnless { it == "null" }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}

/** Shared helper so future providers parse the same three formats consistently. */
object LyricsFormatDetector {
    fun detect(format: String?): Format = when (format?.lowercase()) {
        "ttml", "xml" -> Format.Ttml
        "krc" -> Format.Krc
        "lrc", "syncedlyrics" -> Format.Lrc
        else -> Format.Lrc
    }
    enum class Format { Lrc, Krc, Ttml }
    fun parse(format: Format, payload: String): ParseResult = when (format) {
        Format.Lrc -> LrcParser.parse(payload)
        Format.Krc -> KrcParser.parse(payload.toByteArray(Charsets.ISO_8859_1))
        Format.Ttml -> TtmlParser.parse(payload)
    }
    fun guardLength(payload: String): Boolean = payload.length <= ParserLimits.MAX_DECOMPRESSED_BYTES * 2
}
