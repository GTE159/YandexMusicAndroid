package com.flow.yandexmusic.audio.dsp

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class TenBandEqAudioProcessorTest {

    @Test
    fun bypassMode_passesFloat32SamplesUntouched() {
        val bridge = EqualizerParameterBridge()
        bridge.update(isEnabled = false, preampDb = 6f, bandGainsDb = List(10) { 6f })

        val processor = TenBandEqAudioProcessor(bridge)
        val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(format)
        processor.flush()

        val inputSamples = floatArrayOf(0.15f, -0.25f, 0.5f, -0.75f, 0.9f, -0.1f, 0f, 0.33f)
        val inputBuf = ByteBuffer.allocateDirect(inputSamples.size * 4).order(ByteOrder.nativeOrder())
        inputSamples.forEach { inputBuf.putFloat(it) }
        inputBuf.flip()

        processor.queueInput(inputBuf)
        val outBuf = processor.getOutput().order(ByteOrder.nativeOrder())
        val outSamples = FloatArray(inputSamples.size) { outBuf.getFloat() }

        assertArrayEquals(inputSamples, outSamples, 1e-6f)
    }

    @Test
    fun bassBoostPreset_amplifiesLowFrequencySineWithoutNaNsOrClipping() {
        val bridge = EqualizerParameterBridge()
        bridge.update(
            isEnabled = true,
            preampDb = 0f,
            bandGainsDb = EqualizerPresets.BASS_BOOST.bandGainsDb
        )

        val processor = TenBandEqAudioProcessor(bridge)
        val sampleRate = 48_000
        val format = AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(format)
        processor.flush()

        val frames = 2048
        val freq = 60.0
        val amplitude = 0.25
        val inBuf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        val originalMono = DoubleArray(frames)
        for (i in 0 until frames) {
            val s = amplitude * sin(2.0 * PI * freq * i / sampleRate)
            originalMono[i] = s
            inBuf.putFloat(s.toFloat())
            inBuf.putFloat(s.toFloat())
        }
        inBuf.flip()

        processor.queueInput(inBuf)
        val outBuf = processor.getOutput().order(ByteOrder.nativeOrder())
        assertEquals(frames * 2 * 4, outBuf.remaining())

        val outLeft = DoubleArray(frames)
        for (i in 0 until frames) {
            val l = outBuf.getFloat().toDouble()
            val r = outBuf.getFloat().toDouble()
            assertTrue(l.isFinite() && r.isFinite())
            assertTrue(abs(l) <= 1.0 && abs(r) <= 1.0)
            assertEquals(l, r, 1e-5)
            outLeft[i] = l
        }

        val inputRms = sqrt(originalMono.drop(1024).sumOf { it * it } / 1024.0)
        val outputRms = sqrt(outLeft.drop(1024).sumOf { it * it } / 1024.0)
        // +5 dB boost around 64 Hz corresponds to ~1.78x voltage gain
        assertTrue("Expected noticeable bass amplification (in=$inputRms, out=$outputRms)", outputRms > inputRms * 1.4)
    }

    @Test
    fun pcm16Fallback_processesCleanlyAndRespectsBitPerfectBypass() {
        val bridge = EqualizerParameterBridge()
        bridge.update(isEnabled = true, preampDb = 3f, bandGainsDb = EqualizerPresets.ROCK.bandGainsDb)
        bridge.setBitPerfectBypass(false)

        val processor = TenBandEqAudioProcessor(bridge)
        val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        processor.configure(format)
        processor.flush()

        val frames = 256
        val inBuf = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val sample = (4000.0 * sin(2.0 * PI * 1000.0 * i / 44_100.0)).toInt().toShort()
            inBuf.putShort(sample)
            inBuf.putShort(sample)
        }
        inBuf.flip()

        processor.queueInput(inBuf)
        val outBuf = processor.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 4, outBuf.remaining())

        // Enabling bit-perfect bypass must immediately force isBypassed == true
        bridge.setBitPerfectBypass(true)
        assertTrue(bridge.currentSnapshot().isBypassed)
        assertEquals(12f, EqualizerPresets.clampGain(42f), 1e-6f)
        assertEquals(-12f, EqualizerPresets.clampGain(-99f), 1e-6f)
    }
}
