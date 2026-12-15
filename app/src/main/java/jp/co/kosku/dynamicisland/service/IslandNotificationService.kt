package jp.co.kosku.dynamicisland.service

import android.app.Notification
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import jp.co.kosku.dynamicisland.DynamicIslandApp
import jp.co.kosku.dynamicisland.domain.TimerDetector
import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.MediaActions
import jp.co.kosku.dynamicisland.domain.model.NotificationActionItem
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Collects posted notifications and media sessions and forwards them to the
 * process-wide [jp.co.kosku.dynamicisland.AppContainer].
 *
 * Notification access is granted by the user in system settings; media
 * sessions are queried through that same notification-listener access.
 */
class IslandNotificationService : NotificationListenerService() {

    private val container: jp.co.kosku.dynamicisland.AppContainer
        get() = (application as DynamicIslandApp).container

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** All active non-summary notifications, including ongoing ones (for timer detection). */
    private val allItems = LinkedHashMap<String, AppNotificationItem>()

    private var listenerComponent: ComponentName? = null
    private var mediaSessionManager: MediaSessionManager? = null
    private var currentControllers: List<MediaController> = emptyList()
    /** Controllers currently carrying [controllerCallback]; kept separate from the selected one. */
    private val registeredControllers = mutableListOf<MediaController>()
    private var currentController: MediaController? = null
    private var artworkJob: Job? = null
    private var artworkIdentity: String? = null
    private val appLabelCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_APP_LABEL_CACHE_ENTRIES
    }
    private val missingAppLabels = object : LinkedHashMap<String, Unit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean =
            size > MAX_APP_LABEL_CACHE_ENTRIES
    }
    private val pendingAppLabels = ConcurrentHashMap.newKeySet<String>()
    private var destroyed = false

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            bindControllers(controllers)
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (destroyed) return
            // Any active session can become the best candidate. This callback is
            // registered on every active controller, not just the selected one, so
            // a session that was already active can start playing later.
            onControllerChanged()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            if (destroyed) return
            onControllerChanged()
        }

        override fun onSessionDestroyed() {
            if (destroyed) return
            refreshActiveSessions()
        }
    }

    private fun onControllerChanged() {
        if (currentControllers.isNotEmpty()) {
            bindControllers(currentControllers)
        } else {
            refreshActiveSessions()
        }
    }

    // ---- Lifecycle ----

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "Notification listener connected")
        destroyed = false
        refreshActiveNotifications()
        setupMediaSessions()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.w(TAG, "Notification listener disconnected; requesting rebind")
        clearState()
        teardownMediaSessions()
        scheduleRebind()
    }

    override fun onDestroy() {
        destroyed = true
        teardownMediaSessions()
        ioScope.cancel()
        clearState()
        super.onDestroy()
    }

    private fun clearState() {
        allItems.clear()
        container.clearNotifications()
        container.onNotifications(emptyList())
        container.onTimer(null)
        container.onHeadsUp(null)
        container.activeController = null
        container.onMediaSnapshot(null)
        clearArtwork()
        container.onMediaActions(MediaActions())
    }

    private fun scheduleRebind() {
        val component = ComponentName(this, IslandNotificationService::class.java)
        mainHandler.postDelayed({
            if (destroyed) return@postDelayed
            try {
                getSystemService(android.app.NotificationManager::class.java)
                    ?.let { nm ->
                        if (nm.isNotificationListenerAccessGranted(component)) {
                            requestRebind(component)
                        }
                    }
            } catch (e: Exception) {
                Log.w(TAG, "requestRebind failed", e)
            }
        }, REBIND_DELAY_MS)
    }

    // ---- Notifications ----

    private fun refreshActiveNotifications() {
        allItems.clear()
        val active = try {
            activeNotifications
        } catch (e: Exception) {
            Log.w(TAG, "activeNotifications unavailable", e)
            null
        }
        active?.forEach { sbn ->
            val item = toItem(sbn) ?: return@forEach
            allItems[item.key] = item
            registerIntents(sbn, item)
        }
        publishNotifications()
        updateTimer()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return
        val item = toItem(sbn) ?: return
        val previous = allItems.put(item.key, item)
        registerIntents(sbn, item)
        publishNotifications()
        updateTimer()
        val contentChanged = previous != null &&
            (previous.title != item.title || previous.text != item.text)
        val isProgressUpdate = sbn.notification.extras?.containsKey(Notification.EXTRA_PROGRESS) == true
        if (shouldHeadsUp(item) &&
            (previous == null || (contentChanged && !isProgressUpdate))
        ) {
            container.postHeadsUp(item)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return
        container.dismissHeadsUp(sbn.key)
        if (allItems.remove(sbn.key) != null) {
            container.unregisterNotification(sbn.key)
            publishNotifications()
            updateTimer()
        }
    }

    private fun toItem(sbn: StatusBarNotification): AppNotificationItem? {
        val notification = sbn.notification ?: return null
        val flags = notification.flags
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val extras: Bundle = notification.extras ?: Bundle()

        val cachedAppLabel = appLabelCache[sbn.packageName]
        val appLabel = cachedAppLabel ?: sbn.packageName
        if (cachedAppLabel == null) resolveAppLabelAsync(sbn.packageName)

        val title = firstNonBlank(
            extras.getCharSequence(Notification.EXTRA_TITLE),
            extras.getCharSequence(Notification.EXTRA_TITLE_BIG)
        )
        val text = firstNonBlank(
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
            extras.getCharSequence(Notification.EXTRA_TEXT),
            extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
        )
        val hasChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val chronometerCountDown = extras.getBoolean(EXTRA_CHRONOMETER_COUNT_DOWN, false)
        val isMediaStyle = extras.containsKey(EXTRA_MEDIA_SESSION) ||
            notification.category == Notification.CATEGORY_TRANSPORT
        val isOngoing = (flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0
        val whenMs = notification.`when`

        val actions = notification.actions?.mapIndexed { index, action ->
            val actionTitle = action.title?.toString()?.trim().orEmpty()
            NotificationActionItem(
                index = index,
                title = actionTitle.ifBlank { "Action ${index + 1}" },
                isPause = isPauseAction(actionTitle)
            )
        }.orEmpty()

        return AppNotificationItem(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = text,
            postedAtMs = sbn.postTime,
            timestampMs = if (whenMs > 0L) whenMs else sbn.postTime,
            category = notification.category,
            isOngoing = isOngoing,
            hasChronometer = hasChronometer,
            chronometerCountDown = chronometerCountDown,
            actions = actions,
            isMediaStyle = isMediaStyle
        )
    }

    private fun resolveAppLabelAsync(packageName: String) {
        if (packageName.isBlank() || packageName in appLabelCache ||
            packageName in missingAppLabels || !pendingAppLabels.add(packageName)
        ) return

        ioScope.launch {
            val label = try {
                val pm = applicationContext.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0))
                    .toString().trim().takeIf { it.isNotBlank() }
            } catch (e: PackageManager.NameNotFoundException) {
                Log.d(TAG, "No app label for $packageName")
                null
            } catch (e: Exception) {
                Log.w(TAG, "Unable to load app label for $packageName", e)
                null
            } finally {
                pendingAppLabels.remove(packageName)
            }

            withContext(Dispatchers.Main) {
                if (destroyed) return@withContext
                if (label == null) {
                    missingAppLabels[packageName] = Unit
                    return@withContext
                }

                appLabelCache[packageName] = label
                val currentItems = allItems.entries.toList()
                var changed = false
                currentItems.forEach { (key, item) ->
                    if (item.packageName == packageName && item.appLabel != label) {
                        allItems[key] = item.copy(appLabel = label)
                        changed = true
                    }
                }
                if (changed) {
                    publishNotifications()
                    updateTimer()
                }
                container.updateHeadsUpAppLabel(packageName, label)
            }
        }
    }

    private fun firstNonBlank(vararg values: CharSequence?): String =
        values.firstOrNull { !it.isNullOrBlank() }?.toString()?.trim().orEmpty()

    private fun isPauseAction(title: String): Boolean {
        if (title.isBlank()) return false
        val lower = title.lowercase()
        return lower.contains("pause") || lower.contains("resume") ||
            lower.contains("stop") || title.contains("一時停止") ||
            title.contains("停止")
    }

    private fun registerIntents(sbn: StatusBarNotification, item: AppNotificationItem) {
        val notification = sbn.notification ?: return
        val actionIntents = notification.actions?.map { it.actionIntent }.orEmpty()
        container.registerNotification(
            key = item.key,
            packageName = item.packageName,
            contentIntent = notification.contentIntent,
            actions = actionIntents
        )
    }

    private fun shouldHeadsUp(item: AppNotificationItem): Boolean {
        if (item.isOngoing || item.isMediaStyle) return false
        return item.title.isNotBlank() || item.text.isNotBlank()
    }

    private fun publishNotifications() {
        val visible = allItems.values
            .filter { !it.isOngoing && !it.isMediaStyle }
            .sortedByDescending { it.postedAtMs }
        container.onNotifications(visible)
    }

    private fun updateTimer() {
        val detected = TimerDetector.detect(
            notifications = allItems.values.toList(),
            nowWallMs = System.currentTimeMillis(),
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
        container.onTimer(detected)
    }

    // ---- Media sessions ----

    private fun setupMediaSessions() {
        // onListenerConnected can be delivered again after a reconnect without an
        // explicit teardown callback. Make setup idempotent instead of adding a
        // duplicate OnActiveSessionsChangedListener.
        teardownMediaSessions()
        val component = ComponentName(this, IslandNotificationService::class.java)
        val manager = getSystemService(MediaSessionManager::class.java) ?: return
        listenerComponent = component
        mediaSessionManager = manager
        try {
            manager.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            bindControllers(manager.getActiveSessions(component))
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification access missing; media sessions unavailable", e)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to observe media sessions", e)
        }
    }

    private fun refreshActiveSessions() {
        val manager = mediaSessionManager ?: return
        val component = listenerComponent ?: return
        try {
            bindControllers(manager.getActiveSessions(component))
        } catch (e: Exception) {
            Log.w(TAG, "Unable to refresh media sessions", e)
        }
    }

    private fun teardownMediaSessions() {
        val manager = mediaSessionManager
        val listener = listenerComponent
        if (manager != null && listener != null) {
            try {
                manager.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to remove session listener", e)
            }
        }
        unregisterAllControllerCallbacks()
        currentController = null
        container.activeController = null
        mediaSessionManager = null
        listenerComponent = null
        currentControllers = emptyList()
    }

    private fun refreshControllerCallbacks(controllers: List<MediaController>) {
        val wantedTokens = controllers.mapTo(HashSet()) { it.sessionToken }
        val iterator = registeredControllers.iterator()
        while (iterator.hasNext()) {
            val registered = iterator.next()
            if (registered.sessionToken !in wantedTokens) {
                unregisterControllerCallback(registered)
                iterator.remove()
            }
        }
        val registeredTokens = registeredControllers.mapTo(HashSet()) { it.sessionToken }
        for (controller in controllers) {
            if (controller.sessionToken in registeredTokens) continue
            try {
                controller.registerCallback(controllerCallback, mainHandler)
                registeredControllers += controller
            } catch (e: Exception) {
                Log.w(TAG, "Unable to register media callback", e)
            }
        }
    }

    private fun unregisterControllerCallback(controller: MediaController) {
        try {
            controller.unregisterCallback(controllerCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to unregister media callback", e)
        }
    }

    private fun unregisterAllControllerCallbacks() {
        registeredControllers.forEach(::unregisterControllerCallback)
        registeredControllers.clear()
    }

    private fun bindControllers(controllers: List<MediaController>?) {
        if (destroyed) return
        val list = controllers.orEmpty()
        currentControllers = list
        // Subscribe to every active session so a resume in a session that was
        // already active (but not selected) still triggers re-selection.
        refreshControllerCallbacks(list)
        val selected = pickController(list)
        currentController = selected
        container.activeController = selected
        if (selected != null) {
            publishMediaState(selected)
        } else {
            container.onMediaSnapshot(null)
            clearArtwork()
            container.onMediaActions(MediaActions())
        }
    }

    private fun pickController(controllers: List<MediaController>): MediaController? {
        if (controllers.isEmpty()) return null
        val playing = controllers.filter {
            it.playbackState?.state == PlaybackState.STATE_PLAYING ||
                it.playbackState?.state == PlaybackState.STATE_BUFFERING
        }
        val current = currentController
        if (current != null && playing.any { it.sessionToken == current.sessionToken }) return current
        return playing.firstOrNull { it.metadata != null }
            ?: playing.firstOrNull()
            ?: current?.takeIf { c -> controllers.any { it.sessionToken == c.sessionToken } }
            ?: controllers.firstOrNull { it.metadata != null }
            ?: controllers.firstOrNull()
    }

    private fun publishMediaState(controller: MediaController) {
        if (destroyed) return
        val metadata = controller.metadata
        val state = controller.playbackState
        if (metadata == null && state == null) {
            container.onMediaSnapshot(null)
            clearArtwork()
            return
        }

        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)
            ?: ""
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        // Buffering is an active session, but it is not forward audio progress.
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastUpdate = state?.lastPositionUpdateTime ?: 0L
        // When playing, lastPositionUpdateTime is the elapsedRealtime at which
        // `position` was sampled, so PositionResolver can continue from there.
        val sampledAt = if (isPlaying && lastUpdate > 0L && lastUpdate <= nowElapsed) lastUpdate else nowElapsed
        val rawPosition = state?.position ?: 0L
        val playbackSpeed = state?.playbackSpeed?.takeIf { it.isFinite() && it > 0f } ?: 1f

        val snapshot = MediaSnapshot(
            title = title.trim(),
            artist = artist.trim(),
            album = album.trim(),
            positionMs = rawPosition.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            sampledAtMs = sampledAt,
            isPlaying = isPlaying,
            playbackSpeed = playbackSpeed
        )
        container.onMediaSnapshot(snapshot)

        val actionsMask = state?.actions ?: 0L
        val canPlayPause = if (isPlaying) {
            actionsMask and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE) != 0L
        } else {
            actionsMask and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L
        }
        container.onMediaActions(
            MediaActions(
                canPlayPause = canPlayPause,
                canSkipNext = actionsMask and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
                canSkipPrevious = actionsMask and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
                canSeek = actionsMask and PlaybackState.ACTION_SEEK_TO != 0L,
                isPlaying = isPlaying
            )
        )
        updateArtwork(metadata)
    }

    private fun updateArtwork(metadata: MediaMetadata?) {
        if (metadata == null) {
            clearArtwork()
            return
        }

        val uriString = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
        val identity = artworkIdentity(metadata, uriString)
        if (identity == artworkIdentity) return
        artworkIdentity = identity
        artworkJob?.cancel()

        val embedded = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
        if (embedded != null) {
            container.onArtwork(scaleBitmap(embedded).asImageBitmap())
            return
        }
        if (uriString.isNullOrBlank()) {
            container.onArtwork(null)
            return
        }
        artworkJob = ioScope.launch {
            val decoded = decodeArtworkUri(uriString)
            withContext(Dispatchers.Main) {
                if (!destroyed && artworkIdentity == identity) {
                    container.onArtwork(decoded)
                }
            }
        }
    }

    private fun artworkIdentity(metadata: MediaMetadata, uriString: String?): String =
        listOf(
            metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty(),
            (metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)).orEmpty().trim(),
            (metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)).orEmpty().trim(),
            (metadata.getString(MediaMetadata.METADATA_KEY_ALBUM)
                ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)).orEmpty().trim(),
            metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).toString(),
            uriString.orEmpty()
        ).joinToString(separator = "\u001f")

    private fun clearArtwork() {
        artworkJob?.cancel()
        artworkJob = null
        artworkIdentity = null
        container.onArtwork(null)
    }

    private fun decodeArtworkUri(uriString: String): ImageBitmap? = try {
        val uri = Uri.parse(uriString)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) {
            null
        } else {
            var sample = 1
            while (largest / sample > MAX_ARTWORK_PX) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = contentResolver.openInputStream(uri)
                ?.use { BitmapFactory.decodeStream(it, null, options) }
            bitmap?.asImageBitmap()
        }
    } catch (e: Exception) {
        Log.w(TAG, "Artwork URI could not be decoded", e)
        null
    }

    private fun scaleBitmap(bitmap: Bitmap): Bitmap {
        val largest = maxOf(bitmap.width, bitmap.height)
        if (largest <= MAX_ARTWORK_PX) return bitmap
        val scale = MAX_ARTWORK_PX.toFloat() / largest
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        } catch (e: Exception) {
            bitmap
        }
    }

    companion object {
        private const val TAG = "IslandNotification"
        private const val REBIND_DELAY_MS = 1_500L
        private const val MAX_APP_LABEL_CACHE_ENTRIES = 128
        private const val MAX_ARTWORK_PX = 512
        private const val EXTRA_CHRONOMETER_COUNT_DOWN = "android.chronometerCountDown"
        private const val EXTRA_MEDIA_SESSION = "android.mediaSession"
    }
}
