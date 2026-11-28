package com.flow.yandexmusic.audio.dsp

import androidx.compose.runtime.Immutable
import kotlin.math.abs

@Immutable
data class EqPreset(
    val id: String,
    val title: String,
    val bandGainsDb: List<Float>,
    val preampDb: Float = 0f
)

object EqualizerPresets {
    const val BAND_COUNT = 10
    const val MIN_GAIN_DB = -12f
    const val MAX_GAIN_DB = 12f
    const val DEFAULT_BAND_Q = 1.414f // ~1 octave bandwidth

    val FREQUENCIES_HZ = intArrayOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
    val BAND_LABELS = listOf("32", "64", "125", "250", "500", "1K", "2K", "4K", "8K", "16K")

    val FLAT = EqPreset("flat", "Ровный", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
    val ACOUSTIC = EqPreset("acoustic", "Акустика", listOf(3f, 2f, 1f, 1f, 0f, 1f, 2f, 3f, 3f, 2f))
    val BASS_BOOST = EqPreset("bass_boost", "Усиление басов", listOf(6f, 5f, 4f, 2f, 1f, 0f, 0f, 0f, 1f, 1f))
    val ELECTRONIC = EqPreset("electronic", "Электроника", listOf(5f, 4f, 2f, 0f, -2f, 1f, 2f, 4f, 5f, 4f))
    val JAZZ = EqPreset("jazz", "Джаз", listOf(3f, 2f, 1f, 2f, -1f, -1f, 0f, 2f, 3f, 4f))
    val POP = EqPreset("pop", "Поп", listOf(-1f, 2f, 4f, 4f, 2f, -1f, -1f, 1f, 3f, 3f))
    val ROCK = EqPreset("rock", "Рок", listOf(5f, 4f, 2f, -1f, -2f, 0f, 2f, 4f, 5f, 5f))
    val CLASSICAL = EqPreset("classical", "Классика", listOf(4f, 3f, 2f, 1f, 0f, 0f, 1f, 2f, 3f, 4f))
    val VOCAL = EqPreset("vocal", "Вокал", listOf(-2f, -2f, -1f, 1f, 4f, 4f, 3f, 2f, 1f, 0f))

    val ALL: List<EqPreset> = listOf(
        FLAT,
        ACOUSTIC,
        BASS_BOOST,
        ELECTRONIC,
        JAZZ,
        POP,
        ROCK,
        CLASSICAL,
        VOCAL
    )

    fun byId(id: String): EqPreset? = ALL.firstOrNull { it.id == id }

    fun clampGain(gainDb: Float): Float {
        if (!gainDb.isFinite()) return 0f
        return gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
    }

    fun isNeutral(preampDb: Float, bandGainsDb: FloatArray): Boolean {
        if (abs(preampDb) >= 0.05f) return false
        for (gain in bandGainsDb) {
            if (abs(gain) >= 0.05f) return false
        }
        return true
    }
}
