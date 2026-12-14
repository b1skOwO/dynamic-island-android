package jp.co.kosku.dynamicisland.lyrics.cache

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult

/**
 * Bounded LRU cache keyed by `providerId|trackIdentity`.
 * Only Found and definitive Miss results are cached (transient failures are not).
 */
class LyricsCache(maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    private val maxEntries = maxEntries.coerceAtLeast(1)
    private val entries = object : LinkedHashMap<String, FetchResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FetchResult>?): Boolean =
            size > this@LyricsCache.maxEntries
    }

    @Synchronized
    fun get(providerId: String, identity: String): FetchResult? = entries[key(providerId, identity)]

    @Synchronized
    fun put(providerId: String, identity: String, result: FetchResult) {
        when (result) {
            is FetchResult.Found, is FetchResult.Miss -> entries[key(providerId, identity)] = result
            is FetchResult.Failed -> Unit
        }
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()

    fun key(providerId: String, identity: String): String = "$providerId|$identity"

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
    }
}

/**
 * Per-provider token bucket: burst of [burst] requests, then refills at
 * [refillPerSecond]. Time is injected so tests stay deterministic.
 */
class ProviderRateLimiter(
    private val clock: MonotonicClock,
    private val burst: Double = 10.0,
    private val refillPerSecond: Double = 0.5,
    private val enabled: Boolean = true
) {

    private data class Bucket(var tokens: Double, var lastRefillMs: Long)

    private val buckets = HashMap<String, Bucket>()

    @Synchronized
    fun tryAcquire(providerId: String): Boolean {
        if (!enabled) return true
        val now = clock.nowMs()
        val bucket = buckets.getOrPut(providerId) { Bucket(burst, now) }
        val elapsedMs = (now - bucket.lastRefillMs).coerceAtLeast(0L)
        if (elapsedMs > 0) {
            bucket.tokens = (bucket.tokens + elapsedMs / 1000.0 * refillPerSecond).coerceAtMost(burst)
            bucket.lastRefillMs = now
        }
        if (bucket.tokens < 1.0) return false
        bucket.tokens -= 1.0
        return true
    }

    @Synchronized
    fun availableTokens(providerId: String): Double {
        val now = clock.nowMs()
        val bucket = buckets[providerId] ?: return burst
        val elapsedMs = (now - bucket.lastRefillMs).coerceAtLeast(0L)
        return (bucket.tokens + elapsedMs / 1000.0 * refillPerSecond).coerceAtMost(burst)
    }

    @Synchronized
    fun reset() = buckets.clear()
}
