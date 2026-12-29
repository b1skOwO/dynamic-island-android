package jp.co.kosku.dynamicisland.service

import android.media.audiofx.Visualizer
import android.util.Log
import jp.co.kosku.dynamicisland.AppContainer
import jp.co.kosku.dynamicisland.audio.KickDetector

/**
 * Global output-mix visualization fallback for apps that refuse
 * AudioPlaybackCapture. It requires RECORD_AUDIO and MODIFY_AUDIO_SETTINGS,
 * never accesses the microphone, and only runs while the fallback is active.
 *
 * Visualizer calls us on the main looper with 8-bit unsigned waveform chunks.
 * The callback interval can be as long as 50 ms, so the detector is fed each
 * callback's latest samples and uses the sampling rate supplied by the system.
 */
internal class KickVisualizerCapture(
    private val container: AppContainer
) {
    private var visualizer: Visualizer? = null
    private var detector: KickDetector? = null
    private var detectorSampleRate = 0
    private var pcm = ShortArray(0)

    @Volatile
    private var active = false

    private val listener = object : Visualizer.OnDataCaptureListener {
        override fun onWaveFormDataCapture(
            visualizer: Visualizer,
            waveform: ByteArray,
            samplingRate: Int
        ) {
            if (!active || waveform.isEmpty() || samplingRate <= 0) return
            val currentDetector = detector?.takeIf { detectorSampleRate == samplingRate }
                ?: KickDetector(samplingRate).also {
                    detector = it
                    detectorSampleRate = samplingRate
                }
            if (pcm.size != waveform.size) pcm = ShortArray(waveform.size)
            for (index in waveform.indices) {
                // Visualizer wave data is 8-bit unsigned mono; convert to PCM16.
                val centered = (waveform[index].toInt() and 0xFF) - 128
                pcm[index] = (centered shl 8).toShort()
            }
            currentDetector.sensitivity = container.settings.state.value.kickSensitivity
            currentDetector.process(pcm)?.let(container::onKick)
        }

        override fun onFftDataCapture(visualizer: Visualizer, fft: ByteArray, samplingRate: Int) = Unit
    }

    fun start(): Boolean {
        if (active) return true
        val created = try {
            Visualizer(0)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create global Visualizer", e)
            return false
        }
        try {
            val range = Visualizer.getCaptureSizeRange()
            if (range == null || range.size < 2) {
                Log.w(TAG, "Visualizer capture-size range unavailable")
                created.release()
                return false
            }
            created.setCaptureSize(DEFAULT_CAPTURE_SIZE.coerceIn(range[0], range[1]))
            val listenerStatus = created.setDataCaptureListener(
                listener,
                Visualizer.getMaxCaptureRate(),
                true,
                false
            )
            if (listenerStatus != Visualizer.SUCCESS) {
                Log.w(TAG, "Unable to register Visualizer listener: $listenerStatus")
                created.release()
                return false
            }
            val enableStatus = created.setEnabled(true)
            if (enableStatus != Visualizer.SUCCESS) {
                Log.w(TAG, "Unable to enable Visualizer: $enableStatus")
                runCatching { created.setDataCaptureListener(null, 0, false, false) }
                created.release()
                return false
            }
            visualizer = created
            active = true
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start global Visualizer", e)
            runCatching { created.setDataCaptureListener(null, 0, false, false) }
            runCatching { created.release() }
            return false
        }
    }

    fun release() {
        active = false
        detector = null
        detectorSampleRate = 0
        pcm = ShortArray(0)
        val current = visualizer
        visualizer = null
        if (current != null) {
            try {
                current.setDataCaptureListener(null, 0, false, false)
            } catch (e: Exception) {
                Log.d(TAG, "Unable to detach Visualizer listener", e)
            }
            try {
                current.setEnabled(false)
            } catch (e: Exception) {
                Log.d(TAG, "Unable to disable Visualizer", e)
            }
            try {
                current.release()
            } catch (e: Exception) {
                Log.d(TAG, "Unable to release Visualizer", e)
            }
        }
    }

    private companion object {
        private const val TAG = "KickVisualizer"
        private const val DEFAULT_CAPTURE_SIZE = 1024
    }
}
