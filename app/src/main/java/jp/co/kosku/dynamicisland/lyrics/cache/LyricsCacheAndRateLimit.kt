package jp.co.kosku.dynamicisland.lyrics.cache

import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.core.time.SystemMonotonicClock
import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import kotlin.math.ceil

/**
 * Bounded LRU cache keyed by provider and canonical track identity.
 * Negative and plain-only results expire so later catalog updates can upgrade them.
 */
class LyricsCache(
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val missTtlMs: Long = DEFAULT_MISS_TTL_MS,
    private val plainTtlMs: Long = DEFAULT_PLAIN_TTL_MS,
    private val rateLimitedTtlMs: Long = DEFAULT_RATE_LIMITED_TTL_MS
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
            is FetchResult.Miss -> if (result.reason == RATE_LIMITED_REASON) rateLimitedTtlMs else missTtlMs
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
        const val DEFAULT_RATE_LIMITED_TTL_MS = 30_000L
        const val RATE_LIMITED_REASON = "RateLimited"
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
    private val minimumIntervalsMs = HashMap<String, Long>()
    private val lastHardAcquiredAtMs = HashMap<String, Long>()
    private val blockedUntilMs = HashMap<String, Long>()

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (enabledState == enabled) return
        enabledState = enabled
        buckets.clear()
    }

    @Synchronized
    fun tryAcquire(providerId: String): Boolean {
        val now = clock.nowMs()
        if (now < (blockedUntilMs[providerId] ?: Long.MIN_VALUE)) return false
        val minimumIntervalMs = minimumIntervalsMs[providerId] ?: 0L
        val lastAcquiredAtMs = lastHardAcquiredAtMs[providerId]
        if (minimumIntervalMs > 0L && lastAcquiredAtMs != null &&
            (now - lastAcquiredAtMs).coerceAtLeast(0L) < minimumIntervalMs
        ) return false

        if (!enabledState) {
            if (minimumIntervalMs > 0L) lastHardAcquiredAtMs[providerId] = now
            return true
        }
        val bucket = buckets.getOrPut(providerId) { Bucket(burst, now) }
        val elapsedMs = (now - bucket.lastRefillMs).coerceAtLeast(0L)
        if (elapsedMs > 0) {
            bucket.tokens = (bucket.tokens + elapsedMs / 1000.0 * refillPerSecond).coerceAtMost(burst)
            bucket.lastRefillMs = now
        }
        if (bucket.tokens < 1.0) return false
        bucket.tokens -= 1.0
        if (minimumIntervalMs > 0L) lastHardAcquiredAtMs[providerId] = now
        return true
    }

    /**
     * Returns the earliest monotonic time at which [providerId] can be acquired.
     * This is observational only: it does not refill or consume the token bucket.
     */
    @Synchronized
    fun nextAvailableAtMs(providerId: String): Long {
        val now = clock.nowMs()
        var availableAt = maxOf(now, blockedUntilMs[providerId] ?: now)

        val minimumIntervalMs = minimumIntervalsMs[providerId] ?: 0L
        val lastAcquiredAtMs = lastHardAcquiredAtMs[providerId]
        if (minimumIntervalMs > 0L && lastAcquiredAtMs != null) {
            availableAt = maxOf(availableAt, saturatedAdd(lastAcquiredAtMs, minimumIntervalMs))
        }

        if (enabledState) {
            val bucket = buckets[providerId]
            val tokens = if (bucket == null) burst else {
                val elapsedMs = (now - bucket.lastRefillMs).coerceAtLeast(0L)
                (bucket.tokens + elapsedMs / 1000.0 * refillPerSecond).coerceAtMost(burst)
            }
            if (tokens < 1.0) {
                if (burst < 1.0 || refillPerSecond <= 0.0) return Long.MAX_VALUE
                val waitMs = ceil((1.0 - tokens) / refillPerSecond * 1_000.0)
                    .toLong().coerceAtLeast(1L)
                availableAt = maxOf(availableAt, saturatedAdd(now, waitMs))
            }
        }
        return availableAt
    }

    /** Applies a non-bypassable spacing floor, even when the user disables the token bucket. */
    @Synchronized
    fun setMinimumIntervalMs(providerId: String, intervalMs: Long) {
        if (intervalMs <= 0L) minimumIntervalsMs.remove(providerId)
        else minimumIntervalsMs[providerId] = intervalMs
    }

    /** Blocks future attempts for [durationMs]; the current track is never retried here. */
    @Synchronized
    fun blockFor(providerId: String, durationMs: Long) {
        if (durationMs <= 0L) return
        val now = clock.nowMs()
        val until = if (now > Long.MAX_VALUE - durationMs) Long.MAX_VALUE else now + durationMs
        blockedUntilMs[providerId] = maxOf(blockedUntilMs[providerId] ?: Long.MIN_VALUE, until)
    }

    @Synchronized
    fun availableTokens(providerId: String): Double {
        val now = clock.nowMs()
        val bucket = buckets[providerId] ?: return burst
        val elapsedMs = (now - bucket.lastRefillMs).coerceAtLeast(0L)
        return (bucket.tokens + elapsedMs / 1000.0 * refillPerSecond).coerceAtMost(burst)
    }

    @Synchronized
    fun reset() {
        buckets.clear()
        lastHardAcquiredAtMs.clear()
        blockedUntilMs.clear()
    }

    private fun saturatedAdd(value: Long, increment: Long): Long =
        if (increment > 0L && value > Long.MAX_VALUE - increment) Long.MAX_VALUE else value + increment
}
