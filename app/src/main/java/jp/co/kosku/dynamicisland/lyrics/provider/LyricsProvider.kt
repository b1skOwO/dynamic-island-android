package jp.co.kosku.dynamicisland.lyrics.provider

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.parser.KrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.LrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.ParserLimits
import jp.co.kosku.dynamicisland.lyrics.parser.TtmlParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * A lyrics source. Implementations must:
 *  - be safe to call from a background coroutine,
 *  - switch to [Dispatchers.IO] around blocking calls (network / disk),
 *  - never throw for "not found" (return [FetchResult.Miss]),
 *  - return [FetchResult.Failed] for transport / parse problems,
 *  - honour coroutine cancellation.
 */
interface LyricsProvider {
    val id: String

    /** Lower value = higher preference. */
    val priority: Int

    suspend fun fetch(track: LyricsTrack): FetchResult
}

/**
 * HTTP client indirection so providers are testable without a network.
 */
fun interface LyricsHttpClient {
    /** @return [HttpResponse] or throws an [java.io.IOException]. */
    suspend fun get(url: String, headers: Map<String, String>): HttpResponse
}

data class HttpResponse(
    val statusCode: Int,
    val body: String
)

/** Minimal HttpURLConnection implementation (no extra dependency). */
class UrlConnectionHttpClient(
    private val connectTimeoutMs: Int = 6_000,
    private val readTimeoutMs: Int = 8_000,
    private val userAgent: String = "DynamicIslandAndroid/1.0 (jp.co.kosku.dynamicisland)"
) : LyricsHttpClient {

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        withContext(Dispatchers.IO) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readLimited(it) }.orEmpty()
                HttpResponse(status, body)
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

    companion object {
        const val MAX_BODY_BYTES = 2 * 1024 * 1024
    }
}

/**
 * LRCLIB provider (https://lrclib.net/api/get). Plain and synced lyrics are
 * both handled; synced lyrics are parsed with [LrcParser].
 */
class LrcLibProvider(
    private val httpClient: LyricsHttpClient = UrlConnectionHttpClient(),
    override val priority: Int = 0,
    private val baseUrl: String = "https://lrclib.net/api/get"
) : LyricsProvider {

    override val id: String = "lrclib"

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        if (track.title.isBlank() || track.artist.isBlank()) {
            return FetchResult.Miss(id, "EmptyMetadata")
        }
        val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
        val url = buildString {
            append(baseUrl)
            append("?artist_name=").append(encode(track.artist))
            append("&track_name=").append(encode(track.title))
            if (track.album.isNotBlank()) append("&album_name=").append(encode(track.album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val response = try {
            httpClient.get(url, emptyMap())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return FetchResult.Failed(id, "Http:${e.message ?: e.javaClass.simpleName}")
        }
        when {
            response.statusCode == 404 -> return FetchResult.Miss(id, "NotFound")
            response.statusCode !in 200..299 -> return FetchResult.Failed(id, "Http${response.statusCode}")
            response.body.isBlank() -> return FetchResult.Miss(id, "EmptyBody")
        }
        return parseBody(response.body)
    }

    internal fun parseBody(body: String): FetchResult {
        val synced = extractJsonString(body, "syncedLyrics")?.takeIf { it.isNotBlank() }
        val plain = extractJsonString(body, "plainLyrics")?.takeIf { it.isNotBlank() }
        if (synced != null) {
            when (val parsed = LrcParser.parse(synced)) {
                is ParseResult.Success -> return FetchResult.Found(id, parsed.lyrics)
                is ParseResult.Error -> {
                    if (plain != null) {
                        return FetchResult.Found(id, Lyrics(plainText = plain, syncedLines = emptyList()))
                    }
                    return FetchResult.Failed(id, "Parse:${parsed.message}")
                }
            }
        }
        if (plain != null) {
            return FetchResult.Found(id, Lyrics(plainText = plain, syncedLines = emptyList()))
        }
        return FetchResult.Miss(id, "NoLyricsInResponse")
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        /** Tolerant JSON string extraction so no JSON dependency is needed here. */
        fun extractJsonString(json: String, key: String): String? {
            val token = "\"$key\""
            var index = json.indexOf(token)
            if (index < 0) return null
            index = json.indexOf(':', index + token.length)
            if (index < 0) return null
            var i = index + 1
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < json.length) {
                val c = json[i]
                when {
                    c == '\\' && i + 1 < json.length -> {
                        val next = json[i + 1]
                        when (next) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('"').append('\r').append('"').let { }
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 5 < json.length) {
                                    val hex = json.substring(i + 2, i + 6)
                                    val code = hex.toIntOrNull(16)
                                    if (code != null) sb.append(code.toChar())
                                    i += 6
                                    continue
                                } else {
                                    sb.append(next)
                                }
                            }
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            else -> sb.append(next)
                        }
                        i += 2
                    }
                    c == '"' -> return sb.toString()
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            return null
        }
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
