package com.flow.yandexmusic.audio.dsp

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lock-free real-time bridge delivering 10-band EQ parameters from UI/Settings to Media3 audio thread
 * without allocations or locks in AudioProcessor.queueInput().
 */
@Singleton
class EqualizerParameterBridge @Inject constructor() {

    class Snapshot(
        val generation: Long,
        val isEnabled: Boolean,
        val isBypassedForBitPerfect: Boolean,
        val preampDb: Float,
        val bandGainsDb: FloatArray
    ) {
        val isBypassed: Boolean =
            !isEnabled || isBypassedForBitPerfect || EqualizerPresets.isNeutral(preampDb, bandGainsDb)
    }

    private val generationCounter = AtomicLong(1L)
    private val snapshotRef = AtomicReference(
        Snapshot(
            generation = 1L,
            isEnabled = false,
            isBypassedForBitPerfect = false,
            preampDb = 0f,
            bandGainsDb = FloatArray(EqualizerPresets.BAND_COUNT)
        )
    )

    fun currentSnapshot(): Snapshot = snapshotRef.get()

    fun update(
        isEnabled: Boolean,
        preampDb: Float,
        bandGainsDb: List<Float>,
        isBypassedForBitPerfect: Boolean = snapshotRef.get().isBypassedForBitPerfect
    ) {
        val sanitized = FloatArray(EqualizerPresets.BAND_COUNT) { idx ->
            EqualizerPresets.clampGain(bandGainsDb.getOrElse(idx) { 0f })
        }
        val gen = generationCounter.incrementAndGet()
        snapshotRef.set(
            Snapshot(
                generation = gen,
                isEnabled = isEnabled,
                isBypassedForBitPerfect = isBypassedForBitPerfect,
                preampDb = EqualizerPresets.clampGain(preampDb),
                bandGainsDb = sanitized
            )
        )
    }

    fun setBitPerfectBypass(bypassed: Boolean) {
        while (true) {
            val prev = snapshotRef.get()
            if (prev.isBypassedForBitPerfect == bypassed) return
            val next = Snapshot(
                generation = generationCounter.incrementAndGet(),
                isEnabled = prev.isEnabled,
                isBypassedForBitPerfect = bypassed,
                preampDb = prev.preampDb,
                bandGainsDb = prev.bandGainsDb
            )
            if (snapshotRef.compareAndSet(prev, next)) return
        }
    }
}
