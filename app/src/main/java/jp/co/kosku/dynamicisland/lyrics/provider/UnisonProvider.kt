package jp.co.kosku.dynamicisland.lyrics.provider

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.parser.LrcParser
import jp.co.kosku.dynamicisland.lyrics.parser.TtmlParser
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Unison (community TTML/LRC cache). Submissions arrive as TTML with word timing
 * or as plain LRC. The API does not need an API key.
 */
class UnisonProvider(
    private val httpClient: LyricsHttpClient,
    override val priority: Int = 2,
    private val endpoint: String = DEFAULT_ENDPOINT
) : LyricsProvider {

    override val id: String = ID

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        if (track.title.isBlank() || track.artist.isBlank()) return FetchResult.Miss(id, "EmptyMetadata")
        val parameters = buildList {
            add("song" to track.title.trim())
            add("artist" to track.artist.trim())
            if (track.album.isNotBlank()) add("album" to track.album.trim())
            val seconds = durationSeconds(track.durationMs)
            if (seconds > 0L) add("duration" to seconds.toString())
        }
        val response = try {
            httpClient.get("$endpoint?${queryString(parameters)}", JSON_QUERY_HEADERS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return FetchResult.Failed(id, "Network:${error.message ?: error.javaClass.simpleName}")
        }

        when (response.statusCode) {
            404 -> return FetchResult.Miss(id, "NotFound")
            429 -> return FetchResult.Miss(id, "RateLimited", parseRetryAfterMs(response.headers))
        }
        if (response.statusCode !in 200..299) {
            return FetchResult.Failed(id, "HTTP ${response.statusCode}")
        }
        if (response.body.isBlank()) return FetchResult.Miss(id, "EmptyBody")

        val root = try {
            JSONObject(response.body)
        } catch (_: Exception) {
            return FetchResult.Failed(id, "MalformedJson")
        }
        val data = root.optJSONObject("data") ?: return FetchResult.Miss(id, "NoLyrics")
        val text = data.optString("lyrics").takeIf { it.isNotBlank() }
            ?: return FetchResult.Miss(id, "NoLyrics")
        val format = data.optString("format")
        val parsed = if (format.equals("ttml", ignoreCase = true)) {
            TtmlParser.parse(text)
        } else {
            LrcParser.parse(text)
        }
        return when (parsed) {
            is ParseResult.Success -> FetchResult.Found(
                providerId = id,
                lyrics = parsed.lyrics,
                durationMs = parsed.lyrics.trackDurationMs.takeIf { it > 0L }
            )
            is ParseResult.Error -> FetchResult.Failed(id, "Parse:${parsed.message}")
        }
    }

    private companion object {
        const val ID = "unison"
        const val DEFAULT_ENDPOINT = "https://unison.betterlyrics.org/lyrics"
    }
}
