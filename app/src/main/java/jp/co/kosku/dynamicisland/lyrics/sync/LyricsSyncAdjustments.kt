package jp.co.kosku.dynamicisland.lyrics.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Per-song user adjustments: timing offset, rejected providers and the last used provider. */
data class LyricsSyncAdjustment(
    val offsetMs: Long = 0L,
    val rejectedProviderIds: Set<String> = emptySet(),
    val preferredProviderId: String? = null
) {
    val isEmpty: Boolean
        get() = offsetMs == 0L && rejectedProviderIds.isEmpty() && preferredProviderId.isNullOrBlank()
}

/**
 * In-memory synchronous store for per-identity adjustments.
 *
 * [persist] is invoked with a fresh immutable snapshot after every effective
 * change so the Android layer can save it to SharedPreferences. Keeping this
 * class free of Android types lets the lookup and timeline behavior be tested
 * on the JVM.
 */
class LyricsSyncAdjustments(
    initial: Map<String, LyricsSyncAdjustment> = emptyMap(),
    private val persist: (Map<String, LyricsSyncAdjustment>) -> Unit = {}
) {
    private val lock = Any()
    private val _entries = MutableStateFlow(normalize(initial))
    val entries: StateFlow<Map<String, LyricsSyncAdjustment>> = _entries.asStateFlow()

    fun adjustment(identity: String): LyricsSyncAdjustment =
        _entries.value[identity] ?: LyricsSyncAdjustment()

    fun offsetMs(identity: String): Long = adjustment(identity).offsetMs

    fun rejectedProviderIds(identity: String): Set<String> =
        adjustment(identity).rejectedProviderIds

    fun preferredProviderId(identity: String): String? =
        adjustment(identity).preferredProviderId

    fun setOffset(identity: String, offsetMs: Long): Long = synchronized(lock) {
        setOffsetLocked(identity, offsetMs)
    }

    fun adjustOffset(identity: String, deltaMs: Long): Long = synchronized(lock) {
        val current = adjustment(identity).offsetMs
        val next = when {
            deltaMs > 0L && current > Long.MAX_VALUE - deltaMs -> Long.MAX_VALUE
            deltaMs < 0L && current < Long.MIN_VALUE - deltaMs -> Long.MIN_VALUE
            else -> current + deltaMs
        }
        setOffsetLocked(identity, next)
    }

    fun resetOffset(identity: String): Long = setOffset(identity, 0L)

    /** Adds [providerId] to the rejected set for [identity]; false when already rejected. */
    fun rejectProvider(identity: String, providerId: String): Boolean = synchronized(lock) {
        val key = identity.trim()
        val provider = providerId.trim()
        if (key.isEmpty() || provider.isEmpty()) return@synchronized false
        val current = adjustment(key)
        if (provider in current.rejectedProviderIds) return@synchronized false
        updateLocked(
            key,
            current.copy(
                rejectedProviderIds = current.rejectedProviderIds + provider,
                preferredProviderId = current.preferredProviderId.takeUnless { it == provider }
            )
        )
        true
    }

    /** Remembers the timed provider adopted for this song so later lookups can prefer it. */
    fun rememberProvider(identity: String, providerId: String): Boolean = synchronized(lock) {
        val key = identity.trim()
        val provider = providerId.trim()
        if (key.isEmpty() || provider.isEmpty()) return@synchronized false
        val current = adjustment(key)
        if (provider in current.rejectedProviderIds) return@synchronized false
        if (current.preferredProviderId == provider) return@synchronized false
        updateLocked(key, current.copy(preferredProviderId = provider))
        true
    }

    private fun setOffsetLocked(identity: String, offsetMs: Long): Long {
        val key = identity.trim()
        val clamped = clampOffset(offsetMs)
        if (key.isEmpty()) return clamped
        val current = adjustment(key)
        if (current.offsetMs == clamped) return clamped
        updateLocked(key, current.copy(offsetMs = clamped))
        return clamped
    }

    private fun updateLocked(identity: String, adjustment: LyricsSyncAdjustment) {
        val next = LinkedHashMap(_entries.value)
        if (adjustment.isEmpty) next.remove(identity) else next[identity] = adjustment
        if (next == _entries.value) return
        _entries.value = next
        persist(next)
    }

    companion object {
        const val MIN_OFFSET_MS = -10_000L
        const val MAX_OFFSET_MS = 10_000L
        const val OFFSET_STEP_MS = 250L

        internal fun clampOffset(offsetMs: Long): Long =
            offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)

        private fun normalize(
            initial: Map<String, LyricsSyncAdjustment>
        ): Map<String, LyricsSyncAdjustment> {
            val normalized = LinkedHashMap<String, LyricsSyncAdjustment>()
            initial.forEach { (rawIdentity, adjustment) ->
                val identity = rawIdentity.trim()
                if (identity.isEmpty()) return@forEach
                val offset = clampOffset(adjustment.offsetMs)
                val rejected = LinkedHashSet<String>()
                adjustment.rejectedProviderIds.forEach { rawProvider ->
                    rawProvider.trim().takeIf { it.isNotEmpty() }?.let(rejected::add)
                }
                val preferred = adjustment.preferredProviderId
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it !in rejected }
                val value = LyricsSyncAdjustment(offset, rejected, preferred)
                if (!value.isEmpty) normalized[identity] = value
            }
            return normalized
        }
    }
}

/** JSON encoding used by the SharedPreferences-backed Android store. */
object LyricsSyncAdjustmentCodec {
    fun encode(entries: Map<String, LyricsSyncAdjustment>): String {
        val root = JSONObject()
        entries.forEach { (identity, adjustment) ->
            if (identity.isBlank() || adjustment.isEmpty) return@forEach
            val item = JSONObject()
            if (adjustment.offsetMs != 0L) item.put("offsetMs", adjustment.offsetMs)
            if (adjustment.rejectedProviderIds.isNotEmpty()) {
                val rejected = JSONArray()
                adjustment.rejectedProviderIds.sorted().forEach(rejected::put)
                item.put("rejected", rejected)
            }
            adjustment.preferredProviderId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                item.put("preferredProviderId", it)
            }
            root.put(identity, item)
        }
        return root.toString()
    }

    fun decode(raw: String?): Map<String, LyricsSyncAdjustment> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, LyricsSyncAdjustment>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val identity = keys.next().trim()
                if (identity.isEmpty()) continue
                val item = root.optJSONObject(identity) ?: continue
                val offset = LyricsSyncAdjustments.clampOffset(item.optLong("offsetMs", 0L))
                val rejected = LinkedHashSet<String>()
                item.optJSONArray("rejected")?.let { array ->
                    for (index in 0 until array.length()) {
                        array.optString(index).trim().takeIf { it.isNotEmpty() }?.let(rejected::add)
                    }
                }
                val preferred = item.optString("preferredProviderId")
                    .trim()
                    .takeIf { it.isNotEmpty() && it !in rejected }
                val adjustment = LyricsSyncAdjustment(offset, rejected, preferred)
                if (!adjustment.isEmpty) result[identity] = adjustment
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
