package com.flow.yandexmusic.audio.dsp

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Custom 10-band RBJ Biquad IIR AudioProcessor for AndroidX Media3.
 * Never uses android.media.audiofx.Equalizer.
 * Supports C.ENCODING_PCM_FLOAT and C.ENCODING_PCM_16BIT with zero-allocation real-time processing
 * and zero-overhead pass-through when bypassed or neutral.
 */
@OptIn(UnstableApi::class)
class TenBandEqAudioProcessor(
    private val parameterBridge: EqualizerParameterBridge
) : BaseAudioProcessor() {

    private var activeChannels: Int = 0
    private var activeSampleRate: Int = 0
    private var appliedGeneration: Long = -1L
    private var preampLinear: Float = 1f

    // 10 bands * biquad coefficients
    private val b0 = DoubleArray(BAND_COUNT) { 1.0 }
    private val b1 = DoubleArray(BAND_COUNT)
    private val b2 = DoubleArray(BAND_COUNT)
    private val a1 = DoubleArray(BAND_COUNT)
    private val a2 = DoubleArray(BAND_COUNT)
    private val bandActive = BooleanArray(BAND_COUNT)

    // Filter delay lines sized lazily per channel count in onConfigure(): [channel * BAND_COUNT + band]
    private var z1 = DoubleArray(0)
    private var z2 = DoubleArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_FLOAT && encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }

        if (activeChannels != inputAudioFormat.channelCount ||
            activeSampleRate != inputAudioFormat.sampleRate
        ) {
            activeChannels = inputAudioFormat.channelCount
            activeSampleRate = inputAudioFormat.sampleRate
            z1 = DoubleArray(activeChannels * BAND_COUNT)
            z2 = DoubleArray(activeChannels * BAND_COUNT)
            appliedGeneration = -1L
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val snapshot = parameterBridge.currentSnapshot()
        if (snapshot.isBypassed) {
            if (appliedGeneration != snapshot.generation) {
                appliedGeneration = snapshot.generation
                resetDelayLines()
            }
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        if (snapshot.generation != appliedGeneration) {
            recomputeCoefficients(snapshot)
            appliedGeneration = snapshot.generation
        }

        val out = replaceOutputBuffer(remaining)
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_FLOAT -> processFloatBuffer(inputBuffer, out, remaining)
            C.ENCODING_PCM_16BIT -> processPcm16Buffer(inputBuffer, out, remaining)
            else -> {
                out.put(inputBuffer)
            }
        }
        out.flip()
    }

    private fun processFloatBuffer(input: ByteBuffer, output: ByteBuffer, remainingBytes: Int) {
        val channels = inputAudioFormat.channelCount
        val totalSamples = remainingBytes / 4
        val frameCount = totalSamples / channels
        val inFloat = input.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val outFloat = output.order(ByteOrder.nativeOrder()).asFloatBuffer()

        val gain = preampLinear.toDouble()
        for (frame in 0 until frameCount) {
            for (ch in 0 until channels) {
                val sample = processSample(inFloat.get().toDouble() * gain, ch)
                outFloat.put(softClamp(sample).toFloat())
            }
        }
        input.position(input.position() + frameCount * channels * 4)
        output.position(output.position() + frameCount * channels * 4)
    }

    private fun processPcm16Buffer(input: ByteBuffer, output: ByteBuffer, remainingBytes: Int) {
        val channels = inputAudioFormat.channelCount
        val totalSamples = remainingBytes / 2
        val frameCount = totalSamples / channels
        val inShort = input.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val outShort = output.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

        val gain = preampLinear.toDouble()
        val inv32768 = 1.0 / 32768.0
        for (frame in 0 until frameCount) {
            for (ch in 0 until channels) {
                val normalized = inShort.get().toDouble() * inv32768 * gain
                val filtered = softClamp(processSample(normalized, ch))
                val scaled = (filtered * 32767.0).toInt().coerceIn(-32768, 32767)
                outShort.put(scaled.toShort())
            }
        }
        input.position(input.position() + frameCount * channels * 2)
        output.position(output.position() + frameCount * channels * 2)
    }

    private fun processSample(initialSample: Double, channel: Int): Double {
        var x = initialSample
        val stateBase = channel * BAND_COUNT
        for (band in 0 until BAND_COUNT) {
            if (!bandActive[band]) continue
            val idx = stateBase + band
            val y = b0[band] * x + z1[idx]
            var nextZ1 = b1[band] * x - a1[band] * y + z2[idx]
            var nextZ2 = b2[band] * x - a2[band] * y
            if (!nextZ1.isFinite()) nextZ1 = 0.0
            if (!nextZ2.isFinite()) nextZ2 = 0.0
            // Flush subnormal values to zero to preserve CPU throughput on ARM64
            if (abs(nextZ1) < 1e-24) nextZ1 = 0.0
            if (abs(nextZ2) < 1e-24) nextZ2 = 0.0
            z1[idx] = nextZ1
            z2[idx] = nextZ2
            x = if (y.isFinite()) y else x
        }
        return x
    }

    private fun softClamp(sample: Double): Double {
        if (!sample.isFinite()) return 0.0
        return when {
            sample > 1.0 -> 1.0
            sample < -1.0 -> -1.0
            else -> sample
        }
    }

    private fun recomputeCoefficients(snapshot: EqualizerParameterBridge.Snapshot) {
        val fs = activeSampleRate.coerceAtLeast(8000).toDouble()
        val nyquistLimit = fs * 0.48
        preampLinear = 10.0.pow(snapshot.preampDb / 20.0).toFloat()

        for (band in 0 until BAND_COUNT) {
            val gainDb = snapshot.bandGainsDb[band].toDouble()
            if (abs(gainDb) < 0.05) {
                bandActive[band] = false
                b0[band] = 1.0
                b1[band] = 0.0
                b2[band] = 0.0
                a1[band] = 0.0
                a2[band] = 0.0
                continue
            }

            val fc = EqualizerPresets.FREQUENCIES_HZ[band].toDouble()
            if (fc >= nyquistLimit) {
                bandActive[band] = false
                continue
            }

            val A = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * fc / fs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)

            var rawB0: Double
            var rawB1: Double
            var rawB2: Double
            var rawA0: Double
            var rawA1: Double
            var rawA2: Double

            when (band) {
                0 -> {
                    // RBJ Low-Shelf (slope S = 1.0)
                    val sqrtA = sqrt(A)
                    val alpha = (sinW0 / 2.0) * sqrt(2.0)
                    val twoSqrtAAlpha = 2.0 * sqrtA * alpha
                    rawB0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha)
                    rawB1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0)
                    rawB2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha)
                    rawA0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha
                    rawA1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0)
                    rawA2 = (A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha
                }
                BAND_COUNT - 1 -> {
                    // RBJ High-Shelf (slope S = 1.0)
                    val sqrtA = sqrt(A)
                    val alpha = (sinW0 / 2.0) * sqrt(2.0)
                    val twoSqrtAAlpha = 2.0 * sqrtA * alpha
                    rawB0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha)
                    rawB1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0)
                    rawB2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha)
                    rawA0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha
                    rawA1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0)
                    rawA2 = (A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha
                }
                else -> {
                    // RBJ Peaking EQ (Q = 1.414)
                    val alpha = sinW0 / (2.0 * EqualizerPresets.DEFAULT_BAND_Q)
                    rawB0 = 1.0 + alpha * A
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0 - alpha * A
                    rawA0 = 1.0 + alpha / A
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha / A
                }
            }

            if (rawA0 == 0.0 || !rawA0.isFinite()) {
                bandActive[band] = false
                continue
            }

            b0[band] = rawB0 / rawA0
            b1[band] = rawB1 / rawA0
            b2[band] = rawB2 / rawA0
            a1[band] = rawA1 / rawA0
            a2[band] = rawA2 / rawA0
            bandActive[band] = true
        }
    }

    override fun onFlush() {
        resetDelayLines()
    }

    override fun onReset() {
        activeChannels = 0
        activeSampleRate = 0
        appliedGeneration = -1L
        z1 = DoubleArray(0)
        z2 = DoubleArray(0)
    }

    private fun resetDelayLines() {
        z1.fill(0.0)
        z2.fill(0.0)
    }

    companion object {
        private const val BAND_COUNT = EqualizerPresets.BAND_COUNT
    }
}
