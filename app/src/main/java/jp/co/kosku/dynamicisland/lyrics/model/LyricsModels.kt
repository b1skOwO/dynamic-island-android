package jp.co.kosku.dynamicisland.lyrics.model

/** A single word (or syllable) with absolute timing. */
data class WordSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/** A single lyric line. [endMs] is the end of the line (next line start or explicit end). */
data class SyncedLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<WordSegment> = emptyList(),
    val isBackground: Boolean = false
)

/** Parsed lyrics: either synced lines or plain text (or both). */
data class Lyrics(
    val syncedLines: List<SyncedLine> = emptyList(),
    val plainText: String? = null,
    val offsetMs: Long = 0L,
    /** Duration reported by the lyrics itself (LRC [length:] / TTML body dur), when present. */
    val trackDurationMs: Long = 0L
) {
    val hasWordSync: Boolean get() = syncedLines.any { it.words.isNotEmpty() }

    /**
     * True when most timed, non-whitespace lyric segments cover a single code
     * point each (for example Japanese karaoke syllables or per-letter timing).
     * Singleton words in otherwise word-timed lyrics do not qualify.
     */
    val hasCharacterSync: Boolean
        get() {
            var segments = 0
            var singleCharacterSegments = 0
            for (line in syncedLines) {
                if (line.isBackground) continue
                for (word in line.words) {
                    val text = word.text.trim()
                    if (text.isEmpty()) continue
                    segments += 1
                    if (Character.codePointCount(text, 0, text.length) == 1) {
                        singleCharacterSegments += 1
                    }
                }
            }
            return segments >= MIN_CHARACTER_SYNC_SEGMENTS &&
                singleCharacterSegments * 100 >= segments * MIN_CHARACTER_SYNC_PERCENT
        }

    val isSynced: Boolean get() = syncedLines.isNotEmpty()

    val syncGranularity: LyricSyncGranularity
        get() = when {
            hasCharacterSync -> LyricSyncGranularity.CHARACTER
            hasWordSync -> LyricSyncGranularity.WORD
            syncedLines.isNotEmpty() -> LyricSyncGranularity.LINE
            else -> LyricSyncGranularity.NONE
        }
}

/** Timing detail exposed by the chosen lyric source; higher values are preferred. */
enum class LyricSyncGranularity {
    NONE,
    LINE,
    WORD,
    CHARACTER
}

private const val MIN_CHARACTER_SYNC_SEGMENTS = 2
private const val MIN_CHARACTER_SYNC_PERCENT = 75

/** Result of a provider fetch. Miss and Failed are distinct by design. */
sealed interface FetchResult {
    data class Found(
        val providerId: String,
        val lyrics: Lyrics,
        /** Actual provider candidate duration, when supplied by the source. */
        val durationMs: Long? = null
    ) : FetchResult
    data class Miss(
        val providerId: String,
        val reason: String = "NotFound",
        /** Server-requested cooldown, used on 429 without retrying this track. */
        val retryAfterMs: Long? = null
    ) : FetchResult
    data class Failed(val providerId: String, val error: String) : FetchResult
}

/** Parser outcome; parsers never throw for malformed input. */
sealed interface ParseResult {
    data class Success(val lyrics: Lyrics) : ParseResult
    data class Error(val message: String) : ParseResult
}

/** Non-blocking lookup state exposed to the UI. */
sealed interface LookupState {
    data object Idle : LookupState
    data class Settling(val identity: String, val startedAtMs: Long) : LookupState
    data class Searching(val identity: String, val generation: Long) : LookupState
    data class Found(
        val identity: String,
        val lyrics: Lyrics,
        /** Provider whose result was selected, when known. */
        val providerId: String? = null
    ) : LookupState
    data class NotFound(val identity: String) : LookupState
    data class Failed(val identity: String, val reason: String) : LookupState
}

/** What the island actually renders for the media slot. */
sealed interface LyricsUiState {
    data object Hidden : LyricsUiState

    data class Active(
        val currentLine: SyncedLine?,
        val previousLine: SyncedLine?,
        val nextLine: SyncedLine?,
        val remainingMs: Long,
        val lineProgress: Float,
        val isInterlude: Boolean = false
    ) : LyricsUiState
}
