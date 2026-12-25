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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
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
    /** Optional form POST; legacy GET-only fakes remain source-compatible. */
    suspend fun postForm(url: String, headers: Map<String, String>, form: Map<String, String>): HttpResponse =
        throw UnsupportedOperationException("HTTP POST is not supported by this client")
}

data class HttpResponse(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap()
)

/** Minimal HttpURLConnection implementation (no extra dependency). */
class UrlConnectionHttpClient(
    private val connectTimeoutMs: Int = 6_000,
    private val readTimeoutMs: Int = 15_000,
    private val userAgent: String = "DynamicIslandAndroid/1.0.1 (jp.co.kosku.dynamicisland)"
) : LyricsHttpClient {
    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        execute("GET", url, headers, null)

    override suspend fun postForm(
        url: String,
        headers: Map<String, String>,
        form: Map<String, String>
    ): HttpResponse = execute("POST", url, headers, encodeForm(form))

    private suspend fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?
    ): HttpResponse {
        val connection = withContext(Dispatchers.IO) {
            URL(url).openConnection() as HttpURLConnection
        }
        return try {
            withContext(Dispatchers.IO) {
                // Blocking socket reads cannot observe coroutine cancellation by
                // themselves. Disconnecting when this job is cancelled releases the
                // worker and makes provider timeouts / race deadlines effective.
                val cancellationHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) {
                        try { connection.disconnect() } catch (_: Exception) { }
                    }
                }
                try {
                    performRequest(connection, method, headers, body)
                } finally {
                    cancellationHandle?.dispose()
                }
            }
        } finally {
            try { connection.disconnect() } catch (_: Exception) { }
        }
    }

    private fun performRequest(
        connection: HttpURLConnection,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?
    ): HttpResponse {
        connection.requestMethod = method
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.setRequestProperty("User-Agent", userAgent)
        connection.setRequestProperty("Accept", "application/json")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
        }
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        if (body != null) connection.outputStream.use { it.write(body) }

        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val responseHeaders = connection.headerFields.entries.mapNotNull { (key, values) ->
            key?.let { it to values.orEmpty().joinToString(",") }
        }.toMap()
        return HttpResponse(status, stream?.use(::readLimited).orEmpty(), responseHeaders)
    }

    private fun encodeForm(form: Map<String, String>): ByteArray = form.entries.joinToString("&") { (key, value) ->
        "${URLEncoder.encode(key, Charsets.UTF_8.name())}=${URLEncoder.encode(value, Charsets.UTF_8.name())}"
    }.toByteArray(Charsets.UTF_8)

    private fun readLimited(stream: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_BODY_BYTES) {
                throw java.io.IOException("ResponseTooLarge")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object { const val MAX_BODY_BYTES = 8 * 1024 * 1024 }
}

/** LRCLIB exact lookup followed by a ranked search fallback. */
class LrcLibProvider(
    private val httpClient: LyricsHttpClient = UrlConnectionHttpClient(),
    override val priority: Int = 1,
    private val baseUrl: String = "https://lrclib.net/api/get",
    private val searchUrl: String = "https://lrclib.net/api/search",
    private val interRequestDelayMs: Long = REQUEST_SPACING_MS
) : LyricsProvider {
    override val id: String = "lrclib"

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        if (track.title.isBlank() || track.artist.isBlank()) return FetchResult.Miss(id, "EmptyMetadata")
        val requests = RequestSequence(httpClient, interRequestDelayMs)
        val firstDirect = fetchExact(track, requests)
        if (firstDirect is FetchResult.Miss && firstDirect.reason == "RateLimited") return firstDirect
        val direct = if (firstDirect is FetchResult.Miss && track.album.isNotBlank()) {
            fetchExact(track.copy(album = ""), requests)
        } else firstDirect
        if (direct is FetchResult.Miss && direct.reason == "RateLimited") return direct
        val directFound = direct as? FetchResult.Found
        if (directFound?.lyrics?.isSynced == true) return directFound
        if (direct is FetchResult.Miss && direct.reason == "Instrumental") return direct

        val searched = fetchSearch(track, requests)
        if (searched is FetchResult.Miss && searched.reason == "RateLimited") return searched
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

    private suspend fun fetchExact(track: LyricsTrack, requests: RequestSequence): FetchResult {
        val durationSec = if (track.durationMs > 0L) (track.durationMs / 1000.0).roundToLong() else 0L
        val url = buildString {
            append(baseUrl)
            append("?artist_name=").append(encode(track.artist.trim()))
            append("&track_name=").append(encode(track.title.trim()))
            if (track.album.isNotBlank()) append("&album_name=").append(encode(track.album.trim()))
            if (durationSec > 0L) append("&duration=").append(durationSec)
        }
        val response = try {
            requests.get(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return FetchResult.Failed(id, "Http:${error.message ?: error.javaClass.simpleName}")
        }
        if (response.statusCode == 404) return FetchResult.Miss(id, "NotFound")
        if (response.statusCode == 429) return FetchResult.Miss(id, "RateLimited", parseRetryAfter(response.headers))
        if (response.statusCode !in 200..299) return FetchResult.Failed(id, "Http${response.statusCode}")
        if (response.body.isBlank()) return FetchResult.Miss(id, "EmptyBody")
        return parseObject(response.body)
    }

    private suspend fun fetchSearch(track: LyricsTrack, requests: RequestSequence): FetchResult {
        val query = listOf(track.title, track.artist)
            .joinToString(" ") { LyricsTrack.normalizeMusicIdentity(it) }
            .trim()
        if (query.isBlank()) return FetchResult.Miss(id, "EmptyQuery")
        val urls = listOf(
            "$searchUrl?q=${encode(query)}",
            "$searchUrl?track_name=${encode(track.title.trim())}&artist_name=${encode(track.artist.trim())}",
            "$searchUrl?q=${encode(track.title.trim())}"
        ).distinct()
        var bestPlain: FetchResult.Found? = null
        var lastMiss: FetchResult = FetchResult.Miss(id, "NoSearchResults")
        var lastFailed: FetchResult.Failed? = null
        for (url in urls) {
            val result = fetchSearchUrl(url, track, requests)
            when (result) {
                is FetchResult.Found -> {
                    if (result.lyrics.isSynced) return result
                    if (bestPlain == null) bestPlain = result
                }
                is FetchResult.Miss -> {
                    if (result.reason == "RateLimited") return result
                    lastMiss = result
                }
                is FetchResult.Failed -> lastFailed = result
            }
        }
        return bestPlain ?: lastFailed ?: lastMiss
    }

    private suspend fun fetchSearchUrl(
        url: String,
        track: LyricsTrack,
        requests: RequestSequence
    ): FetchResult {
        val response = try {
            requests.get(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return FetchResult.Failed(id, "SearchHttp:${error.message ?: error.javaClass.simpleName}")
        }
        if (response.statusCode == 404) return FetchResult.Miss(id, "SearchNotFound")
        if (response.statusCode == 429) return FetchResult.Miss(id, "RateLimited", parseRetryAfter(response.headers))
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
        val candidates: List<SearchCandidate> = try {
            val array = JSONArray(body)
            val parsed = mutableListOf<SearchCandidate>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val title = jsonString(item, "trackName") ?: jsonString(item, "track_name") ?: continue
                val artist = jsonString(item, "artistName") ?: jsonString(item, "artist_name").orEmpty()
                val titleSimilarity = identitySimilarity(track.title, title)
                if (titleSimilarity < MIN_TITLE_SIMILARITY) continue
                val artistSimilarity = identitySimilarity(track.artist, artist)
                val result = parseCandidate(item, fallbackDurationMs = null) as? FetchResult.Found ?: continue
                parsed += SearchCandidate(
                    candidate = LyricsCandidate(
                        providerId = "$id-$index",
                        priority = priority,
                        lyrics = result.lyrics,
                        durationMs = result.durationMs
                    ),
                    result = result,
                    artistSimilarity = artistSimilarity
                )
            }
            parsed
        } catch (error: Exception) {
            return FetchResult.Failed(id, "SearchJson:${error.message ?: error.javaClass.simpleName}")
        }
        if (candidates.isEmpty()) return FetchResult.Miss(id, "NoLyricsInSearchResults")

        // Prefer timed lyrics. Within a pool, candidates whose artist matches the
        // playing track win over a better duration match from a different artist;
        // fall back to the loose pool when no artist match is usable.
        val synced = candidates.filter { it.result.lyrics.isSynced }
        val chosen = chooseCandidate(track, synced)
            ?: chooseCandidate(track, candidates)
            ?: return FetchResult.Miss(id, "NoValidSearchCandidate")
        return chosen.result
    }

    private fun chooseCandidate(
        track: LyricsTrack,
        candidates: List<SearchCandidate>
    ): SearchCandidate? {
        if (candidates.isEmpty()) return null
        val artistMatches = candidates.filter { it.artistSimilarity >= MIN_ARTIST_SIMILARITY }
        if (artistMatches.isNotEmpty()) {
            chooseRanked(track, artistMatches)?.let { return it }
        }
        return chooseRanked(track, candidates)
    }

    private fun chooseRanked(
        track: LyricsTrack,
        candidates: List<SearchCandidate>
    ): SearchCandidate? {
        val best = LyricsRanker.selectBest(track, candidates.map { it.candidate }) ?: return null
        return candidates.firstOrNull { it.candidate.providerId == best.providerId }
    }

    private data class SearchCandidate(
        val candidate: LyricsCandidate,
        val result: FetchResult.Found,
        val artistSimilarity: Double
    )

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

    private fun identitySimilarity(expected: String, candidate: String): Double {
        val left = LyricsTrack.normalizeMusicIdentity(expected).take(256)
        val right = LyricsTrack.normalizeMusicIdentity(candidate).take(256)
        if (left.isEmpty() || right.isEmpty()) return 0.0
        if (left == right) return 1.0
        if (minOf(left.length, right.length) >= 3 && (left.contains(right) || right.contains(left))) {
            return minOf(left.length, right.length).toDouble() / maxOf(left.length, right.length)
        }
        val maxLength = maxOf(left.length, right.length)
        var previous = IntArray(right.length + 1) { it }
        var current = IntArray(right.length + 1)
        for (i in left.indices) {
            current[0] = i + 1
            for (j in right.indices) {
                val substitution = previous[j] + if (left[i] == right[j]) 0 else 1
                current[j + 1] = minOf(previous[j + 1] + 1, current[j] + 1, substitution)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return 1.0 - previous[right.length].toDouble() / maxLength.toDouble()
    }

    private fun parseRetryAfter(headers: Map<String, String>): Long? {
        val raw = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toLongOrNull()?.let { seconds ->
            val safe = seconds.coerceAtLeast(0L)
            return if (safe > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else safe * 1000L
        }
        return try {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            format.timeZone = TimeZone.getTimeZone("GMT")
            (format.parse(raw)?.time ?: return null).minus(System.currentTimeMillis()).coerceAtLeast(0L)
        } catch (_: Exception) {
            null
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private class RequestSequence(
        private val client: LyricsHttpClient,
        private val spacingMs: Long
    ) {
        private var hasRequested = false
        private val headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to "DynamicIslandAndroid/1.0.1 (jp.co.kosku.dynamicisland)"
        )

        suspend fun get(url: String): HttpResponse {
            if (hasRequested && spacingMs > 0L) delay(spacingMs)
            hasRequested = true
            return client.get(url, headers)
        }
    }

    companion object {
        const val REQUEST_SPACING_MS = 250L
        const val MIN_TITLE_SIMILARITY = 0.62
        const val MIN_ARTIST_SIMILARITY = 0.6
    }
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
