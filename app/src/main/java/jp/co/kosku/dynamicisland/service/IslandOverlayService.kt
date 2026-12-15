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
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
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
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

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
    private var touchRegionController: OverlayTouchableRegionController? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var settingsJob: Job? = null
    private var stateJob: Job? = null
    private var selectedAppMonitorJob: Job? = null
    private var usageStatsMonitor: UsageStatsForegroundAppMonitor? = null
    private var hiddenBySelectedApp = false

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
        val touchRegion = OverlayTouchableRegionController()
        val view = ComposeView(this).apply {
            // Compose requires all three owners before the view is attached.
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                DynamicIslandRoot(container, onIslandBoundsChanged = touchRegion::update)
            }
        }
        val params = buildLayoutParams()
        try {
            manager.addView(view, params)
            touchRegion.install(view)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to add overlay window", e)
            touchRegion.close()
            owner.destroy()
            stopSelf()
            return
        }
        composeView = view
        touchRegionController = touchRegion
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
        touchRegionController?.close()
        touchRegionController = null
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
            container.islandState.collect { state ->
                applyTouchability(!hiddenBySelectedApp && state.primary !is IslandContent.Idle)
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
        val view = composeView ?: return
        if (!view.isAttachedToWindow) return
        view.visibility = if (hidden) View.GONE else View.VISIBLE
        val interactive = !hidden && container.islandState.value.primary !is IslandContent.Idle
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
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to update overlay touchability", e)
        }
    }

    private fun applyOffsets(state: IslandSettingsState) {
        val view = composeView ?: return
        if (!view.isAttachedToWindow) return
        val params = overlayParams ?: return
        val x = dpToPx(state.offsetXDp)
        val y = dpToPx(state.offsetYDp)
        if (params.x == x && params.y == y) return
        params.x = x
        params.y = y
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
            // Keep a fixed, bounded surface so WindowManager does not resize
            // the overlay on each Compose expansion frame.
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = dpToPx(MAX_WINDOW_HEIGHT_DP)
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            format = PixelFormat.TRANSLUCENT
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = dpToPx(settings.offsetXDp)
            y = dpToPx(settings.offsetYDp)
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
        private const val ACTION_STOP = "jp.co.kosku.dynamicisland.action.STOP_OVERLAY"
        private const val MAX_WINDOW_HEIGHT_DP = 520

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

/**
 * Restricts an application-overlay window to the island's rectangle. Android
 * exposes this ViewTreeObserver API as hidden; reflection is best-effort and
 * can be rejected for targetSdk 35, so real-device verification is required.
 */
private class OverlayTouchableRegionController {
    @Volatile
    private var boundsInWindow: Rect? = null
    private var view: ComposeView? = null
    private var observer: Any? = null
    private var listener: Any? = null
    private var removeListenerMethod: Method? = null

    fun install(composeView: ComposeView): Boolean {
        view = composeView
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val observerInstance = composeView.viewTreeObserver
            val observerClass = Class.forName("android.view.ViewTreeObserver")
            val listenerClass = Class.forName(
                "android.view.ViewTreeObserver\$OnComputeInternalInsetsListener"
            )
            val infoClass = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
            val addMethod = observerClass.getDeclaredMethod(
                "addOnComputeInternalInsetsListener",
                listenerClass
            ).apply { isAccessible = true }
            val removeMethod = observerClass.getDeclaredMethod(
                "removeOnComputeInternalInsetsListener",
                listenerClass
            ).apply { isAccessible = true }
            val regionField = infoClass.getField("touchableRegion")
            val setInsetsMethod = infoClass.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
            val regionMode = infoClass.getField("TOUCHABLE_INSETS_REGION").getInt(null)
            val handler = InvocationHandler { _, method, args ->
                when (method.name) {
                    "onComputeInternalInsets" -> {
                        val info = args?.firstOrNull() ?: return@InvocationHandler null
                        setInsetsMethod.invoke(info, regionMode)
                        val region = regionField.get(info) as Region
                        val bounds = boundsInWindow
                        if (bounds == null || bounds.isEmpty) region.setEmpty() else region.set(bounds)
                        null
                    }
                    "toString" -> "IslandTouchableRegionListener"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> false
                    else -> null
                }
            }
            val listenerProxy = Proxy.newProxyInstance(
                listenerClass.classLoader,
                arrayOf(listenerClass),
                handler
            )
            addMethod.invoke(observerInstance, listenerProxy)
            observer = observerInstance
            listener = listenerProxy
            removeListenerMethod = removeMethod
            true
        } catch (e: Throwable) {
            Log.w(
                "IslandOverlayService",
                "Touchable-region reflection unavailable; island bounds may not pass touches through",
                e
            )
            false
        }
    }

    fun update(bounds: Rect?) {
        val copy = bounds?.let(::Rect)
        if (boundsInWindow == copy) return
        boundsInWindow = copy
        // Invalidating schedules a traversal; the internal-insets callback then
        // publishes the latest region without resizing the WindowManager surface.
        view?.postInvalidateOnAnimation()
    }

    fun close() {
        val oldObserver = observer
        val oldListener = listener
        val removeMethod = removeListenerMethod
        if (oldObserver != null && oldListener != null && removeMethod != null) {
            try {
                removeMethod.invoke(oldObserver, oldListener)
            } catch (e: Exception) {
                Log.w("IslandOverlayService", "Unable to remove touch-region listener", e)
            }
        }
        observer = null
        listener = null
        removeListenerMethod = null
        view = null
        boundsInWindow = null
    }
}
