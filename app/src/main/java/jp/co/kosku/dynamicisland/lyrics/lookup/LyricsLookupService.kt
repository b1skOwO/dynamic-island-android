package jp.co.kosku.dynamicisland.lyrics.lookup

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.cache.LyricsCache
import jp.co.kosku.dynamicisland.lyrics.cache.ProviderRateLimiter
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.model.identityKey
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Non-blocking lyrics lookup facade.
 *
 * [update] is cheap and safe to call every frame: it only starts work when the
 * track identity changes, and a search only begins after the identity has been
 * stable for [settleMs]. Generation + identity checks guarantee that results
 * from an old track never reach the UI.
 *
 * All work runs on the dispatcher of the injected [scope]; production passes
 * `Dispatchers.Default`. Providers that perform blocking IO must switch to
 * `Dispatchers.IO` themselves, so tests can inject fake providers with virtual
 * delays. No network / parsing / ranking happens on the UI thread.
 */
class LyricsLookupService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    providers: List<LyricsProvider>,
    private val cache: LyricsCache = LyricsCache(),
    private val rateLimiter: ProviderRateLimiter,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val providerTimeoutMs: Long = DEFAULT_PROVIDER_TIMEOUT_MS,
    private val race: LyricsLookupRace = LyricsLookupRace()
) {

    private val providers = providers.sortedBy { it.priority }

    private val _state = MutableStateFlow<LookupState>(LookupState.Idle)
    val state: StateFlow<LookupState> = _state.asStateFlow()

    private var generation = 0L
    private var settleJob: Job? = null
    private var currentIdentity: String? = null

    @Volatile
    private var closed = false

    /** Number of provider fetches started; exposed for diagnostics / tests. */
    @Volatile
    var fetchCount: Int = 0
        private set

    /** Cheap, non-blocking. Call from the frame/poll loop. */
    fun update(snapshot: MediaSnapshot?) {
        if (closed) return
        if (snapshot == null) {
            clear()
            return
        }
        val track = snapshot.track
        if (track.title.isBlank() || track.artist.isBlank()) {
            settleJob?.cancel()
            settleJob = null
            currentIdentity = null
            generation += 1
            _state.value = LookupState.NotFound(INVALID_METADATA_IDENTITY)
            return
        }
        val identity = track.identityKey
        if (identity == currentIdentity) return

        settleJob?.cancel()
        generation += 1
        val myGeneration = generation
        currentIdentity = identity
        _state.value = LookupState.Settling(identity, clock.nowMs())

        settleJob = scope.launch {
            delay(settleMs)
            if (closed || myGeneration != generation) return@launch
            performLookup(track, identity, myGeneration)
        }
    }

    private suspend fun performLookup(track: LyricsTrack, identity: String, myGeneration: Long) {
        if (closed || myGeneration != generation) return

        // 1) cache first: no network when anything is cached.
        val cached = providers.mapNotNull { cache.get(it.id, identity) }
        val cachedFound = cached.filterIsInstance<FetchResult.Found>().firstOrNull()
        if (cachedFound != null) {
            publishIfCurrent(identity, myGeneration) {
                LookupState.Found(identity, cachedFound.lyrics)
            }
            return
        }
        if (cached.size == providers.size && cached.all { it is FetchResult.Miss }) {
            publishIfCurrent(identity, myGeneration) { LookupState.NotFound(identity) }
            return
        }

        // 2) only providers that are not cached and within the rate limit.
        val attempts = mutableListOf<LyricsLookupRace.Attempt>()
        var rateLimited = 0
        for (provider in providers) {
            if (cache.get(provider.id, identity) != null) continue
            if (!rateLimiter.tryAcquire(provider.id)) {
                rateLimited++
                continue
            }
            attempts += LyricsLookupRace.Attempt(
                providerId = provider.id,
                priority = provider.priority,
                durationMs = track.durationMs
            ) {
                fetchWithTimeout(provider, track)
            }
        }

        if (attempts.isEmpty()) {
            publishIfCurrent(identity, myGeneration) {
                LookupState.Failed(identity, "RateLimited($rateLimited)")
            }
            return
        }

        publishIfCurrent(identity, myGeneration) {
            LookupState.Searching(identity, myGeneration)
        }

        val outcome = try {
            race.run(track, attempts, clock)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            publishIfCurrent(identity, myGeneration) {
                LookupState.Failed(identity, error.message ?: "RaceFailure")
            }
            return
        }

        // Cache stable outcomes only (Found and deterministic Miss).
        for (result in outcome.results) {
            when (result) {
                is FetchResult.Found -> cache.put(result.providerId, identity, result)
                is FetchResult.Miss -> cache.put(result.providerId, identity, result)
                is FetchResult.Failed -> Unit
            }
        }

        if (closed || myGeneration != generation) return

        val best = outcome.best
        _state.value = when {
            best != null -> LookupState.Found(identity, best.lyrics)
            outcome.results.isNotEmpty() && outcome.results.all { it is FetchResult.Failed } ->
                LookupState.Failed(identity, "AllProvidersFailed")
            else -> LookupState.NotFound(identity)
        }
    }

    private suspend fun fetchWithTimeout(provider: LyricsProvider, track: LyricsTrack): FetchResult {
        fetchCount += 1
        return try {
            withTimeoutOrNull(providerTimeoutMs) {
                provider.fetch(track)
            } ?: FetchResult.Failed(provider.id, "Timeout")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            FetchResult.Failed(provider.id, error.message ?: error.javaClass.simpleName)
        }
    }

    private inline fun publishIfCurrent(
        identity: String,
        myGeneration: Long,
        crossinline stateProducer: () -> LookupState
    ) {
        if (closed || myGeneration != generation) return
        _state.value = stateProducer()
    }

    /** Cancels in-flight work and resets state. Safe to call repeatedly. */
    fun close() {
        closed = true
        generation += 1
        settleJob?.cancel()
        settleJob = null
        currentIdentity = null
        _state.value = LookupState.Idle
    }

    fun reset() {
        if (closed) return
        generation += 1
        settleJob?.cancel()
        settleJob = null
        currentIdentity = null
        _state.value = LookupState.Idle
    }

    private fun clear() {
        settleJob?.cancel()
        settleJob = null
        currentIdentity = null
        generation += 1
        _state.value = LookupState.Idle
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 2_000L
        const val DEFAULT_PROVIDER_TIMEOUT_MS = 8_000L
        const val INVALID_METADATA_IDENTITY = "invalid-metadata"
    }
}
