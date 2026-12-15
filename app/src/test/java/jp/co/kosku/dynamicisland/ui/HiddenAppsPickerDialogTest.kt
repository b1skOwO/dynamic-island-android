package jp.co.kosku.dynamicisland.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenAppsPickerDialogTest {
    @Test
    fun mapInstalledApps_includesPackageFromRecordsWithoutLauncherFiltering() {
        val records = listOf(
            HiddenAppRecord(
                packageName = "com.example.arbitrary",
                label = "Arbitrary",
                enabled = true,
                hasCode = true
            )
        )
        val entries = mapInstalledApps(records, selfPackageName = "com.example.self")
        assertEquals(
            listOf(HiddenAppEntry("com.example.arbitrary", "Arbitrary")),
            entries
        )
    }

    @Test
    fun mapInstalledApps_excludesSelfDisabledAndNoCodeRecords() {
        val records = listOf(
            HiddenAppRecord("com.self", "Self", enabled = true, hasCode = true),
            HiddenAppRecord("com.disabled", "Disabled", enabled = false, hasCode = true),
            HiddenAppRecord("com.nocode", "NoCode", enabled = true, hasCode = false),
            HiddenAppRecord("com.good", "Good", enabled = true, hasCode = true)
        )
        val entries = mapInstalledApps(records, selfPackageName = "com.self")
        assertEquals(
            listOf(HiddenAppEntry("com.good", "Good")),
            entries
        )
    }

    @Test
    fun mapInstalledApps_keepsFirstDuplicateAndNormalizesLabels() {
        val records = listOf(
            HiddenAppRecord("com.dup", "First Label", enabled = true, hasCode = true),
            HiddenAppRecord("com.dup", "Second Label", enabled = true, hasCode = true),
            HiddenAppRecord("com.null", null, enabled = true, hasCode = true),
            HiddenAppRecord("com.blank", "   ", enabled = true, hasCode = true),
            HiddenAppRecord("com.same", "com.same", enabled = true, hasCode = true),
            HiddenAppRecord("com.normal", "Normal", enabled = true, hasCode = true)
        )
        val entries = mapInstalledApps(records, selfPackageName = "com.self")
        assertEquals(5, entries.size)
        val byPackage = entries.associateBy { it.packageName }
        assertEquals("First Label", byPackage.getValue("com.dup").label)
        assertEquals("com.null", byPackage.getValue("com.null").label)
        assertEquals("com.blank", byPackage.getValue("com.blank").label)
        assertEquals("com.same", byPackage.getValue("com.same").label)
        assertEquals("Normal", byPackage.getValue("com.normal").label)
    }

    @Test
    fun mapInstalledApps_sortsByLowercasedLabelThenPackageName() {
        val records = listOf(
            HiddenAppRecord("com.zeta", "alpha", enabled = true, hasCode = true),
            HiddenAppRecord("com.alpha", "Alpha", enabled = true, hasCode = true),
            HiddenAppRecord("com.beta", "Beta", enabled = true, hasCode = true),
            HiddenAppRecord("com.empty", null, enabled = true, hasCode = true)
        )
        val entries = mapInstalledApps(records, selfPackageName = null)
        assertEquals(
            listOf(
                HiddenAppEntry("com.alpha", "Alpha"),
                HiddenAppEntry("com.zeta", "alpha"),
                HiddenAppEntry("com.beta", "Beta"),
                HiddenAppEntry("com.empty", "com.empty")
            ),
            entries
        )
    }

    @Test
    fun buildHiddenAppEntries_appendsSortedStaleEntriesAndDoesNotDuplicateInstalled() {
        val installedEntries = listOf(
            HiddenAppEntry("com.b", "B"),
            HiddenAppEntry("com.a", "A")
        )
        val selectedPackageIds = setOf("com.a", "com.zeta", "com.alpha", "com.beta")
        val result = buildHiddenAppEntries(installedEntries, selectedPackageIds)
        assertEquals(5, result.size)
        assertEquals(installedEntries, result.take(2))
        assertEquals(1, result.count { it.packageName == "com.a" })
        val staleEntries = result.drop(2)
        assertEquals(
            listOf("com.alpha", "com.beta", "com.zeta"),
            staleEntries.map { it.packageName }
        )
        staleEntries.forEach { entry ->
            assertEquals(STALE_HIDDEN_APP_LABEL, entry.label)
            assertTrue(entry.isStale)
        }
    }

    @Test
    fun toggleHiddenAppSelection_addsAndRemovesExactlyRequestedPackageWithoutMutatingInput() {
        val input = mutableSetOf("com.a", "com.b")
        val added = toggleHiddenAppSelection(input, "com.c")
        assertEquals(setOf("com.a", "com.b", "com.c"), added)
        assertEquals(setOf("com.a", "com.b"), input)
        val removed = toggleHiddenAppSelection(input, "com.a")
        assertEquals(setOf("com.b"), removed)
        assertEquals(setOf("com.a", "com.b"), input)
        val fromEmpty = toggleHiddenAppSelection(emptySet(), "com.x")
        assertEquals(setOf("com.x"), fromEmpty)
    }
}
