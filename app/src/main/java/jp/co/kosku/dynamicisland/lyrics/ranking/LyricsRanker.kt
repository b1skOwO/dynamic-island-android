package jp.co.kosku.dynamicisland.lyrics.ranking

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.parser.ParserSupport
import kotlin.math.abs

data class LyricsCandidate(
    val providerId: String,
    val priority: Int,
    val lyrics: Lyrics,
    val durationMs: Long
)

data class RankedCandidate(
    val candidate: LyricsCandidate,
    val score: Double,
    val medianGapMs: Long?,
    val driftMs: Long?,
    val durationDeltaMs: Long,
    val alignedLines: Int
)

/**
 * Pure, UI-free ranking of provider candidates.
 *
 * Rules (in order):
 *  1. Reject candidates whose duration differs from the track by more than 3 s.
 *  2. Reject candidates whose last synced line starts more than 2 s after the track end.
 *  3. When several candidates exist, align normalized line texts (at most 200 lines
 *     per comparison) and compute the median absolute start gap and the drift between
 *     the first and second half of the matched lines, in line order.
 *  4. Reject candidates whose best alignment shows a constant offset > 2.5 s or a
 *     drift > 1.5 s.
 *  5. Score the rest by alignment quality, duration match, word sync and provider order.
 */
object LyricsRanker {

    const val MAX_DURATION_DELTA_MS = 3_000L
    const val MAX_LAST_LINE_OVERSHOOT_MS = 2_000L
    const val MAX_MEDIAN_GAP_MS = 2_500L
    const val MAX_DRIFT_MS = 1_500L
    const val MAX_ALIGN_LINES = 200

    private data class Alignment(
        val matchedLines: Int,
        val medianGapMs: Long,
        val driftMs: Long
    )

    fun rank(track: LyricsTrack, candidates: List<LyricsCandidate>): List<RankedCandidate> {
        val structurallyValid = candidates.filter { isStructurallyValid(track, it) }
        if (structurallyValid.isEmpty()) return emptyList()

        val prepared = structurallyValid.map { it to syncedLines(it.lyrics) }
        val ranked = mutableListOf<RankedCandidate>()

        for ((candidate, lines) in prepared) {
            val others = prepared.filter { it.first !== candidate }
            val alignment = bestAlignment(lines, others)

            if (alignment != null) {
                if (alignment.matchedLines > 0 && alignment.medianGapMs > MAX_MEDIAN_GAP_MS) continue
                if (alignment.matchedLines > 1 && alignment.driftMs > MAX_DRIFT_MS) continue
            }

            val durationDelta = abs(candidate.durationMs - track.durationMs)
            var score = 100.0
            score -= durationDelta / 100.0
            if (alignment != null) {
                score -= alignment.medianGapMs / 100.0
                score -= alignment.driftMs / 100.0
                score += alignment.matchedLines.coerceAtMost(20) * 0.25
            }
            if (candidate.lyrics.hasWordSync) score += 15.0
            if (candidate.lyrics.isSynced) score += 5.0
            score -= candidate.priority.coerceIn(0, 10) * 3.0

            ranked += RankedCandidate(
                candidate = candidate,
                score = score,
                medianGapMs = alignment?.medianGapMs,
                driftMs = alignment?.driftMs,
                durationDeltaMs = durationDelta,
                alignedLines = alignment?.matchedLines ?: 0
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
            if (abs(candidate.durationMs - track.durationMs) > MAX_DURATION_DELTA_MS) return false
            if (lines.isNotEmpty() && lines.last().startMs > track.durationMs + MAX_LAST_LINE_OVERSHOOT_MS) {
                return false
            }
        }
        return true
    }

    private fun syncedLines(lyrics: Lyrics): List<SyncedLine> =
        lyrics.syncedLines.filterNot { it.isBackground }.sortedBy { it.startMs }

    /**
     * Picks the tightest alignment with any other candidate (smallest median gap,
     * then smallest drift). Returns null when no line text is shared with an other
     * candidate, in which case the candidate is accepted on its structural merits.
     */
    private fun bestAlignment(
        lines: List<SyncedLine>,
        others: List<Pair<LyricsCandidate, List<SyncedLine>>>
    ): Alignment? {
        if (lines.isEmpty()) return null
        var best: Alignment? = null
        for ((_, otherLines) in others) {
            val alignment = align(lines, otherLines) ?: continue
            val current = best
            if (current == null ||
                alignment.medianGapMs < current.medianGapMs ||
                (alignment.medianGapMs == current.medianGapMs && alignment.driftMs < current.driftMs) ||
                (alignment.medianGapMs == current.medianGapMs && alignment.driftMs == current.driftMs &&
                    alignment.matchedLines > current.matchedLines)
            ) {
                best = alignment
            }
        }
        return best
    }

    /**
     * Matches normalized line texts in order and computes the signed start gap
     * `line.startMs - other.startMs` for each match. The comparison is capped at
     * [MAX_ALIGN_LINES] matched lines.
     */
    private fun align(a: List<SyncedLine>, b: List<SyncedLine>): Alignment? {
        if (a.isEmpty() || b.isEmpty()) return null
        val index = HashMap<String, Long>(b.size * 2)
        for (line in b) {
            val key = ParserSupport.normalizeForCompare(line.text)
            if (key.isNotEmpty()) index.putIfAbsent(key, line.startMs)
        }
        val gaps = ArrayList<Long>(minOf(a.size, MAX_ALIGN_LINES))
        for (line in a) {
            if (gaps.size >= MAX_ALIGN_LINES) break
            val key = ParserSupport.normalizeForCompare(line.text)
            if (key.isEmpty()) continue
            val otherStart = index[key] ?: continue
            gaps += line.startMs - otherStart
        }
        if (gaps.isEmpty()) return null

        val medianGap = median(gaps.map { abs(it) })
        val drift = if (gaps.size < 2) {
            0L
        } else {
            val half = gaps.size / 2
            val firstHalf = median(gaps.subList(0, half))
            val secondHalf = median(gaps.subList(half, gaps.size))
            abs(secondHalf - firstHalf)
        }
        return Alignment(gaps.size, medianGap, drift)
    }

    private fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }
}
