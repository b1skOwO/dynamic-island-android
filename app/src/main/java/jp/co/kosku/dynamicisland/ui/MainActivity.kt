package jp.co.kosku.dynamicisland.ui

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import jp.co.kosku.dynamicisland.AppContainer
import jp.co.kosku.dynamicisland.DynamicIslandApp
import jp.co.kosku.dynamicisland.core.foreground.hasUsageStatsAccess
import jp.co.kosku.dynamicisland.domain.model.IslandContent
import jp.co.kosku.dynamicisland.domain.model.IslandUiState
import jp.co.kosku.dynamicisland.service.IslandNotificationService
import jp.co.kosku.dynamicisland.service.IslandOverlayService
import jp.co.kosku.dynamicisland.service.KickAudioCaptureService
import java.util.Locale
import kotlin.math.roundToInt

private const val TAG = "MainActivity"

private val AppColorScheme = darkColorScheme(
    primary = Color(0xFF8AB4FF),
    onPrimary = Color.Black,
    background = Color(0xFF0B0C10),
    onBackground = Color(0xFFF2F4F8),
    surface = Color(0xFF15161C),
    onSurface = Color(0xFFF2F4F8),
    surfaceVariant = Color(0xFF1D1F27),
    onSurfaceVariant = Color(0xFFB3B9C7),
    outline = Color(0xFF3A3D49)
)

private val PanelColor = Color(0xFF15161C)
private val TextSecondaryColor = Color(0xFFB3B9C7)
private val TextMutedColor = Color(0xFF7A8090)
private val AccentColor = Color(0xFF8AB4FF)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as DynamicIslandApp).container
        setContent {
            MaterialTheme(colorScheme = AppColorScheme) {
                Surface(modifier = Modifier.fillMaxSize().safeDrawingPadding(), color = MaterialTheme.colorScheme.background) {
                    SettingsScreen(container)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Safety net for MIUI/HyperOS: ask the system to rebind the listener
        // whenever the user returns to the app.
        try {
            val component = ComponentName(this, IslandNotificationService::class.java)
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && nm.isNotificationListenerAccessGranted(component)) {
                NotificationListenerService.requestRebind(component)
            }
        } catch (e: Exception) {
            Log.w(TAG, "requestRebind failed", e)
        }
    }
}

@Composable
private fun SettingsScreen(container: AppContainer) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by container.settings.state.collectAsState()
    val running by container.overlayRunning.collectAsState()
    val islandState by container.islandState.collectAsState()
    val lyricDiagnostics by container.lyrics.diagnostics.collectAsState()
    val petitLyricsSuspected by container.lyrics.petitLyricsSuspectedUnavailable.collectAsState()
    val kickCaptureActive by container.kickCaptureActive.collectAsState()
    val kickVisualizerFallbackActive by container.kickVisualizerFallbackActive.collectAsState()

    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var listenerGranted by remember { mutableStateOf(isListenerGranted(context)) }
    var notificationsGranted by remember { mutableStateOf(isNotificationPermissionGranted(context)) }
    var batteryIgnored by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var usageAccessGranted by remember { mutableStateOf(hasUsageStatsAccess(context)) }
    var showHiddenAppsPicker by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> notificationsGranted = granted }

    val kickProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val resultData = result.data
        if (result.resultCode == Activity.RESULT_OK && resultData != null) {
            container.settings.setKickBounceEnabled(true)
            KickAudioCaptureService.start(context, result.resultCode, resultData)
        } else {
            container.settings.setKickBounceEnabled(false)
            Toast.makeText(context, "音声キャプチャが許可されませんでした", Toast.LENGTH_SHORT).show()
        }
    }
    val requestKickProjection: () -> Unit = {
        try {
            val manager = context.getSystemService(MediaProjectionManager::class.java)
            if (manager != null) {
                kickProjectionLauncher.launch(manager.createScreenCaptureIntent())
            } else {
                container.settings.setKickBounceEnabled(false)
                Toast.makeText(context, "音声キャプチャを開始できません", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaProjection permission request failed", e)
            container.settings.setKickBounceEnabled(false)
            Toast.makeText(context, "音声キャプチャを開始できません", Toast.LENGTH_SHORT).show()
        }
    }
    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            requestKickProjection()
        } else {
            container.settings.setKickBounceEnabled(false)
            Toast.makeText(context, "マイク権限が必要です", Toast.LENGTH_SHORT).show()
        }
    }
    val requestKickCapture: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestKickProjection()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlayGranted = Settings.canDrawOverlays(context)
                listenerGranted = isListenerGranted(context)
                notificationsGranted = isNotificationPermissionGranted(context)
                batteryIgnored = isIgnoringBatteryOptimizations(context)
                usageAccessGranted = hasUsageStatsAccess(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val startOverlay: () -> Unit = {
        when {
            !Settings.canDrawOverlays(context) -> {
                openOverlaySettings(context)
            }
            !isListenerGranted(context) -> {
                openNotificationAccessSettings(context)
            }
            else -> IslandOverlayService.start(context)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Dynamic Island",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Xiaomi 13T / Android 15 (targetSdk 35, minSdk 31)",
                fontSize = 12.sp,
                color = TextMutedColor
            )
        }

        // ---- Status + start/stop ----
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (running) "オーバーレイ実行中" else "オーバーレイ停止中",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = describeIsland(islandState),
                            fontSize = 11.sp,
                            color = TextSecondaryColor
                        )
                    }
                    Switch(
                        checked = running,
                        onCheckedChange = { want ->
                            if (want) startOverlay() else IslandOverlayService.stop(context)
                        }
                    )
                }
                Button(
                    onClick = { if (running) IslandOverlayService.stop(context) else startOverlay() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (running) "オーバーレイを停止" else "オーバーレイを開始", fontSize = 14.sp)
                }
                Text(
                    text = "島は常駐フォアグラウンドサービス (specialUse) として表示されます。開始にはオーバーレイ権限と通知アクセスが必要です。",
                    fontSize = 10.sp,
                    color = TextMutedColor
                )
            }
        }

        // ---- Permission 1: overlay ----
        PermissionCard(
            title = "1. オーバーレイ表示",
            description = "SYSTEM_ALERT_WINDOW: 他のアプリの上に島を表示するために必要です。",
            granted = overlayGranted,
            buttonLabel = if (overlayGranted) "オーバーレイ設定を開く" else "オーバーレイを許可する",
            onClick = { openOverlaySettings(context) }
        )

        // ---- Permission 2: notification listener ----
        PermissionCard(
            title = "2. 通知へのアクセス",
            description = "NotificationListenerService: 通知アイコン・タイマー検出・メディアセッションの取得に必要です。",
            granted = listenerGranted,
            buttonLabel = if (listenerGranted) "通知アクセス設定を開く" else "通知アクセスを許可する",
            onClick = { openNotificationAccessSettings(context) }
        ) {
            TextButton(onClick = { rebindListener(context) }) {
                Text("リスナーを再バインド（MIUIの復旧用）", fontSize = 12.sp)
            }
            if (!notificationsGranted) {
                TextButton(onClick = {
                    try {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } catch (e: Exception) {
                        Log.w(TAG, "POST_NOTIFICATIONS request failed", e)
                    }
                }) {
                    Text("常駐通知の表示権限を許可 (Android 13+)", fontSize = 12.sp)
                }
            }
        }

        // ---- Xiaomi / MIUI guidance ----
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Xiaomi (MIUI / HyperOS) での追加設定",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Xiaomi端末では『バックグラウンドでのポップアップ画面の表示』と『バッテリーセーバー: 制限なし』を許可してください。" +
                        "MIUIはメモリ解放時に通知リスナーを切断することがあるため、本アプリでは再バインド要求と通知アクセス設定への案内を用意しています。",
                    fontSize = 12.sp,
                    color = TextSecondaryColor,
                    lineHeight = 18.sp
                )
                OutlinedButton(
                    onClick = { openAppDetails(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("アプリ情報を開く（バックグラウンドでのポップアップ表示 等）", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { requestIgnoreBatteryOptimizations(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (batteryIgnored) "バッテリー: 制限なし（許可済み）" else "バッテリーセーバー: 制限なしにする",
                        fontSize = 12.sp
                    )
                }
                OutlinedButton(
                    onClick = { openMiuiAutostart(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("MIUI 自動起動設定を開く", fontSize = 12.sp)
                }
                Text(
                    text = "設定のデフォルト値: 歌詞=ON / 単語同期=ON / タイムアウト=15秒 / キャッシュ=256件 / レート制限=burst 10・0.5 req/s / 新着通知展開=3秒",
                    fontSize = 10.sp,
                    color = TextMutedColor,
                    lineHeight = 15.sp
                )
            }
        }

        // ---- Settings ----
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "表示と歌詞の設定",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                SwitchRow(
                    title = "歌詞を表示",
                    subtitle = "PetitLyrics・LyricsPlus・Unison・LRCLIB・NetEaseから歌詞を取得して同期表示",
                    checked = settings.lyricsEnabled,
                    onCheckedChange = { container.settings.setLyricsEnabled(it) }
                )
                SwitchRow(
                    title = "単語同期の演出",
                    subtitle = "単語タイムスタンプがある行をディムから段階的にハイライト",
                    checked = settings.wordSyncEnabled,
                    onCheckedChange = { container.settings.setWordSyncEnabled(it) }
                )
                SwitchRow(
                    title = "何もないとき完全に隠す",
                    subtitle = "待機時にカメラ穴ピルを描画しない",
                    checked = settings.hideWhenIdle,
                    onCheckedChange = { container.settings.setHideWhenIdle(it) }
                )
                SwitchRow(
                    title = "選択したアプリを開いている間は隠す",
                    subtitle = "ゲームなど、アプリ一覧で選んだアプリが前面にある間に非表示",
                    checked = settings.hideWhenSelectedAppOpen,
                    onCheckedChange = { container.settings.setHideWhenSelectedAppOpen(it) }
                )
                if (settings.hideWhenSelectedAppOpen) {
                    OutlinedButton(onClick = { showHiddenAppsPicker = true }) {
                        Text("非表示にするアプリを選択（${settings.hiddenAppPackages.size}）")
                    }
                    if (settings.hiddenAppPackages.isEmpty()) {
                        Text(
                            text = "非表示にするアプリが未選択です。アプリを選択してください。",
                            fontSize = 11.sp,
                            color = TextMutedColor
                        )
                    }
                }
                Text(
                    text = "島の位置は、島を長押ししてからドラッグすると画面上の好きな場所へ移動できます。位置は自動保存されます。",
                    fontSize = 11.sp,
                    color = TextMutedColor,
                    lineHeight = 16.sp
                )
                SwitchRow(
                    title = "歌詞検索のレート制限",
                    subtitle = "ON：最初の10回は即時、その後0.5回/秒。OFF：制限なし",
                    checked = settings.rateLimitEnabled,
                    onCheckedChange = { container.settings.setRateLimitEnabled(it) }
                )
                SliderRow(
                    title = "プロバイダー タイムアウト（次回起動時に反映）",
                    valueLabel = "${settings.providerTimeoutMs / 1000} 秒",
                    value = settings.providerTimeoutMs.toFloat(),
                    range = 2_000f..20_000f,
                    steps = 17,
                    onValueChange = { container.settings.setProviderTimeoutMs(it.toLong()) }
                )
                SliderRow(
                    title = "歌詞の最大表示行数",
                    valueLabel = "${settings.maxVisibleLines} 行",
                    value = settings.maxVisibleLines.toFloat(),
                    range = 1f..5f,
                    steps = 3,
                    onValueChange = { container.settings.setMaxVisibleLines(it.toInt()) }
                )
                SliderRow(
                    title = "歌詞フォントサイズ",
                    valueLabel = "${settings.fontSizeSp} sp",
                    value = settings.fontSizeSp.toFloat(),
                    range = 9f..20f,
                    steps = 10,
                    onValueChange = { container.settings.setFontSizeSp(it.toInt()) }
                )
                SliderRow(
                    title = "新着通知の展開時間",
                    valueLabel = "${settings.headsUpDurationMs / 1000} 秒",
                    value = settings.headsUpDurationMs.toFloat(),
                    range = 1_000f..8_000f,
                    steps = 6,
                    onValueChange = { container.settings.setHeadsUpDurationMs(it.toLong()) }
                )
            }
        }

        // ---- Kick-synced artwork bounce ----
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "キック同期サムネイル",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                SwitchRow(
                    title = "キックでサムネイルを弾ませる",
                    subtitle = "再生中の他アプリの音声を解析し、低音のキックに合わせてアートワークを跳ねさせます。再生音を取得できないアプリはVisualizer方式へ切り替えます（マイクは使用しません）",
                    checked = settings.kickBounceEnabled,
                    onCheckedChange = { want ->
                        container.settings.setKickBounceEnabled(want)
                        if (want) {
                            if (!kickCaptureActive) requestKickCapture()
                        } else {
                            KickAudioCaptureService.stop(context)
                        }
                    }
                )
                if (settings.kickBounceEnabled) {
                    Text(
                        text = when {
                            !kickCaptureActive -> "音声キャプチャ停止中（許可が必要です）"
                            kickVisualizerFallbackActive -> "音声キャプチャ実行中（Visualizerフォールバック）"
                            else -> "音声キャプチャ実行中（再生音）"
                        },
                        fontSize = 11.sp,
                        color = if (kickCaptureActive) {
                            if (kickVisualizerFallbackActive) Color(0xFFFFB74D) else Color(0xFF7CE38B)
                        } else {
                            Color(0xFFFFB74D)
                        }
                    )
                    if (!kickCaptureActive) {
                        Button(
                            onClick = requestKickCapture,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("音声キャプチャを許可して開始", fontSize = 13.sp)
                        }
                    }
                    SliderRow(
                        title = "弾む高さ",
                        valueLabel = "${settings.kickBounceHeightDp} dp",
                        value = settings.kickBounceHeightDp.toFloat(),
                        range = 2f..14f,
                        steps = 11,
                        onValueChange = { container.settings.setKickBounceHeightDp(it.roundToInt()) }
                    )
                    SliderRow(
                        title = "キック感度",
                        valueLabel = String.format(Locale.US, "%.2f", settings.kickSensitivity),
                        value = settings.kickSensitivity,
                        range = 0.5f..2.0f,
                        steps = 14,
                        onValueChange = { container.settings.setKickSensitivity((it * 20f).roundToInt() / 20f) }
                    )
                    Text(
                        text = "RECORD_AUDIO と画面キャプチャの許可が必要です。再生音を取得できない場合はVisualizerによるシステム出力解析へ自動で切り替えます（マイクは使用しません）。端末・DRM・再生方式によっては取得できない場合があります。録音内容は保存・送信しません。",
                        fontSize = 10.sp,
                        color = TextMutedColor,
                        lineHeight = 15.sp
                    )
                }
            }
        }

        if (settings.hideWhenSelectedAppOpen && !usageAccessGranted) {
            PermissionCard(
                title = "使用状況へのアクセス",
                description = "選択したアプリが前面にあるか判定するために必要です。判定は端末内で行います。",
                granted = false,
                buttonLabel = "設定を開く",
                onClick = { openUsageAccessSettings(context) }
            )
        }
        if (showHiddenAppsPicker) {
            HiddenAppsPickerDialog(
                selectedPackageIds = settings.hiddenAppPackages,
                onSelectionChanged = { container.settings.setHiddenAppPackages(it) },
                onDismissRequest = { showHiddenAppsPicker = false }
            )
        }

        // ---- Notes ----
        Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "歌詞プロバイダーと既知の制約",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "・プロバイダー: PetitLyrics・LyricsPlus・Unison・LRCLIB・NetEase を同梱し、結果を並列取得します。\n" +
                        "・採点優先度: 設定優先順（既定: PetitLyrics → LyricsPlus → Unison → LRCLIB → NetEase）を同点時の優先に使用します。NetEaseは非公式APIです。\n" +
                        "・PetitLyricsは構造化POST APIを使用します。clientAppIdの利用条件とAPIの継続性には不確実さがあります。\n" +
                        "・歌詞は同じ曲 identity (正規化した artist / title) が 2 秒継続した場合のみ検索します。\n" +
                        "・通信できない場合や歌詞がない場合は曲名・アーティスト表示にフォールバックします。\n" +
                        "・タイマー detected は通知の chronometer / alarm / stopwatch カテゴリに依存します。\n" +
                        "・MIUI の省電力設定や通知リスナーの切断挙動は端末・OS バージョンにより異なります。",
                    fontSize = 11.sp,
                    color = TextSecondaryColor,
                    lineHeight = 17.sp
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val displayReason by container.lyricsDisplayReason.collectAsState()
                Text(
                    text = "歌詞検索の診断（直近20件）",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "現在の歌詞表示: ${displayReason.label}",
                    fontSize = 12.sp,
                    color = TextSecondaryColor,
                    lineHeight = 17.sp
                )
                Text(
                    text = if (petitLyricsSuspected) {
                        "PetitLyricsから空の検索応答が続いています。API側の変更またはクライアント識別子の問題が疑われます。"
                    } else {
                        "PetitLyricsの連続空応答は検出されていません。"
                    },
                    fontSize = 12.sp,
                    color = if (petitLyricsSuspected) Color(0xFFFFB74D) else TextSecondaryColor,
                    lineHeight = 17.sp
                )
                Text(
                    text = "found:synced＝同期歌詞あり、found:plain＝時刻情報なし（同期表示の対象外）。同期歌詞も、歌詞表示ON・再生中・再生位置の連続進行確認後に表示されます。選択＝実際に採用されたプロバイダーで、曲長やタイミングの条件に合う候補がない場合は「なし」になります。",
                    fontSize = 11.sp,
                    color = TextSecondaryColor,
                    lineHeight = 16.sp
                )
                Text(
                    text = "履歴はこの端末のメモリ内に最大20件保持し、外部送信しません。",
                    fontSize = 10.sp,
                    color = TextMutedColor
                )
                if (lyricDiagnostics.isEmpty()) {
                    Text("検索履歴はありません。", fontSize = 11.sp, color = TextMutedColor)
                } else {
                    lyricDiagnostics.asReversed().forEach { item ->
                        Text(
                            text = "${item.title} — ${item.artist}（${item.elapsedMs} ms）\n${item.providerSummary}\n選択: ${item.selectedProviderId ?: "なし"}",
                            fontSize = 11.sp,
                            color = TextSecondaryColor,
                            lineHeight = 15.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    description: String,
    granted: Boolean,
    buttonLabel: String,
    onClick: () -> Unit,
    extraContent: @Composable () -> Unit = {}
) {
    val statusColor = if (granted) Color(0xFF7CE38B) else Color(0xFFFFB74D)
    Card(colors = CardDefaults.cardColors(containerColor = PanelColor)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (granted) "✓" else "!",
                    color = statusColor,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = if (granted) "許可済み" else "未許可",
                    color = statusColor,
                    fontSize = 11.sp
                )
            }
            Text(text = description, fontSize = 12.sp, color = TextSecondaryColor)
            Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
                Text(buttonLabel, fontSize = 13.sp)
            }
            extraContent()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(text = title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(text = subtitle, fontSize = 11.sp, color = TextMutedColor)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(text = title, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(text = valueLabel, fontSize = 12.sp, color = AccentColor)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps
        )
    }
}

// ---- Platform helpers ----

private fun describeIsland(state: IslandUiState): String = when (val primary = state.primary) {
    is IslandContent.Media -> {
        val title = primary.snapshot.title.ifBlank { "再生中" }
        val artist = primary.snapshot.artist
        val lyrics = if (primary.lyricsUiState is jp.co.kosku.dynamicisland.lyrics.model.LyricsUiState.Active) "歌詞同期中" else "歌詞非表示"
        "表示中: 音楽 — " + listOf(title, artist).filter { it.isNotBlank() }.joinToString(" / ") + " ($lyrics)"
    }
    is IslandContent.Timer -> "表示中: タイマー — ${primary.title}"
    is IslandContent.Notifications -> "表示中: 通知 ${primary.items.size + primary.overflowCount} 件"
    is IslandContent.Idle -> if (primary.hideCompletely) "待機中（完全非表示）" else "待機中（カメラ穴ピル）"
}

private fun isListenerGranted(context: Context): Boolean = try {
    val nm = context.getSystemService(NotificationManager::class.java)
    val component = ComponentName(context, IslandNotificationService::class.java)
    nm != null && nm.isNotificationListenerAccessGranted(component)
} catch (e: Exception) {
    Log.w(TAG, "Unable to query notification listener access", e)
    false
}

private fun isNotificationPermissionGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

private fun isIgnoringBatteryOptimizations(context: Context): Boolean = try {
    val pm = context.getSystemService(PowerManager::class.java)
    pm != null && pm.isIgnoringBatteryOptimizations(context.packageName)
} catch (e: Exception) {
    false
}

private fun rebindListener(context: Context) {
    try {
        val component = ComponentName(context, IslandNotificationService::class.java)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm != null && nm.isNotificationListenerAccessGranted(component)) {
            NotificationListenerService.requestRebind(component)
            Toast.makeText(context, "リスナーに再バインドを要求しました", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "通知アクセスが許可されていません", Toast.LENGTH_SHORT).show()
        }
    } catch (e: Exception) {
        Log.w(TAG, "rebind failed", e)
        Toast.makeText(context, "再バインドに失敗しました", Toast.LENGTH_SHORT).show()
    }
}

private fun openOverlaySettings(context: Context) {
    val direct = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}")
    )
    launchSafely(context, direct, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
}

private fun openUsageAccessSettings(context: Context) {
    val direct = Intent(
        Settings.ACTION_USAGE_ACCESS_SETTINGS,
        Uri.parse("package:${context.packageName}")
    )
    val usageAccessSettings = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
    if (!launchSafely(context, direct, usageAccessSettings)) {
        launchSafely(context, Intent(Settings.ACTION_SETTINGS), null)
    }
}

private fun openNotificationAccessSettings(context: Context) {
    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
        try {
            putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(context, IslandNotificationService::class.java).flattenToString()
            )
        } catch (e: Exception) {
            Log.d(TAG, "Listener component extra not applied: ${e.message}")
        }
    }
    launchSafely(context, intent, Intent(Settings.ACTION_SETTINGS))
}

private fun openAppDetails(context: Context) {
    val direct = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}")
    )
    launchSafely(context, direct, Intent(Settings.ACTION_SETTINGS))
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    )
    if (!launchSafely(context, direct, null)) {
        launchSafely(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), null)
    }
}

private fun openMiuiAutostart(context: Context) {
    val miui = Intent().setComponent(
        ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity"
        )
    )
    val fallback = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}")
    )
    launchSafely(context, miui, fallback)
}

private fun launchSafely(context: Context, intent: Intent, fallback: Intent?): Boolean {
    return try {
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        Log.w(TAG, "Unable to open $intent", e)
        if (fallback != null) {
            try {
                context.startActivity(fallback)
                true
            } catch (second: Exception) {
                Log.w(TAG, "Unable to open fallback $fallback", second)
                false
            }
        } else {
            false
        }
    }
}
