package jp.co.kosku.dynamicisland.service

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import jp.co.kosku.dynamicisland.core.foreground.ForegroundAppSnapshot
import jp.co.kosku.dynamicisland.core.foreground.ForegroundAppTracker
import jp.co.kosku.dynamicisland.core.foreground.ForegroundEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Reads activity lifecycle transitions from UsageStatsManager and retains the
 * resumed activity stack when a poll contains no new events. Tracking pause and
 * stop events lets an underlying app remain foreground when a popup activity is
 * opened above it in multi-window mode.
 */
class UsageStatsForegroundAppMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val tracker = ForegroundAppTracker()
    private var lastQueryEndMs: Long? = null

    suspend fun poll(): String? = pollSnapshot()?.currentForegroundPackage

    suspend fun pollSnapshot(): ForegroundAppSnapshot? = withContext(Dispatchers.IO) {
        val usageStatsManager = appContext.getSystemService(UsageStatsManager::class.java)
        if (usageStatsManager == null) {
            reset()
            return@withContext null
        }

        val nowMs = System.currentTimeMillis()
        val queryStartMs = lastQueryEndMs
            ?.minus(CURSOR_OVERLAP_MS)
            ?: (nowMs - BOOTSTRAP_LOOKBACK_MS).coerceAtLeast(0L)

        try {
            val usageEvents = usageStatsManager.queryEvents(queryStartMs, nowMs)
            val foregroundEvents = mutableListOf<ForegroundEvent>()
            val event = UsageEvents.Event()
            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                val isResumed = when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> true
                    UsageEvents.Event.ACTIVITY_PAUSED,
                    UsageEvents.Event.ACTIVITY_STOPPED -> false
                    else -> continue
                }
                val packageName = event.packageName ?: continue
                if (packageName.isBlank()) continue
                foregroundEvents += ForegroundEvent(
                    packageName = packageName,
                    timestampMs = event.timeStamp,
                    isResumed = isResumed,
                    activityClassName = event.className
                )
            }
            ensureActive()
            tracker.consume(foregroundEvents)
            lastQueryEndMs = nowMs
            tracker.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            reset()
            null
        } catch (_: Exception) {
            reset()
            null
        }
    }

    fun reset() {
        tracker.reset()
        lastQueryEndMs = null
    }

    private companion object {
        const val BOOTSTRAP_LOOKBACK_MS = 6L * 60L * 60L * 1000L
        const val CURSOR_OVERLAP_MS = 500L
    }
}
