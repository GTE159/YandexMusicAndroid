package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

@Immutable
@Serializable(with = YMTrackShortSerializer::class)
data class YMTrackShort(
    val id: String,
    val albumId: String? = null,
    val timestamp: String? = null,
    val track: YMTrack? = null
)

object YMTrackShortSerializer : KSerializer<YMTrackShort> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMTrackShort") {
        element<String>("id")
        element<String?>("albumId", isOptional = true)
        element<String?>("timestamp", isOptional = true)
        element<YMTrack?>("track", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMTrackShort {
        if (decoder !is JsonDecoder) {
            throw SerializationException("YMTrackShort requires JsonDecoder")
        }
        val obj = decoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject for YMTrackShort")

        val decodedTrack = (obj["track"] as? JsonObject)?.let { trackObj ->
            try {
                decoder.json.decodeFromJsonElement(YMTrack.serializer(), trackObj)
            } catch (_: Exception) {
                null
            }
        }
        val id = obj.flexibleString("id")?.takeIf { it.isNotEmpty() }
            ?: decodedTrack?.id
            ?: UUID.randomUUID().toString()
        val albumId = obj.flexibleString("albumId") ?: decodedTrack?.primaryAlbumId
        val timestamp = obj.flexibleString("timestamp")

        return YMTrackShort(
            id = id,
            albumId = albumId,
            timestamp = timestamp,
            track = decodedTrack
        )
    }

    override fun serialize(encoder: Encoder, value: YMTrackShort) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    value.albumId?.let { put("albumId", it) }
                    value.timestamp?.let { put("timestamp", it) }
                    value.track?.let { put("track", encoder.json.encodeToJsonElement(it)) }
                }
            )
        }
    }
}

@Immutable
@Serializable(with = YMPlaylistSerializer::class)
data class YMPlaylist(
    val uid: String,
    val kind: Int,
    val title: String,
    val description: String? = null,
    val visibility: String? = null,
    val revision: Int? = null,
    val trackCount: Int? = null,
    val coverUri: String? = null,
    val ogImage: String? = null,
    val tracks: List<YMTrackShort>? = null
) {
    val id: String
        get() = "${uid}_$kind"

    val isPrivate: Boolean
        get() = visibility?.lowercase() == "private"

    val resolvedTracks: List<YMTrack>
        get() = tracks.orEmpty().mapNotNull { it.track }

    fun coverUrl(size: YMCoverSize = YMCoverSize.MEDIUM): String? =
        YMCoverURLBuilder.buildUrl(coverUri, size)
}

object YMPlaylistSerializer : KSerializer<YMPlaylist> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMPlaylist") {
        element<String>("uid")
        element<Int>("kind")
        element<String>("title")
        element<String?>("description", isOptional = true)
        element<String?>("visibility", isOptional = true)
        element<Int?>("revision", isOptional = true)
        element<Int?>("trackCount", isOptional = true)
        element<String?>("coverUri", isOptional = true)
        element<String?>("ogImage", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMPlaylist {
        if (decoder !is JsonDecoder) {
            throw SerializationException("YMPlaylist requires JsonDecoder")
        }
        val obj = decoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject for YMPlaylist")

        val ownerObj = obj["owner"] as? JsonObject
        val uid = obj.flexibleString("uid")
            ?: ownerObj?.flexibleString("uid")
            ?: "0"
        val kind = obj.flexibleInt("kind") ?: 0
        val title = obj.flexibleString("title") ?: "Плейлист"

        val description = resolveDescription(obj)
        val visibility = obj.flexibleString("visibility")
        val revision = obj.flexibleInt("revision")
        val trackCount = obj.flexibleInt("trackCount")
        val ogImage = obj.flexibleString("ogImage")

        val coverObj = obj["cover"] as? JsonObject
        val coverUriFromContainer = coverObj?.flexibleString("uri")?.takeIf { it.isNotBlank() }
        val coverItemsUriFirst = (coverObj?.get("itemsUri") as? JsonArray)
            ?.firstOrNull()
            ?.let { it as? JsonPrimitive }
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        val coverDir = coverObj?.flexibleString("dir")?.takeIf { it.isNotBlank() }
        val fallbackCoverUri = obj.flexibleString("coverUri")?.takeIf { it.isNotBlank() }

        var resolvedCover = coverUriFromContainer
            ?: coverItemsUriFirst
            ?: fallbackCoverUri
            ?: ogImage?.takeIf { it.isNotBlank() }

        if (resolvedCover == null && coverDir != null && YMCoverURLBuilder.buildUrl(coverDir) != null) {
            resolvedCover = coverDir
        }

        val tracksElement = obj["tracks"]
        val tracks = if (tracksElement != null && tracksElement !is JsonNull && tracksElement is JsonArray) {
            decoder.decodeLossyArray(obj, "tracks", YMTrackShort.serializer())
        } else {
            null
        }

        return YMPlaylist(
            uid = uid,
            kind = kind,
            title = title,
            description = description,
            visibility = visibility,
            revision = revision,
            trackCount = trackCount,
            coverUri = resolvedCover,
            ogImage = ogImage,
            tracks = tracks
        )
    }

    private fun resolveDescription(obj: JsonObject): String? {
        val descEl = obj["description"]
        if (descEl is JsonPrimitive) {
            val str = descEl.contentOrNull
            if (!str.isNullOrEmpty()) return str
        } else if (descEl is JsonObject) {
            val text = descEl.flexibleString("text")
            if (!text.isNullOrEmpty()) return text
        }
        val formatted = obj.flexibleString("descriptionFormatted")
        return formatted?.takeIf { it.isNotEmpty() }
    }

    override fun serialize(encoder: Encoder, value: YMPlaylist) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("uid", value.uid)
                    put("kind", value.kind)
                    put("title", value.title)
                    value.description?.let { put("description", it) }
                    value.visibility?.let { put("visibility", it) }
                    value.revision?.let { put("revision", it) }
                    value.trackCount?.let { put("trackCount", it) }
                    value.coverUri?.let { put("coverUri", it) }
                    value.ogImage?.let { put("ogImage", it) }
                    value.tracks?.let { put("tracks", encoder.json.encodeToJsonElement(it)) }
                }
            )
        }
    }
}
