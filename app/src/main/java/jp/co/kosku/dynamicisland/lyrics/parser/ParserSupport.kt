package jp.co.kosku.dynamicisland.lyrics.parser

import java.util.Locale

/** Hard safety limits shared by every parser. */
object ParserLimits {
    const val MAX_LINES = 2000
    const val MAX_TIME_MS = 86_400_000L
    const val MAX_XML_DEPTH = 32
    const val MAX_DECOMPRESSED_BYTES = 2 * 1024 * 1024
}

internal object ParserSupport {

    private val tagPatterns = listOf(
        // [mm:ss.xx] / [mm:ss:xx] / [m:ss]
        Regex("""\[(\d{1,4}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    )

    /** Parses an LRC style [mm:ss.xxx] timestamp, returning null when malformed. */
    fun parseLrcTimestamp(fractionRaw: String?, minutesRaw: String, secondsRaw: String): Long? {
        val minutes = minutesRaw.toLongOrNull() ?: return null
        val seconds = secondsRaw.toLongOrNull() ?: return null
        if (seconds > 59) return null
        val fraction = when {
            fractionRaw.isNullOrEmpty() -> 0L
            fractionRaw.length == 1 -> fractionRaw.toLong() * 100L
            fractionRaw.length == 2 -> fractionRaw.toLong() * 10L
            else -> fractionRaw.take(3).toLong()
        }
        val ms = minutes * 60_000L + seconds * 1_000L + fraction
        return ms.takeIf { it in 0..ParserLimits.MAX_TIME_MS }
    }

    /**
     * Parses TTML clock / offset-time values:
     *  - `hh:mm:ss.mmm`, `mm:ss.mmm`
     *  - bare offset seconds such as `12.5`, `12.5s`, `0.250`
     *  - bare milliseconds such as `12500ms`
     * Returns null when malformed or outside 0..24h.
     */
    fun parseClock(value: String?): Long? {
        if (value == null) return null
        var raw = value.trim()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase(Locale.ROOT)
        if (lower.endsWith("ms")) {
            val ms = raw.substring(0, raw.length - 2).trim().toLongOrNull() ?: return null
            return ms.takeIf { it in 0..ParserLimits.MAX_TIME_MS }
        }
        if (lower.endsWith("s")) {
            raw = raw.substring(0, raw.length - 1).trim()
            if (raw.isEmpty()) return null
        }
        val parts = raw.split(':')
        if (parts.isEmpty() || parts.size > 3) return null
        return try {
            var ms = 0L
            if (parts.size == 3) {
                ms += parts[0].toLong() * 3_600_000L
            }
            if (parts.size >= 2) {
                ms += parts[parts.size - 2].toLong() * 60_000L
            }
            val secondsMs = parseSecondsFraction(parts.last()) ?: return null
            ms += secondsMs
            ms.takeIf { it in 0..ParserLimits.MAX_TIME_MS }
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun parseSecondsFraction(sec: String): Long? {
        if (sec.isEmpty()) return null
        val dot = sec.indexOf('.')
        val whole = if (dot >= 0) sec.substring(0, dot) else sec
        val frac = if (dot >= 0) sec.substring(dot + 1) else ""
        val wholeValue = if (whole.isEmpty()) 0L else whole.toLongOrNull() ?: return null
        val fractionValue = when (frac.length) {
            0 -> 0L
            1 -> frac.toLongOrNull()?.times(100L) ?: return null
            2 -> frac.toLongOrNull()?.times(10L) ?: return null
            else -> frac.take(3).toLongOrNull() ?: return null
        }
        return wholeValue * 1_000L + fractionValue
    }

    fun findAllTimestamps(line: String): List<MatchResult> =
        tagPatterns.flatMap { it.findAll(line).toList() }

    fun normalizeForCompare(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), "")
}
