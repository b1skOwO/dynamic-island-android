package jp.co.kosku.dynamicisland.lyrics.provider

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.parser.LrcParser
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private const val NETEASE_PROVIDER_ID = "netease"
private const val SEARCH_URL = "https://music.163.com/api/search/get/"
private const val LYRICS_URL = "https://music.163.com/api/song/lyric"
private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
private const val MAX_CANDIDATE_SCAN = 10
private const val MAX_DURATION_DELTA_MS = 8_000L
private const val MIN_IDENTITY_SIMILARITY = 0.88
private const val SUBSTRING_MIN_LENGTH = 4
private const val TITLE_SCORE_WEIGHT = 0.7
private const val ARTIST_SCORE_WEIGHT = 0.3
private const val SCORE_EPSILON = 1e-9
private const val MAX_LEVENSHTEIN_CELLS = 4_000_000L

private const val ANDROID_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

private val REQUEST_HEADERS: Map<String, String> = mapOf(
    "Referer" to "https://music.163.com/",
    "User-Agent" to ANDROID_USER_AGENT,
    "Accept" to "application/json"
)

private val TIMED_LRC_HINT = Regex("""\[\s*\d{1,4}\s*[:：]\s*[0-9A-Za-z]{0,4}""")

private val LRC_METADATA_LINE = Regex(
    """^\[(?:ar|ti|al|by|offset|re|ve|length|au|lyricist|composer|tool)\s*:.*]$""",
    RegexOption.IGNORE_CASE
)

private sealed class HttpOutcome {
    data class Body(val body: String) : HttpOutcome()
    data class Miss(val reason: String, val retryAfterMs: Long? = null) : HttpOutcome()
    data class Failed(val error: String) : HttpOutcome()
}

private data class SongCandidate(
    val id: Long,
    val title: String,
    val artistNames: List<String>,
    val durationMs: Long?
)

private sealed class CandidateParseResult {
    data class Success(val candidates: List<SongCandidate>) : CandidateParseResult()
    object Empty : CandidateParseResult()
    data class Failed(val error: String) : CandidateParseResult()
}

class NetEaseProvider(
    private val httpClient: LyricsHttpClient,
    override val priority: Int = 2
) : LyricsProvider {

    override val id: String = NETEASE_PROVIDER_ID

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        val normalizedTrackTitle = normalizeIdentity(track.title)
        val normalizedTrackArtist = normalizeIdentity(track.artist)
        if (normalizedTrackTitle.isBlank() || normalizedTrackArtist.isBlank()) {
            return FetchResult.Miss(id)
        }

        val encodedQuery = URLEncoder.encode(
            track.title + " " + track.artist,
            Charsets.UTF_8.name()
        )
        val searchUrl =
            "$SEARCH_URL?s=$encodedQuery&type=1&offset=0&total=true&limit=10"

        val searchBody = when (val outcome = getBounded(searchUrl)) {
            is HttpOutcome.Body -> outcome.body
            is HttpOutcome.Miss -> return FetchResult.Miss(
                providerId = id,
                reason = outcome.reason,
                retryAfterMs = outcome.retryAfterMs
            )
            is HttpOutcome.Failed -> return FetchResult.Failed(id, outcome.error)
        }

        if (searchBody.isBlank()) {
            return FetchResult.Miss(id)
        }

        val candidates = when (val parsed = parseSearchCandidates(searchBody)) {
            is CandidateParseResult.Success -> parsed.candidates
            CandidateParseResult.Empty -> return FetchResult.Miss(id)
            is CandidateParseResult.Failed -> return FetchResult.Failed(id, parsed.error)
        }

        val selected = selectCandidate(track, candidates)
            ?: return FetchResult.Miss(id)

        val selectedDuration = selected.durationMs?.takeIf { it > 0L }
        val lyricsUrl =
            "$LYRICS_URL?os=pc&id=${selected.id}&lv=-1&kv=-1&tv=-1"

        val lyricsBody = when (val outcome = getBounded(lyricsUrl)) {
            is HttpOutcome.Body -> outcome.body
            is HttpOutcome.Miss -> return FetchResult.Miss(
                providerId = id,
                reason = outcome.reason,
                retryAfterMs = outcome.retryAfterMs
            )
            is HttpOutcome.Failed -> return FetchResult.Failed(id, outcome.error)
        }

        if (lyricsBody.isBlank()) {
            return FetchResult.Miss(id)
        }

        return parseLyricsResponse(lyricsBody, selectedDuration)
    }

    private suspend fun getBounded(url: String): HttpOutcome {
        val response = try {
            httpClient.get(url, REQUEST_HEADERS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() }
                ?: e.javaClass.simpleName
            return HttpOutcome.Failed("NetworkError: $detail")
        }

        return when {
            response.statusCode == 404 -> HttpOutcome.Miss("NotFound")
            response.statusCode == 429 -> HttpOutcome.Miss(
                reason = "RateLimited",
                retryAfterMs = netEaseParseRetryAfterMs(response.headers)
            )
            response.statusCode !in 200..299 ->
                HttpOutcome.Failed("HTTP ${response.statusCode}")
            netEaseExceedsUtf8Limit(response.body, MAX_RESPONSE_BYTES) ->
                HttpOutcome.Failed("ResponseTooLarge")
            else -> HttpOutcome.Body(response.body)
        }
    }

    private fun parseSearchCandidates(body: String): CandidateParseResult {
        val root = try {
            JSONObject(body)
        } catch (_: JSONException) {
            return CandidateParseResult.Failed("MalformedJson")
        }

        jsonCodeError(root, "Search")?.let {
            return CandidateParseResult.Failed(it)
        }

        val resultValue = root.opt("result")
        if (resultValue == null || resultValue == JSONObject.NULL) {
            return CandidateParseResult.Empty
        }
        if (resultValue !is JSONObject) {
            return CandidateParseResult.Failed("MalformedSearchResponse")
        }

        val songsValue = resultValue.opt("songs")
        if (songsValue == null || songsValue == JSONObject.NULL) {
            return CandidateParseResult.Empty
        }
        if (songsValue !is JSONArray) {
            return CandidateParseResult.Failed("MalformedSearchResponse")
        }
        if (songsValue.length() == 0) {
            return CandidateParseResult.Empty
        }

        val limit = min(songsValue.length(), MAX_CANDIDATE_SCAN)
        val candidates = ArrayList<SongCandidate>(limit)

        for (index in 0 until limit) {
            val songObject = songsValue.opt(index) as? JSONObject ?: continue
            parseSongCandidate(songObject)?.let(candidates::add)
        }

        return if (candidates.isEmpty()) {
            CandidateParseResult.Empty
        } else {
            CandidateParseResult.Success(candidates)
        }
    }

    private fun parseSongCandidate(obj: JSONObject): SongCandidate? {
        val title = obj.opt("name") as? String ?: return null
        if (title.isBlank()) return null

        val artistsValue = obj.opt("artists")
        if (artistsValue !is JSONArray) return null

        val artistNames = ArrayList<String>(artistsValue.length())
        for (index in 0 until artistsValue.length()) {
            val artistObject = artistsValue.opt(index) as? JSONObject ?: continue
            val artistName = artistObject.opt("name") as? String ?: continue
            if (artistName.isNotBlank()) {
                artistNames.add(artistName)
            }
        }
        if (artistNames.isEmpty()) return null

        val songId = jsonLong(obj, "id") ?: return null
        if (songId <= 0L) return null

        val duration = jsonLong(obj, "duration")?.takeIf { it > 0L }
        return SongCandidate(
            id = songId,
            title = title,
            artistNames = artistNames,
            durationMs = duration
        )
    }

    private fun selectCandidate(
        track: LyricsTrack,
        candidates: List<SongCandidate>
    ): SongCandidate? {
        val trackTitle = normalizeIdentity(track.title)
        val trackArtist = normalizeIdentity(track.artist)
        if (trackTitle.isBlank() || trackArtist.isBlank()) return null

        val trackDurationRaw: Long? = track.durationMs
        val trackDuration = trackDurationRaw?.takeIf { it > 0L }

        var bestCandidate: SongCandidate? = null
        var bestScore = Double.NEGATIVE_INFINITY
        var bestDurationDelta = Long.MAX_VALUE

        val scanLimit = min(candidates.size, MAX_CANDIDATE_SCAN)
        for (index in 0 until scanLimit) {
            val candidate = candidates[index]

            val candidateTitle = normalizeIdentity(candidate.title)
            if (candidateTitle.isBlank()) continue

            val titleScore = netEaseStrictIdentityScore(
                trackTitle,
                candidateTitle
            ) ?: continue

            val normalizedArtistNames = candidate.artistNames
                .map(::normalizeIdentity)
                .filter { it.isNotBlank() }
            if (normalizedArtistNames.isEmpty()) continue

            val artistScore = bestArtistIdentityScore(
                trackArtist = trackArtist,
                rawArtistNames = candidate.artistNames,
                normalizedArtistNames = normalizedArtistNames
            ) ?: continue

            val candidateDuration = candidate.durationMs?.takeIf { it > 0L }
            val durationDelta: Long

            if (trackDuration != null && candidateDuration != null) {
                val delta = positiveDurationDelta(trackDuration, candidateDuration)
                if (delta > MAX_DURATION_DELTA_MS) continue
                durationDelta = delta
            } else {
                durationDelta = Long.MAX_VALUE
            }

            val identityScore =
                titleScore * TITLE_SCORE_WEIGHT +
                    artistScore * ARTIST_SCORE_WEIGHT

            val isBetter = bestCandidate == null ||
                identityScore > bestScore + SCORE_EPSILON ||
                (
                    abs(identityScore - bestScore) <= SCORE_EPSILON &&
                        durationDelta < bestDurationDelta
                    )

            if (isBetter) {
                bestCandidate = candidate
                bestScore = identityScore
                bestDurationDelta = durationDelta
            }
        }

        return bestCandidate
    }

    private fun bestArtistIdentityScore(
        trackArtist: String,
        rawArtistNames: List<String>,
        normalizedArtistNames: List<String>
    ): Double? {
        if (trackArtist.isBlank() || normalizedArtistNames.isEmpty()) {
            return null
        }

        val comparisonValues = ArrayList<String>(
            normalizedArtistNames.size + 2
        )
        comparisonValues.addAll(normalizedArtistNames)

        val joinedRawNormalized = normalizeIdentity(
            rawArtistNames.joinToString(" ")
        )
        if (joinedRawNormalized.isNotBlank()) {
            comparisonValues.add(joinedRawNormalized)
        }

        val joinedNormalized = normalizeIdentity(
            normalizedArtistNames.joinToString(" ")
        )
        if (joinedNormalized.isNotBlank()) {
            comparisonValues.add(joinedNormalized)
        }

        var best: Double? = null
        for (artistValue in comparisonValues) {
            val score = netEaseStrictIdentityScore(
                trackArtist,
                artistValue
            ) ?: continue

            val currentBest = best
            if (currentBest == null || score > currentBest) {
                best = score
            }
        }
        return best
    }

    private fun parseLyricsResponse(
        body: String,
        durationMs: Long?
    ): FetchResult {
        val root = try {
            JSONObject(body)
        } catch (_: JSONException) {
            return FetchResult.Failed(id, "MalformedJson")
        }

        jsonCodeError(root, "Lyrics")?.let {
            return FetchResult.Failed(id, it)
        }

        val lrcValue = root.opt("lrc")
        if (lrcValue == null || lrcValue == JSONObject.NULL) {
            return FetchResult.Miss(id)
        }
        if (lrcValue !is JSONObject) {
            return FetchResult.Failed(id, "MalformedLyricsResponse")
        }

        val lyricValue = lrcValue.opt("lyric")
        if (lyricValue == null || lyricValue == JSONObject.NULL) {
            return FetchResult.Miss(id)
        }
        if (lyricValue !is String) {
            return FetchResult.Failed(id, "MalformedLyricsResponse")
        }

        val lyricText = lyricValue
        if (lyricText.isBlank()) {
            return FetchResult.Miss(id)
        }

        val parsed = try {
            LrcParser.parse(lyricText)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return FetchResult.Failed(id, "MalformedLrc")
        }

        if (netEaseLooksLikeTimedLrc(lyricText)) {
            return when (parsed) {
                is ParseResult.Success -> FetchResult.Found(
                    providerId = id,
                    lyrics = parsed.lyrics,
                    durationMs = durationMs
                )
                else -> FetchResult.Failed(id, "MalformedLrc")
            }
        }

        val plainText = netEaseValidPlainLyricTextOrNull(lyricText)
            ?: return FetchResult.Miss(id)

        return FetchResult.Found(
            providerId = id,
            lyrics = Lyrics(plainText = plainText),
            durationMs = durationMs
        )
    }

    private fun normalizeIdentity(value: String): String {
        return LyricsTrack.normalizeMusicIdentity(value).orEmpty()
    }

    private fun jsonLong(obj: JSONObject, key: String): Long? {
        val value = obj.opt(key)
        if (value == null || value == JSONObject.NULL) return null

        return when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }
    }

    private fun jsonCodeError(root: JSONObject, apiName: String): String? {
        val value = root.opt("code")
        if (value == null || value == JSONObject.NULL) return null

        val code = when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        } ?: return "MalformedJson"

        return if (code == 200) null else "${apiName}Error:$code"
    }
}

internal fun netEaseStrictIdentityScore(
    left: String,
    right: String
): Double? {
    if (left.isBlank() || right.isBlank()) return null
    if (left == right) return 1.0

    val similarity = netEaseBoundedLevenshteinRatio(
        left,
        right,
        MIN_IDENTITY_SIMILARITY
    )
    if (similarity != null) return similarity

    if (
        left.length >= SUBSTRING_MIN_LENGTH &&
        right.length >= SUBSTRING_MIN_LENGTH &&
        (left.contains(right) || right.contains(left))
    ) {
        return MIN_IDENTITY_SIMILARITY
    }

    return null
}

internal fun netEaseBoundedLevenshteinRatio(
    left: String,
    right: String,
    minRatio: Double = MIN_IDENTITY_SIMILARITY
): Double? {
    if (left.isEmpty() || right.isEmpty()) {
        return if (left == right) 1.0 else null
    }
    if (left == right) return 1.0

    val maxLength = max(left.length, right.length)
    val minLength = min(left.length, right.length)
    val maxDistance = floor(
        maxLength.toDouble() * (1.0 - minRatio) + 1e-9
    ).toInt()

    if (maxLength - minLength > maxDistance) return null

    val rowString = if (left.length >= right.length) left else right
    val columnString = if (left.length >= right.length) right else left
    val rows = rowString.length
    val columns = columnString.length

    val estimatedCells =
        rows.toLong() * (2L * maxDistance.toLong() + 1L)
    if (estimatedCells > MAX_LEVENSHTEIN_CELLS) return null

    val infinity = maxDistance + 1
    var previous = IntArray(columns + 1) {
        if (it <= maxDistance) it else infinity
    }
    var current = IntArray(columns + 1) { infinity }

    for (row in 1..rows) {
        current[0] = if (row <= maxDistance) row else infinity

        val fromColumn = max(1, row - maxDistance)
        val toColumn = min(columns, row + maxDistance)

        if (fromColumn > 1) {
            current[fromColumn - 1] = infinity
        }

        for (column in fromColumn..toColumn) {
            val substitutionCost =
                if (rowString[row - 1] == columnString[column - 1]) 0 else 1

            val deletion = previous[column] + 1
            val insertion = current[column - 1] + 1
            val substitution = previous[column - 1] + substitutionCost

            var value = minOf(deletion, insertion, substitution)
            if (value > maxDistance) {
                value = infinity
            }
            current[column] = value
        }

        if (toColumn < columns) {
            current[toColumn + 1] = infinity
        }

        val swap = previous
        previous = current
        current = swap
    }

    val distance = previous[columns]
    if (distance > maxDistance) return null

    val ratio = 1.0 - distance.toDouble() / maxLength.toDouble()
    return if (ratio + 1e-12 >= minRatio) ratio else null
}

internal fun netEaseParseRetryAfterMs(
    headers: Map<String, String>,
    nowMs: Long = System.currentTimeMillis()
): Long? {
    val rawValue = headers.entries
        .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
        ?.value
        ?.trim()
        ?: return null

    if (rawValue.isEmpty()) return null

    rawValue.toLongOrNull()?.let { seconds ->
        if (seconds < 0L) return null
        val cappedSeconds = seconds.coerceAtMost(Long.MAX_VALUE / 1_000L)
        return cappedSeconds * 1_000L
    }

    return parseRfc1123RetryAfterDate(rawValue, nowMs)
}

private fun parseRfc1123RetryAfterDate(
    value: String,
    nowMs: Long
): Long? {
    val formatter = SimpleDateFormat(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        Locale.US
    )
    formatter.isLenient = false
    formatter.timeZone = TimeZone.getTimeZone("GMT")

    val position = ParsePosition(0)
    val date = formatter.parse(value, position) ?: return null
    if (position.index != value.length) return null

    return (date.time - nowMs).coerceAtLeast(0L)
}

internal fun netEaseExceedsUtf8Limit(
    text: String,
    maxBytes: Int
): Boolean {
    if (maxBytes < 0) return true
    if (text.length > maxBytes) return true

    var totalBytes = 0
    var index = 0

    while (index < text.length) {
        val first = text[index]
        val hasSurrogatePair =
            Character.isHighSurrogate(first) &&
                index + 1 < text.length &&
                Character.isLowSurrogate(text[index + 1])

        val codePoint: Int
        val step: Int

        if (hasSurrogatePair) {
            codePoint = Character.toCodePoint(first, text[index + 1])
            step = 2
        } else {
            codePoint = first.code
            step = 1
        }

        totalBytes += when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }

        if (totalBytes > maxBytes) return true
        index += step
    }

    return false
}

internal fun netEaseLooksLikeTimedLrc(text: String): Boolean {
    return TIMED_LRC_HINT.containsMatchIn(text)
}

internal fun netEaseValidPlainLyricTextOrNull(text: String): String? {
    if (text.isBlank() || netEaseLooksLikeTimedLrc(text)) return null

    var hasLyricContent = false
    for (line in text.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) continue
        if (LRC_METADATA_LINE.matches(trimmed)) continue
        hasLyricContent = true
        break
    }

    return if (hasLyricContent) text.trim() else null
}

private fun positiveDurationDelta(first: Long, second: Long): Long {
    return if (first >= second) first - second else second - first
}