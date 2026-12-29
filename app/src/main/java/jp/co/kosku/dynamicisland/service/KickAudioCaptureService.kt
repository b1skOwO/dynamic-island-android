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
import android.media.MediaRecorder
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
 * Audio Playback Capture only works for apps that allow capture. Some music apps
 * (especially DRM-protected streaming apps) report silence to it. When playback
 * capture stays silent while media is playing, the service falls back to the
 * microphone so speaker playback can still drive the artwork bounce. The
 * microphone is only used while this foreground service is active and media is
 * playing; it returns to playback capture after media goes idle.
 */
class KickAudioCaptureService : Service() {

    private val container: jp.co.kosku.dynamicisland.AppContainer
        get() = (application as DynamicIslandApp).container

    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var microphoneTypeAllowed = false
    @Volatile private var running = false
    @Volatile private var captureGeneration = 0L
    @Volatile private var captureSource = CaptureSource.PLAYBACK

    private enum class CaptureSource {
        PLAYBACK,
        MICROPHONE
    }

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
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startAsForeground(): Boolean {
        val projectionType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        val typesWithMicrophone = projectionType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), typesWithMicrophone)
            microphoneTypeAllowed = true
            true
        } catch (first: Exception) {
            // A device or OS policy may reject the microphone foreground-service
            // type. Keep the original playback-capture behavior in that case.
            Log.w(TAG, "Microphone foreground service type unavailable; using playback capture only", first)
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), projectionType)
                microphoneTypeAllowed = false
                true
            } catch (second: Exception) {
                Log.e(TAG, "Unable to start media projection foreground service", second)
                false
            }
        }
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

        val playback = buildPlaybackAudioRecord(projection)
        if (playback != null && startRecordingLoop(playback, CaptureSource.PLAYBACK)) {
            return true
        }
        if (startMicrophoneFallback()) {
            Log.w(TAG, "Playback capture unavailable; using microphone fallback")
            return true
        }

        Log.w(TAG, "No usable audio capture source")
        releaseCapture()
        return false
    }

    private fun startRecordingLoop(record: AudioRecord, source: CaptureSource): Boolean {
        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start $source capture", e)
            runCatching { record.release() }
            return false
        }

        audioRecord = record
        captureSource = source
        running = true
        captureGeneration += 1
        val generation = captureGeneration
        captureThread = Thread(
            { captureLoop(record, source, generation) },
            "KickAudioCapture"
        ).apply { start() }
        container.setKickCaptureActive(true)
        container.setKickMicFallbackActive(source == CaptureSource.MICROPHONE)
        return true
    }

    private fun startMicrophoneFallback(): Boolean {
        if (!microphoneTypeAllowed) return false
        for (source in MICROPHONE_SOURCES) {
            val record = buildMicrophoneAudioRecord(source) ?: continue
            if (startRecordingLoop(record, CaptureSource.MICROPHONE)) return true
        }
        return false
    }

    private fun captureLoop(record: AudioRecord, source: CaptureSource, generation: Long) {
        val samples = ShortArray(READ_SAMPLES)
        val detector = if (source == CaptureSource.MICROPHONE) {
            KickDetector(SAMPLE_RATE, minimumRms = MICROPHONE_MINIMUM_RMS)
        } else {
            KickDetector(SAMPLE_RATE)
        }
        val silenceTracker = PlaybackSilenceTracker()
        var switchRequested = false
        var notPlayingSinceMs: Long? = null

        while (running && generation == captureGeneration) {
            val read = try {
                record.read(samples, 0, samples.size)
            } catch (e: Exception) {
                if (running && generation == captureGeneration) {
                    Log.w(TAG, "Audio read failed ($source)", e)
                }
                -1
            }
            if (!running || generation != captureGeneration) break
            if (read < 0) {
                Log.w(TAG, "Audio read ended ($source)")
                mainHandler.post {
                    if (generation == captureGeneration) stopSelf()
                }
                break
            }

            val nowMs = SystemClock.elapsedRealtime()
            val mediaPlaying = container.media.value?.isPlaying == true
            if (source == CaptureSource.PLAYBACK) {
                val hasSignal = read > 0 && hasSignal(samples, read)
                if (!switchRequested && microphoneTypeAllowed &&
                    silenceTracker.observe(hasSignal, mediaPlaying, nowMs)
                ) {
                    switchRequested = true
                    mainHandler.post {
                        if (generation == captureGeneration) {
                            switchToMicrophone(generation)
                        }
                    }
                }
                if (read == 0) {
                    if (!sleepBriefly()) break
                    continue
                }
            } else {
                if (!mediaPlaying) {
                    val since = notPlayingSinceMs ?: nowMs.also { notPlayingSinceMs = it }
                    if (!switchRequested && nowMs - since >= MICROPHONE_IDLE_SWITCH_MS) {
                        switchRequested = true
                        mainHandler.post {
                            if (generation == captureGeneration) {
                                switchBackToPlayback(generation)
                            }
                        }
                    }
                } else {
                    notPlayingSinceMs = null
                }
                if (read == 0) {
                    if (!sleepBriefly()) break
                    continue
                }
            }

            detector.sensitivity = container.settings.state.value.kickSensitivity
            detector.process(samples, read)?.let(container::onKick)
        }
    }

    private fun switchToMicrophone(expectedGeneration: Long) {
        if (!running || expectedGeneration != captureGeneration ||
            captureSource != CaptureSource.PLAYBACK
        ) return
        stopLoop()
        if (startMicrophoneFallback()) {
            Log.i(TAG, "Switched to microphone fallback")
            return
        }
        Log.w(TAG, "Microphone fallback failed; restoring playback capture")
        restorePlaybackOrStop()
    }

    private fun switchBackToPlayback(expectedGeneration: Long) {
        if (!running || expectedGeneration != captureGeneration ||
            captureSource != CaptureSource.MICROPHONE
        ) return
        stopLoop()
        val projection = mediaProjection
        val playback = projection?.let { buildPlaybackAudioRecord(it) }
        if (playback != null && startRecordingLoop(playback, CaptureSource.PLAYBACK)) {
            Log.i(TAG, "Switched back to playback capture")
            return
        }
        Log.w(TAG, "Playback capture restore failed; retrying microphone")
        if (!startMicrophoneFallback()) {
            stopSelf()
        }
    }

    private fun restorePlaybackOrStop() {
        val projection = mediaProjection
        val playback = projection?.let { buildPlaybackAudioRecord(it) }
        if (playback != null && startRecordingLoop(playback, CaptureSource.PLAYBACK)) return
        stopSelf()
    }

    private fun buildPlaybackAudioRecord(projection: MediaProjection): AudioRecord? {
        val minimumBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minimumBytes <= 0) {
            Log.w(TAG, "Unable to query playback capture buffer size")
            return null
        }
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(monoAudioFormat())
                .setBufferSizeInBytes(maxOf(minimumBytes * 2, MINIMUM_BUFFER_BYTES))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create playback AudioRecord", e)
            null
        }
        if (record?.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "Playback AudioRecord unavailable")
            runCatching { record?.release() }
            return null
        }
        return record
    }

    private fun buildMicrophoneAudioRecord(source: Int): AudioRecord? {
        val minimumBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minimumBytes <= 0) {
            Log.w(TAG, "Unable to query microphone buffer size")
            return null
        }
        val record = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(monoAudioFormat())
                .setBufferSizeInBytes(maxOf(minimumBytes * 2, MINIMUM_BUFFER_BYTES))
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create microphone AudioRecord (source=$source)", e)
            null
        }
        if (record?.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "Microphone AudioRecord unavailable (source=$source)")
            runCatching { record?.release() }
            return null
        }
        return record
    }

    private fun monoAudioFormat(): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()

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

    private fun stopLoop() {
        running = false
        captureGeneration += 1
        val record = audioRecord
        audioRecord = null
        val thread = captureThread
        captureThread = null
        if (record != null) {
            try {
                record.stop()
            } catch (e: Exception) {
                Log.d(TAG, "AudioRecord stop failed: ${e.message}")
            }
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(THREAD_JOIN_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (record != null) {
            try {
                record.release()
            } catch (e: Exception) {
                Log.d(TAG, "AudioRecord release failed: ${e.message}")
            }
        }
    }

    private fun releaseCapture() {
        stopLoop()
        container.setKickCaptureActive(false)
        container.setKickMicFallbackActive(false)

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
        private const val MICROPHONE_IDLE_SWITCH_MS = 3_000L
        private const val MICROPHONE_MINIMUM_RMS = 0.006f
        private val MICROPHONE_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.MIC
        )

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
