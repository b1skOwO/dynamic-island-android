package jp.co.kosku.dynamicisland.core.foreground

private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

data class ForegroundEvent(
    val packageName: String,
    val timestampMs: Long,
    val isResumed: Boolean
)

class ForegroundAppTracker {

    var currentForegroundPackage: String? = null
        private set

    private var latestResumedTimestampMs: Long? = null

    fun consume(events: List<ForegroundEvent>) {
        if (events.isEmpty()) return

        var newestTimestamp = latestResumedTimestampMs
        var newestPackage: String? = null

        for (event in events.sortedBy { it.timestampMs }) {
            if (!event.isResumed || event.packageName == SYSTEM_UI_PACKAGE) continue
            val floor = newestTimestamp
            if (floor != null && event.timestampMs < floor) continue
            newestTimestamp = event.timestampMs
            newestPackage = event.packageName
        }

        if (newestPackage != null) {
            currentForegroundPackage = newestPackage
            latestResumedTimestampMs = newestTimestamp
        }
    }

    fun reset() {
        currentForegroundPackage = null
        latestResumedTimestampMs = null
    }
}

fun shouldHideOverlay(
    hideWhenSelectedAppOpen: Boolean = false,
    hasUsageAccess: Boolean = false,
    hiddenAppPackages: Set<String> = emptySet(),
    currentForegroundPackage: String? = null
): Boolean {
    if (!hideWhenSelectedAppOpen || !hasUsageAccess) return false
    if (hiddenAppPackages.isEmpty()) return false
    val current = currentForegroundPackage?.takeIf { it.isNotBlank() } ?: return false
    return current in hiddenAppPackages
}
