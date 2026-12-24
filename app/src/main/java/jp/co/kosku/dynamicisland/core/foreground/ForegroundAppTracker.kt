package jp.co.kosku.dynamicisland.core.foreground

private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

data class ForegroundEvent(
    val packageName: String,
    val timestampMs: Long,
    val isResumed: Boolean,
    val activityClassName: String? = null
)

data class ForegroundAppSnapshot(
    val currentForegroundPackage: String?,
    val resumedPackages: Set<String>
)

class ForegroundAppTracker {

    private data class ActivityKey(
        val packageName: String,
        val activityClassName: String?
    )

    private val resumedActivities = LinkedHashSet<ActivityKey>()
    private var latestEventTimestampMs: Long? = null

    var currentForegroundPackage: String? = null
        private set

    /** Packages that still have at least one resumed activity (including behind a popup). */
    val resumedPackages: Set<String>
        get() = resumedActivities.mapTo(LinkedHashSet()) { it.packageName }

    fun consume(events: List<ForegroundEvent>) {
        if (events.isEmpty()) return

        for (event in events.sortedBy { it.timestampMs }) {
            if (event.packageName.isBlank() || event.packageName == SYSTEM_UI_PACKAGE) continue
            val floor = latestEventTimestampMs
            if (floor != null && event.timestampMs < floor) continue
            latestEventTimestampMs = event.timestampMs

            val key = ActivityKey(
                packageName = event.packageName,
                activityClassName = event.activityClassName?.takeIf { it.isNotBlank() }
            )
            if (event.isResumed) {
                // Move a newly resumed activity to the top of the stack. Overlapping
                // polls can replay the same resume event, so re-adding is idempotent.
                resumedActivities.remove(key)
                resumedActivities.add(key)
            } else if (!resumedActivities.remove(key) && key.activityClassName == null) {
                // Some sources omit the class name; a package-only pause still clears
                // that package's resumed entries.
                resumedActivities.removeAll { it.packageName == key.packageName }
            }
        }
        currentForegroundPackage = resumedActivities.lastOrNull()?.packageName
    }

    fun snapshot(): ForegroundAppSnapshot =
        ForegroundAppSnapshot(currentForegroundPackage, resumedPackages)

    fun reset() {
        resumedActivities.clear()
        latestEventTimestampMs = null
        currentForegroundPackage = null
    }
}

fun shouldHideOverlay(
    hideWhenSelectedAppOpen: Boolean = false,
    hasUsageAccess: Boolean = false,
    hiddenAppPackages: Set<String> = emptySet(),
    currentForegroundPackage: String? = null,
    resumedPackages: Set<String> = emptySet()
): Boolean {
    if (!hideWhenSelectedAppOpen || !hasUsageAccess) return false
    if (hiddenAppPackages.isEmpty()) return false
    val current = currentForegroundPackage?.takeIf { it.isNotBlank() }
    if (current != null && current in hiddenAppPackages) return true
    return resumedPackages.any { it.isNotBlank() && it in hiddenAppPackages }
}
