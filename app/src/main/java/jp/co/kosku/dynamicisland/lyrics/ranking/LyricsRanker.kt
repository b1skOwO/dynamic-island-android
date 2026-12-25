package jp.co.kosku.dynamicisland.lyrics.ranking

import jp.co.kosku.dynamicisland.lyrics.model.LyricSyncGranularity
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.parser.ParserSupport
import kotlin.math.abs

data class LyricsCandidate(
    val providerId: String,
    val priority: Int,
    val lyrics: Lyrics,
    val durationMs: Long?
)

data class RankedCandidate(
    val candidate: LyricsCandidate,
    val score: Double,
    val medianGapMs: Long?,
    val driftMs: Long?,
    val durationDeltaMs: Long,
    val alignedLines: Int,
    val isVerified: Boolean = false
)

/** Pure, UI-free ranking of provider candidates. */
object LyricsRanker {
    const val MAX_DURATION_DELTA_MS = 8_000L
    const val MAX_LAST_LINE_OVERSHOOT_MS = 2_000L
    const val MAX_MEDIAN_GAP_MS = 2_500L
    const val MAX_DRIFT_MS = 1_500L
    const val MAX_ALIGN_LINES = 200
    const val MIN_AGREEING_LINES = 3
    const val VERIFIED_DURATION_BONUS = 5.0

    private data class Alignment(val matchedLines: Int, val medianGapMs: Long, val driftMs: Long)

    private data class AlignLine(val key: String, val startMs: Long)

    fun rank(track: LyricsTrack, candidates: List<LyricsCandidate>): List<RankedCandidate> {
        val structurallyValid = candidates.filter { isStructurallyValid(track, it) }
        if (structurallyValid.isEmpty()) return emptyList()
        // Timed lyrics are the only thing the island can render. Never let a plain
        // candidate outrank a timed one just because its duration or priority is better.
        val rankedPool = structurallyValid.filter { it.lyrics.isSynced }
            .ifEmpty { structurallyValid }
        val strict = rankPool(track, rankedPool, rejectMisaligned = true)
        // If every candidate was discarded only because providers disagree on line
        // timing, keep them as a best-effort fallback instead of showing no lyrics
        // even though a provider reported a timed result.
        val ranked = if (strict.isNotEmpty()) strict else rankPool(track, rankedPool, rejectMisaligned = false)
        if (ranked.none { it.candidate.lyrics.syncGranularity == LyricSyncGranularity.CHARACTER }) return ranked
        // Character-level timing is the most precise karaoke source. Keep the
        // existing score order inside each tier, but put character-synced
        // candidates ahead of word-only and line-only candidates.
        return ranked.sortedWith(compareBy { if (it.candidate.lyrics.hasCharacterSync) 0 else 1 })
    }

    private fun rankPool(
        track: LyricsTrack,
        pool: List<LyricsCandidate>,
        rejectMisaligned: Boolean
    ): List<RankedCandidate> {
        val prepared = pool.map { it to syncedLines(it.lyrics) }
        val ranked = mutableListOf<RankedCandidate>()
        for ((candidate, lines) in prepared) {
            val alignment = bestAlignment(lines, prepared.filter { it.first !== candidate })
            if (rejectMisaligned && alignment != null) {
                if (alignment.medianGapMs > MAX_MEDIAN_GAP_MS) continue
                if (alignment.driftMs > MAX_DRIFT_MS) continue
            }
            val candidateDurationMs = candidate.durationMs
            val durationDelta = if (track.durationMs > 0L && candidateDurationMs != null && candidateDurationMs > 0L) {
                abs(candidateDurationMs - track.durationMs)
            } else 0L
            val isVerified = track.durationMs > 0L && candidateDurationMs != null && candidateDurationMs > 0L
            var score = 100.0 - durationDelta / 100.0
            if (alignment != null) {
                score -= alignment.medianGapMs / 100.0
                score -= alignment.driftMs / 100.0
                score += alignment.matchedLines.coerceAtMost(20) * 0.25
            }
            if (candidate.lyrics.hasWordSync) score += 15.0
            if (candidate.lyrics.hasCharacterSync) score += 20.0
            if (candidate.lyrics.isSynced) score += 5.0
            // Prefer a provider-reported length when one is available. Priority is only
            // a tie-breaker here so adding providers does not distort the score range.
            if (isVerified) score += VERIFIED_DURATION_BONUS
            ranked += RankedCandidate(
                candidate = candidate,
                score = score,
                medianGapMs = alignment?.medianGapMs,
                driftMs = alignment?.driftMs,
                durationDeltaMs = durationDelta,
                alignedLines = alignment?.matchedLines ?: 0,
                isVerified = isVerified
            )
        }
        return ranked.sortedWith(
            compareByDescending<RankedCandidate> { it.score }
                .thenBy { it.candidate.priority }
                .thenBy { it.medianGapMs ?: Long.MAX_VALUE }
                .thenBy { it.candidate.providerId }
        )
    }

    fun selectBest(track: LyricsTrack, candidates: List<LyricsCandidate>): LyricsCandidate? =
        rank(track, candidates).firstOrNull()?.candidate

    fun isStructurallyValid(track: LyricsTrack, candidate: LyricsCandidate): Boolean {
        val lines = syncedLines(candidate.lyrics)
        if (lines.isEmpty() && candidate.lyrics.plainText.isNullOrBlank()) return false
        if (track.durationMs > 0L) {
            val candidateDurationMs = candidate.durationMs
            if (candidateDurationMs != null && candidateDurationMs > 0L &&
                abs(candidateDurationMs - track.durationMs) > MAX_DURATION_DELTA_MS
            ) return false
            if (lines.isNotEmpty() && lines.last().startMs > track.durationMs + MAX_LAST_LINE_OVERSHOOT_MS) return false
        }
        return true
    }

    private fun syncedLines(lyrics: Lyrics): List<SyncedLine> =
        lyrics.syncedLines.filterNot { it.isBackground }.sortedBy { it.startMs }

    private fun bestAlignment(lines: List<SyncedLine>, others: List<Pair<LyricsCandidate, List<SyncedLine>>>): Alignment? {
        if (lines.isEmpty()) return null
        var best: Alignment? = null
        for ((_, otherLines) in others) {
            val alignment = align(lines, otherLines) ?: continue
            val current = best
            if (current == null || alignment.medianGapMs < current.medianGapMs ||
                (alignment.medianGapMs == current.medianGapMs && alignment.driftMs < current.driftMs) ||
                (alignment.medianGapMs == current.medianGapMs && alignment.driftMs == current.driftMs && alignment.matchedLines > current.matchedLines)
            ) best = alignment
        }
        return best
    }

    private fun align(a: List<SyncedLine>, b: List<SyncedLine>): Alignment? {
        val left = alignLines(a)
        val right = alignLines(b)
        if (left.isEmpty() || right.isEmpty()) return null

        // LCS of the two line sequences. A line text can repeat (a chorus is the
        // common case); matching every occurrence to the first occurrence of the
        // same text creates huge artificial gaps and rejects valid candidates.
        val columns = right.size + 1
        val common = IntArray((left.size + 1) * columns)
        for (row in left.indices.reversed()) {
            val rowOffset = row * columns
            val nextOffset = (row + 1) * columns
            for (column in right.indices.reversed()) {
                common[rowOffset + column] =
                    if (left[row].key == right[column].key) {
                        common[nextOffset + column + 1] + 1
                    } else {
                        maxOf(common[nextOffset + column], common[rowOffset + column + 1])
                    }
            }
        }

        val gaps = ArrayList<Long>(minOf(left.size, right.size))
        var row = 0
        var column = 0
        while (row < left.size && column < right.size) {
            if (left[row].key == right[column].key) {
                gaps += left[row].startMs - right[column].startMs
                row++
                column++
            } else if (common[(row + 1) * columns + column] >= common[row * columns + column + 1]) {
                row++
            } else {
                column++
            }
        }
        // A couple of shared generic lines ("Yeah", a repeated hook) are too weak
        // to judge timing. Require at least three agreeing lines.
        if (gaps.size < MIN_AGREEING_LINES) return null

        val medianGap = median(gaps.map { abs(it) })
        val half = gaps.size / 2
        val drift = abs(median(gaps.subList(half, gaps.size)) - median(gaps.subList(0, half)))
        return Alignment(gaps.size, medianGap, drift)
    }

    private fun alignLines(lines: List<SyncedLine>): List<AlignLine> {
        val result = ArrayList<AlignLine>(minOf(lines.size, MAX_ALIGN_LINES))
        for (line in lines) {
            if (result.size >= MAX_ALIGN_LINES) break
            val key = ParserSupport.normalizeForCompare(line.text)
            if (key.isNotEmpty()) result += AlignLine(key, line.startMs)
        }
        return result
    }

    private fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }
}
