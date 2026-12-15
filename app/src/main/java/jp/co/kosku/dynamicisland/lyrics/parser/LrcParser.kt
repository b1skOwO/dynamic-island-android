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
    private val lengthRegex = Regex("""^\[length:\s*(\d{1,4}):(\d{1,2})(?:[.:](\d{1,3}))?\s*]$""", RegexOption.IGNORE_CASE)
    private val metaRegex = Regex("""^\[(ti|ar|al|by|length|re|ve):.*]$""", RegexOption.IGNORE_CASE)

    private data class RawLine(
        val startMs: Long,
        val text: String,
        val words: List<WordSegment>
    )

    fun parse(input: String): ParseResult {
        if (input.isBlank()) return ParseResult.Error("EmptyInput")
        var offset = 0L
        var lengthMs = 0L
        val raw = mutableListOf<RawLine>()
        val plain = StringBuilder()
        var lineCount = 0

        for (original in input.lineSequence()) {
            val line = original.trim()
            if (line.isEmpty()) continue
            lineCount++
            if (lineCount > ParserLimits.MAX_LINES) return ParseResult.Error("TooManyLines")

            val offsetMatch = offsetRegex.matchEntire(line)
            if (offsetMatch != null) {
                offset = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }
            val lengthMatch = lengthRegex.matchEntire(line)
            if (lengthMatch != null) {
                lengthMs = ParserSupport.parseLrcTimestamp(
                    fractionRaw = lengthMatch.groupValues[3].ifEmpty { null },
                    minutesRaw = lengthMatch.groupValues[1],
                    secondsRaw = lengthMatch.groupValues[2]
                ) ?: 0L
                continue
            }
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

            val firstStamp = stamps.first()
            val firstBase = ParserSupport.parseLrcTimestamp(
                firstStamp.groupValues[3],
                firstStamp.groupValues[1],
                firstStamp.groupValues[2]
            ) ?: return ParseResult.Error("InvalidTimestamp:${firstStamp.value}")
            for (stamp in stamps) {
                val base = ParserSupport.parseLrcTimestamp(
                    stamp.groupValues[3],
                    stamp.groupValues[1],
                    stamp.groupValues[2]
                ) ?: return ParseResult.Error("InvalidTimestamp:${stamp.value}")
                // Enhanced word tags are relative to the first line stamp. If the
                // same line is repeated with several line stamps, move its words
                // to each occurrence before the file-wide [offset:] is applied.
                val relativeShift = base - firstBase
                val occurrenceWords = if (words.isEmpty()) emptyList() else {
                    words.map {
                        it.copy(
                            startMs = (it.startMs + relativeShift).coerceAtLeast(0),
                            endMs = (it.endMs + relativeShift).coerceAtLeast(0)
                        )
                    }
                }
                raw += RawLine(base, text, occurrenceWords)
                if (raw.size > ParserLimits.MAX_LINES) return ParseResult.Error("TooManyLines")
            }
        }

        // [offset:] applies to every line, not only lines that appear after the tag.
        // Resolve timestamps once the whole file (and therefore the final offset) is known.
        val shifted = ArrayList<RawLine>(raw.size)
        for (item in raw) {
            val target = item.startMs - offset
            if (target < 0) continue
            if (target > ParserLimits.MAX_TIME_MS) return ParseResult.Error("TimestampTooLarge")
            val words = if (item.words.isEmpty()) emptyList() else {
                val shift = target - item.startMs
                item.words.map {
                    it.copy(
                        startMs = (it.startMs + shift).coerceAtLeast(0),
                        endMs = (it.endMs + shift).coerceAtLeast(0)
                    )
                }
            }
            shifted += RawLine(target, item.text, words)
        }

        if (shifted.isEmpty()) {
            val plainText = plain.toString().trim()
            if (plainText.isEmpty()) return ParseResult.Error("NoLyrics")
            return ParseResult.Success(
                Lyrics(
                    syncedLines = emptyList(),
                    plainText = plainText,
                    offsetMs = offset,
                    trackDurationMs = lengthMs
                )
            )
        }

        shifted.sortBy { it.startMs }
        val lines = ArrayList<SyncedLine>(shifted.size)
        for ((index, item) in shifted.withIndex()) {
            val next = shifted.getOrNull(index + 1)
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
        return ParseResult.Success(
            Lyrics(
                syncedLines = lines,
                plainText = plainText,
                offsetMs = offset,
                trackDurationMs = lengthMs
            )
        )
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
