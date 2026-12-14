package jp.co.kosku.dynamicisland

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaController
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import jp.co.kosku.dynamicisland.core.settings.IslandSettings
import jp.co.kosku.dynamicisland.core.time.MonotonicClock
import jp.co.kosku.dynamicisland.core.time.SystemMonotonicClock
import jp.co.kosku.dynamicisland.domain.IslandInput
import jp.co.kosku.dynamicisland.domain.StateCoordinator
import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.IslandUiState
import jp.co.kosku.dynamicisland.domain.model.MediaActions
import jp.co.kosku.dynamicisland.domain.model.TimerInfo
import jp.co.kosku.dynamicisland.lyrics.cache.LyricsCache
import jp.co.kosku.dynamicisland.lyrics.cache.ProviderRateLimiter
import jp.co.kosku.dynamicisland.lyrics.lookup.LyricsLookupService
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.provider.LrcLibProvider
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGate
import jp.co.kosku.dynamicisland.lyrics.sync.PositionResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide wiring shared by the notification listener, the overlay service
 * and the Compose UI. All lyric work (network, parsing, ranking) runs on
 * [Dispatchers.Default]; only the small state transform feeds Compose.
 */
class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    val settings = IslandSettings(appContext)
    val clock: MonotonicClock = SystemMonotonicClock

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val media = MutableStateFlow<MediaSnapshot?>(null)
    val artwork = MutableStateFlow<ImageBitmap?>(null)
    val mediaActions = MutableStateFlow(MediaActions())
    val notifications = MutableStateFlow<List<AppNotificationItem>>(emptyList())
    val headsUp = MutableStateFlow<AppNotificationItem?>(null)
    val timer = MutableStateFlow<TimerInfo?>(null)
    val gateOpen = MutableStateFlow(false)
    val overlayRunning = MutableStateFlow(false)

    /** Updated by the overlay ticker so lyrics/position stay current. */
    val nowElapsedMs = MutableStateFlow(clock.nowMs())

    private val playbackGate = PlaybackGate()
    val cache = LyricsCache(settings.state.value.cacheSize)
    val rateLimiter = ProviderRateLimiter(clock)

    val lyrics = LyricsLookupService(
        scope = scope,
        clock = clock,
        providers = listOf(LrcLibProvider(priority = 0)),
        cache = cache,
        rateLimiter = rateLimiter,
        providerTimeoutMs = settings.state.value.providerTimeoutMs
    )

    /** Current media session controller; set/cleared by IslandNotificationService. */
    @Volatile
    var activeController: MediaController? = null

    private val contentIntents = ConcurrentHashMap<String, PendingIntent>()
    private val actionIntents = ConcurrentHashMap<String, List<PendingIntent?>>()
    private val notificationPackages = ConcurrentHashMap<String, String>()

    private var headsUpJob: Job? = null

    private var cachedLyricsRef: Lyrics? = null
    private var cachedTimeline: LyricsTimeline? = null

    val islandState: StateFlow<IslandUiState>

    init {
        scope.launch {
            media.collect { lyrics.update(it) }
        }

        val mediaAt = combine(media, nowElapsedMs) { snapshot, now -> snapshot to now }
        val mediaBundle = combine(
            mediaAt,
            lyrics.state,
            gateOpen,
            mediaActions,
            artwork
        ) { (snapshot, now), lyricState, gate, actions, art ->
            MediaBundle(
                snapshot = snapshot,
                now = now,
                lyricState = lyricState,
                gateOpen = gate,
                actions = actions,
                hasArtwork = art != null
            )
        }

        islandState = combine(
            mediaBundle,
            timer,
            notifications,
            headsUp,
            settings.state
        ) { bundle, timerInfo, notificationItems, alert, settingsState ->
            val snapshot = bundle.snapshot
            val lyricsForTrack = when (val state = bundle.lyricState) {
                is LookupState.Found -> state.lyrics
                else -> null
            }
            val timeline = if (settingsState.lyricsEnabled) timelineFor(lyricsForTrack) else null
            val input = IslandInput(
                media = snapshot,
                mediaActions = bundle.actions.copy(isPlaying = snapshot?.isPlaying ?: false),
                lyrics = if (settingsState.lyricsEnabled) lyricsForTrack else null,
                timeline = timeline,
                playbackGateOpen = bundle.gateOpen,
                timer = timerInfo,
                notifications = notificationItems,
                headsUp = alert,
                hideWhenIdle = settingsState.hideWhenIdle,
                nowElapsedMs = bundle.now,
                hasArtwork = bundle.hasArtwork
            )
            StateCoordinator.resolve(input)
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = IslandUiState()
        )
    }

    @Synchronized
    private fun timelineFor(lyrics: Lyrics?): LyricsTimeline? {
        if (lyrics == null) return null
        if (cachedLyricsRef !== lyrics) {
            cachedLyricsRef = lyrics
            cachedTimeline = LyricsTimeline.from(lyrics)
        }
        return cachedTimeline
    }

    fun onMediaSnapshot(snapshot: MediaSnapshot?) {
        media.value = snapshot
        if (snapshot == null) {
            artwork.value = null
            gateOpen.value = false
            playbackGate.reset()
        }
    }

    fun onArtwork(bitmap: ImageBitmap?) {
        artwork.value = bitmap
    }

    fun onMediaActions(actions: MediaActions) {
        mediaActions.value = actions
    }

    fun onNotifications(items: List<AppNotificationItem>) {
        notifications.value = items
    }

    fun onHeadsUp(item: AppNotificationItem?) {
        if (item == null) {
            headsUpJob?.cancel()
            headsUp.value = null
            return
        }
        postHeadsUp(item)
    }

    /** Shows a transient expanded alert for [IslandSettingsState.headsUpDurationMs]. */
    fun postHeadsUp(item: AppNotificationItem) {
        headsUp.value = item
        headsUpJob?.cancel()
        headsUpJob = scope.launch {
            delay(settings.state.value.headsUpDurationMs)
            if (headsUp.value?.key == item.key) headsUp.value = null
        }
    }

    /** Stores the Android PendingIntents behind a notification key. */
    fun registerNotification(
        key: String,
        packageName: String,
        contentIntent: PendingIntent?,
        actions: List<PendingIntent?>
    ) {
        notificationPackages[key] = packageName
        if (contentIntent != null) contentIntents[key] = contentIntent else contentIntents.remove(key)
        actionIntents[key] = actions
    }

    fun unregisterNotification(key: String) {
        notificationPackages.remove(key)
        contentIntents.remove(key)
        actionIntents.remove(key)
    }

    fun clearNotifications() {
        notificationPackages.clear()
        contentIntents.clear()
        actionIntents.clear()
    }

    /** Fires a notification's content intent. Returns true when something was launched. */
    fun openNotification(key: String): Boolean {
        contentIntents[key]?.let { if (sendPendingIntent(it)) return true }
        val packageName = notificationPackages[key] ?: return false
        return launchApp(packageName)
    }

    /** Fires one of a notification's action PendingIntents (timer stop/pause etc.). */
    fun fireNotificationAction(key: String, actionIndex: Int): Boolean {
        val pendingIntent = actionIntents[key]?.getOrNull(actionIndex) ?: return false
        return sendPendingIntent(pendingIntent)
    }

    private fun sendPendingIntent(pendingIntent: PendingIntent): Boolean = try {
        pendingIntent.send()
        true
    } catch (e: PendingIntent.CanceledException) {
        Log.w(TAG, "Notification PendingIntent was cancelled", e)
        false
    } catch (e: Exception) {
        Log.w(TAG, "Unable to send notification PendingIntent", e)
        false
    }

    private fun launchApp(packageName: String): Boolean = try {
        val intent = appContext.packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            false
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            appContext.startActivity(intent)
            true
        }
    } catch (e: Exception) {
        Log.w(TAG, "Unable to launch $packageName", e)
        false
    }

    fun onTimer(info: TimerInfo?) {
        timer.value = info
        // Refresh the interpolation clock immediately so the timer does not show
        // a stale remaining value until the next overlay tick.
        tick()
    }

    // ---- Media transport (expanded island controls) ----

    fun togglePlayPause() {
        val controller = activeController ?: return
        val playing = media.value?.isPlaying == true
        try {
            if (playing) controller.transportControls.pause() else controller.transportControls.play()
        } catch (e: Exception) {
            Log.w(TAG, "togglePlayPause failed", e)
        }
    }

    fun skipNext() {
        try {
            activeController?.transportControls?.skipToNext()
        } catch (e: Exception) {
            Log.w(TAG, "skipToNext failed", e)
        }
    }

    fun skipPrevious() {
        try {
            activeController?.transportControls?.skipToPrevious()
        } catch (e: Exception) {
            Log.w(TAG, "skipToPrevious failed", e)
        }
    }

    fun seekTo(positionMs: Long) {
        try {
            activeController?.transportControls?.seekTo(positionMs.coerceAtLeast(0L))
        } catch (e: Exception) {
            Log.w(TAG, "seekTo failed", e)
        }
    }

    /** Called by the overlay ticker; updates interpolation + playback gate. */
    fun tick() {
        val now = clock.nowMs()
        nowElapsedMs.value = now
        val snapshot = media.value
        if (snapshot == null) {
            if (gateOpen.value) gateOpen.value = false
            return
        }
        // Feed the gate the interpolated position: OS snapshots are point samples,
        // so the raw value would look frozen between callbacks.
        val resolved = PositionResolver.resolve(snapshot, now)
        val open = playbackGate.update(
            identity = snapshot.track.key,
            positionMs = resolved,
            nowMs = now,
            isPlaying = snapshot.isPlaying
        )
        if (open != gateOpen.value) gateOpen.value = open
    }

    fun appIcon(packageName: String): ImageBitmap? = iconCache[packageName] ?: run {
        val bitmap = try {
            val drawable = appContext.packageManager.getApplicationIcon(packageName)
            drawable.toBitmap(64, 64).asImageBitmap()
        } catch (e: PackageManager.NameNotFoundException) {
            Log.d(TAG, "No icon for $packageName")
            null
        } catch (e: Exception) {
            Log.w(TAG, "Unable to load icon for $packageName", e)
            null
        }
        bitmap?.let { iconCache[packageName] = it }
        bitmap
    }

    private val iconCache = HashMap<String, ImageBitmap>()

    fun shutdown() {
        headsUpJob?.cancel()
        lyrics.close()
        scope.cancel()
        clearNotifications()
    }

    private data class MediaBundle(
        val snapshot: MediaSnapshot?,
        val now: Long,
        val lyricState: LookupState,
        val gateOpen: Boolean,
        val actions: MediaActions,
        val hasArtwork: Boolean
    )

    companion object {
        private const val TAG = "AppContainer"
    }
}
