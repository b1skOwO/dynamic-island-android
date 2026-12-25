package jp.co.kosku.dynamicisland.lyrics.lookup

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.cache.LyricsCache
import jp.co.kosku.dynamicisland.lyrics.cache.ProviderRateLimiter
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.model.identityKey
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsProvider
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsCandidate
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsRanker
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustments
import jp.co.kosku.dynamicisland.lyrics.text.LyricsTextCleaner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class LyricsLookupDiagnostic(
    val title: String,
    val artist: String,
    val providerSummary: String,
    val elapsedMs: Long,
    /** Provider actually adopted for this lookup, or null when ranking selected nothing. */
    val selectedProviderId: String? = null,
    val occurredAtMs: Long = System.currentTimeMillis()
)

/** Non-blocking lyrics lookup facade. Results are always checked against the current identity/generation. */
class LyricsLookupService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    providers: List<LyricsProvider>,
    private val cache: LyricsCache = LyricsCache(),
    private val rateLimiter: ProviderRateLimiter,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val providerTimeoutMs: Long = DEFAULT_PROVIDER_TIMEOUT_MS,
    private val race: LyricsLookupRace = LyricsLookupRace(),
    private val syncAdjustments: LyricsSyncAdjustments = LyricsSyncAdjustments()
) {
    private val providers = providers.sortedBy { it.priority }
    private val _state = MutableStateFlow<LookupState>(LookupState.Idle)
    val state: StateFlow<LookupState> = _state.asStateFlow()
    private val _diagnostics = MutableStateFlow<List<LyricsLookupDiagnostic>>(emptyList())
    val diagnostics: StateFlow<List<LyricsLookupDiagnostic>> = _diagnostics.asStateFlow()
    private val _petitLyricsSuspectedUnavailable = MutableStateFlow(false)
    val petitLyricsSuspectedUnavailable: StateFlow<Boolean> = _petitLyricsSuspectedUnavailable.asStateFlow()
    private val diagnosticsLock = Any()
    private var consecutivePetitLyricsNoSongs = 0
    private var generation = 0L
    private var activeJob: Job? = null
    private var currentIdentity: String? = null
    private var currentTrack: LyricsTrack? = null
    private var lastAttemptAtMs = Long.MIN_VALUE
    private val exhaustedRetryKeys = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    @Volatile private var closed = false
    @Volatile var fetchCount: Int = 0
        private set

    /** Cheap, non-blocking. Call from media callbacks; repeated snapshots do not re-fetch immediately. */
    fun update(snapshot: MediaSnapshot?) {
        if (closed) return
        if (snapshot == null) { clear(); return }
        val track = snapshot.track
        if (track.title.isBlank() || track.artist.isBlank()) {
            activeJob?.cancel(); activeJob = null
            currentIdentity = null
            currentTrack = null
            generation += 1
            exhaustedRetryKeys.clear()
            _state.value = LookupState.NotFound(INVALID_METADATA_IDENTITY)
            return
        }
        val identity = track.identityKey
        currentTrack = track
        if (identity == currentIdentity) {
            maybeRefreshExpired(identity, track)
            return
        }
        activeJob?.cancel()
        generation += 1
        exhaustedRetryKeys.clear()
        val myGeneration = generation
        currentIdentity = identity
        lastAttemptAtMs = Long.MIN_VALUE
        _state.value = LookupState.Settling(identity, clock.nowMs())
        activeJob = scope.launch {
            delay(settleMs)
            if (!isCurrent(identity, myGeneration)) return@launch
            performLookup(track, identity, myGeneration)
        }
    }

    private fun maybeRefreshExpired(identity: String, track: LyricsTrack) {
        if (activeJob?.isActive == true || !shouldRefresh(identity)) return
        val now = clock.nowMs()
        if (lastAttemptAtMs != Long.MIN_VALUE && now - lastAttemptAtMs < MIN_RETRY_COOLDOWN_MS) return
        val myGeneration = generation
        activeJob = scope.launch {
            if (isCurrent(identity, myGeneration)) performLookup(track, identity, myGeneration)
        }
    }

    private fun shouldRefresh(identity: String): Boolean {
        if (_state.value !is LookupState.NotFound && _state.value !is LookupState.Failed &&
            !((_state.value as? LookupState.Found)?.lyrics?.isSynced == false)
        ) return false
        val rejected = syncAdjustments.rejectedProviderIds(identity)
        val eligible = providers.filterNot { it.id in rejected }
        if (eligible.isEmpty()) return false
        val cached = eligible.map { it.id to cache.get(it.id, identity) }
        if (cached.any { (_, result) -> result is FetchResult.Found && result.lyrics.isSynced }) return false
        // A still-valid negative entry is a short-lived terminal result; expired entries read as null.
        return cached.any { (providerId, result) ->
            (result is FetchResult.Found && !result.lyrics.isSynced) ||
                (result == null && (identity to providerId) !in exhaustedRetryKeys)
        }
    }

    private suspend fun performLookup(track: LyricsTrack, identity: String, myGeneration: Long) {
        while (isCurrent(identity, myGeneration)) {
            val retryAtMs = performLookupRound(track, identity, myGeneration) ?: return
            if (retryAtMs == Long.MAX_VALUE) return
            val waitMs = (retryAtMs - clock.nowMs()).coerceAtLeast(1L)
            delay(waitMs)
            if (!isCurrent(identity, myGeneration)) return
        }
    }

    /** Performs one provider round and returns a same-job retry deadline when throttled. */
    private suspend fun performLookupRound(
        track: LyricsTrack,
        identity: String,
        myGeneration: Long
    ): Long? {
        if (!isCurrent(identity, myGeneration)) return null
        val lookupStartedAtMs = clock.nowMs()
        lastAttemptAtMs = lookupStartedAtMs
        val rejected = syncAdjustments.rejectedProviderIds(identity)
        val preferredProviderId = syncAdjustments.preferredProviderId(identity)
            ?.takeIf { it !in rejected }
        val cached = providers.associate { provider ->
            provider.id to if (provider.id in rejected) null else cache.get(provider.id, identity)
        }
        val cachedSynced = selectCachedFound(
            track,
            cached,
            synced = true,
            preferredProviderId = preferredProviderId
        )
        if (cachedSynced != null) {
            if (isCurrent(identity, myGeneration)) {
                _state.value = LookupState.Found(identity, cachedSynced.lyrics, cachedSynced.providerId)
                rememberSelectedProvider(identity, cachedSynced)
            }
            return null
        }
        val cachedPlain = selectCachedFound(track, cached, synced = false)
        if (cachedPlain != null) {
            // Visible as a provisional result; it does not prevent a fresh synchronized lookup.
            publishIfCurrent(identity, myGeneration) {
                LookupState.Found(identity, cachedPlain.lyrics, cachedPlain.providerId)
            }
        }

        val attempts = mutableListOf<LyricsLookupRace.Attempt>()
        var rateLimited = 0
        val retryAtMs = AtomicLong(Long.MAX_VALUE)
        fun noteRateLimit(providerId: String) {
            val availableAt = rateLimiter.nextAvailableAtMs(providerId)
            retryAtMs.updateAndGet { current -> minOf(current, availableAt) }
        }
        for (provider in providers) {
            if (provider.id in rejected) continue
            val existing = cached[provider.id]
            if (existing is FetchResult.Miss) {
                val retryingRateLimitedMiss = existing.reason == LyricsCache.RATE_LIMITED_REASON &&
                    clock.nowMs() >= rateLimiter.nextAvailableAtMs(provider.id)
                if (cachedPlain == null && !retryingRateLimitedMiss) {
                    if (existing.reason == LyricsCache.RATE_LIMITED_REASON) noteRateLimit(provider.id)
                    continue
                }
            }
            if (existing is FetchResult.Found && existing.lyrics.isSynced) continue
            if ((identity to provider.id) in exhaustedRetryKeys) continue
            if (!rateLimiter.tryAcquire(provider.id)) {
                rateLimited++
                noteRateLimit(provider.id)
                continue
            }
            attempts += LyricsLookupRace.Attempt(provider.id, provider.priority, track.durationMs) {
                var result = fetchWithTimeout(provider, track)
                val retryKey = identity to provider.id
                RETRY_DELAYS_MS.forEach { retryDelay ->
                    if (result !is FetchResult.Failed || result.error == LOCAL_RETRY_RATE_LIMITED) return@Attempt result
                    delay(retryDelay)
                    if (!rateLimiter.tryAcquire(provider.id)) {
                        noteRateLimit(provider.id)
                        return@Attempt FetchResult.Failed(provider.id, LOCAL_RETRY_RATE_LIMITED)
                    }
                    result = fetchWithTimeout(provider, track)
                }
                if (result is FetchResult.Failed && result.error != LOCAL_RETRY_RATE_LIMITED) exhaustedRetryKeys.add(retryKey)
                else exhaustedRetryKeys.remove(retryKey)
                result
            }
        }
        if (attempts.isEmpty()) {
            val retryAt = retryAtMs.get()
            if (retryAt != Long.MAX_VALUE) {
                if (cachedPlain == null) publishIfCurrent(identity, myGeneration) {
                    LookupState.Searching(identity, myGeneration)
                }
                return retryAt
            }
            if (rateLimited > 0 && cachedPlain == null) publishIfCurrent(identity, myGeneration) {
                LookupState.Failed(identity, "RateLimited($rateLimited)")
            } else if (cachedPlain == null) {
                publishIfCurrent(identity, myGeneration) { LookupState.NotFound(identity) }
            }
            return null
        }

        if (cachedPlain == null) {
            publishIfCurrent(identity, myGeneration) { LookupState.Searching(identity, myGeneration) }
        }
        val outcome = try {
            race.run(track, attempts, clock)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            publishIfCurrent(identity, myGeneration) { LookupState.Failed(identity, error.message ?: "RaceFailure") }
            return null
        }
        outcome.results.forEach { result ->
            when (result) {
                is FetchResult.Found, is FetchResult.Miss -> {
                    val providerId = providerIdOf(result)
                    cache.put(providerId, identity, result)
                    exhaustedRetryKeys.remove(identity to providerId)
                    if (result is FetchResult.Miss && result.reason == LyricsCache.RATE_LIMITED_REASON) {
                        rateLimiter.blockFor(
                            providerId,
                            (result.retryAfterMs ?: DEFAULT_RATE_LIMITED_RETRY_MS).coerceAtLeast(1L)
                        )
                        noteRateLimit(providerId)
                    }
                }
                is FetchResult.Failed -> Unit
            }
        }
        if (!isCurrent(identity, myGeneration)) return null
        val preferredFound = preferredProviderId?.let { providerId ->
            outcome.results
                .filterIsInstance<FetchResult.Found>()
                .firstOrNull { it.providerId == providerId && it.lyrics.isSynced }
        }
        val outcomeBest = outcome.best
        val best = when {
            preferredFound == null -> outcomeBest
            outcomeBest == null -> preferredFound
            outcomeBest.lyrics.syncGranularity > preferredFound.lyrics.syncGranularity -> outcomeBest
            else -> preferredFound
        }
        val selected = best ?: cachedPlain
        recordDiagnostic(
            track = track,
            results = outcome.results,
            elapsedMs = (clock.nowMs() - lookupStartedAtMs).coerceAtLeast(0L),
            selectedProviderId = selected?.let(::providerIdOf)
        )
        _state.value = when {
            best != null -> LookupState.Found(identity, best.lyrics, best.providerId)
            cachedPlain != null -> LookupState.Found(identity, cachedPlain.lyrics, cachedPlain.providerId)
            retryAtMs.get() != Long.MAX_VALUE -> LookupState.Searching(identity, myGeneration)
            outcome.results.isNotEmpty() && outcome.results.all { it is FetchResult.Failed } ->
                LookupState.Failed(identity, "AllProvidersFailed")
            else -> LookupState.NotFound(identity)
        }
        if (best?.lyrics?.isSynced == true) {
            rememberSelectedProvider(identity, best)
        }
        return if (best?.lyrics?.isSynced == true) null else retryAtMs.get().takeIf { it != Long.MAX_VALUE }
    }

    private fun selectCachedFound(
        track: LyricsTrack,
        cached: Map<String, FetchResult?>,
        synced: Boolean,
        preferredProviderId: String? = null
    ): FetchResult.Found? {
        val entries = providers.mapNotNull { provider ->
            val found = cached[provider.id] as? FetchResult.Found ?: return@mapNotNull null
            if (found.lyrics.isSynced != synced) return@mapNotNull null
            LyricsCandidate(
                providerId = provider.id,
                priority = provider.priority,
                lyrics = found.lyrics,
                durationMs = found.durationMs
            ) to found
        }
        if (entries.isEmpty()) return null
        val best = LyricsRanker.selectBest(track, entries.map { it.first })
        val preferred = preferredProviderId?.let { providerId ->
            entries.firstOrNull { it.first.providerId == providerId }
        }
        val ranked = entries.firstOrNull { it.first.providerId == best?.providerId }
        val selected = when {
            ranked == null -> preferred
            preferred == null -> ranked
            ranked.first.lyrics.syncGranularity > preferred.first.lyrics.syncGranularity -> ranked
            else -> preferred
        }
        return (selected ?: entries.first()).second
    }

    private fun rememberSelectedProvider(identity: String, found: FetchResult.Found) {
        if (found.lyrics.isSynced) {
            syncAdjustments.rememberProvider(identity, found.providerId)
        }
    }

    /**
     * Rejects the provider currently being displayed for the active track and
     * switches to the next best result. The rejection is persisted per track,
     * so later lookups skip that provider as well. If no timed alternative is
     * cached, the rejected lyrics are removed immediately and the remaining
     * providers are searched without the settle delay.
     */
    fun rejectCurrentProvider() {
        if (closed) return
        val state = _state.value as? LookupState.Found ?: return
        val identity = currentIdentity ?: return
        val track = currentTrack ?: return
        if (state.identity != identity) return
        val providerId = state.providerId ?: return
        if (!syncAdjustments.rejectProvider(identity, providerId)) return

        activeJob?.cancel()
        activeJob = null
        generation += 1
        val myGeneration = generation
        exhaustedRetryKeys.clear()

        val rejected = syncAdjustments.rejectedProviderIds(identity)
        val preferredProviderId = syncAdjustments.preferredProviderId(identity)
            ?.takeIf { it !in rejected }
        val cached = providers.associate { provider ->
            provider.id to if (provider.id in rejected) null else cache.get(provider.id, identity)
        }
        val cachedSynced = selectCachedFound(
            track,
            cached,
            synced = true,
            preferredProviderId = preferredProviderId
        )
        if (cachedSynced != null) {
            _state.value = LookupState.Found(identity, cachedSynced.lyrics, cachedSynced.providerId)
            rememberSelectedProvider(identity, cachedSynced)
            return
        }
        _state.value = LookupState.Searching(identity, myGeneration)
        lastAttemptAtMs = clock.nowMs()
        activeJob = scope.launch {
            performLookup(track, identity, myGeneration)
        }
    }

    private suspend fun fetchWithTimeout(provider: LyricsProvider, track: LyricsTrack): FetchResult {
        fetchCount += 1
        return try {
            val result = withTimeoutOrNull(providerTimeoutMs) { provider.fetch(track) }
                ?: FetchResult.Failed(provider.id, "Timeout")
            // Clean before the provider results race and are cached, so ranking and
            // all later cache hits see the same display text.
            if (result is FetchResult.Found) {
                result.copy(lyrics = LyricsTextCleaner.clean(result.lyrics))
            } else {
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            FetchResult.Failed(provider.id, error.message ?: error.javaClass.simpleName)
        }
    }

    private fun isCurrent(identity: String, myGeneration: Long): Boolean =
        !closed && myGeneration == generation && identity == currentIdentity

    private inline fun publishIfCurrent(identity: String, myGeneration: Long, crossinline stateProducer: () -> LookupState) {
        if (isCurrent(identity, myGeneration)) _state.value = stateProducer()
    }

    private fun providerIdOf(result: FetchResult): String = when (result) {
        is FetchResult.Found -> result.providerId
        is FetchResult.Miss -> result.providerId
        is FetchResult.Failed -> result.providerId
    }

    private fun recordDiagnostic(
        track: LyricsTrack,
        results: List<FetchResult>,
        elapsedMs: Long,
        selectedProviderId: String?
    ) {
        val petitResult = results.lastOrNull { providerIdOf(it) == PETITLYRICS_PROVIDER_ID }
        synchronized(diagnosticsLock) {
            when (petitResult) {
                is FetchResult.Miss -> {
                    consecutivePetitLyricsNoSongs =
                        if (petitResult.reason == "NoSongs") consecutivePetitLyricsNoSongs + 1 else 0
                }
                is FetchResult.Found -> consecutivePetitLyricsNoSongs = 0
                is FetchResult.Failed -> {
                    if (petitResult.error !in SYNTHETIC_RACE_FAILURES) consecutivePetitLyricsNoSongs = 0
                }
                null -> Unit
            }
            _petitLyricsSuspectedUnavailable.value =
                consecutivePetitLyricsNoSongs >= PETITLYRICS_EMPTY_RESPONSE_THRESHOLD
            val details = results.joinToString(" / ") { result ->
                val name = providerIdOf(result)
                val status = when (result) {
                    is FetchResult.Found ->
                        if (result.lyrics.isSynced) "found:synced" else "found:plain"
                    is FetchResult.Miss -> "miss:${result.reason}"
                    is FetchResult.Failed -> "failed:${result.error.take(48)}"
                }
                "$name=$status"
            }
            val record = LyricsLookupDiagnostic(
                title = track.title,
                artist = track.artist,
                providerSummary = details.ifBlank { "no provider response" },
                elapsedMs = elapsedMs,
                selectedProviderId = selectedProviderId
            )
            _diagnostics.value = (_diagnostics.value + record).takeLast(MAX_DIAGNOSTICS)
        }
    }

    fun close() {
        closed = true
        generation += 1
        activeJob?.cancel(); activeJob = null
        currentIdentity = null
        currentTrack = null
        exhaustedRetryKeys.clear()
        _state.value = LookupState.Idle
    }

    fun reset() {
        if (closed) return
        generation += 1
        activeJob?.cancel(); activeJob = null
        currentIdentity = null
        currentTrack = null
        lastAttemptAtMs = Long.MIN_VALUE
        exhaustedRetryKeys.clear()
        _state.value = LookupState.Idle
    }

    private fun clear() {
        activeJob?.cancel(); activeJob = null
        currentIdentity = null
        currentTrack = null
        generation += 1
        lastAttemptAtMs = Long.MIN_VALUE
        exhaustedRetryKeys.clear()
        _state.value = LookupState.Idle
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 2_000L
        // A provider may use up to 15s, but LyricsLookupRace's 12s global deadline cancels first.
        const val DEFAULT_PROVIDER_TIMEOUT_MS = 15_000L
        const val INVALID_METADATA_IDENTITY = "invalid-metadata"
        const val MIN_RETRY_COOLDOWN_MS = 10_000L
        const val MAX_DIAGNOSTICS = 20
        const val PETITLYRICS_EMPTY_RESPONSE_THRESHOLD = 3
        const val PETITLYRICS_PROVIDER_ID = "petitlyrics"
        const val DEFAULT_RATE_LIMITED_RETRY_MS = 30_000L
        private const val LOCAL_RETRY_RATE_LIMITED = "RetryRateLimited"
        private val SYNTHETIC_RACE_FAILURES = setOf("Deadline", "GraceExpired", "Cancelled")
        val RETRY_DELAYS_MS = longArrayOf(500L)
    }
}
