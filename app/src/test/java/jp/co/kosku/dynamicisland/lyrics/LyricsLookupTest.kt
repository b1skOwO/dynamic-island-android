package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.cache.LyricsCache
import jp.co.kosku.dynamicisland.lyrics.cache.ProviderRateLimiter
import jp.co.kosku.dynamicisland.lyrics.lookup.LyricsLookupRace
import jp.co.kosku.dynamicisland.lyrics.lookup.LyricsLookupService
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Requirements 4, 5, 6, 7, 10, 11, 15: identity dedupe, settle, generation
 * invalidation, race timing, cache, rate limiting and safe shutdown.
 */
class LyricsLookupTest {

    private fun testClock(scope: kotlinx.coroutines.test.TestScope): MonotonicClock =
        MonotonicClock { scope.testScheduler.currentTime }

    private fun service(
        scope: kotlinx.coroutines.test.TestScope,
        providers: List<LyricsProvider>,
        cache: LyricsCache = LyricsCache(),
        limiter: ProviderRateLimiter = ProviderRateLimiter(testClock(scope), enabled = false)
    ) = LyricsLookupService(
        scope = scope,
        clock = testClock(scope),
        providers = providers,
        cache = cache,
        rateLimiter = limiter
    )

    @Test
    fun sameIdentityIsSearchedOnceAndSettleDelayIsRespected() = runTest {
        val calls = IntArray(1)
        val provider = FakeProvider("p", counter = calls) { found("p", lines(10_000, 20_000)) }
        val lookup = service(this, listOf(provider))
        val snap = snapshot(title = "Song A", artist = "Artist A", durationMs = 200_000)

        lookup.update(snap)
        advanceTimeBy(1_999)
        assertEquals("no fetch before the 2s settle window", 0, calls[0])
        advanceUntilIdle()
        assertEquals(1, calls[0])
        assertTrue(lookup.state.value is LookupState.Found)

        // Same identity for many frames / repeats must not re-search.
        repeat(10) { lookup.update(snap) }
        advanceUntilIdle()
        assertEquals(1, calls[0])

        // Album and duration differences do not change lookup identity.
        lookup.update(snap.copy(album = "Different edition", durationMs = 201_000))
        advanceUntilIdle()
        assertEquals(1, calls[0])

        lookup.close()
    }

    @Test
    fun failedProviderRetriesOncePerIdentityAndReopensForNewIdentity() = runTest {
        val calls = IntArray(1)
        val provider = FakeProvider("p", counter = calls) { currentTrack ->
            if (currentTrack.title == "Next") found("p", lines(10_000))
            else FetchResult.Failed("p", "offline")
        }
        val lookup = service(this, listOf(provider))
        val failedSnapshot = snapshot(title = "Failed identity")

        lookup.update(failedSnapshot)
        advanceUntilIdle()
        assertEquals("initial fetch plus one delayed retry", 2, calls[0])

        repeat(3) {
            lookup.update(failedSnapshot)
            advanceTimeBy(10_001)
            advanceUntilIdle()
        }
        assertEquals("same identity must not retry again", 2, calls[0])

        lookup.update(snapshot(title = "Next"))
        advanceUntilIdle()
        assertEquals("a new identity gets a fresh lookup", 3, calls[0])
        assertTrue(lookup.state.value is LookupState.Found)
        lookup.close()
    }

    @Test
    fun missAfterFailedRetryExpiresAndAllowsRefresh() = runTest {
        val calls = IntArray(1)
        val cache = LyricsCache(clock = testClock(this), missTtlMs = 1_000)
        val provider = FakeProvider("p", counter = calls) {
            when (calls[0]) {
                1 -> FetchResult.Failed("p", "temporary")
                2 -> FetchResult.Miss("p", "not-found")
                else -> found("p", lines(10_000))
            }
        }
        val lookup = service(this, listOf(provider), cache = cache)
        val snap = snapshot(title = "TTL refresh")

        lookup.update(snap)
        advanceUntilIdle()
        assertEquals(2, calls[0])
        assertTrue(lookup.state.value is LookupState.NotFound)

        advanceTimeBy(10_001)
        lookup.update(snap)
        advanceUntilIdle()
        assertEquals("expired Miss is searched again", 3, calls[0])
        assertTrue(lookup.state.value is LookupState.Found)
        lookup.close()
    }

    @Test
    fun plainFoundCanUpgradeWithoutRetryingExhaustedProvider() = runTest {
        val plainCalls = IntArray(1)
        val failedCalls = IntArray(1)
        val plainProvider = FakeProvider("plain", priority = 0, counter = plainCalls) {
            if (plainCalls[0] == 1) FetchResult.Found("plain", Lyrics(plainText = "plain lyrics"))
            else found("plain", lines(10_000, 20_000))
        }
        val failedProvider = FakeProvider("failed", priority = 1, counter = failedCalls) {
            FetchResult.Failed("failed", "offline")
        }
        val lookup = service(this, listOf(plainProvider, failedProvider))
        val snap = snapshot(title = "Upgrade plain lyrics")

        lookup.update(snap)
        advanceUntilIdle()
        assertEquals(1, plainCalls[0])
        assertEquals("one initial failure plus one retry", 2, failedCalls[0])
        assertTrue((lookup.state.value as LookupState.Found).lyrics.isSynced.not())

        advanceTimeBy(10_001)
        lookup.update(snap)
        advanceUntilIdle()
        assertEquals("plain Found remains eligible for promotion", 2, plainCalls[0])
        assertEquals("exhausted provider remains suppressed", 2, failedCalls[0])
        assertTrue((lookup.state.value as LookupState.Found).lyrics.isSynced)
        lookup.close()
    }

    @Test
    fun trackChangeDiscardsInFlightResult() = runTest {
        val calls = IntArray(1)
        val provider = FakeProvider("p", counter = calls, delayMs = 1_500) { found("p", lines(10_000, 20_000)) }
        val lookup = service(this, listOf(provider))

        lookup.update(snapshot(title = "Track One", durationMs = 200_000))
        advanceTimeBy(2_100) // settle elapsed, fetch in flight
        // New track arrives before the old fetch resolves.
        lookup.update(snapshot(title = "Track Two", durationMs = 200_000))
        advanceUntilIdle()

        val state = lookup.state.value
        assertTrue("expected Found, was $state", state is LookupState.Found)
        assertTrue((state as LookupState.Found).identity.contains("track two"))
        lookup.close()
    }

    @Test
    fun cacheHitAvoidsNewRequests() = runTest {
        val cache = LyricsCache(16)
        val firstCalls = IntArray(1)
        val firstProvider = FakeProvider("p", counter = firstCalls) { found("p", lines(10_000, 20_000)) }
        val first = service(this, listOf(firstProvider), cache = cache)
        val snap = snapshot(title = "Cached Song", durationMs = 200_000)
        first.update(snap)
        advanceUntilIdle()
        assertTrue(first.state.value is LookupState.Found)
        assertEquals(1, firstCalls[0])
        first.close()

        val secondCalls = IntArray(1)
        val secondProvider = FakeProvider("p", counter = secondCalls) { found("p", lines(99_000)) }
        val second = service(this, listOf(secondProvider), cache = cache)
        second.update(snap)
        advanceUntilIdle()
        assertTrue(second.state.value is LookupState.Found)
        assertEquals("cache hit must not hit the provider", 0, secondCalls[0])
        second.close()
    }

    @Test
    fun rateLimiterSuppressesRequests() = runTest {
        val clock = testClock(this)
        // burst = 1, refill = 0.2/s: after the 2s settle window only 0.4 tokens exist,
        // so the lookup must be suppressed without calling the provider.
        val limiter = ProviderRateLimiter(clock, burst = 1.0, refillPerSecond = 0.2)
        assertTrue(limiter.tryAcquire("p"))
        assertTrue(!limiter.tryAcquire("p"))

        val calls = IntArray(1)
        val provider = FakeProvider("p", counter = calls) { found("p", lines(10_000)) }
        val lookup = service(this, listOf(provider), limiter = limiter)

        lookup.update(snapshot(title = "Limited", durationMs = 200_000))
        advanceUntilIdle()
        assertEquals(0, calls[0])
        assertTrue(lookup.state.value is LookupState.Failed)

        // Let the bucket refill (5s at 0.2/s = one token), then a new track may search.
        advanceTimeBy(3_000)
        lookup.update(snapshot(title = "Allowed Later", durationMs = 200_000))
        advanceUntilIdle()
        assertEquals(1, calls[0])
        lookup.close()
    }

    @Test
    fun retryAfterBlocksOnlyThatProviderAndAnotherProviderCanWin() = runTest {
        val limiter = ProviderRateLimiter(testClock(this), enabled = false)
        val petit = FakeProvider("petitlyrics", priority = 0) {
            FetchResult.Miss("petitlyrics", "RateLimited", retryAfterMs = 30_000L)
        }
        val lrclib = FakeProvider("lrclib", priority = 1) { found("lrclib", lines(10_000, textPrefix = "lrc")) }
        val lookup = service(this, listOf(petit, lrclib), limiter = limiter)

        lookup.update(snapshot(title = "Cooldown fallback"))
        advanceUntilIdle()

        val state = lookup.state.value as LookupState.Found
        assertEquals("lrc0", state.lyrics.syncedLines.first().text)
        assertFalse("Retry-After blocks only PetitLyrics", limiter.tryAcquire("petitlyrics"))
        assertTrue(limiter.tryAcquire("lrclib"))
        assertTrue(lookup.diagnostics.value.single().providerSummary.contains("petitlyrics=miss:RateLimited"))
        advanceTimeBy(30_000L)
        assertTrue("PetitLyrics becomes available after Retry-After", limiter.tryAcquire("petitlyrics"))
        lookup.close()
    }

    @Test
    fun consecutivePetitLyricsNoSongsRaisesWarningAndHistoryIsCappedAtTwenty() = runTest {
        val petit = FakeProvider("petitlyrics") {
            FetchResult.Miss("petitlyrics", "NoSongs")
        }
        val lookup = service(this, listOf(petit))

        repeat(21) { index ->
            lookup.update(snapshot(title = "Empty track ${index + 1}"))
            advanceUntilIdle()
        }

        assertTrue(lookup.petitLyricsSuspectedUnavailable.value)
        assertEquals(20, lookup.diagnostics.value.size)
        assertEquals("Empty track 2", lookup.diagnostics.value.first().title)
        assertTrue(lookup.diagnostics.value.last().providerSummary.contains("petitlyrics=miss:NoSongs"))
        lookup.close()
    }

    @Test
    fun defaultRateLimiterAllowsBurstTenThenRefillsHalfPerSecond() {
        var now = 0L
        val limiter = ProviderRateLimiter({ now }, burst = 10.0, refillPerSecond = 0.5)
        repeat(10) { assertTrue("token ${it + 1} of burst", limiter.tryAcquire("p")) }
        assertTrue("11th request must be throttled", !limiter.tryAcquire("p"))
        now = 1_999L
        assertTrue(!limiter.tryAcquire("p"))
        now = 2_000L
        assertTrue("one token refills after 2s at 0.5/s", limiter.tryAcquire("p"))
        assertTrue(!limiter.tryAcquire("p"))
    }

    @Test
    fun rateLimiterSettingCanToggleAtRuntime() {
        val limiter = ProviderRateLimiter({ 0L }, burst = 1.0, refillPerSecond = 0.2)
        assertTrue(limiter.tryAcquire("p"))
        assertTrue(!limiter.tryAcquire("p"))

        limiter.setEnabled(false)
        assertTrue(limiter.tryAcquire("p"))
        assertTrue(limiter.tryAcquire("p"))

        limiter.setEnabled(true)
        assertTrue("re-enabled limiter starts with a fresh bucket", limiter.tryAcquire("p"))
        assertTrue(!limiter.tryAcquire("p"))
    }

    @Test
    fun petitLyricsMinimumIntervalSurvivesLimiterOffAndTrackChange() = runTest {
        val calls = IntArray(1)
        val limiter = ProviderRateLimiter(testClock(this), enabled = true)
        limiter.setMinimumIntervalMs("petitlyrics", 30_000L)
        limiter.setEnabled(false)
        val provider = FakeProvider("petitlyrics", counter = calls) {
            found("petitlyrics", lines(10_000))
        }
        val lookup = service(this, listOf(provider), limiter = limiter)

        lookup.update(snapshot(title = "Petit first"))
        advanceUntilIdle()
        assertEquals(1, calls[0])

        lookup.update(snapshot(title = "Petit second"))
        advanceUntilIdle()
        assertEquals("the hard floor applies across tracks even with limiter OFF", 1, calls[0])
        assertTrue(lookup.state.value is LookupState.Failed)

        advanceTimeBy(28_000L) // first request was at 2s; 30s have now elapsed
        lookup.update(snapshot(title = "Petit second"))
        advanceUntilIdle()
        assertEquals("the next track is allowed at the 30s boundary", 2, calls[0])
        assertTrue(lookup.state.value is LookupState.Found)
        lookup.close()
    }

    @Test
    fun race_returnsAfterAllProvidersRespond() = runTest {
        val clock = testClock(this)
        val race = LyricsLookupRace()
        val duration = 200_000L
        val attempts = listOf(
            LyricsLookupRace.Attempt("a", 0, duration) { found("a", lines(10_000, 20_000)) },
            LyricsLookupRace.Attempt("b", 1, duration) { delay(500); found("b", lines(10_000, 20_000)) }
        )
        val outcome = race.run(track(durationMs = duration), attempts, clock)
        assertTrue(outcome.allResponded)
        assertEquals(2, outcome.results.size)
        assertNotNull(outcome.best)
        assertTrue(testScheduler.currentTime < 1_000)
    }

    @Test
    fun race_keepsNullProviderDurationInsteadOfEstimatedDurations() = runTest {
        val clock = testClock(this)
        val race = LyricsLookupRace()
        val attempts = listOf(
            LyricsLookupRace.Attempt("p", 0, 100_000L) {
                FetchResult.Found("p", lines(10_000, 20_000), durationMs = null)
            }
        )

        val outcome = race.run(track(durationMs = 200_000L), attempts, clock)
        val best = outcome.best
        assertNotNull(best)
        assertNull(best?.durationMs)
    }

    @Test
    fun race_stopsTwoSecondsAfterFirstFound() = runTest {
        val clock = testClock(this)
        val race = LyricsLookupRace()
        val duration = 200_000L
        val attempts = listOf(
            LyricsLookupRace.Attempt("fast", 0, duration) { found("fast", lines(10_000, 20_000)) },
            LyricsLookupRace.Attempt("second", 1, duration) { delay(1_000); found("second", lines(10_000, 20_000)) },
            LyricsLookupRace.Attempt("slow", 2, duration) { delay(9_000); found("slow", lines(10_000, 20_000)) }
        )
        val outcome = race.run(track(durationMs = duration), attempts, clock)
        assertNotNull(outcome.best)
        assertTrue(outcome.graceExpired)
        // The two responders are Found; the non-responder is reported as Failed.
        assertEquals(3, outcome.results.size)
        assertEquals(2, outcome.results.count { it is FetchResult.Found })
        val slow = outcome.results.filterIsInstance<FetchResult.Failed>().single()
        assertEquals("slow", slow.providerId)
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test
    fun race_deadlineMarksNonRespondersAsFailed() = runTest {
        val clock = testClock(this)
        val race = LyricsLookupRace(deadlineMs = 12_000)
        val duration = 200_000L
        val attempts = listOf(
            LyricsLookupRace.Attempt("stuck", 0, duration) { delay(60_000); found("stuck", lines(10_000)) }
        )
        val outcome = race.run(track(durationMs = duration), attempts, clock)
        assertTrue(outcome.deadlineHit)
        assertNull(outcome.best)
        assertEquals(1, outcome.results.size)
        assertTrue(outcome.results.all { it is FetchResult.Failed })
        assertEquals(12_000L, testScheduler.currentTime)
    }

    @Test
    fun closeDuringInFlightLookupIsSafe() = runTest {
        val calls = IntArray(1)
        val provider = FakeProvider("p", counter = calls, delayMs = 5_000) { found("p", lines(10_000)) }
        val lookup = service(this, listOf(provider))
        lookup.update(snapshot(title = "Closing", durationMs = 200_000))
        advanceTimeBy(2_100)
        assertEquals(1, calls[0])
        lookup.close()
        advanceUntilIdle()
        assertEquals(LookupState.Idle, lookup.state.value)

        // Nothing may revive after close.
        advanceTimeBy(60_000)
        advanceUntilIdle()
        assertEquals(LookupState.Idle, lookup.state.value)
        lookup.update(snapshot(title = "After Close", durationMs = 200_000))
        advanceUntilIdle()
        assertEquals(1, calls[0])
        assertEquals(LookupState.Idle, lookup.state.value)
    }
}
