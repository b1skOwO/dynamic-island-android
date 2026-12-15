package jp.co.kosku.dynamicisland.lyrics.cache

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.core.time.SystemMonotonicClock
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult

/**
 * Bounded LRU cache keyed by provider and canonical track identity.
 * Negative and plain-only results expire so later catalog updates can upgrade them.
 */
class LyricsCache(
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val missTtlMs: Long = DEFAULT_MISS_TTL_MS,
    private val plainTtlMs: Long = DEFAULT_PLAIN_TTL_MS
) {
    private data class Entry(val result: FetchResult, val expiresAtMs: Long?)

    private val maxEntries = maxEntries.coerceAtLeast(1)
    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > this@LyricsCache.maxEntries
    }

    @Synchronized
    fun get(providerId: String, identity: String): FetchResult? {
        val entry = entries[key(providerId, identity)] ?: return null
        if (entry.expiresAtMs != null && clock.nowMs() >= entry.expiresAtMs) {
            entries.remove(key(providerId, identity))
            return null
        }
        return entry.result
    }

    @Synchronized
    fun put(providerId: String, identity: String, result: FetchResult) {
        val now = clock.nowMs()
        val ttl = when (result) {
            is FetchResult.Found -> if (result.lyrics.isSynced) null else plainTtlMs
            is FetchResult.Miss -> missTtlMs
            is FetchResult.Failed -> return
        }
        val expiry = ttl?.let { now + it.coerceAtLeast(0L) }
        entries[key(providerId, identity)] = Entry(result, expiry)
    }

    @Synchronized
    fun size(): Int {
        val now = clock.nowMs()
        entries.entries.removeAll { (_, entry) -> entry.expiresAtMs?.let { now >= it } == true }
        return entries.size
    }

    @Synchronized
    fun clear() = entries.clear()

    fun key(providerId: String, identity: String): String = "$providerId|$identity"

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
        const val DEFAULT_MISS_TTL_MS = 10 * 60_000L
        const val DEFAULT_PLAIN_TTL_MS = 10 * 60_000L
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
    enabled: Boolean = true
) {
    private data class Bucket(var tokens: Double, var lastRefillMs: Long)

    private var enabledState = enabled
    private val buckets = HashMap<String, Bucket>()

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (enabledState == enabled) return
        enabledState = enabled
        buckets.clear()
    }

    @Synchronized
    fun tryAcquire(providerId: String): Boolean {
        if (!enabledState) return true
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
