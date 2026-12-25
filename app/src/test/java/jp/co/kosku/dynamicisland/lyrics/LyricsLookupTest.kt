package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.cache.LyricsCache
import jp.co.kosku.dynamicisland.lyrics.cache.ProviderRateLimiter
import jp.co.kosku.dynamicisland.lyrics.lookup.LyricsLookupRace
import jp.co.kosku.dynamicisland.lyrics.lookup.LyricsLookupService
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LyricSyncGranularity
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.identityKey
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsProvider
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustments
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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
        limiter: ProviderRateLimiter = ProviderRateLimiter(testClock(scope), enabled = false),
        syncAdjustments: LyricsSyncAdjustments = LyricsSyncAdjustments()
    ) = LyricsLookupService(
        scope = scope,
        clock = testClock(scope),
        providers = providers,
        cache = cache,
        rateLimiter = limiter,
        syncAdjustments = syncAdjustments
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
    fun cachedPlainStaysVisibleAndMissedProvidersAreRetriedForSyncedLyrics() = runTest {
        val cache = LyricsCache(clock = testClock(this))
        val snap = snapshot(title = "Cached plain upgrade")
        val identity = snap.track.identityKey
        cache.put("plain", identity, FetchResult.Found("plain", Lyrics(plainText = "cached provisional")))
        cache.put("lrclib", identity, FetchResult.Miss("lrclib", "NotFound"))
        val plainCalls = IntArray(1)
        val lrclibCalls = IntArray(1)
        val plain = FakeProvider("plain", counter = plainCalls, delayMs = 1_500L) {
            FetchResult.Found("plain", Lyrics(plainText = "plain result remains provisional"))
        }
        val lrclib = FakeProvider("lrclib", priority = 1, counter = lrclibCalls, delayMs = 1_000L) {
            found("lrclib", lines(10_000, textPrefix = "lrclib-sync"))
        }
        val lookup = service(this, listOf(plain, lrclib), cache = cache)

        lookup.update(snap)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("cached plain lyrics remain visible during the new race", "cached provisional", (lookup.state.value as LookupState.Found).lyrics.plainText)
        assertEquals("a provider with a cached Miss is retried for promotion", 1, lrclibCalls[0])

        advanceUntilIdle()
        val promoted = (lookup.state.value as LookupState.Found).lyrics
        assertTrue(promoted.isSynced)
        assertTrue(promoted.syncedLines.first().text.startsWith("lrclib-sync"))
        lookup.close()
    }

    @Test
    fun locallyRateLimitedProviderRetriesInsideActiveJobWithoutCachingMiss() = runTest {
        val clock = testClock(this)
        val limiter = ProviderRateLimiter(clock)
        limiter.blockFor("p", 5_000L)
        val cache = LyricsCache(clock = clock)
        val calls = IntArray(1)
        val provider = FakeProvider("p", counter = calls) { found("p", lines(10_000)) }
        val lookup = service(this, listOf(provider), cache = cache, limiter = limiter)
        val snap = snapshot(title = "Retry after local limit")

        lookup.update(snap)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(0, calls[0])
        assertNull("local limiter rejection is not cached as a provider Miss", cache.get("p", snap.track.identityKey))
        assertTrue("the lookup remains pending instead of finalizing", lookup.state.value is LookupState.Searching)

        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(0, calls[0])
        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(1, calls[0])
        assertTrue(lookup.state.value is LookupState.Found)
        lookup.close()
    }

    @Test
    fun scheduledLocalRetryIsCancelledWhenTrackChanges() = runTest {
        val clock = testClock(this)
        val limiter = ProviderRateLimiter(clock)
        limiter.blockFor("p", 5_000L)
        val calls = IntArray(1)
        val requestedTitles = mutableListOf<String>()
        val provider = FakeProvider("p", counter = calls) { currentTrack ->
            requestedTitles += currentTrack.title
            found("p", lines(10_000, textPrefix = currentTrack.title))
        }
        val lookup = service(this, listOf(provider), limiter = limiter)

        lookup.update(snapshot(title = "Old track"))
        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue(lookup.state.value is LookupState.Searching)
        assertEquals(0, calls[0])

        val newTrack = snapshot(title = "New track")
        advanceTimeBy(1_000L)
        lookup.update(newTrack)
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(0, calls[0])
        advanceTimeBy(1L)
        advanceUntilIdle()

        assertEquals(1, calls[0])
        assertEquals(listOf("New track"), requestedTitles)
        val found = lookup.state.value as LookupState.Found
        assertEquals(newTrack.track.identityKey, found.identity)
        assertTrue(found.lyrics.syncedLines.first().text.startsWith("New track"))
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
    fun rateLimitedMissExpiresEarlierThanNotFoundMiss() {
        var now = 0L
        val cache = LyricsCache(clock = MonotonicClock { now })
        cache.put("p", "limited", FetchResult.Miss("p", "RateLimited"))
        cache.put("p", "missing", FetchResult.Miss("p", "NotFound"))

        now = LyricsCache.DEFAULT_RATE_LIMITED_TTL_MS
        assertNull("429 result has a short negative TTL", cache.get("p", "limited"))
        assertNotNull("ordinary misses keep their longer TTL", cache.get("p", "missing"))

        now = LyricsCache.DEFAULT_MISS_TTL_MS
        assertNull(cache.get("p", "missing"))
    }

    @Test
    fun rateLimiterSchedulesRetryUntilTokenIsAvailable() = runTest {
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
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(0, calls[0])
        assertTrue(lookup.state.value is LookupState.Searching)

        // The same active lookup retries at 5s, when one token has refilled.
        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(0, calls[0])
        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(1, calls[0])
        assertTrue(lookup.state.value is LookupState.Found)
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
    fun diagnosticsDistinguishSyncedAndPlainFoundResults() = runTest {
        val provider = FakeProvider("p") { currentTrack ->
            if (currentTrack.title == "Plain") {
                FetchResult.Found("p", Lyrics(plainText = "lyrics without timestamps"))
            } else {
                found("p", lines(10_000L))
            }
        }
        val lookup = service(this, listOf(provider))

        lookup.update(snapshot(title = "Plain"))
        advanceUntilIdle()
        assertEquals("p=found:plain", lookup.diagnostics.value.last().providerSummary)
        assertEquals("p", lookup.diagnostics.value.last().selectedProviderId)

        lookup.update(snapshot(title = "Synced"))
        advanceUntilIdle()
        assertEquals("p=found:synced", lookup.diagnostics.value.last().providerSummary)
        assertEquals("p", lookup.diagnostics.value.last().selectedProviderId)
        lookup.close()
    }

    @Test
    fun diagnosticsReportNoSelectionWhenFoundCandidateIsRejected() = runTest {
        val provider = FakeProvider("p") {
            FetchResult.Found("p", lines(10_000L), durationMs = 100_000L)
        }
        val lookup = service(this, listOf(provider))

        lookup.update(snapshot(durationMs = 200_000L))
        advanceUntilIdle()

        val diagnostic = lookup.diagnostics.value.last()
        assertEquals("p=found:synced", diagnostic.providerSummary)
        assertNull(diagnostic.selectedProviderId)
        lookup.close()
    }

    @Test
    fun selectedProviderIsRememberedAndPreferredOnNextPlayback() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val firstCalls = IntArray(1)
        val remembered = FakeProvider("remembered", priority = 0, counter = firstCalls) {
            found("remembered", lines(10_000, textPrefix = "remembered"))
        }
        val first = service(this, listOf(remembered), syncAdjustments = adjustments)
        val snap = snapshot(title = "Remember Provider", durationMs = 200_000)

        first.update(snap)
        advanceUntilIdle()
        val firstFound = first.state.value as LookupState.Found
        assertEquals("remembered", firstFound.providerId)
        assertEquals("remembered", adjustments.preferredProviderId(snap.track.identityKey))
        first.close()

        val rememberedCalls = IntArray(1)
        val otherCalls = IntArray(1)
        val rememberedAgain = FakeProvider("remembered", priority = 9, counter = rememberedCalls) {
            found("remembered", lines(10_000, textPrefix = "remembered"))
        }
        val other = FakeProvider("other", priority = 0, counter = otherCalls) {
            found("other", lines(10_000, textPrefix = "other"))
        }
        val second = service(this, listOf(rememberedAgain, other), syncAdjustments = adjustments)
        second.update(snap)
        advanceUntilIdle()

        val secondFound = second.state.value as LookupState.Found
        assertEquals("remembered", secondFound.providerId)
        assertEquals("remembered0", secondFound.lyrics.syncedLines.first().text)
        assertEquals(1, rememberedCalls[0])
        assertEquals(1, otherCalls[0])
        second.close()
    }

    @Test
    fun preferredProviderFallsBackAndMemoryMovesToReplacement() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val snap = snapshot(title = "Preferred Failure", durationMs = 200_000)
        val identity = snap.track.identityKey
        adjustments.rememberProvider(identity, "preferred")

        val preferred = FakeProvider("preferred", priority = 0) {
            FetchResult.Failed("preferred", "offline")
        }
        val fallback = FakeProvider("fallback", priority = 1) {
            found("fallback", lines(10_000, textPrefix = "fallback"))
        }
        val lookup = service(this, listOf(preferred, fallback), syncAdjustments = adjustments)
        lookup.update(snap)
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertEquals("fallback", found.providerId)
        assertEquals("fallback", adjustments.preferredProviderId(identity))
        lookup.close()
    }

    @Test
    fun characterSyncedProviderBeatsRememberedProviderAndIsRemembered() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val snap = snapshot(title = "Character Sync Priority", durationMs = 200_000L)
        val identity = snap.track.identityKey
        adjustments.rememberProvider(identity, "remembered")

        val remembered = FakeProvider("remembered", priority = 0) {
            found("remembered", lines(10_000, 20_000))
        }
        val character = FakeProvider("character", priority = 1) {
            found("character", characterSyncLyrics())
        }
        val lookup = service(this, listOf(remembered, character), syncAdjustments = adjustments)
        lookup.update(snap)
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertEquals("character", found.providerId)
        assertTrue(found.lyrics.hasCharacterSync)
        assertEquals("character", adjustments.preferredProviderId(identity))
        lookup.close()
    }

    @Test
    fun wordSyncedProviderBeatsRememberedLineProviderAndIsRemembered() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val snap = snapshot(title = "Word Sync Priority", durationMs = 200_000L)
        val identity = snap.track.identityKey
        adjustments.rememberProvider(identity, "remembered")

        val remembered = FakeProvider("remembered", priority = 0) {
            found("remembered", lines(10_000, 20_000))
        }
        val word = FakeProvider("word", priority = 1) {
            found("word", wordTimedLyrics())
        }
        val lookup = service(this, listOf(remembered, word), syncAdjustments = adjustments)
        lookup.update(snap)
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertEquals("word", found.providerId)
        assertEquals(LyricSyncGranularity.WORD, found.lyrics.syncGranularity)
        assertEquals("word", adjustments.preferredProviderId(identity))
        lookup.close()
    }

    @Test
    fun characterSyncedCachedProviderBeatsRememberedCachedProvider() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val snap = snapshot(title = "Character Cache Priority", durationMs = 200_000L)
        val identity = snap.track.identityKey
        val cache = LyricsCache()
        cache.put("remembered", identity, FetchResult.Found("remembered", lines(10_000, 20_000)))
        cache.put("character", identity, FetchResult.Found("character", characterSyncLyrics()))
        adjustments.rememberProvider(identity, "remembered")

        val remembered = FakeProvider("remembered", priority = 0) {
            throw AssertionError("cache hit must not fetch the remembered provider")
        }
        val character = FakeProvider("character", priority = 1) {
            throw AssertionError("cache hit must not fetch the character provider")
        }
        val lookup = service(
            this,
            listOf(remembered, character),
            cache = cache,
            syncAdjustments = adjustments
        )
        lookup.update(snap)
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertEquals("character", found.providerId)
        assertTrue(found.lyrics.hasCharacterSync)
        assertEquals("character", adjustments.preferredProviderId(identity))
        lookup.close()
    }

    @Test
    fun cachedPreferredProviderWinsWithoutFetchingOnNextPlayback() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val snap = snapshot(title = "Preferred Cache", durationMs = 200_000)
        val identity = snap.track.identityKey
        val cache = LyricsCache()
        cache.put("remembered", identity, FetchResult.Found("remembered", lines(10_000, textPrefix = "remembered")))
        cache.put("other", identity, FetchResult.Found("other", lines(10_000, textPrefix = "other")))
        adjustments.rememberProvider(identity, "remembered")

        val rememberedCalls = IntArray(1)
        val otherCalls = IntArray(1)
        val remembered = FakeProvider("remembered", priority = 9, counter = rememberedCalls) {
            throw AssertionError("cache hit must not fetch the remembered provider")
        }
        val other = FakeProvider("other", priority = 0, counter = otherCalls) {
            throw AssertionError("cache hit must not fetch the other provider")
        }
        val lookup = service(this, listOf(remembered, other), cache = cache, syncAdjustments = adjustments)
        lookup.update(snap)
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertEquals("remembered", found.providerId)
        assertEquals("remembered0", found.lyrics.syncedLines.first().text)
        assertEquals(0, rememberedCalls[0])
        assertEquals(0, otherCalls[0])
        lookup.close()
    }

    @Test
    fun rejectingCurrentProviderSwitchesToCachedSyncedAlternative() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val callsA = IntArray(1)
        val callsB = IntArray(1)
        val a = FakeProvider("a", priority = 0, counter = callsA) {
            found("a", lines(10_000, textPrefix = "a"))
        }
        val b = FakeProvider("b", priority = 1, counter = callsB) {
            found("b", lines(10_000, textPrefix = "b"))
        }
        val lookup = service(this, listOf(a, b), syncAdjustments = adjustments)
        val snap = snapshot(title = "Reject Cached Alternate", durationMs = 200_000)

        lookup.update(snap)
        advanceUntilIdle()
        val initial = lookup.state.value as LookupState.Found
        assertEquals("a", initial.providerId)
        assertEquals("a", adjustments.preferredProviderId(snap.track.identityKey))

        lookup.rejectCurrentProvider()

        val switched = lookup.state.value as LookupState.Found
        assertEquals("b", switched.providerId)
        assertEquals("b0", switched.lyrics.syncedLines.single().text)
        assertEquals(setOf("a"), adjustments.rejectedProviderIds(snap.track.identityKey))
        assertEquals("b", adjustments.preferredProviderId(snap.track.identityKey))
        assertEquals(1, callsA[0])
        assertEquals(1, callsB[0])
        lookup.close()
    }

    @Test
    fun rejectingCurrentProviderSearchesProviderThatMissedGraceWindow() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val callsA = IntArray(1)
        val callsB = IntArray(1)
        val a = FakeProvider("a", priority = 0, counter = callsA) {
            found("a", lines(10_000, textPrefix = "a"))
        }
        val b = FakeProvider("b", priority = 1, counter = callsB, delayMs = 3_000L) {
            found("b", lines(10_000, textPrefix = "b"))
        }
        val lookup = service(this, listOf(a, b), syncAdjustments = adjustments)
        val snap = snapshot(title = "Reject Slow Alternate", durationMs = 200_000)

        lookup.update(snap)
        advanceUntilIdle()
        val initial = lookup.state.value as LookupState.Found
        assertEquals("a", initial.providerId)
        assertEquals(1, callsA[0])
        assertEquals(1, callsB[0])

        lookup.rejectCurrentProvider()
        assertTrue(lookup.state.value is LookupState.Searching)
        advanceUntilIdle()

        val switched = lookup.state.value as LookupState.Found
        assertEquals("b", switched.providerId)
        assertEquals("b0", switched.lyrics.syncedLines.single().text)
        assertEquals(1, callsA[0])
        assertEquals(2, callsB[0])
        lookup.close()
    }

    @Test
    fun rejectingLastProviderHidesLyricsAndStaysRejectedForNextPlayback() = runTest {
        val adjustments = LyricsSyncAdjustments()
        val calls = IntArray(1)
        val provider = FakeProvider("only", priority = 0, counter = calls) {
            found("only", lines(10_000))
        }
        val lookup = service(this, listOf(provider), syncAdjustments = adjustments)
        val snap = snapshot(title = "Only Rejected Provider", durationMs = 200_000)

        lookup.update(snap)
        advanceUntilIdle()
        assertTrue(lookup.state.value is LookupState.Found)

        lookup.rejectCurrentProvider()
        assertFalse(lookup.state.value is LookupState.Found)
        assertNull(adjustments.preferredProviderId(snap.track.identityKey))
        advanceUntilIdle()
        assertTrue(lookup.state.value is LookupState.NotFound)

        // Updating the same identity does not retry the rejected provider.
        advanceTimeBy(10_001L)
        lookup.update(snap)
        advanceUntilIdle()
        assertEquals(1, calls[0])
        assertTrue(lookup.state.value is LookupState.NotFound)
        lookup.close()

        // Next playback with the same adjustments also skips the rejected provider.
        val nextCalls = IntArray(1)
        val nextProvider = FakeProvider("only", priority = 0, counter = nextCalls) {
            found("only", lines(10_000))
        }
        val nextLookup = service(this, listOf(nextProvider), syncAdjustments = adjustments)
        nextLookup.update(snap)
        advanceUntilIdle()
        assertEquals(0, nextCalls[0])
        assertTrue(nextLookup.state.value is LookupState.NotFound)
        nextLookup.close()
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
    fun nextAvailableAtHonorsBlockIntervalAndTokenRefillWithoutConsuming() {
        var now = 100L
        val limiter = ProviderRateLimiter({ now }, burst = 1.0, refillPerSecond = 0.5)
        limiter.setMinimumIntervalMs("p", 5_000L)
        assertTrue(limiter.tryAcquire("p"))
        limiter.blockFor("p", 3_000L)

        assertEquals(5_100L, limiter.nextAvailableAtMs("p"))
        assertEquals(5_100L, limiter.nextAvailableAtMs("p"))
        assertEquals(0.0, limiter.availableTokens("p"), 0.0001)
        now = 5_099L
        assertFalse(limiter.tryAcquire("p"))
        now = 5_100L
        assertTrue(limiter.tryAcquire("p"))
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
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("the hard floor applies across tracks even with limiter OFF", 1, calls[0])
        assertTrue(lookup.state.value is LookupState.Searching)

        advanceTimeBy(27_999L)
        runCurrent()
        assertEquals(1, calls[0])
        advanceTimeBy(1L) // first request was at 2s; the 30s spacing floor expires now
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
    fun providerMarkupIsCleanedBeforePublishingTheResult() = runTest {
        val provider = FakeProvider("p") {
            FetchResult.Found(
                providerId = "p",
                lyrics = Lyrics(
                    syncedLines = listOf(
                        SyncedLine(
                            startMs = 0L,
                            endMs = 2_000L,
                            text = "<i>Hello</i>,world &amp; friends"
                        )
                    )
                )
            )
        }
        val lookup = service(this, listOf(provider))

        lookup.update(snapshot(title = "Markup cleanup"))
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertEquals("Hello, world & friends", found.lyrics.syncedLines.single().text)
        lookup.close()
    }

    @Test
    fun lookupAdoptsSyncedLyricsOverBetterDurationPlainCandidate() = runTest {
        val plain = FakeProvider("plain", priority = 0) {
            FetchResult.Found(
                providerId = "plain",
                lyrics = Lyrics(plainText = "plain lyrics"),
                durationMs = 200_000L
            )
        }
        val synced = FakeProvider("synced", priority = 1) {
            FetchResult.Found(
                providerId = "synced",
                lyrics = lines(10_000L, 20_000L),
                durationMs = 200_300L
            )
        }
        val lookup = service(this, listOf(plain, synced))

        lookup.update(snapshot(title = "Synced wins", durationMs = 200_000L))
        advanceUntilIdle()

        val found = lookup.state.value as LookupState.Found
        assertTrue(found.lyrics.isSynced)
        assertEquals("line0", found.lyrics.syncedLines.first().text)
        lookup.close()
    }

    @Test
    fun raceKeepsSearchingAfterPlainResultUntilSyncedProviderResponds() = runTest {
        val race = LyricsLookupRace()
        val duration = 200_000L
        val attempts = listOf(
            LyricsLookupRace.Attempt("plain", 0, duration) {
                FetchResult.Found("plain", Lyrics(plainText = "provisional plain"))
            },
            LyricsLookupRace.Attempt("slow-sync", 1, duration) {
                delay(3_000L)
                found("slow-sync", lines(10_000, textPrefix = "synchronized"))
            }
        )

        val outcome = race.run(track(durationMs = duration), attempts, testClock(this))

        assertTrue(outcome.allResponded)
        assertFalse(outcome.graceExpired)
        assertEquals("slow-sync", outcome.best?.providerId)
        assertEquals(3_000L, testScheduler.currentTime)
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
