package jp.co.kosku.dynamicisland.lyrics.provider

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import jp.co.kosku.dynamicisland.lyrics.parser.ParserLimits
import jp.co.kosku.dynamicisland.lyrics.parser.ParserSupport
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * LyricsPlus lyrics: line- or word-timed JSON from a community index.
 * Syllable data is only trusted when every syllable is timed inside its line
 * and the syllables spell out the line text.
 */
class LyricsPlusProvider(
    private val httpClient: LyricsHttpClient,
    override val priority: Int = 1,
    private val endpoint: String = DEFAULT_ENDPOINT
) : LyricsProvider {

    override val id: String = ID

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        if (track.title.isBlank() || track.artist.isBlank()) return FetchResult.Miss(id, "EmptyMetadata")
        val parameters = buildList {
            add("title" to track.title.trim())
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
        return try {
            parsePayload(JSONObject(response.body))
        } catch (_: Exception) {
            FetchResult.Failed(id, "MalformedJson")
        }
    }

    internal fun parsePayload(root: JSONObject): FetchResult {
        val sourceLines = root.optJSONArray("lyrics")
            ?: return FetchResult.Miss(id, "NoLyrics")
        if (sourceLines.length() == 0) return FetchResult.Miss(id, "NoLyrics")
        if (sourceLines.length() > ParserLimits.MAX_LINES) return FetchResult.Failed(id, "TooManyLines")

        val type = root.optString("type")
        val isTimed = type.equals("Word", ignoreCase = true) || type.equals("Line", ignoreCase = true)
        val synced = ArrayList<SyncedLine>()
        val plainLines = ArrayList<String>(sourceLines.length())
        var wordCount = 0

        for (index in 0 until sourceLines.length()) {
            val source = sourceLines.optJSONObject(index) ?: continue
            val text = jsonText(source, "text")
            plainLines += text
            val syllables = source.optJSONArray("syllabus")
            wordCount += syllables?.length() ?: 0
            if (wordCount > MAX_WORDS) return FetchResult.Failed(id, "TooManyWords")
            if (!isTimed) continue

            val start = jsonLong(source, "time") ?: continue
            if (start < 0L || start > ParserLimits.MAX_TIME_MS) continue
            val end = lineEnd(start, jsonLong(source, "duration"))
            val words = if (type.equals("Word", ignoreCase = true)) {
                lineWords(syllables, start, text)
            } else {
                emptyList()
            }
            if (words.isEmpty()) {
                synced += SyncedLine(startMs = start, endMs = maxOf(start, end), text = text)
                continue
            }
            if (hasBackground(syllables, words.size)) {
                val lead = trimWords(words.filterIndexed { wordIndex, _ ->
                    !jsonBoolean(syllables?.optJSONObject(wordIndex) ?: JSONObject(), "isBackground")
                })
                val background = trimWords(words.filterIndexed { wordIndex, _ ->
                    jsonBoolean(syllables?.optJSONObject(wordIndex) ?: JSONObject(), "isBackground")
                })
                if (lead.isNotEmpty()) {
                    synced += splitLine(lead, isBackground = false)
                }
                if (background.isNotEmpty()) {
                    synced += splitLine(background, isBackground = true)
                }
            } else {
                synced += SyncedLine(
                    startMs = start,
                    endMs = maxOf(start, end),
                    text = text,
                    words = words
                )
            }
        }

        if (synced.isNotEmpty()) {
            synced.sortBy { it.startMs }
            fillMissingEnds(synced)
            return FetchResult.Found(
                providerId = id,
                lyrics = Lyrics(
                    syncedLines = synced,
                    plainText = plainLines.joinToString("\n").takeIf { it.isNotBlank() }
                ),
                durationMs = metadataDuration(root)
            )
        }

        val plainText = plainLines.joinToString("\n").takeIf { it.isNotBlank() }
            ?: return FetchResult.Miss(id, "NoLyrics")
        return FetchResult.Found(
            providerId = id,
            lyrics = Lyrics(plainText = plainText),
            durationMs = metadataDuration(root)
        )
    }

    private fun lineWords(
        syllables: JSONArray?,
        lineStart: Long,
        lineText: String
    ): List<WordSegment> {
        if (syllables == null || syllables.length() == 0 || lineText.isEmpty()) return emptyList()
        val words = ArrayList<WordSegment>(syllables.length())
        for (index in 0 until syllables.length()) {
            val syllable = syllables.optJSONObject(index) ?: return emptyList()
            val start = jsonLong(syllable, "time") ?: return emptyList()
            if (start < lineStart || start > ParserLimits.MAX_TIME_MS) return emptyList()
            val end = lineEnd(start, jsonLong(syllable, "duration"))
            words += WordSegment(
                startMs = start,
                endMs = maxOf(start, end),
                text = jsonText(syllable, "text")
            )
        }
        if (words.joinToString("") { it.text } != lineText) return emptyList()
        return words
    }

    private fun lineEnd(start: Long, durationMs: Long?): Long {
        val duration = (durationMs ?: 0L).coerceIn(0L, ParserLimits.MAX_TIME_MS)
        return (start + duration).coerceAtMost(ParserLimits.MAX_TIME_MS)
    }

    private fun hasBackground(syllables: JSONArray?, wordCount: Int): Boolean {
        if (syllables == null) return false
        for (index in 0 until minOf(syllables.length(), wordCount)) {
            val syllable = syllables.optJSONObject(index) ?: continue
            if (jsonBoolean(syllable, "isBackground")) return true
        }
        return false
    }

    private fun splitLine(words: List<WordSegment>, isBackground: Boolean): SyncedLine {
        val start = words.minOf { it.startMs }
        val end = words.maxOf { it.endMs }
        return SyncedLine(
            startMs = start,
            endMs = maxOf(start, end),
            text = words.joinToString("") { it.text },
            words = words,
            isBackground = isBackground
        )
    }

    private fun trimWords(words: List<WordSegment>): List<WordSegment> {
        if (words.isEmpty()) return words
        val result = ArrayList(words)
        while (result.isNotEmpty()) {
            val trimmed = result.first().text.trimStart()
            if (trimmed.isEmpty()) {
                result.removeAt(0)
                continue
            }
            result[0] = result[0].copy(text = trimmed)
            break
        }
        while (result.isNotEmpty()) {
            val trimmed = result.last().text.trimEnd()
            if (trimmed.isEmpty()) {
                result.removeAt(result.size - 1)
                continue
            }
            result[result.size - 1] = result[result.size - 1].copy(text = trimmed)
            break
        }
        return result
    }

    private fun fillMissingEnds(lines: MutableList<SyncedLine>) {
        for (index in lines.indices) {
            val line = lines[index]
            if (line.endMs > line.startMs) continue
            val nextStart = lines.getOrNull(index + 1)?.startMs?.takeIf { it > line.startMs }
            val end = nextStart ?: (line.startMs + 4_000L).coerceAtMost(ParserLimits.MAX_TIME_MS)
            lines[index] = line.copy(endMs = end)
        }
    }

    private fun metadataDuration(root: JSONObject): Long? {
        val metadata = root.optJSONObject("metadata") ?: return null
        when (val total = metadata.opt("totalDuration")) {
            is Number -> total.toLong().takeIf { it > 0L && it <= ParserLimits.MAX_TIME_MS }?.let { return it }
            is String -> ParserSupport.parseClock(total)?.let { return it }
        }
        // Some responses omit totalDuration and describe the length with songParts instead.
        val parts = metadata.optJSONArray("songParts") ?: return null
        var endMs = 0L
        for (index in 0 until parts.length()) {
            val part = parts.optJSONObject(index) ?: continue
            val time = (jsonLong(part, "time") ?: 0L).coerceAtLeast(0L)
            val duration = (jsonLong(part, "duration") ?: 0L).coerceAtLeast(0L)
            endMs = maxOf(endMs, (time + duration).coerceAtMost(ParserLimits.MAX_TIME_MS))
        }
        return endMs.takeIf { it > 0L }
    }

    private fun jsonText(source: JSONObject, key: String): String {
        val value = source.opt(key) ?: return ""
        if (value == JSONObject.NULL) return ""
        return value as? String ?: value.toString()
    }

    private companion object {
        const val ID = "lyricsplus"
        const val DEFAULT_ENDPOINT = "https://lyricsplus.binimum.org/v2/lyrics/get"
        const val MAX_WORDS = 100_000
    }
}
