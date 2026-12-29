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
import jp.co.kosku.dynamicisland.audio.KickPulse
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
import jp.co.kosku.dynamicisland.lyrics.model.identityKey
import jp.co.kosku.dynamicisland.lyrics.provider.LrcLibProvider
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsPlusProvider
import jp.co.kosku.dynamicisland.lyrics.provider.NetEaseProvider
import jp.co.kosku.dynamicisland.lyrics.provider.PetitLyricsProvider
import jp.co.kosku.dynamicisland.lyrics.provider.UnisonProvider
import jp.co.kosku.dynamicisland.lyrics.provider.UrlConnectionHttpClient
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsDisplayReason
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustmentCodec
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustments
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsTimeline
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsVisibilityDiagnostics
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGate
import jp.co.kosku.dynamicisland.lyrics.sync.PlaybackGateStatus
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.LinkedHashMap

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
    val kickPulse = MutableStateFlow(KickPulse())
    val kickCaptureActive = MutableStateFlow(false)
    val kickVisualizerFallbackActive = MutableStateFlow(false)
    val notifications = MutableStateFlow<List<AppNotificationItem>>(emptyList())
    val headsUp = MutableStateFlow<AppNotificationItem?>(null)
    val timer = MutableStateFlow<TimerInfo?>(null)
    val gateOpen = MutableStateFlow(false)
    private val playbackGateStatus = MutableStateFlow(PlaybackGateStatus.Idle)
    val lyricsDisplayReason = MutableStateFlow(LyricsDisplayReason.NoTrack)
    val overlayRunning = MutableStateFlow(false)

    /** Updated by the overlay ticker so lyrics/position stay current. */
    val nowElapsedMs = MutableStateFlow(clock.nowMs())

    private val playbackGate = PlaybackGate()
    val cache = LyricsCache(settings.state.value.cacheSize)
    val rateLimiter = ProviderRateLimiter(clock)
    private val lyricsHttpClient = UrlConnectionHttpClient()
    private val providerPriorityOrder = settings.state.value.providerPriority
    private val lyricAdjustmentPrefs =
        appContext.getSharedPreferences(LYRIC_ADJUSTMENT_PREFS, Context.MODE_PRIVATE)
    private val syncAdjustments = LyricsSyncAdjustments(
        initial = LyricsSyncAdjustmentCodec.decode(
            lyricAdjustmentPrefs.getString(KEY_LYRIC_ADJUSTMENTS, null)
        ),
        persist = { entries ->
            lyricAdjustmentPrefs.edit()
                .putString(KEY_LYRIC_ADJUSTMENTS, LyricsSyncAdjustmentCodec.encode(entries))
                .apply()
        }
    )

    val lyrics = LyricsLookupService(
        scope = scope,
        clock = clock,
        providers = listOf(
            PetitLyricsProvider(lyricsHttpClient, priority = providerPriority("petitlyrics", 0)),
            LyricsPlusProvider(httpClient = lyricsHttpClient, priority = providerPriority("lyricsplus", 1)),
            UnisonProvider(httpClient = lyricsHttpClient, priority = providerPriority("unison", 2)),
            LrcLibProvider(httpClient = lyricsHttpClient, priority = providerPriority("lrclib", 3)),
            NetEaseProvider(httpClient = lyricsHttpClient, priority = providerPriority("netease", 4))
        ),
        cache = cache,
        rateLimiter = rateLimiter,
        providerTimeoutMs = settings.state.value.providerTimeoutMs,
        syncAdjustments = syncAdjustments
    )

    /** Current media session controller; set/cleared by IslandNotificationService. */
    @Volatile
    var activeController: MediaController? = null

    private val contentIntents = ConcurrentHashMap<String, PendingIntent>()
    private val actionIntents = ConcurrentHashMap<String, List<PendingIntent?>>()
    private val notificationPackages = ConcurrentHashMap<String, String>()

    private var headsUpJob: Job? = null

    private var cachedLyricsRef: Lyrics? = null
    private var cachedTimelineOffsetMs: Long? = null
    private var cachedTimeline: LyricsTimeline? = null

    private val mediaWithAdjustments: StateFlow<MediaWithAdjustments>
    val currentLyricsOffsetMs: StateFlow<Long>
    val islandState: StateFlow<IslandUiState>

    init {
        mediaWithAdjustments = combine(media, syncAdjustments.entries) { snapshot, entries ->
            MediaWithAdjustments(
                snapshot = snapshot,
                lyricsOffsetMs = snapshot?.track?.identityKey
                    ?.let { identity -> entries[identity]?.offsetMs ?: 0L }
                    ?: 0L
            )
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = MediaWithAdjustments(null, 0L)
        )
        currentLyricsOffsetMs = mediaWithAdjustments
            .map { it.lyricsOffsetMs }
            .stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = 0L
            )
        rateLimiter.setMinimumIntervalMs("petitlyrics", 30_000L)
        scope.launch {
            // Lyrics are a network feature: do not query providers while the user has
            // disabled lyrics or while the overlay is not running. Clearing the lookup
            // also cancels any in-flight search.
            combine(media, settings.state, overlayRunning) { snapshot, settingsState, running ->
                snapshot.takeIf { settingsState.lyricsEnabled && running }
            }
                .distinctUntilChanged()
                .collect { lyrics.update(it) }
        }
        scope.launch {
            settings.state.collect { rateLimiter.setEnabled(it.rateLimitEnabled) }
        }

        val gateSnapshot = combine(gateOpen, playbackGateStatus) { open, status ->
            GateSnapshot(open = open, status = status)
        }
        val mediaBundle = combine(
            mediaWithAdjustments,
            lyrics.state,
            gateSnapshot,
            mediaActions,
            artwork
        ) { mediaSync, lyricState, gate, actions, art ->
            MediaBundle(
                snapshot = mediaSync.snapshot,
                lyricState = lyricState,
                gateOpen = gate.open,
                gateStatus = gate.status,
                actions = actions,
                hasArtwork = art != null,
                lyricsOffsetMs = mediaSync.lyricsOffsetMs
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
            val lyricsForTrack = LyricsVisibilityDiagnostics.matchingLyrics(snapshot, bundle.lyricState)
            val timeline = if (settingsState.lyricsEnabled) {
                timelineFor(lyricsForTrack, bundle.lyricsOffsetMs)
            } else null
            val displayReason = LyricsVisibilityDiagnostics.resolve(
                lyricsEnabled = settingsState.lyricsEnabled,
                snapshot = snapshot,
                lookupState = bundle.lyricState,
                timeline = timeline,
                playbackGateOpen = bundle.gateOpen,
                playbackGateStatus = bundle.gateStatus
            )
            if (lyricsDisplayReason.value != displayReason) {
                lyricsDisplayReason.value = displayReason
            }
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
                nowElapsedMs = clock.nowMs(),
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
    private fun timelineFor(lyrics: Lyrics?, offsetMs: Long): LyricsTimeline? {
        if (lyrics == null) return null
        if (cachedLyricsRef !== lyrics || cachedTimelineOffsetMs != offsetMs) {
            cachedLyricsRef = lyrics
            cachedTimelineOffsetMs = offsetMs
            cachedTimeline = LyricsTimeline.from(lyrics, offsetMs)
        }
        return cachedTimeline
    }

    private fun providerPriority(id: String, fallback: Int): Int =
        providerPriorityOrder.indexOf(id).takeIf { it >= 0 } ?: fallback

    @Synchronized
    fun onMediaSnapshot(snapshot: MediaSnapshot?) {
        val now = clock.nowMs()
        nowElapsedMs.value = now
        if (snapshot == null) {
            artwork.value = null
            gateOpen.value = false
            playbackGateStatus.value = PlaybackGateStatus.Idle
            playbackGate.reset()
        } else {
            updatePlaybackGate(snapshot, now)
        }
        media.value = snapshot
        tick()
    }

    fun onArtwork(bitmap: ImageBitmap?) {
        artwork.value = bitmap
    }

    fun onMediaActions(actions: MediaActions) {
        mediaActions.value = actions
    }

    /** Called from the audio capture thread for each detected kick onset. */
    fun onKick(strength: Float) {
        if (!settings.state.value.kickBounceEnabled || media.value?.isPlaying != true) return
        val previous = kickPulse.value
        kickPulse.value = KickPulse(
            serial = previous.serial + 1L,
            strength = strength.coerceIn(0f, 1f)
        )
    }

    fun setKickCaptureActive(active: Boolean) {
        kickCaptureActive.value = active
        if (!active) {
            kickVisualizerFallbackActive.value = false
            val previous = kickPulse.value
            kickPulse.value = KickPulse(serial = previous.serial, strength = 0f)
        }
    }

    fun setKickVisualizerFallbackActive(active: Boolean) {
        kickVisualizerFallbackActive.value = active
    }

    fun onNotifications(items: List<AppNotificationItem>) {
        notifications.value = items
    }

    fun onHeadsUp(item: AppNotificationItem?) {
        if (item == null) {
            headsUpJob?.cancel()
            headsUpJob = null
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

    fun updateHeadsUpAppLabel(packageName: String, appLabel: String) {
        val current = headsUp.value ?: return
        if (current.packageName == packageName && current.appLabel != appLabel) {
            headsUp.value = current.copy(appLabel = appLabel)
        }
    }

    /** Dismisses a heads-up immediately when its source notification leaves the shade. */
    fun dismissHeadsUp(key: String) {
        if (headsUp.value?.key != key) return
        headsUpJob?.cancel()
        headsUpJob = null
        headsUp.value = null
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
        if (!mediaActions.value.canPlayPause) return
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

    // ---- Per-song lyric sync adjustments ----

    /** Positive values delay the lyrics; the value is stored per normalized track identity. */
    fun adjustLyricsOffset(deltaMs: Long) {
        val identity = media.value?.track?.identityKey ?: return
        syncAdjustments.adjustOffset(identity, deltaMs)
    }

    fun resetLyricsOffset() {
        val identity = media.value?.track?.identityKey ?: return
        syncAdjustments.setOffset(identity, 0L)
    }

    /** Rejects the currently displayed provider and switches to the next available one. */
    fun rejectCurrentLyrics() {
        lyrics.rejectCurrentProvider()
    }

    /** Called by the overlay ticker; updates interpolation + playback gate. */
    @Synchronized
    fun tick() {
        val now = clock.nowMs()
        nowElapsedMs.value = now
        val snapshot = media.value
        if (snapshot == null) {
            playbackGate.reset()
            if (gateOpen.value) gateOpen.value = false
            if (playbackGateStatus.value != PlaybackGateStatus.Idle) {
                playbackGateStatus.value = PlaybackGateStatus.Idle
            }
            return
        }
        updatePlaybackGate(snapshot, now)
    }

    private fun updatePlaybackGate(snapshot: MediaSnapshot, now: Long) {
        val open = playbackGate.update(
            identity = snapshot.track.identityKey,
            // MediaSession timestamps anchor interpolation and need not refresh every tick.
            positionMs = snapshot.positionMs,
            sampledAtMs = snapshot.sampledAtMs,
            nowMs = now,
            isPlaying = snapshot.isPlaying,
            playbackSpeed = snapshot.playbackSpeed
        )
        val status = playbackGate.status
        if (playbackGateStatus.value != status) playbackGateStatus.value = status
        if (open != gateOpen.value) gateOpen.value = open
    }

    /** Returns a cached icon immediately and schedules PackageManager work off the main thread. */
    fun appIcon(packageName: String): ImageBitmap? {
        if (packageName.isBlank()) return null
        synchronized(iconCache) { iconCache[packageName] }?.let { return it }
        if (isMissingIcon(packageName) || !pendingIcons.add(packageName)) return null
        scope.launch(Dispatchers.IO) {
            val bitmap = try {
                appContext.packageManager.getApplicationIcon(packageName)
                    .toBitmap(64, 64)
                    .asImageBitmap()
            } catch (e: PackageManager.NameNotFoundException) {
                Log.d(TAG, "No icon for $packageName")
                null
            } catch (e: Exception) {
                Log.w(TAG, "Unable to load icon for $packageName", e)
                null
            } finally {
                pendingIcons.remove(packageName)
            }
            if (bitmap == null) {
                synchronized(missingIcons) { missingIcons[packageName] = Unit }
            } else {
                synchronized(missingIcons) { missingIcons.remove(packageName) }
                synchronized(iconCache) { iconCache[packageName] = bitmap }
                iconRevision.value = iconRevision.value + 1
            }
        }
        return null
    }

    private fun isMissingIcon(packageName: String): Boolean =
        synchronized(missingIcons) { packageName in missingIcons }

    val iconRevision = MutableStateFlow(0)
    private val iconCache = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
            size > MAX_CACHED_APP_ICONS
    }
    private val pendingIcons = ConcurrentHashMap.newKeySet<String>()
    private val missingIcons = object : LinkedHashMap<String, Unit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean =
            size > MAX_CACHED_APP_ICONS
    }

    fun shutdown() {
        headsUpJob?.cancel()
        lyrics.close()
        scope.cancel()
        clearNotifications()
    }

    private data class GateSnapshot(
        val open: Boolean,
        val status: PlaybackGateStatus
    )

    private data class MediaWithAdjustments(
        val snapshot: MediaSnapshot?,
        val lyricsOffsetMs: Long
    )

    private data class MediaBundle(
        val snapshot: MediaSnapshot?,
        val lyricState: LookupState,
        val gateOpen: Boolean,
        val gateStatus: PlaybackGateStatus,
        val actions: MediaActions,
        val hasArtwork: Boolean,
        val lyricsOffsetMs: Long
    )

    companion object {
        private const val TAG = "AppContainer"
        private const val MAX_CACHED_APP_ICONS = 128
        private const val LYRIC_ADJUSTMENT_PREFS = "lyrics_sync_adjustments"
        private const val KEY_LYRIC_ADJUSTMENTS = "adjustments"
    }
}
