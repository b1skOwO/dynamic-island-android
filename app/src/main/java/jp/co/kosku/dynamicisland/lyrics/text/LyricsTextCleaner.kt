package jp.co.kosku.dynamicisland.lyrics.text

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment

/**
 * Removes provider markup and normalizes a few presentation details before lyrics
 * are ranked, cached or shown. Timing data and word boundaries are preserved.
 */
object LyricsTextCleaner {

    private val markupTag = Regex("""<[A-Za-z/!?][^>]*>""")
    private val entity = Regex("""&(#x[0-9A-Fa-f]{1,8}|#[0-9]{1,8}|[A-Za-z]{2,8});""")
    private val namedEntities = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to "\u00A0"
    )

    fun clean(lyrics: Lyrics): Lyrics {
        if (lyrics.syncedLines.isEmpty() && lyrics.plainText == null) return lyrics
        val lines = lyrics.syncedLines.map { line ->
            line.copy(
                text = cleanLineText(line.text),
                words = cleanWords(line.words)
            )
        }
        return lyrics.copy(
            syncedLines = lines,
            plainText = lyrics.plainText?.let(::cleanLineText)
        )
    }

    fun cleanLineText(text: String): String = cleanInlineText(text).trim()

    fun cleanInlineText(text: String): String {
        if (text.isEmpty()) return text
        var result = markupTag.replace(text, "")
        result = decodeEntities(result)
        result = spaceCommas(result)
        return result
    }

    private fun decodeEntities(text: String): String = entity.replace(text) { match ->
        val body = match.groupValues[1]
        val decoded = when {
            body.startsWith("#x", ignoreCase = true) ->
                codePointText(body.substring(2).toIntOrNull(16))
            body.startsWith("#") -> codePointText(body.substring(1).toIntOrNull())
            else -> namedEntities[body]
        }
        decoded ?: match.value
    }

    private fun codePointText(value: Int?): String? {
        if (value == null || value == 0 || value > 0x10FFFF) return null
        if (value in 0xD800..0xDFFF) return null
        return String(Character.toChars(value))
    }

    private fun spaceCommas(text: String): String {
        val codePoints = text.codePoints().toArray()
        val out = StringBuilder(text.length + 4)
        for (index in codePoints.indices) {
            val value = codePoints[index]
            out.appendCodePoint(value)
            if (!isComma(value) || index + 1 >= codePoints.size) continue
            val next = codePoints[index + 1]
            if (isWhitespace(next) || isPunctuation(next)) continue
            val previous = if (index > 0) codePoints[index - 1] else null
            if (previous != null && Character.isDigit(previous) && Character.isDigit(next)) continue
            out.append(' ')
        }
        return out.toString()
    }

    private fun isComma(value: Int): Boolean = value == ','.code || value == '，'.code

    private fun isWhitespace(value: Int): Boolean =
        Character.isWhitespace(value) || Character.isSpaceChar(value)

    private fun isPunctuation(value: Int): Boolean = when (Character.getType(value)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt() -> true
        else -> false
    }

    /** Kept with the cleaner so callers can test word-boundary preparation independently. */
    internal fun cleanWords(words: List<WordSegment>): List<WordSegment> =
        words.map { it.copy(text = cleanInlineText(it.text)) }
}
