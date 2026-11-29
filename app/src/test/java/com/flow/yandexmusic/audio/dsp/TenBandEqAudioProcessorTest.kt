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

    @Test
    fun pcm24AndPcm32FlacFormats_processCleanlyAndSupportMidTrackColdStartToggle() {
        val bridge = EqualizerParameterBridge()
        bridge.update(isEnabled = false, preampDb = 0f, bandGainsDb = EqualizerPresets.BASS_BOOST.bandGainsDb)

        val proc24 = TenBandEqAudioProcessor(bridge)
        proc24.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT))
        proc24.flush()

        val frames = 1024
        val amplitude24 = (8388607.0 * 0.2).toInt()
        val in24 = ByteBuffer.allocateDirect(frames * 2 * 3).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = (amplitude24 * sin(2.0 * PI * 60.0 * i / 48_000.0)).toInt()
            repeat(2) {
                in24.put((v and 0xFF).toByte())
                in24.put(((v ushr 8) and 0xFF).toByte())
                in24.put(((v ushr 16) and 0xFF).toByte())
            }
        }
        in24.flip()

        // While disabled -> passes through untouched
        proc24.queueInput(in24.duplicate())
        val passOut24 = proc24.getOutput()
        assertEquals(frames * 2 * 3, passOut24.remaining())

        // Cold-start mid-track enable on same instance (no track switch) -> boosts 60Hz cleanly
        bridge.update(isEnabled = true, preampDb = 0f, bandGainsDb = EqualizerPresets.BASS_BOOST.bandGainsDb)
        proc24.queueInput(in24)
        val eqOut24 = proc24.getOutput()
        assertEquals(frames * 2 * 3, eqOut24.remaining())
        var sumSqEq = 0.0
        for (i in 0 until frames) {
            val b0 = eqOut24.get().toInt() and 0xFF
            val b1 = eqOut24.get().toInt() and 0xFF
            val b2 = eqOut24.get().toInt()
            val sample = ((b2 shl 16) or (b1 shl 8) or b0) / 8388608.0
            eqOut24.get(); eqOut24.get(); eqOut24.get() // skip right channel
            if (i >= 512) sumSqEq += sample * sample
        }
        val rmsEq = sqrt(sumSqEq / 512.0)
        val expectedInputRms = 0.2 / sqrt(2.0)
        assertTrue("Expected 24-bit FLAC EQ boost (in=$expectedInputRms, out=$rmsEq)", rmsEq > expectedInputRms * 1.4)

        // Verify 32-bit PCM path too
        val proc32 = TenBandEqAudioProcessor(bridge)
        proc32.configure(AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_32BIT))
        proc32.flush()
        val in32 = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = ((2147483647.0 * 0.2) * sin(2.0 * PI * 60.0 * i / 96_000.0)).toInt()
            in32.putInt(s)
            in32.putInt(s)
        }
        in32.flip()
        proc32.queueInput(in32)
        val out32 = proc32.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 2 * 4, out32.remaining())
    }
}
