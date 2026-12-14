package jp.co.kosku.dynamicisland.lyrics.lookup

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsCandidate
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsRanker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fetches all uncached providers in parallel with:
 *  - a global [deadlineMs] deadline (12s),
 *  - a [graceAfterFirstFoundMs] grace window after the first Found (2s),
 *  - ranking performed only after collection, never on the calling UI thread.
 *
 * The race settles when every provider answered, the grace window after the
 * first Found expires, or the deadline is reached. Providers that did not
 * answer in time are reported as [FetchResult.Failed] (reason "GraceExpired"
 * or "Deadline") so callers can log / cache deterministically.
 *
 * The call suspends; callers must invoke it from a background dispatcher.
 */
class LyricsLookupRace(
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    private val graceAfterFirstFoundMs: Long = DEFAULT_GRACE_MS,
    private val ranker: LyricsRanker = LyricsRanker
) {

    data class Attempt(
        val providerId: String,
        val priority: Int,
        val durationMs: Long,
        val fetch: suspend () -> FetchResult
    )

    data class Outcome(
        val results: List<FetchResult>,
        val best: FetchResult.Found?,
        val allResponded: Boolean,
        val deadlineHit: Boolean,
        val graceExpired: Boolean
    )

    suspend fun run(
        track: LyricsTrack,
        attempts: List<Attempt>,
        clock: MonotonicClock
    ): Outcome = coroutineScope {
        if (attempts.isEmpty()) {
            return@coroutineScope Outcome(emptyList(), null, true, false, false)
        }

        val channel = Channel<FetchResult>(Channel.UNLIMITED)
        val jobs: List<Job> = attempts.map { attempt ->
            launch {
                val result = try {
                    attempt.fetch()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    FetchResult.Failed(
                        attempt.providerId,
                        error.message ?: error.javaClass.simpleName
                    )
                }
                try {
                    channel.send(result)
                } catch (ignored: CancellationException) {
                    // collector already finished
                }
            }
        }

        val collected = mutableListOf<FetchResult>()
        var firstFoundAtMs: Long? = null
        var deadlineHit = false
        var graceExpired = false
        val startedAt = clock.nowMs()
        val deadlineAt = startedAt + deadlineMs

        while (collected.size < attempts.size) {
            val now = clock.nowMs()
            if (now >= deadlineAt) {
                deadlineHit = true
                break
            }
            val waitUntil = firstFoundAtMs?.let { minOf(deadlineAt, it + graceAfterFirstFoundMs) }
                ?: deadlineAt
            val remaining = waitUntil - now
            if (remaining <= 0L) {
                if (firstFoundAtMs != null) graceExpired = true else deadlineHit = true
                break
            }
            val result = withTimeoutOrNull(remaining) { channel.receive() }
            if (result == null) {
                if (firstFoundAtMs != null) graceExpired = true else deadlineHit = true
                break
            }
            collected += result
            if (result is FetchResult.Found && firstFoundAtMs == null) {
                firstFoundAtMs = clock.nowMs()
            }
        }

        jobs.forEach { it.cancel() }
        channel.close()

        val respondedIds = collected.map { providerIdOf(it) }.toSet()
        val missingReason = when {
            deadlineHit && !graceExpired -> "Deadline"
            graceExpired -> "GraceExpired"
            else -> "Cancelled"
        }
        val missing = attempts.filter { it.providerId !in respondedIds }.map {
            FetchResult.Failed(it.providerId, missingReason)
        }
        val allResults = collected + missing

        val candidates = collected.filterIsInstance<FetchResult.Found>().map { found ->
            val attempt = attempts.firstOrNull { it.providerId == found.providerId }
            LyricsCandidate(
                providerId = found.providerId,
                priority = attempt?.priority ?: 99,
                lyrics = found.lyrics,
                durationMs = attempt?.durationMs ?: track.durationMs
            )
        }
        val best = if (candidates.isEmpty()) null else {
            val selected = ranker.selectBest(track, candidates)
            collected.filterIsInstance<FetchResult.Found>()
                .firstOrNull { it.providerId == selected?.providerId }
        }

        Outcome(
            results = allResults,
            best = best,
            allResponded = collected.size == attempts.size,
            deadlineHit = deadlineHit,
            graceExpired = graceExpired
        )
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
