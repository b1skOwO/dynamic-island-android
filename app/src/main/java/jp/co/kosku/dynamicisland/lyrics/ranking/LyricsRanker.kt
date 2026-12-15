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
    val durationMs: Long?
)

data class RankedCandidate(
    val candidate: LyricsCandidate,
    val score: Double,
    val medianGapMs: Long?,
    val driftMs: Long?,
    val durationDeltaMs: Long,
    val alignedLines: Int
)

/** Pure, UI-free ranking of provider candidates. */
object LyricsRanker {
    const val MAX_DURATION_DELTA_MS = 8_000L
    const val MAX_LAST_LINE_OVERSHOOT_MS = 2_000L
    const val MAX_MEDIAN_GAP_MS = 2_500L
    const val MAX_DRIFT_MS = 1_500L
    const val MAX_ALIGN_LINES = 200

    private data class Alignment(val matchedLines: Int, val medianGapMs: Long, val driftMs: Long)

    fun rank(track: LyricsTrack, candidates: List<LyricsCandidate>): List<RankedCandidate> {
        val structurallyValid = candidates.filter { isStructurallyValid(track, it) }
        if (structurallyValid.isEmpty()) return emptyList()
        // Timed lyrics are the only thing the island can render. Never let a plain
        // candidate outrank a timed one just because its duration or priority is better.
        val rankedPool = structurallyValid.filter { it.lyrics.isSynced }
            .ifEmpty { structurallyValid }
        val prepared = rankedPool.map { it to syncedLines(it.lyrics) }
        val ranked = mutableListOf<RankedCandidate>()
        for ((candidate, lines) in prepared) {
            val alignment = bestAlignment(lines, prepared.filter { it.first !== candidate })
            if (alignment != null) {
                if (alignment.matchedLines > 0 && alignment.medianGapMs > MAX_MEDIAN_GAP_MS) continue
                if (alignment.matchedLines > 1 && alignment.driftMs > MAX_DRIFT_MS) continue
            }
            val candidateDurationMs = candidate.durationMs
            val durationDelta = if (track.durationMs > 0L && candidateDurationMs != null && candidateDurationMs > 0L) {
                abs(candidateDurationMs - track.durationMs)
            } else 0L
            var score = 100.0 - durationDelta / 100.0
            if (alignment != null) {
                score -= alignment.medianGapMs / 100.0
                score -= alignment.driftMs / 100.0
                score += alignment.matchedLines.coerceAtMost(20) * 0.25
            }
            if (candidate.lyrics.hasWordSync) score += 15.0
            if (candidate.lyrics.isSynced) score += 5.0
            score -= candidate.priority.coerceIn(0, 10) * 3.0
            ranked += RankedCandidate(candidate, score, alignment?.medianGapMs, alignment?.driftMs, durationDelta, alignment?.matchedLines ?: 0)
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
            if (key.isNotEmpty()) index[key]?.let { gaps += line.startMs - it }
        }
        if (gaps.isEmpty()) return null
        val medianGap = median(gaps.map { abs(it) })
        val drift = if (gaps.size < 2) 0L else {
            val half = gaps.size / 2
            abs(median(gaps.subList(half, gaps.size)) - median(gaps.subList(0, half)))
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
