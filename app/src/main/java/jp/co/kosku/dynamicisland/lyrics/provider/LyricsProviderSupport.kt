package jp.co.kosku.dynamicisland.lyrics.provider

import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal val JSON_QUERY_HEADERS: Map<String, String> = mapOf("Accept" to "application/json")

internal fun queryString(parameters: List<Pair<String, String>>): String =
    parameters.joinToString("&") { (key, value) ->
        "${URLEncoder.encode(key, Charsets.UTF_8.name())}=${URLEncoder.encode(value, Charsets.UTF_8.name())}"
    }

internal fun durationSeconds(durationMs: Long): Long =
    if (durationMs > 0L && durationMs <= Long.MAX_VALUE - 500L) (durationMs + 500L) / 1_000L else 0L

internal fun jsonLong(value: JSONObject, key: String): Long? {
    val raw = value.opt(key) ?: return null
    if (raw == JSONObject.NULL) return null
    return when (raw) {
        is Number -> raw.toLong()
        is String -> raw.trim().toLongOrNull()
        else -> null
    }
}

internal fun jsonBoolean(value: JSONObject, key: String): Boolean {
    val raw = value.opt(key) ?: return false
    return when (raw) {
        is Boolean -> raw
        is Number -> raw.toInt() != 0
        is String -> raw.equals("true", ignoreCase = true) || raw.trim() == "1"
        else -> false
    }
}

internal fun parseRetryAfterMs(
    headers: Map<String, String>,
    nowMs: Long = System.currentTimeMillis()
): Long? {
    val raw = headers.entries
        .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
        ?.value
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    raw.toLongOrNull()?.let { seconds ->
        if (seconds < 0L) return null
        return if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L
    }
    return try {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        val time = format.parse(raw)?.time ?: return null
        (time - nowMs).coerceAtLeast(0L)
    } catch (_: Exception) {
        null
    }
}
