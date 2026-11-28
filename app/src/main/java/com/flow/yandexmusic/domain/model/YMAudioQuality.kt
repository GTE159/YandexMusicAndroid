package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
enum class YMAudioQualityPreset(val rawValue: String) {
    AUTO("auto"),
    LOSSLESS("lossless"),
    HIGH_320("320"),
    MEDIUM_192("192"),
    STANDARD_128("128"),
    LOW_64("64");

    val title: String
        get() = when (this) {
            AUTO -> "Авто (Лучшее доступное)"
            LOSSLESS -> "Lossless (FLAC)"
            HIGH_320 -> "Высокое (320 kbps)"
            MEDIUM_192 -> "Оптимальное (192 kbps)"
            STANDARD_128 -> "Стандартное (128 kbps)"
            LOW_64 -> "Экономичное (64 kbps)"
        }

    val shortBadge: String
        get() = when (this) {
            AUTO -> "AUTO"
            LOSSLESS -> "LOSSLESS"
            HIGH_320 -> "320K"
            MEDIUM_192 -> "192K"
            STANDARD_128 -> "128K"
            LOW_64 -> "64K"
        }

    val subtitle: String
        get() = when (this) {
            AUTO -> "Автоматический выбор максимального качества"
            LOSSLESS -> "Качество без потерь (до 1411 kbps), если поддерживается"
            HIGH_320 -> "Максимальное сжатие MP3/AAC для чистого звука"
            MEDIUM_192 -> "Оптимальный баланс качества и трафика"
            STANDARD_128 -> "Базовый битрейт для умеренного потребления данных"
            LOW_64 -> "Минимальное потребление ОЗУ и интернет-трафика"
        }

    val targetBitrate: Int?
        get() = when (this) {
            AUTO -> null
            LOSSLESS -> 1411
            HIGH_320 -> 320
            MEDIUM_192 -> 192
            STANDARD_128 -> 128
            LOW_64 -> 64
        }

    val fileInfoQualityParam: String
        get() = when (this) {
            LOSSLESS, AUTO -> "lossless"
            HIGH_320 -> "hq"
            MEDIUM_192, STANDARD_128 -> "nq"
            LOW_64 -> "lq"
        }

    companion object {
        fun fromRawValue(raw: String?): YMAudioQualityPreset =
            entries.firstOrNull { it.rawValue == raw } ?: HIGH_320
    }
}

@Serializable
enum class YMAudioCodecPreference(val rawValue: String) {
    ANY("any"),
    MP3("mp3"),
    AAC("aac"),
    HE_AAC("he-aac"),
    FLAC("flac");

    val title: String
        get() = when (this) {
            ANY -> "Любой (Авто)"
            MP3 -> "MP3"
            AAC -> "AAC"
            HE_AAC -> "HE-AAC / AAC-MP4"
            FLAC -> "FLAC"
        }

    companion object {
        fun fromRawValue(raw: String?): YMAudioCodecPreference =
            entries.firstOrNull { it.rawValue == raw } ?: ANY
    }
}

@Immutable
@Serializable
data class YMDownloadInfo(
    val codec: String,
    val bitrateInKbps: Int,
    val gain: Boolean? = null,
    val preview: Boolean? = null,
    val downloadInfoUrl: String,
    val direct: Boolean? = null,
    val lossless: Boolean? = null
) {
    val variantKey: String
        get() = "${codec.lowercase()}_${bitrateInKbps}_${if (isDirectCdnStream) "cdn" else "storage"}"

    val isLossless: Boolean
        get() = lossless == true ||
            codec.lowercase().contains("flac") ||
            codec.lowercase().contains("alac") ||
            bitrateInKbps > 500

    val isDirectCdnStream: Boolean
        get() {
            if (direct == true) return true
            if (direct == false) return false
            val str = downloadInfoUrl.lowercase()
            if (str.contains("download-info") || str.contains("u2fsdgvk") || str.contains("api.music.yandex.net/get-mp3/")) {
                return false
            }
            return str.contains(".strm.yandex.net") ||
                str.contains("/music-v2/raw/") ||
                str.contains(".mp3") ||
                str.contains(".flac") ||
                str.contains(".m4a") ||
                str.contains("/get-file/")
        }

    val displayCodec: String
        get() = when (codec.lowercase()) {
            "flac-mp4" -> "FLAC (MP4)"
            "flac" -> "FLAC"
            "aac-mp4" -> "AAC (MP4)"
            "he-aac", "he-aac-mp4" -> "HE-AAC"
            else -> codec.uppercase()
        }

    val displayDescription: String
        get() = if (isLossless) {
            "Lossless ($displayCodec, ~$bitrateInKbps kbps)"
        } else {
            "$bitrateInKbps kbps $displayCodec"
        }

    fun matchesVariant(other: YMDownloadInfo): Boolean {
        return codec.lowercase() == other.codec.lowercase() &&
            bitrateInKbps == other.bitrateInKbps &&
            isLossless == other.isLossless
    }
}

fun Collection<YMDownloadInfo>.selectBestAudioDownloadInfo(): YMDownloadInfo? {
    val nonPreview = filter { it.preview != true }
    val candidates = nonPreview.ifEmpty { toList() }

    return candidates
        .filter { candidate ->
            val c = candidate.codec.lowercase()
            c.contains("mp3") || c.contains("aac") || c.contains("flac")
        }
        .maxWithOrNull(Comparator { a, b ->
            if (a.bitrateInKbps != b.bitrateInKbps) {
                a.bitrateInKbps.compareTo(b.bitrateInKbps)
            } else {
                val aMp3 = a.codec.lowercase().contains("mp3")
                val bMp3 = b.codec.lowercase().contains("mp3")
                aMp3.compareTo(bMp3)
            }
        })
        ?: candidates.maxByOrNull { it.bitrateInKbps }
}

fun Collection<YMDownloadInfo>.selectDownloadInfo(
    preset: YMAudioQualityPreset,
    codecPreference: YMAudioCodecPreference = YMAudioCodecPreference.ANY
): YMDownloadInfo? {
    val nonPreview = filter { it.preview != true }
    val pool = nonPreview.ifEmpty { toList() }
    if (pool.isEmpty()) return null

    val codecFiltered = when (codecPreference) {
        YMAudioCodecPreference.MP3 ->
            pool.filter { it.codec.lowercase().contains("mp3") }
        YMAudioCodecPreference.AAC ->
            pool.filter {
                val c = it.codec.lowercase()
                c.contains("aac") && !c.contains("he-aac")
            }
        YMAudioCodecPreference.HE_AAC ->
            pool.filter {
                val c = it.codec.lowercase()
                c.contains("he-aac") || c.contains("aac-mp4")
            }
        YMAudioCodecPreference.FLAC ->
            pool.filter { it.isLossless }
        YMAudioCodecPreference.ANY -> pool
    }

    val candidates = codecFiltered.ifEmpty { pool }

    return when (preset) {
        YMAudioQualityPreset.AUTO -> {
            candidates.maxWithOrNull(Comparator { a, b ->
                if (a.isLossless != b.isLossless) {
                    a.isLossless.compareTo(b.isLossless)
                } else if (a.bitrateInKbps != b.bitrateInKbps) {
                    a.bitrateInKbps.compareTo(b.bitrateInKbps)
                } else {
                    val aMp3 = a.codec.lowercase().contains("mp3")
                    val bMp3 = b.codec.lowercase().contains("mp3")
                    aMp3.compareTo(bMp3)
                }
            })
        }

        YMAudioQualityPreset.LOSSLESS -> {
            candidates.firstOrNull { it.isLossless }
                ?: pool.firstOrNull { it.isLossless }
                ?: candidates.filter { !it.isLossless }.maxByOrNull { it.bitrateInKbps }
                ?: pool.maxByOrNull { it.bitrateInKbps }
        }

        YMAudioQualityPreset.HIGH_320,
        YMAudioQualityPreset.MEDIUM_192,
        YMAudioQualityPreset.STANDARD_128,
        YMAudioQualityPreset.LOW_64 -> {
            val target = preset.targetBitrate ?: return null
            val nonLosslessCandidates = candidates.filter { !it.isLossless }
            val searchPool = nonLosslessCandidates.ifEmpty { pool.filter { !it.isLossless } }
            val effectivePool = searchPool.ifEmpty { candidates }

            effectivePool.firstOrNull { it.bitrateInKbps == target }
                ?: if (codecPreference == YMAudioCodecPreference.ANY) {
                    pool.filter { !it.isLossless }.firstOrNull { it.bitrateInKbps == target }
                } else {
                    null
                }
                ?: effectivePool.minWithOrNull(Comparator { a, b ->
                    val diffA = abs(a.bitrateInKbps - target)
                    val diffB = abs(b.bitrateInKbps - target)
                    if (diffA != diffB) {
                        diffA.compareTo(diffB)
                    } else {
                        b.bitrateInKbps.compareTo(a.bitrateInKbps)
                    }
                })
        }
    }
}
