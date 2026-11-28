package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

@Immutable
@Serializable(with = YMAlbumSerializer::class)
data class YMAlbum(
    val id: String,
    val title: String,
    val year: Int? = null,
    val releaseDate: String? = null,
    val coverUri: String? = null,
    val genre: String? = null,
    val trackCount: Int? = null,
    val artists: List<YMArtist>? = null
) {
    fun coverUrl(size: YMCoverSize = YMCoverSize.MEDIUM): String? =
        YMCoverURLBuilder.buildUrl(coverUri, size)
}

object YMAlbumSerializer : KSerializer<YMAlbum> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMAlbum") {
        element<String>("id")
        element<String>("title")
        element<Int?>("year", isOptional = true)
        element<String?>("releaseDate", isOptional = true)
        element<String?>("coverUri", isOptional = true)
        element<String?>("genre", isOptional = true)
        element<Int?>("trackCount", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMAlbum {
        if (decoder !is JsonDecoder) {
            throw IllegalStateException("YMAlbum requires JsonDecoder")
        }
        val obj = decoder.decodeJsonElement() as? JsonObject
            ?: throw IllegalStateException("Expected JsonObject for YMAlbum")

        val id = obj.flexibleString("id")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val title = obj.flexibleString("title") ?: "Unknown Album"
        val year = obj.flexibleInt("year")
        val releaseDate = obj.flexibleString("releaseDate")
        val coverUri = obj.flexibleString("coverUri", "ogImage")
        val genre = obj.flexibleString("genre")
        val trackCount = obj.flexibleInt("trackCount")
        val artists = if (obj.containsKey("artists") && obj["artists"] is JsonArray) {
            decoder.decodeLossyArray(obj, "artists", YMArtist.serializer()).ifEmpty { null }
        } else {
            null
        }

        return YMAlbum(
            id = id,
            title = title,
            year = year,
            releaseDate = releaseDate,
            coverUri = coverUri,
            genre = genre,
            trackCount = trackCount,
            artists = artists
        )
    }

    override fun serialize(encoder: Encoder, value: YMAlbum) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    put("title", value.title)
                    value.year?.let { put("year", it) }
                    value.releaseDate?.let { put("releaseDate", it) }
                    value.coverUri?.let { put("coverUri", it) }
                    value.genre?.let { put("genre", it) }
                    value.trackCount?.let { put("trackCount", it) }
                    value.artists?.let { list ->
                        put("artists", encoder.json.encodeToJsonElement(list))
                    }
                }
            )
        }
    }
}
