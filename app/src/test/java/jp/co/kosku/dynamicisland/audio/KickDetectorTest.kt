package jp.co.kosku.dynamicisland.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class KickDetectorTest {

    private val sampleRate = 44_100

    @Test
    fun silenceProducesNoKick() {
        val detector = KickDetector(sampleRate)
        val detections = feed(detector, ShortArray(sampleRate))

        assertEquals(0, detections.size)
    }

    @Test
    fun kickBurstProducesOneOnset() {
        val detector = KickDetector(sampleRate)
        val samples = ShortArray(sampleRate / 2) { index ->
            val seconds = index.toDouble() / sampleRate
            val envelope = exp(-seconds / 0.05)
            val wave = sin(2.0 * PI * 65.0 * seconds) * 0.75 + sin(2.0 * PI * 130.0 * seconds) * 0.25
            (wave * envelope * Short.MAX_VALUE * 0.8).toInt().toShort()
        }

        val detections = feed(detector, samples)

        assertEquals(1, detections.size)
        assertTrue(detections.single() >= 0.4f)
    }

    @Test
    fun periodicKicksAreDetectedSeparately() {
        val detector = KickDetector(sampleRate)
        val totalSamples = sampleRate * 2
        val samples = ShortArray(totalSamples) { index ->
            val seconds = index.toDouble() / sampleRate
            val kickIndex = (seconds / 0.5).toInt()
            val sinceKick = seconds - (kickIndex * 0.5)
            if (sinceKick >= 0.16) {
                0
            } else {
                val envelope = exp(-sinceKick / 0.04)
                (sin(2.0 * PI * 70.0 * sinceKick) * envelope * Short.MAX_VALUE * 0.8).toInt().toShort()
            }
        }

        val detections = feed(detector, samples)

        assertTrue("expected at least 3 kicks, got ${detections.size}", detections.size >= 3)
    }

    @Test
    fun kicksOverContinuousBassAreDetected() {
        val detector = KickDetector(sampleRate)
        val samples = ShortArray(sampleRate * 4) { index ->
            val seconds = index.toDouble() / sampleRate
            val bass = sin(2.0 * PI * 55.0 * seconds) * 0.30
            val sinceKick = seconds % 0.5
            val kick = if (sinceKick < 0.18) {
                val envelope = exp(-sinceKick / 0.05)
                (sin(2.0 * PI * 65.0 * sinceKick) * 0.8 +
                    sin(2.0 * PI * 130.0 * sinceKick) * 0.2) * envelope
            } else {
                0.0
            }
            ((bass + kick) * Short.MAX_VALUE)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

        val detections = feed(detector, samples)

        assertTrue(
            "a song-like mix with persistent bass should still detect its kicks, got ${detections.size}",
            detections.size >= 6
        )
    }

    @Test
    fun steadyBassDoesNotKeepTriggering() {
        val detector = KickDetector(sampleRate)
        val samples = ShortArray(sampleRate * 2) { index ->
            val seconds = index.toDouble() / sampleRate
            val fadeIn = (seconds / 0.1).coerceAtMost(1.0)
            (sin(2.0 * PI * 60.0 * seconds) * fadeIn * Short.MAX_VALUE * 0.65).toInt().toShort()
        }

        val detections = feed(detector, samples)

        assertTrue("steady bass triggered too often: $detections", detections.size <= 1)
    }

    @Test
    fun highFrequencyToneDoesNotTrigger() {
        val detector = KickDetector(sampleRate)
        val samples = ShortArray(sampleRate) { index ->
            val seconds = index.toDouble() / sampleRate
            val fadeIn = (seconds / 0.05).coerceAtMost(1.0)
            (sin(2.0 * PI * 2_000.0 * seconds) * fadeIn * Short.MAX_VALUE * 0.8).toInt().toShort()
        }

        val detections = feed(detector, samples)

        assertEquals(0, detections.size)
    }

    private fun feed(detector: KickDetector, samples: ShortArray): List<Float> {
        val detections = mutableListOf<Float>()
        val chunkSize = 512
        var offset = 0
        while (offset < samples.size) {
            val length = minOf(chunkSize, samples.size - offset)
            val chunk = ShortArray(length)
            samples.copyInto(chunk, 0, offset, offset + length)
            detector.process(chunk)?.let(detections::add)
            offset += length
        }
        return detections
    }
}
