package jp.co.kosku.dynamicisland.lyrics.parser

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * KRC parser.
 *
 * Layout: 4 byte ASCII header ("krc1"), body XOR-encrypted with a fixed 16 byte
 * key, zlib deflated, UTF-8 text of the form
 * `[lineStart,lineDuration]<wordOffset,wordDuration,0>word...`.
 * Malformed input yields [ParseResult.Error]; nothing is thrown.
 */
object KrcParser {

    private val MAGIC = byteArrayOf(0x6B, 0x72, 0x63, 0x31) // "krc1"

    private val KEY = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71,
        81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105
    )

    private val lineRegex = Regex("""^\[(\d{1,9}),(\d{1,9})](.*)$""")
    private val wordRegex = Regex("""<(\d{1,9}),(\d{1,9}),(\d{1,9})>([^<]*)""")

    fun parse(bytes: ByteArray): ParseResult {
        if (bytes.size <= MAGIC.size) return ParseResult.Error("InvalidHeader")
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return ParseResult.Error("InvalidHeader")
        }
        val decrypted = ByteArray(bytes.size - MAGIC.size)
        for (i in decrypted.indices) {
            decrypted[i] = (bytes[i + MAGIC.size].toInt() xor KEY[i % KEY.size].toInt()).toByte()
        }
        val inflated = inflate(decrypted) ?: return ParseResult.Error("InflateFailed")
        val text = try {
            inflated.toString(Charsets.UTF_8)
        } catch (e: Exception) {
            return ParseResult.Error("InvalidEncoding")
        }
        return parseText(text)
    }

    private fun parseText(text: String): ParseResult {
        if (text.isBlank()) return ParseResult.Error("EmptyInput")
        val lines = mutableListOf<SyncedLine>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[") && !lineRegex.matches(line)) continue // metadata like [id:..]
            val match = lineRegex.matchEntire(line) ?: continue
            val start = match.groupValues[1].toLongOrNull() ?: return ParseResult.Error("InvalidTimestamp")
            val duration = match.groupValues[2].toLongOrNull() ?: return ParseResult.Error("InvalidTimestamp")
            if (start > ParserLimits.MAX_TIME_MS || start + duration > ParserLimits.MAX_TIME_MS) {
                return ParseResult.Error("TimestampTooLarge")
            }
            val body = match.groupValues[3]
            val words = mutableListOf<WordSegment>()
            var plainText = StringBuilder()
            for (wordMatch in wordRegex.findAll(body)) {
                val offset = wordMatch.groupValues[1].toLongOrNull() ?: continue
                val wordDuration = wordMatch.groupValues[2].toLongOrNull() ?: 0L
                val wordText = wordMatch.groupValues[4]
                val wordStart = start + offset
                if (wordStart > ParserLimits.MAX_TIME_MS) return ParseResult.Error("TimestampTooLarge")
                words += WordSegment(
                    startMs = wordStart,
                    endMs = (wordStart + wordDuration).coerceAtMost(ParserLimits.MAX_TIME_MS),
                    text = wordText
                )
                plainText.append(wordText)
            }
            if (words.isEmpty()) {
                plainText = StringBuilder(wordRegex.replace(body, ""))
            }
            lines += SyncedLine(
                startMs = start,
                endMs = (start + duration).coerceAtMost(ParserLimits.MAX_TIME_MS),
                text = plainText.toString().trim(),
                words = words
            )
            if (lines.size > ParserLimits.MAX_LINES) return ParseResult.Error("TooManyLines")
        }
        if (lines.isEmpty()) return ParseResult.Error("NoLyrics")
        lines.sortBy { it.startMs }
        return ParseResult.Success(Lyrics(syncedLines = lines))
    }

    private fun inflate(input: ByteArray): ByteArray? {
        val inflater = Inflater()
        try {
            inflater.setInput(input)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (!inflater.finished()) {
                val read = try {
                    inflater.inflate(buffer)
                } catch (e: DataFormatException) {
                    return null
                }
                if (read == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                    continue
                }
                total += read
                if (total > ParserLimits.MAX_DECOMPRESSED_BYTES) return null
                output.write(buffer, 0, read)
            }
            return if (total == 0) null else output.toByteArray()
        } finally {
            inflater.end()
        }
    }

    /** Test / tooling helper: builds a valid KRC payload from plain text. */
    fun encodeForTesting(plainText: String): ByteArray {
        val deflater = java.util.zip.Deflater()
        deflater.setInput(plainText.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val compressed = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            compressed.write(buffer, 0, n)
        }
        deflater.end()
        val payload = compressed.toByteArray()
        val out = ByteArray(MAGIC.size + payload.size)
        MAGIC.copyInto(out, 0)
        for (i in payload.indices) {
            out[i + MAGIC.size] = (payload[i].toInt() xor KEY[i % KEY.size].toInt()).toByte()
        }
        return out
    }
}
