package jp.co.kosku.dynamicisland.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import jp.co.kosku.dynamicisland.core.settings.IslandSettingsState
import jp.co.kosku.dynamicisland.DynamicIslandApp
import jp.co.kosku.dynamicisland.core.foreground.hasUsageStatsAccess
import jp.co.kosku.dynamicisland.core.foreground.shouldHideOverlay
import jp.co.kosku.dynamicisland.R
import jp.co.kosku.dynamicisland.domain.model.IslandContent
import jp.co.kosku.dynamicisland.ui.MainActivity
import jp.co.kosku.dynamicisland.ui.island.DynamicIslandRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Persistent foreground service that hosts the island Compose UI in a
 * TYPE_APPLICATION_OVERLAY window.
 *
 * Uses foregroundServiceType="specialUse" (required when targeting 35).
 */
class IslandOverlayService : Service() {

    private val container: jp.co.kosku.dynamicisland.AppContainer
        get() = (application as DynamicIslandApp).container

    private val windowManager: WindowManager by lazy { getSystemService(WindowManager::class.java) }

    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var composeView: ComposeView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var settingsJob: Job? = null
    private var stateJob: Job? = null
    private var selectedAppMonitorJob: Job? = null
    private var usageStatsMonitor: UsageStatsForegroundAppMonitor? = null
    private var hiddenBySelectedApp = false
    private var contentTransitioning = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing; stopping service")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startAsForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureOverlay()
        requestListenerRebindIfGranted()
        return START_STICKY
    }

    override fun onDestroy() {
        settingsJob?.cancel()
        settingsJob = null
        stateJob?.cancel()
        stateJob = null
        selectedAppMonitorJob?.cancel()
        selectedAppMonitorJob = null
        usageStatsMonitor?.reset()
        usageStatsMonitor = null
        serviceScope.cancel()
        removeOverlay()
        container.overlayRunning.value = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startAsForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException (API 31+), SecurityException, ...
        Log.e(TAG, "Unable to start foreground service", e)
        false
    }

    private fun ensureOverlay() {
        if (composeView != null) {
            container.overlayRunning.value = true
            return
        }
        val manager = windowManager ?: run {
            Log.e(TAG, "WindowManager unavailable")
            stopSelf()
            return
        }
        val owner = OverlayLifecycleOwner().apply { create() }
        val view = ComposeView(this).apply {
            // Compose requires all three owners before the view is attached.
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                DynamicIslandRoot(
                    container = container,
                    onResizeWindow = { widthPx, heightPx, reason ->
                        resizeOverlayWindow(widthPx, heightPx, reason)
                    },
                    onTransitioningChange = { transitioning ->
                        contentTransitioning = transitioning
                        refreshTouchability()
                    }
                )
            }
        }
        val params = buildLayoutParams()
        try {
            manager.addView(view, params)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to add overlay window", e)
            owner.destroy()
            stopSelf()
            return
        }
        composeView = view
        overlayParams = params
        lifecycleOwner = owner
        owner.resume()
        container.overlayRunning.value = true
        startSettingsCollector()
        startStateCollector()
        startSelectedAppMonitor()
    }

    private fun removeOverlay() {
        val view = composeView
        composeView = null
        overlayParams = null
        if (view != null) {
            try {
                windowManager?.removeViewImmediate(view)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to remove overlay window", e)
            }
        }
        lifecycleOwner?.destroy()
        lifecycleOwner = null
    }

    private fun startSettingsCollector() {
        settingsJob?.cancel()
        settingsJob = serviceScope.launch {
            container.settings.state.collect { state ->
                applyOffsets(state)
            }
        }
    }

    private fun startStateCollector() {
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            container.islandState.collect {
                refreshTouchability()
            }
        }
    }

    private fun startSelectedAppMonitor() {
        selectedAppMonitorJob?.cancel()
        val monitor = usageStatsMonitor ?: UsageStatsForegroundAppMonitor(applicationContext).also {
            usageStatsMonitor = it
        }
        monitor.reset()
        selectedAppMonitorJob = serviceScope.launch {
            container.settings.state.collectLatest { settings ->
                val selectedPackages = settings.hiddenAppPackages
                if (!settings.hideWhenSelectedAppOpen || selectedPackages.isEmpty()) {
                    monitor.reset()
                    applySelectedAppHidden(false)
                    return@collectLatest
                }

                while (isActive) {
                    val powerManager = getSystemService(PowerManager::class.java)
                    if (powerManager?.isInteractive != false) {
                        val usageAccessGranted = hasUsageStatsAccess(this@IslandOverlayService)
                        if (!usageAccessGranted) {
                            monitor.reset()
                            applySelectedAppHidden(false)
                        } else {
                            val foregroundPackage = monitor.poll()
                            val shouldHide = shouldHideOverlay(
                                hideWhenSelectedAppOpen = settings.hideWhenSelectedAppOpen,
                                hasUsageAccess = true,
                                hiddenAppPackages = selectedPackages,
                                currentForegroundPackage = foregroundPackage
                            )
                            applySelectedAppHidden(shouldHide)
                        }
                    }
                    delay(1_200L)
                }
            }
        }
    }

    private fun applySelectedAppHidden(hidden: Boolean) {
        if (hiddenBySelectedApp == hidden) return
        hiddenBySelectedApp = hidden
        // Pause Compose (animations/frame callbacks) while the overlay is hidden for a
        // selected foreground app. Coroutine effects that use delay continue updating
        // PlaybackGate/timer state; recomposition resumes as soon as the overlay returns.
        if (hidden) lifecycleOwner?.pause() else lifecycleOwner?.resume()
        val view = composeView ?: return
        if (!view.isAttachedToWindow) return
        view.visibility = if (hidden) View.GONE else View.VISIBLE
        refreshTouchability()
    }

    private fun refreshTouchability() {
        val interactive = !hiddenBySelectedApp &&
            !contentTransitioning &&
            container.islandState.value.primary !is IslandContent.Idle
        applyTouchability(interactive)
    }

    private fun applyTouchability(interactive: Boolean) {
        val view = composeView ?: return
        if (!view.isAttachedToWindow) return
        val params = overlayParams ?: return
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val flags = if (interactive) baseFlags else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (params.flags == flags) return
        params.flags = flags
        params.alpha = 1f
        params.windowAnimations = 0
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to update overlay touchability", e)
        }
    }

    /** Applies only endpoint/stable sizes; animation frames never call this method. */
    private fun resizeOverlayWindow(widthPx: Int, heightPx: Int, reason: String): Boolean {
        if (widthPx <= 0 || heightPx <= 0) return false
        val view = composeView ?: return false
        if (!view.isAttachedToWindow) return false
        val params = overlayParams ?: return false
        val manager = windowManager ?: return false
        if (params.width == widthPx && params.height == heightPx) return true

        val oldWidth = params.width
        val oldHeight = params.height
        params.width = widthPx
        params.height = heightPx
        params.alpha = 1f
        params.windowAnimations = 0
        return try {
            manager.updateViewLayout(view, params)
            Log.d(TAG, "Overlay size update: reason=$reason size=${widthPx}x${heightPx}px")
            true
        } catch (e: Exception) {
            params.width = oldWidth
            params.height = oldHeight
            Log.w(TAG, "Unable to resize overlay window (reason=$reason)", e)
            false
        }
    }

    private fun applyOffsets(state: IslandSettingsState) {
        val view = composeView ?: return
        if (!view.isAttachedToWindow) return
        val params = overlayParams ?: return
        val x = dpToPx(state.offsetXDp)
        val y = dpToPx(state.offsetYDp + TOP_OFFSET_DP)
        if (params.x == x && params.y == y) return
        params.x = x
        params.y = y
        params.alpha = 1f
        params.windowAnimations = 0
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to update overlay position", e)
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun buildLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams().apply {
            val settings = container.settings.state.value
            // Start with wrap content, then pin exact dimensions from Compose
            // once measured and resize only at stable/animation endpoints.
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            format = PixelFormat.TRANSLUCENT
            alpha = 1f
            dimAmount = 0f
            windowAnimations = 0
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = dpToPx(settings.offsetXDp)
            y = dpToPx(settings.offsetYDp + TOP_OFFSET_DP)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "DynamicIslandOverlay"
            // Do not inset the overlay for status/navigation bars: the island is
            // meant to sit on the camera cutout / status bar area.
            setFitInsetsTypes(0)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island_notification)
            .setContentTitle(getString(R.string.foreground_notification_title))
            .setContentText(getString(R.string.foreground_notification_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /**
     * MIUI/HyperOS sometimes drops the notification listener binding without
     * telling the app; asking the system to rebind is a cheap safety net.
     */
    private fun requestListenerRebindIfGranted() {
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

    companion object {
        private const val TAG = "IslandOverlayService"
        private const val CHANNEL_ID = "island_service"
        private const val NOTIFICATION_ID = 1001
        private const val TOP_OFFSET_DP = 6
        private const val ACTION_STOP = "jp.co.kosku.dynamicisland.action.STOP_OVERLAY"

        /** Starts (or re-delivers START to) the foreground overlay service. */
        fun start(context: Context) {
            try {
                val intent = Intent(context, IslandOverlayService::class.java)
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to start overlay service", e)
            }
        }

        /** Stops the overlay service if it is running. */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, IslandOverlayService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop overlay service", e)
            }
        }
    }
}
