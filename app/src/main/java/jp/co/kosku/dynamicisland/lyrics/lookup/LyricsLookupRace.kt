package jp.co.kosku.dynamicisland.lyrics.lookup

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsCandidate
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsRanker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Parallel provider search with a bounded deadline and a grace window after the first synced result. */
class LyricsLookupRace(
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    private val graceAfterFirstFoundMs: Long = DEFAULT_GRACE_MS,
    private val ranker: LyricsRanker = LyricsRanker
) {
    data class Attempt(val providerId: String, val priority: Int, val durationMs: Long, val fetch: suspend () -> FetchResult)
    data class Outcome(
        val results: List<FetchResult>,
        val best: FetchResult.Found?,
        val allResponded: Boolean,
        val deadlineHit: Boolean,
        val graceExpired: Boolean
    )

    suspend fun run(track: LyricsTrack, attempts: List<Attempt>, clock: MonotonicClock): Outcome = coroutineScope {
        if (attempts.isEmpty()) return@coroutineScope Outcome(emptyList(), null, true, false, false)
        val channel = Channel<FetchResult>(Channel.UNLIMITED)
        val jobs: List<Job> = attempts.map { attempt ->
            launch {
                val result = try {
                    attempt.fetch()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    FetchResult.Failed(attempt.providerId, error.message ?: error.javaClass.simpleName)
                }
                // The collector may have already closed the channel after the grace
                // deadline. A late result must not fail the whole race via a
                // ClosedSendChannelException from coroutineScope.
                channel.trySend(result)
            }
        }
        val collected = mutableListOf<FetchResult>()
        var firstSyncedFoundAtMs: Long? = null
        var deadlineHit = false
        var graceExpired = false
        val startedAt = clock.nowMs()
        val deadlineAt = startedAt + deadlineMs
        while (collected.size < attempts.size) {
            val now = clock.nowMs()
            if (now >= deadlineAt) { deadlineHit = true; break }
            val waitUntil = firstSyncedFoundAtMs?.let { minOf(deadlineAt, it + graceAfterFirstFoundMs) } ?: deadlineAt
            val remaining = waitUntil - now
            if (remaining <= 0L) {
                if (firstSyncedFoundAtMs != null) graceExpired = true else deadlineHit = true
                break
            }
            val result = withTimeoutOrNull(remaining) { channel.receive() }
            if (result == null) {
                if (firstSyncedFoundAtMs != null) graceExpired = true else deadlineHit = true
                break
            }
            collected += result
            if (result is FetchResult.Found && result.lyrics.isSynced && firstSyncedFoundAtMs == null) {
                firstSyncedFoundAtMs = clock.nowMs()
            }
        }
        jobs.forEach { it.cancel() }
        channel.close()
        val respondedIds = collected.map(::providerIdOf).toSet()
        val missingReason = when {
            deadlineHit && !graceExpired -> "Deadline"
            graceExpired -> "GraceExpired"
            else -> "Cancelled"
        }
        val allResults = collected + attempts.filter { it.providerId !in respondedIds }
            .map { FetchResult.Failed(it.providerId, missingReason) }
        val candidates = collected.filterIsInstance<FetchResult.Found>().map { found ->
            val attempt = attempts.firstOrNull { it.providerId == found.providerId }
            LyricsCandidate(
                providerId = found.providerId,
                priority = attempt?.priority ?: 99,
                lyrics = found.lyrics,
                durationMs = found.durationMs
            )
        }
        val selected = if (candidates.isEmpty()) null else ranker.selectBest(track, candidates)
        val best = selected?.let { chosen ->
            collected.filterIsInstance<FetchResult.Found>().firstOrNull { it.providerId == chosen.providerId }
        }
        Outcome(allResults, best, collected.size == attempts.size, deadlineHit, graceExpired)
    }

    private fun providerIdOf(result: FetchResult): String = when (result) {
        is FetchResult.Found -> result.providerId
        is FetchResult.Miss -> result.providerId
        is FetchResult.Failed -> result.providerId
    }

    companion object {
        const val DEFAULT_DEADLINE_MS = 12_000L
        const val DEFAULT_GRACE_MS = 2_000L
    }
}
