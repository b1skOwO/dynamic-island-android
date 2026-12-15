package jp.co.kosku.dynamicisland.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val STALE_HIDDEN_APP_LABEL = "アプリ一覧に見つかりません"

internal data class HiddenAppRecord(
    val packageName: String,
    val label: String?,
    val enabled: Boolean,
    val hasCode: Boolean
)

internal data class HiddenAppEntry(
    val packageName: String,
    val label: String,
    val isStale: Boolean = false
)

internal fun normalizeHiddenAppLabel(packageName: String, rawLabel: String?): String {
    if (rawLabel == null || rawLabel.isBlank() || rawLabel == packageName) {
        return packageName
    }
    return rawLabel
}

internal fun mapInstalledApps(
    records: List<HiddenAppRecord>,
    selfPackageName: String?
): List<HiddenAppEntry> {
    val seenPackages = HashSet<String>()
    val entries = ArrayList<HiddenAppEntry>()
    records.forEach { record ->
        val packageName = record.packageName
        if (selfPackageName != null && packageName == selfPackageName) return@forEach
        if (!record.enabled || !record.hasCode) return@forEach
        if (!seenPackages.add(packageName)) return@forEach
        entries.add(
            HiddenAppEntry(
                packageName = packageName,
                label = normalizeHiddenAppLabel(packageName, record.label)
            )
        )
    }
    return entries.sortedWith(
        compareBy<HiddenAppEntry> { it.label.lowercase() }.thenBy { it.packageName }
    )
}

internal fun buildHiddenAppEntries(
    installedEntries: List<HiddenAppEntry>,
    selectedPackageIds: Set<String>,
    staleLabel: String = STALE_HIDDEN_APP_LABEL
): List<HiddenAppEntry> {
    val installedPackages = installedEntries.mapTo(HashSet()) { it.packageName }
    val staleEntries = selectedPackageIds
        .filterNot { it in installedPackages }
        .sorted()
        .map { packageName ->
            HiddenAppEntry(
                packageName = packageName,
                label = staleLabel,
                isStale = true
            )
        }
    return installedEntries + staleEntries
}

internal fun toggleHiddenAppSelection(
    selectedPackageIds: Set<String>,
    packageName: String
): Set<String> = if (packageName in selectedPackageIds) {
    selectedPackageIds - packageName
} else {
    selectedPackageIds + packageName
}

@Composable
fun HiddenAppsPickerDialog(
    selectedPackageIds: Set<String>,
    onSelectionChanged: (Set<String>) -> Unit,
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<HiddenAppEntry>?>(null) }

    LaunchedEffect(context) {
        val appContext = context.applicationContext
        apps = withContext(Dispatchers.IO) {
            loadInstalledApps(appContext)
        }
    }

    val entries = remember(apps, selectedPackageIds) {
        buildHiddenAppEntries(
            installedEntries = apps.orEmpty(),
            selectedPackageIds = selectedPackageIds
        )
    }

    val toggle: (String) -> Unit = { packageName ->
        onSelectionChanged(toggleHiddenAppSelection(selectedPackageIds, packageName))
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("非表示にするアプリ") },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
            ) {
                if (apps == null) {
                    item {
                        Text(
                            text = "読み込み中…",
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                } else if (entries.isEmpty()) {
                    item {
                        Text(
                            text = "選択できるアプリがありません",
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                } else {
                    items(entries, key = { it.packageName }) { entry ->
                        val checked = entry.packageName in selectedPackageIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { toggle(entry.packageName) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { toggle(entry.packageName) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (entry.isStale) "${entry.label}: ${entry.packageName}" else entry.label
                                )
                                Text(
                                    text = entry.packageName,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text("閉じる")
            }
        }
    )
}

private fun loadInstalledApps(context: Context): List<HiddenAppEntry> = try {
    val packageManager = context.packageManager
    val applicationInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getInstalledApplications(
            PackageManager.ApplicationInfoFlags.of(0L)
        )
    } else {
        @Suppress("DEPRECATION")
        packageManager.getInstalledApplications(0)
    }
    val records = applicationInfos.map { appInfo ->
        val rawLabel: String? = try {
            packageManager.getApplicationLabel(appInfo)?.toString()
        } catch (_: Exception) {
            null
        }
        HiddenAppRecord(
            packageName = appInfo.packageName,
            label = rawLabel,
            enabled = appInfo.enabled,
            hasCode = (appInfo.flags and ApplicationInfo.FLAG_HAS_CODE) != 0
        )
    }
    mapInstalledApps(
        records = records,
        selfPackageName = context.packageName
    )
} catch (_: Exception) {
    emptyList()
}
