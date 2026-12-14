package jp.co.kosku.dynamicisland.lyrics.parser

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment

/**
 * LRC parser: line stamps, several stamps per line, `[offset:]`, enhanced
 * word tags (`<mm:ss.xx>`) and plain (unsynced) lyrics.
 *
 * Word segments are trimmed (so "Hello " at the end of a tag becomes "Hello")
 * while the line text removes the tags but keeps the original spacing.
 */
object LrcParser {

    private val stampRegex = Regex("""\[(\d{1,4}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val wordRegex = Regex("""<(\d{1,4}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val offsetRegex = Regex("""^\[offset:\s*([+-]?\d+)\s*]$""", RegexOption.IGNORE_CASE)
    private val metaRegex = Regex("""^\[(ti|ar|al|by|length|re|ve):.*]$""", RegexOption.IGNORE_CASE)

    private data class RawLine(
        val startMs: Long,
        val text: String,
        val words: List<WordSegment>
    )

    fun parse(input: String): ParseResult {
        if (input.isBlank()) return ParseResult.Error("EmptyInput")
        var offset = 0L
        val raw = mutableListOf<RawLine>()
        val plain = StringBuilder()
        var lineCount = 0

        for (original in input.lineSequence()) {
            val line = original.trim()
            if (line.isEmpty()) continue
            lineCount++
            if (lineCount > ParserLimits.MAX_LINES) return ParseResult.Error("TooManyLines")

            offsetRegex.matchEntire(line)?.let { match ->
                offset = match.groupValues[1].toLongOrNull() ?: 0L
                return@let
            }
            if (offsetRegex.matches(line)) continue
            if (metaRegex.matches(line)) continue

            val stamps = stampRegex.findAll(line).toList()
            if (stamps.isEmpty()) {
                if (plain.isNotEmpty()) plain.append('\n')
                plain.append(line)
                continue
            }
            val firstEnd = stamps.first().range.last + 1
            val residue = line.substring(firstEnd)
            val words = parseWords(residue)
            // Remove any remaining line stamps and word tags, keep spacing.
            val text = wordRegex.replace(stampRegex.replace(residue, ""), "").trim()

            for (stamp in stamps) {
                val base = ParserSupport.parseLrcTimestamp(
                    stamp.groupValues[3],
                    stamp.groupValues[1],
                    stamp.groupValues[2]
                ) ?: return ParseResult.Error("InvalidTimestamp:${stamp.value}")
                val target = base - offset
                if (target < 0) continue
                if (target > ParserLimits.MAX_TIME_MS) return ParseResult.Error("TimestampTooLarge")
                val shiftedWords = if (words.isEmpty()) emptyList() else {
                    val shift = target - base
                    words.map {
                        it.copy(
                            startMs = (it.startMs + shift).coerceAtLeast(0),
                            endMs = (it.endMs + shift).coerceAtLeast(0)
                        )
                    }
                }
                raw += RawLine(target, text, shiftedWords)
                if (raw.size > ParserLimits.MAX_LINES) return ParseResult.Error("TooManyLines")
            }
        }

        if (raw.isEmpty()) {
            val plainText = plain.toString().trim()
            if (plainText.isEmpty()) return ParseResult.Error("NoLyrics")
            return ParseResult.Success(
                Lyrics(syncedLines = emptyList(), plainText = plainText, offsetMs = offset)
            )
        }

        raw.sortBy { it.startMs }
        val lines = ArrayList<SyncedLine>(raw.size)
        for ((index, item) in raw.withIndex()) {
            val next = raw.getOrNull(index + 1)
            val wordEnd = item.words.maxOfOrNull { it.endMs } ?: item.startMs
            val end = when {
                next != null && next.startMs > item.startMs -> next.startMs
                wordEnd > item.startMs -> wordEnd
                else -> (item.startMs + 4000L).coerceAtMost(ParserLimits.MAX_TIME_MS)
            }
            lines += SyncedLine(
                startMs = item.startMs,
                endMs = end,
                text = item.text,
                words = item.words
            )
        }
        val plainText = plain.toString().trim().ifEmpty { null }
        return ParseResult.Success(Lyrics(syncedLines = lines, plainText = plainText, offsetMs = offset))
    }

    private fun parseWords(source: String): List<WordSegment> {
        val matches = wordRegex.findAll(source).toList()
        if (matches.isEmpty()) return emptyList()
        val result = mutableListOf<WordSegment>()
        for ((i, match) in matches.withIndex()) {
            val start = ParserSupport.parseLrcTimestamp(
                match.groupValues[3],
                match.groupValues[1],
                match.groupValues[2]
            ) ?: continue
            val textEnd = matches.getOrNull(i + 1)?.range?.first ?: source.length
            val text = source.substring(match.range.last + 1, textEnd).trim()
            if (text.isEmpty()) continue
            val explicitEnd = matches.getOrNull(i + 1)?.let {
                ParserSupport.parseLrcTimestamp(it.groupValues[3], it.groupValues[1], it.groupValues[2])
            }
            val end = explicitEnd ?: (start + 600L)
            result += WordSegment(startMs = start, endMs = maxOf(end, start), text = text)
        }
        return result
    }
}
