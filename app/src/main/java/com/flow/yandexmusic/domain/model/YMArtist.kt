package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

@Immutable
@Serializable(with = YMArtistSerializer::class)
data class YMArtist(
    val id: String,
    val name: String,
    val various: Boolean? = null,
    val composer: Boolean? = null,
    val coverUri: String? = null
) {
    fun coverUrl(size: YMCoverSize = YMCoverSize.MEDIUM): String? =
        YMCoverURLBuilder.buildUrl(coverUri, size)
}

object YMArtistSerializer : KSerializer<YMArtist> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMArtist") {
        element<String>("id")
        element<String>("name")
        element<Boolean?>("various", isOptional = true)
        element<Boolean?>("composer", isOptional = true)
        element<String?>("coverUri", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMArtist {
        if (decoder !is JsonDecoder) {
            throw IllegalStateException("YMArtist requires JsonDecoder")
        }
        val obj = decoder.decodeJsonElement() as? JsonObject
            ?: throw IllegalStateException("Expected JsonObject for YMArtist")

        val id = obj.flexibleString("id")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val name = obj.flexibleString("name") ?: "Unknown Artist"
        val various = obj.flexibleBoolean("various")
        val composer = obj.flexibleBoolean("composer")

        val coverObj = obj["cover"] as? JsonObject
        val resolvedCover = coverObj?.flexibleString("uri", "prefix")
            ?: obj.flexibleString("coverUri", "ogImage")

        return YMArtist(
            id = id,
            name = name,
            various = various,
            composer = composer,
            coverUri = resolvedCover
        )
    }

    override fun serialize(encoder: Encoder, value: YMArtist) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    put("name", value.name)
                    value.various?.let { put("various", it) }
                    value.composer?.let { put("composer", it) }
                    value.coverUri?.let { uri ->
                        put("cover", buildJsonObject { put("uri", uri) })
                    }
                }
            )
        }
    }
}
