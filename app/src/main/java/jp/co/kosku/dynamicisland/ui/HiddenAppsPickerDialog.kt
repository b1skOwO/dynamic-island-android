package jp.co.kosku.dynamicisland.ui

import android.content.Context
import android.content.Intent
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

private data class HiddenAppEntry(
    val packageName: String,
    val label: String,
    val isStale: Boolean = false
)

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
            loadLauncherApps(appContext)
        }
    }

    val entries = remember(apps, selectedPackageIds) {
        val installed = apps.orEmpty()
        val installedPackages = installed.mapTo(HashSet()) { it.packageName }
        val staleEntries = selectedPackageIds
            .filterNot { it in installedPackages }
            .sorted()
            .map { packageName ->
                HiddenAppEntry(
                    packageName = packageName,
                    label = "アプリ一覧に見つかりません",
                    isStale = true
                )
            }
        installed + staleEntries
    }

    val toggle: (String) -> Unit = { packageName ->
        val updated = if (packageName in selectedPackageIds) {
            selectedPackageIds - packageName
        } else {
            selectedPackageIds + packageName
        }
        onSelectionChanged(updated)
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

private fun loadLauncherApps(context: Context): List<HiddenAppEntry> = try {
    val packageManager = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
    }
    val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
        )
    } else {
        @Suppress("DEPRECATION")
        packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }
    val appsByPackage = linkedMapOf<String, String>()
    resolveInfos.forEach { resolveInfo ->
        val packageName = resolveInfo.activityInfo?.packageName ?: return@forEach
        if (packageName == context.packageName || packageName in appsByPackage) return@forEach
        val label = resolveInfo.loadLabel(packageManager)
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: packageName
        appsByPackage[packageName] = label
    }
    appsByPackage
        .map { (packageName, label) -> HiddenAppEntry(packageName, label) }
        .sortedWith(compareBy<HiddenAppEntry> { it.label.lowercase() }.thenBy { it.packageName })
} catch (_: Exception) {
    emptyList()
}
