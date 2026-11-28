package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.max

@Immutable
data class SyncedLyricLine(
    val id: Int,
    val time: Double,
    val text: String
) {
    val formattedTimestamp: String
        get() {
            val total = time.toInt().coerceAtLeast(0)
            val m = total / 60
            val s = total % 60
            return String.format(Locale.US, "%02d:%02d", m, s)
        }
}

@Immutable
data class YMSyncedLyrics(
    val lines: List<SyncedLyricLine>
) {
    val isEmpty: Boolean
        get() = lines.isEmpty()

    /**
     * Finds the index of the active lyric line for the given playback time in seconds in O(log N).
     */
    fun activeLineIndex(forTimeSeconds: Double): Int? {
        if (lines.isEmpty() || !forTimeSeconds.isFinite()) return null
        if (forTimeSeconds < lines[0].time) return null

        var low = 0
        var high = lines.lastIndex
        var result = 0

        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].time <= forTimeSeconds) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    companion object {
        private val leadingTagRegex = Regex("""^\s*\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
        private val inlineTagRegex = Regex("""[\[<]\d{1,3}:\d{2}(?:[.:]\d{1,3})?[\]>]""")
        private val offsetRegex = Regex("""^\[offset:\s*([+-]?\d+)\s*]$""", RegexOption.IGNORE_CASE)

        fun parse(lrcContent: String): YMSyncedLyrics {
            var content = lrcContent
            if (content.startsWith("\uFEFF")) {
                content = content.drop(1)
            }

            var offsetSeconds = 0.0
            val parsed = ArrayList<Pair<Double, String>>()

            for (rawLine in content.lines()) {
                var trimmed = rawLine.trim { it == ' ' || it == '\t' }
                if (trimmed.isEmpty()) continue

                val offsetMatch = offsetRegex.find(trimmed)
                if (offsetMatch != null) {
                    val ms = offsetMatch.groupValues[1].toDoubleOrNull()
                    if (ms != null) {
                        offsetSeconds = ms / 1000.0
                    }
                    continue
                }

                val lower = trimmed.lowercase()
                if (lower.startsWith("[ti:") || lower.startsWith("[ar:") ||
                    lower.startsWith("[al:") || lower.startsWith("[by:") ||
                    lower.startsWith("[offset:") || lower.startsWith("[length:") ||
                    lower.startsWith("[re:") || lower.startsWith("[ve:") ||
                    lower.startsWith("[id:")
                ) {
                    continue
                }

                val lineTimestamps = ArrayList<Double>()
                while (true) {
                    val match = leadingTagRegex.find(trimmed) ?: break
                    val minutes = match.groupValues[1].toDoubleOrNull() ?: 0.0
                    val seconds = match.groupValues[2].toDoubleOrNull() ?: 0.0
                    val fracStr = match.groupValues.getOrNull(3).orEmpty()
                    val fraction = if (fracStr.isNotEmpty()) {
                        "0.$fracStr".toDoubleOrNull() ?: 0.0
                    } else {
                        0.0
                    }
                    lineTimestamps.add((minutes * 60.0) + seconds + fraction)
                    trimmed = trimmed.substring(match.range.last + 1)
                }

                if (lineTimestamps.isEmpty()) continue

                val cleanedText = inlineTagRegex.replace(trimmed, "")
                    .trim { it == ' ' || it == '\t' }

                for (t in lineTimestamps) {
                    parsed.add(t to cleanedText)
                }
            }

            if (parsed.isEmpty()) {
                return YMSyncedLyrics(emptyList())
            }

            val shifted = if (offsetSeconds != 0.0) {
                parsed.map { (time, text) -> max(0.0, time - offsetSeconds) to text }
            } else {
                parsed
            }

            val sorted = shifted.sortedBy { it.first }
            val result = ArrayList<SyncedLyricLine>(sorted.size)
            var idCounter = 0

            for ((time, rawText) in sorted) {
                val text = rawText.ifEmpty { "•••" }
                if (text == "•••" && result.lastOrNull()?.text == "•••") {
                    continue
                }
                result.add(SyncedLyricLine(id = idCounter++, time = time, text = text))
            }

            while (result.lastOrNull()?.text == "•••") {
                result.removeAt(result.lastIndex)
            }

            return YMSyncedLyrics(result)
        }
    }
}

@Immutable
@Serializable
data class YMLyrics(
    val id: Int? = null,
    val lyrics: String? = null,
    val fullLyrics: String? = null,
    val hasRights: Boolean? = null,
    val textLanguage: String? = null
) {
    val displayText: String
        get() {
            val full = fullLyrics
            if (!full.isNullOrEmpty()) return full
            return lyrics ?: "Текст песни отсутствует."
        }
}

@Immutable
@Serializable
data class YMTrackSupplement(
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    val lyrics: YMLyrics? = null
)

@Immutable
@Serializable
data class YMLyricsDownloadResponse(
    val downloadUrl: String? = null,
    val lyricId: Int? = null,
    val externalLyricId: String? = null,
    val writers: List<String>? = null,
    val major: YMLyricsMajor? = null
)

@Immutable
@Serializable
data class YMLyricsMajor(
    val id: Int? = null,
    val name: String? = null
)
