@file:OptIn(ExperimentalSerializationApi::class)

package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.Locale

@Immutable
@Serializable
data class YMLyricsInfo(
    @JsonNames("has-available-sync-lyrics")
    val hasAvailableSyncLyrics: Boolean? = null,
    @JsonNames("has-available-text-lyrics")
    val hasAvailableTextLyrics: Boolean? = null
)

@Immutable
@Serializable(with = YMTrackSerializer::class)
data class YMTrack(
    val id: String,
    val title: String,
    val version: String? = null,
    val durationMs: Int? = null,
    val available: Boolean? = true,
    val artists: List<YMArtist> = emptyList(),
    val albums: List<YMAlbum> = emptyList(),
    val coverUri: String? = null,
    val realId: String? = null,
    val lyricsAvailable: Boolean? = null,
    val lyricsInfo: YMLyricsInfo? = null,
    val isPlaceholder: Boolean = false,
    val isSpacer: Boolean = false
) {
    val cleanTrackId: String
        get() = id.substringBefore(':').ifEmpty { id }

    val effectiveCoverUri: String?
        get() = coverUri ?: albums.firstOrNull()?.coverUri

    val primaryAlbumId: String?
        get() = albums.firstOrNull()?.id

    val primaryAlbumTitle: String?
        get() = albums.firstOrNull()?.title

    val rotorTrackIdentifier: String
        get() {
            if (id.contains(":")) return id
            val albumId = primaryAlbumId ?: "0"
            return "$id:$albumId"
        }

    val artistsString: String
        get() = if (artists.isEmpty()) "Unknown Artist" else artists.joinToString(", ") { it.name }

    val displayTitle: String
        get() = if (!version.isNullOrEmpty()) "$title ($version)" else title

    val formattedDuration: String
        get() {
            val ms = durationMs ?: return "--:--"
            if (ms <= 0) return "--:--"
            val totalSeconds = ms / 1000
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return String.format(Locale.US, "%d:%02d", minutes, seconds)
        }

    val durationSeconds: Double
        get() = (durationMs ?: 0).coerceAtLeast(0) / 1000.0

    val hasLyrics: Boolean
        get() {
            val info = lyricsInfo
            if (info != null && (info.hasAvailableSyncLyrics == true || info.hasAvailableTextLyrics == true)) {
                return true
            }
            return lyricsAvailable == true
        }

    fun coverUrl(size: YMCoverSize = YMCoverSize.MEDIUM): String? =
        YMCoverURLBuilder.buildUrl(effectiveCoverUri, size)

    companion object {
        fun placeholder(id: String): YMTrack = YMTrack(
            id = id,
            title = "",
            version = null,
            durationMs = null,
            available = true,
            artists = emptyList(),
            albums = emptyList(),
            coverUri = null,
            realId = null,
            lyricsAvailable = null,
            lyricsInfo = null,
            isPlaceholder = true,
            isSpacer = false
        )
    }
}

object YMTrackSerializer : KSerializer<YMTrack> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMTrack") {
        element<String>("id")
        element<String>("title")
        element<String?>("version", isOptional = true)
        element<Int?>("durationMs", isOptional = true)
        element<Boolean?>("available", isOptional = true)
        element<String?>("coverUri", isOptional = true)
        element<String?>("realId", isOptional = true)
        element<Boolean?>("lyricsAvailable", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMTrack {
        if (decoder !is JsonDecoder) {
            throw SerializationException("YMTrack requires JsonDecoder")
        }
        val obj = decoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject for YMTrack")

        val id = obj.flexibleString("id")?.takeIf { it.isNotEmpty() }
            ?: throw SerializationException("Missing or invalid track ID (expected Int or String)")

        val title = obj.flexibleString("title") ?: "Unknown Track"
        val version = obj.flexibleString("version")
        val durationMs = obj.flexibleInt("durationMs")
        val available = obj.flexibleBoolean("available")
        val artists = decoder.decodeLossyArray(obj, "artists", YMArtist.serializer())

        // Memory Optimization: retain only the primary album with artists = null
        val rawAlbums = decoder.decodeLossyArray(obj, "albums", YMAlbum.serializer())
        val slimAlbums = rawAlbums.firstOrNull()?.let { first ->
            listOf(
                YMAlbum(
                    id = first.id,
                    title = first.title,
                    year = first.year,
                    releaseDate = first.releaseDate,
                    coverUri = first.coverUri,
                    genre = first.genre,
                    trackCount = first.trackCount,
                    artists = null
                )
            )
        } ?: emptyList()

        val coverUri = obj.flexibleString("coverUri", "ogImage")
        val realId = obj.flexibleString("realId")
        val lyricsAvailable = obj.flexibleBoolean("lyricsAvailable", "lyrics-available")

        val lyricsInfoObj = (obj["lyricsInfo"] as? JsonObject) ?: (obj["lyrics-info"] as? JsonObject)
        val lyricsInfo = lyricsInfoObj?.let { infoObj ->
            YMLyricsInfo(
                hasAvailableSyncLyrics = infoObj.flexibleBoolean("hasAvailableSyncLyrics", "has-available-sync-lyrics"),
                hasAvailableTextLyrics = infoObj.flexibleBoolean("hasAvailableTextLyrics", "has-available-text-lyrics")
            )
        }

        return YMTrack(
            id = id,
            title = title,
            version = version,
            durationMs = durationMs,
            available = available,
            artists = artists,
            albums = slimAlbums,
            coverUri = coverUri,
            realId = realId,
            lyricsAvailable = lyricsAvailable,
            lyricsInfo = lyricsInfo,
            isPlaceholder = false,
            isSpacer = false
        )
    }

    override fun serialize(encoder: Encoder, value: YMTrack) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    put("title", value.title)
                    value.version?.let { put("version", it) }
                    value.durationMs?.let { put("durationMs", it) }
                    value.available?.let { put("available", it) }
                    put("artists", encoder.json.encodeToJsonElement(value.artists))
                    put("albums", encoder.json.encodeToJsonElement(value.albums))
                    value.coverUri?.let { put("coverUri", it) }
                    value.realId?.let { put("realId", it) }
                    value.lyricsAvailable?.let { put("lyricsAvailable", it) }
                    value.lyricsInfo?.let { put("lyricsInfo", encoder.json.encodeToJsonElement(it)) }
                }
            )
        }
    }
}
