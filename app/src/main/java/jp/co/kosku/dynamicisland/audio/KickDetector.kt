package jp.co.kosku.dynamicisland.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** A single detected kick onset, identified by [serial] so repeated hits still animate. */
data class KickPulse(
    val serial: Long = 0L,
    val strength: Float = 0f
)

/**
 * Detects kick-drum onsets from mono 16-bit PCM.
 *
 * The signal is band-limited to the kick's low range (40-170 Hz), then an onset is
 * emitted when its short-term RMS rises sharply above a slow adaptive envelope.
 * The detector is deliberately small and allocation-free after construction so it can
 * run on the audio capture thread.
 */
class KickDetector(
    sampleRate: Int,
    private val minimumRms: Float = MINIMUM_RMS
) {

    private val highPass = BiquadFilter.highPass(sampleRate.toFloat(), HIGH_PASS_HZ, FILTER_Q)
    private val lowPass = BiquadFilter.lowPass(sampleRate.toFloat(), LOW_PASS_HZ, FILTER_Q)
    private val sampleRateDouble = sampleRate.coerceAtLeast(1).toDouble()

    private var slowEnvelope = 0f
    private var fastPower = 0f
    private var previousOnsetLevel = 0f
    private var elapsedSeconds = 0.0
    private var lastKickSeconds = Double.NEGATIVE_INFINITY

    /**
     * Higher values make weaker kicks trigger; 1.0 is the default.
     * The service updates this from the user's setting while capture is running.
     */
    var sensitivity: Float = 1.0f
        set(value) {
            field = value.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
        }

    /**
     * Feeds [length] mono samples and returns a normalized strength in `0.4..1.0`
     * when a kick onset is detected, or `null` otherwise.
     */
    fun process(samples: ShortArray, length: Int = samples.size): Float? {
        val safeLength = length.coerceIn(0, samples.size)
        if (safeLength == 0) return null

        var filteredEnergy = 0.0
        for (index in 0 until safeLength) {
            val input = samples[index] / 32768.0f
            val lowBand = lowPass.process(highPass.process(input))
            filteredEnergy += (lowBand * lowBand).toDouble()
        }

        val lowRms = sqrt(filteredEnergy / safeLength).toFloat()
        val durationSeconds = safeLength / sampleRateDouble
        elapsedSeconds += durationSeconds

        val fastAlpha = (1f - exp(-durationSeconds / FAST_ENVELOPE_TAU_SECONDS)).toFloat()
        fastPower += ((lowRms * lowRms) - fastPower) * fastAlpha
        val onsetLevel = sqrt(fastPower)

        val thresholdRatio = max(MINIMUM_THRESHOLD_RATIO, BASE_THRESHOLD_RATIO / sensitivity)
        val envelopeFloor = max(slowEnvelope, minimumRms)
        val ratio = onsetLevel / envelopeFloor
        val isLoudEnough = onsetLevel >= minimumRms
        val isRising = previousOnsetLevel <= minimumRms || onsetLevel > previousOnsetLevel * RISE_RATIO
        val isOutsideCooldown = elapsedSeconds - lastKickSeconds >= COOLDOWN_SECONDS
        val isKick = isLoudEnough && isRising && isOutsideCooldown && ratio >= thresholdRatio

        val strength = if (isKick) {
            lastKickSeconds = elapsedSeconds
            val excess = ((ratio - thresholdRatio) / thresholdRatio).coerceIn(0f, 1f)
            MINIMUM_STRENGTH + ((1f - MINIMUM_STRENGTH) * excess)
        } else {
            null
        }

        // Chase transients slowly so a kick does not raise the floor immediately, but
        // let the floor follow sustained loud music over roughly half a second.
        val alpha = (1f - exp(-durationSeconds / ENVELOPE_TAU_SECONDS)).toFloat()
        val trackingAlpha = if (onsetLevel > slowEnvelope) alpha * RISING_ENVELOPE_SHARE else alpha
        slowEnvelope += (onsetLevel - slowEnvelope) * trackingAlpha
        previousOnsetLevel = onsetLevel

        return strength
    }

    fun reset() {
        highPass.reset()
        lowPass.reset()
        slowEnvelope = 0f
        fastPower = 0f
        previousOnsetLevel = 0f
        elapsedSeconds = 0.0
        lastKickSeconds = Double.NEGATIVE_INFINITY
    }

    private class BiquadFilter(
        private val b0: Float,
        private val b1: Float,
        private val b2: Float,
        private val a1: Float,
        private val a2: Float
    ) {
        private var z1 = 0f
        private var z2 = 0f

        fun process(input: Float): Float {
            val output = (b0 * input) + z1
            z1 = (b1 * input) - (a1 * output) + z2
            z2 = (b2 * input) - (a2 * output)
            return output
        }

        fun reset() {
            z1 = 0f
            z2 = 0f
        }

        companion object {
            fun highPass(sampleRate: Float, frequency: Float, q: Float): BiquadFilter {
                val omega = (2.0 * PI * frequency / sampleRate).toFloat()
                val cosine = cos(omega)
                val alpha = sin(omega) / (2f * q)
                val a0 = 1f + alpha
                return BiquadFilter(
                    b0 = ((1f + cosine) / 2f) / a0,
                    b1 = (-(1f + cosine)) / a0,
                    b2 = ((1f + cosine) / 2f) / a0,
                    a1 = (-2f * cosine) / a0,
                    a2 = (1f - alpha) / a0
                )
            }

            fun lowPass(sampleRate: Float, frequency: Float, q: Float): BiquadFilter {
                val omega = (2.0 * PI * frequency / sampleRate).toFloat()
                val cosine = cos(omega)
                val alpha = sin(omega) / (2f * q)
                val a0 = 1f + alpha
                return BiquadFilter(
                    b0 = ((1f - cosine) / 2f) / a0,
                    b1 = (1f - cosine) / a0,
                    b2 = ((1f - cosine) / 2f) / a0,
                    a1 = (-2f * cosine) / a0,
                    a2 = (1f - alpha) / a0
                )
            }
        }
    }

    companion object {
        private const val HIGH_PASS_HZ = 40f
        private const val LOW_PASS_HZ = 170f
        private const val FILTER_Q = 0.707f
        private const val MINIMUM_RMS = 0.018f
        // Mixed music often has a sustained bass floor beneath every kick. A 2.2x
        // rise requirement only catches kicks in sparse material (e.g. video speech
        // or isolated drum hits); lower the requirement while keeping the adaptive
        // envelope and cooldown so steady bass still does not retrigger repeatedly.
        private const val BASE_THRESHOLD_RATIO = 1.6f
        private const val MINIMUM_THRESHOLD_RATIO = 1.25f
        private const val RISE_RATIO = 1.12f
        private const val COOLDOWN_SECONDS = 0.14
        private const val FAST_ENVELOPE_TAU_SECONDS = 0.025f
        private const val ENVELOPE_TAU_SECONDS = 0.45f
        private const val RISING_ENVELOPE_SHARE = 0.35f
        private const val MINIMUM_STRENGTH = 0.4f
        private const val MIN_SENSITIVITY = 0.5f
        private const val MAX_SENSITIVITY = 2.0f
    }
}
