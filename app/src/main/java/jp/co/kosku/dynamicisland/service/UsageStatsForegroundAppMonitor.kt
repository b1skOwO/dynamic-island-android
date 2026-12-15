package jp.co.kosku.dynamicisland.service

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import jp.co.kosku.dynamicisland.core.foreground.ForegroundAppTracker
import jp.co.kosku.dynamicisland.core.foreground.ForegroundEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Reads foreground activity transitions from UsageStatsManager and retains the
 * last known resumed package when a poll contains no new events.
 */
class UsageStatsForegroundAppMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val tracker = ForegroundAppTracker()
    private var lastQueryEndMs: Long? = null

    suspend fun poll(): String? = withContext(Dispatchers.IO) {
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
            val resumedEvents = mutableListOf<ForegroundEvent>()
            val event = UsageEvents.Event()
            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                if (event.eventType != UsageEvents.Event.ACTIVITY_RESUMED) continue
                val packageName = event.packageName ?: continue
                if (packageName.isBlank()) continue
                resumedEvents += ForegroundEvent(
                    packageName = packageName,
                    timestampMs = event.timeStamp,
                    isResumed = true
                )
            }
            ensureActive()
            tracker.consume(resumedEvents)
            lastQueryEndMs = nowMs
            tracker.currentForegroundPackage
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
