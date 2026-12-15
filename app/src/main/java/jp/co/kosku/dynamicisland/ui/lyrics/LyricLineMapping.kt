package jp.co.kosku.dynamicisland.ui.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.WordSegment

/** A timed range in the displayed line text. */
internal data class LyricTimedSpan(
    val start: Int,
    val end: Int,
    val startMs: Long,
    val endMs: Long
)

/** The visible line plus the word ranges that can be karaoke-highlighted. */
internal data class LyricLineDisplay(
    val text: String,
    val spans: List<LyricTimedSpan>?
) {
    /**
     * Pieces actually laid out on screen. A piece includes the whitespace before
     * its timed word so the rendered line keeps its original spacing. Lines
     * without word timing still get pieces so the entry animation can stagger.
     */
    fun pieces(): List<LyricPiece> {
        val timed = spans
        if (timed.isNullOrEmpty()) {
            return LyricLineMapper.animationSegments(text).map { range ->
                LyricPiece(text.substring(range.first, range.last + 1))
            }
        }
        val result = ArrayList<LyricPiece>(timed.size)
        var cursor = 0
        for (span in timed) {
            val start = span.start.coerceIn(0, text.length)
            val end = span.end.coerceIn(start, text.length)
            if (end <= cursor) continue
            result += LyricPiece(
                text = text.substring(cursor, end),
                startMs = span.startMs,
                endMs = span.endMs
            )
            cursor = end
        }
        if (cursor < text.length) {
            val trailing = text.substring(cursor)
            if (result.isEmpty()) {
                result += LyricPiece(trailing)
            } else {
                val last = result.removeAt(result.lastIndex)
                result += last.copy(text = last.text + trailing)
            }
        }
        return result
    }
}

/** One rendered slice of a line. Null timings mean timing is not available. */
internal data class LyricPiece(
    val text: String,
    val startMs: Long? = null,
    val endMs: Long? = null
)

/**
 * Maps provider word timings onto the original display text.
 *
 * Some providers (notably Apple TTML) attach timing to syllables and omit
 * whitespace between them. The old exact/token-only mapping dropped the word
 * timing in that case; this mapper also aligns by ignoring whitespace while
 * keeping the original text (spaces included).
 */
internal object LyricLineMapper {

    private val token = Regex("\\S+")

    fun build(text: String, words: List<WordSegment>): LyricLineDisplay {
        if (text.isEmpty() || words.isEmpty()) return LyricLineDisplay(text, null)

        val joined = words.joinToString("") { it.text }
        if (joined == text) {
            val spans = ArrayList<LyricTimedSpan>(words.size)
            var cursor = 0
            for (word in words) {
                val start = cursor
                cursor += word.text.length
                if (word.text.isNotEmpty()) {
                    spans += LyricTimedSpan(start, cursor, word.startMs, word.endMs)
                }
            }
            if (spans.isNotEmpty()) return LyricLineDisplay(text, spans)
        }

        val tokens = token.findAll(text).toList()
        if (tokens.size == words.size) {
            val spans = tokens.mapIndexed { index, match ->
                val word = words[index]
                LyricTimedSpan(match.range.first, match.range.last + 1, word.startMs, word.endMs)
            }
            if (spans.isNotEmpty()) return LyricLineDisplay(text, spans)
        }

        val ignoredWhitespace = spansIgnoringWhitespace(text, words)
        if (!ignoredWhitespace.isNullOrEmpty()) return LyricLineDisplay(text, ignoredWhitespace)
        return LyricLineDisplay(text, null)
    }

    private fun spansIgnoringWhitespace(text: String, words: List<WordSegment>): List<LyricTimedSpan>? {
        val wanted = text.filterNot(::isWhitespace)
        val actual = words.joinToString("") { word -> word.text.filterNot(::isWhitespace) }
        if (wanted.isEmpty() || wanted != actual) return null

        val spans = ArrayList<LyricTimedSpan>(words.size)
        var textIndex = 0
        for (word in words) {
            var first = -1
            var last = -1
            for (character in word.text) {
                if (isWhitespace(character)) continue
                while (textIndex < text.length && isWhitespace(text[textIndex])) textIndex++
                if (textIndex >= text.length || text[textIndex] != character) return null
                if (first < 0) first = textIndex
                last = textIndex
                textIndex++
            }
            if (first >= 0) {
                spans += LyricTimedSpan(first, last + 1, word.startMs, word.endMs)
            }
        }
        return spans.ifEmpty { null }
    }

    /** Splits into Latin words and CJK characters; whitespace leads the next segment. */
    fun animationSegments(text: String): List<IntRange> {
        if (text.isEmpty()) return emptyList()
        val segments = ArrayList<IntRange>()
        var index = 0
        while (index < text.length) {
            val start = index
            while (index < text.length && isWhitespace(text[index])) index++
            if (index == text.length) {
                if (segments.isEmpty()) {
                    segments += 0 until text.length
                } else {
                    segments[segments.lastIndex] = segments.last().first until text.length
                }
                break
            }
            val codePoint = text.codePointAt(index)
            if (isSegmentedPerCharacter(codePoint)) {
                index += Character.charCount(codePoint)
            } else {
                while (index < text.length) {
                    val next = text.codePointAt(index)
                    if (isWhitespace(next) || isSegmentedPerCharacter(next)) break
                    index += Character.charCount(next)
                }
            }
            segments += start until index
        }
        return segments
    }

    private fun isWhitespace(character: Char): Boolean =
        Character.isWhitespace(character) || Character.isSpaceChar(character)

    private fun isWhitespace(codePoint: Int): Boolean =
        Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)

    private fun isSegmentedPerCharacter(codePoint: Int): Boolean =
        codePoint in 0x3000..0x30FF ||
            codePoint in 0x31F0..0x31FF ||
            codePoint in 0x3400..0x4DBF ||
            codePoint in 0x4E00..0x9FFF ||
            codePoint in 0xF900..0xFAFF ||
            codePoint in 0xFF00..0xFFEF
}
