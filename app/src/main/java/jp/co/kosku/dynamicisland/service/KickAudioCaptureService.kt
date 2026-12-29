package jp.co.kosku.dynamicisland.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import jp.co.kosku.dynamicisland.DynamicIslandApp
import jp.co.kosku.dynamicisland.R
import jp.co.kosku.dynamicisland.audio.KickDetector
import jp.co.kosku.dynamicisland.audio.PlaybackSilenceTracker
import jp.co.kosku.dynamicisland.ui.MainActivity

/**
 * Captures playback audio from other apps through a user-approved [MediaProjection]
 * and forwards kick onsets to the process-wide [jp.co.kosku.dynamicisland.AppContainer].
 *
 * Audio Playback Capture only works for apps that allow capture and does not affect
 * playback itself; recording requires the RECORD_AUDIO runtime permission. When a
 * playing app returns digital silence to AudioPlaybackCapture, the service falls
 * back to the global output-mix Visualizer (no microphone input) so apps such as
 * Spotify can still drive the artwork bounce on supported devices.
 */
class KickAudioCaptureService : Service() {

    private val container: jp.co.kosku.dynamicisland.AppContainer
        get() = (application as DynamicIslandApp).container

    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var visualizerFallback: KickVisualizerCapture? = null

    @Volatile
    private var isCapturing = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!startAsForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val resultData = intent.resultDataExtra()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                if (resultData == null || resultCode != Activity.RESULT_OK) {
                    Log.w(TAG, "Missing media projection grant")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!startCapture(resultCode, resultData)) {
                    stopSelf()
                }
            }
            ACTION_STOP -> stopSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseCapture()
        container.setKickCaptureActive(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startAsForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
        true
    } catch (e: Exception) {
        Log.e(TAG, "Unable to start media projection foreground service", e)
        false
    }

    private fun startCapture(resultCode: Int, resultData: Intent): Boolean {
        releaseCapture()

        val manager = getSystemService(MediaProjectionManager::class.java)
        val projection = try {
            manager?.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to obtain MediaProjection", e)
            null
        }
        if (projection == null) {
            Log.w(TAG, "MediaProjection unavailable")
            return false
        }

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    if (mediaProjection === projection) {
                        releaseCapture()
                        stopSelf()
                    }
                }
            }
        }
        projection.registerCallback(callback, mainHandler)
        mediaProjection = projection
        projectionCallback = callback

        val record = try {
            buildAudioRecord(projection)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to create playback AudioRecord", e)
            null
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "Playback AudioRecord unavailable")
            record?.release()
            releaseCapture()
            return false
        }

        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start recording playback audio", e)
            record.release()
            releaseCapture()
            return false
        }

        audioRecord = record
        isCapturing = true
        container.setKickCaptureActive(true)
        captureThread = Thread({ captureLoop(record) }, "KickAudioCapture").apply { start() }
        return true
    }

    private fun buildAudioRecord(projection: MediaProjection): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minimumBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = maxOf(minimumBytes * 2, MINIMUM_BUFFER_BYTES)
        return AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferBytes)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()
    }

    private fun captureLoop(record: AudioRecord) {
        val samples = ShortArray(READ_SAMPLES)
        val detector = KickDetector(SAMPLE_RATE)
        val silenceTracker = PlaybackSilenceTracker()
        var visualizerWanted = false
        while (isCapturing) {
            val read = try {
                record.read(samples, 0, samples.size)
            } catch (e: Exception) {
                if (isCapturing) Log.w(TAG, "Playback audio read failed", e)
                -1
            }
            if (!isCapturing) break
            if (read < 0) {
                Log.w(TAG, "Playback audio read failed")
                mainHandler.post {
                    if (isCapturing) stopSelf()
                }
                break
            }

            val nowMs = SystemClock.elapsedRealtime()
            val mediaPlaying = container.media.value?.isPlaying == true
            val hasSignal = read > 0 && hasSignal(samples, read)
            val wanted = silenceTracker.observe(hasSignal, mediaPlaying, nowMs)
            if (wanted != visualizerWanted) {
                visualizerWanted = wanted
                mainHandler.post {
                    if (wanted) {
                        if (isCapturing) setVisualizerFallbackEnabled(true)
                    } else {
                        setVisualizerFallbackEnabled(false)
                    }
                }
            }
            if (read == 0) {
                if (!sleepBriefly()) break
                continue
            }

            detector.sensitivity = container.settings.state.value.kickSensitivity
            val strength = detector.process(samples, read) ?: continue
            container.onKick(strength)
        }
    }

    private fun setVisualizerFallbackEnabled(enabled: Boolean) {
        if (enabled) {
            if (visualizerFallback != null) return
            val fallback = KickVisualizerCapture(container)
            if (fallback.start()) {
                visualizerFallback = fallback
                container.setKickVisualizerFallbackActive(true)
            } else {
                fallback.release()
                container.setKickVisualizerFallbackActive(false)
            }
        } else {
            visualizerFallback?.release()
            visualizerFallback = null
            container.setKickVisualizerFallbackActive(false)
        }
    }

    private fun hasSignal(samples: ShortArray, length: Int): Boolean {
        for (index in 0 until length) {
            if (samples[index].toInt() != 0) return true
        }
        return false
    }

    private fun sleepBriefly(): Boolean = try {
        Thread.sleep(IDLE_READ_SLEEP_MS)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun releaseCapture() {
        isCapturing = false
        setVisualizerFallbackEnabled(false)
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (e: Exception) {
                Log.d(TAG, "AudioRecord stop failed: ${e.message}")
            }
            record.release()
        }
        val thread = captureThread
        captureThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(THREAD_JOIN_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val callback = projectionCallback
        val projection = mediaProjection
        projectionCallback = null
        mediaProjection = null
        if (callback != null && projection != null) {
            try {
                projection.unregisterCallback(callback)
            } catch (e: Exception) {
                Log.d(TAG, "Unable to unregister projection callback", e)
            }
        }
        if (projection != null) {
            try {
                projection.stop()
            } catch (e: Exception) {
                Log.d(TAG, "Unable to stop MediaProjection", e)
            }
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.kick_capture_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.kick_capture_channel_description)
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
            .setContentTitle(getString(R.string.kick_capture_notification_title))
            .setContentText(getString(R.string.kick_capture_notification_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun Intent.resultDataExtra(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            getParcelableExtra(EXTRA_RESULT_DATA)
        }

    companion object {
        private const val TAG = "KickAudioCapture"
        private const val CHANNEL_ID = "kick_audio_capture"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_START = "jp.co.kosku.dynamicisland.action.START_KICK_CAPTURE"
        private const val ACTION_STOP = "jp.co.kosku.dynamicisland.action.STOP_KICK_CAPTURE"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val SAMPLE_RATE = 44_100
        private const val READ_SAMPLES = 512
        private const val MINIMUM_BUFFER_BYTES = 4_096
        private const val THREAD_JOIN_TIMEOUT_MS = 300L
        private const val IDLE_READ_SLEEP_MS = 10L

        fun start(context: Context, resultCode: Int, resultData: Intent) {
            try {
                val intent = Intent(context, KickAudioCaptureService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_RESULT_CODE, resultCode)
                    putExtra(EXTRA_RESULT_DATA, resultData)
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to start kick audio capture", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, KickAudioCaptureService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop kick audio capture", e)
            }
        }
    }
}
