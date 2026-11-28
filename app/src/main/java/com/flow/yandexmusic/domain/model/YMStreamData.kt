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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Immutable
@Serializable
data class YMStreamData(
    val host: String,
    val path: String,
    @Serializable(with = FlexibleStringSerializer::class)
    val ts: String,
    val s: String,
    @Serializable(with = FlexibleNullableIntSerializer::class)
    val region: Int? = null
)

@Immutable
@Serializable(with = YMFileInfoDownloadInfoSerializer::class)
data class YMFileInfoDownloadInfo(
    val url: String? = null,
    val urls: List<String>? = null,
    val codec: String? = null,
    val bitrate: Int? = null,
    val quality: String? = null,
    val directUrl: String? = null,
    val key: String? = null,
    val transport: String? = null
) {
    val effectiveUrlString: String?
        get() = url ?: urls?.firstOrNull() ?: directUrl

    val isEncrypted: Boolean
        get() = !key.isNullOrEmpty() || transport?.lowercase()?.contains("enc") == true
}

@Immutable
@Serializable(with = YMFileInfoPayloadSerializer::class)
data class YMFileInfoPayload(
    val downloadInfo: YMFileInfoDownloadInfo? = null,
    val url: String? = null,
    val urls: List<String>? = null,
    val codec: String? = null,
    val bitrate: Int? = null,
    val quality: String? = null
)

@Immutable
data class YMResolvedAudioStream(
    val url: String,
    val downloadInfo: YMDownloadInfo,
    val allAvailableInfos: List<YMDownloadInfo>
)

private fun JsonObject.parseBitrateKbps(): Int? {
    val raw = flexibleInt("bitrate", "bitrateInKbps", "bitRate") ?: return null
    if (raw <= 0) return null
    return if (raw > 5000) raw / 1000 else raw
}

private fun JsonObject.stringList(key: String): List<String>? {
    val arr = this[key] as? JsonArray ?: return null
    val list = arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    return list.ifEmpty { null }
}

object YMFileInfoDownloadInfoSerializer : KSerializer<YMFileInfoDownloadInfo> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMFileInfoDownloadInfo") {
        element<String?>("url", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMFileInfoDownloadInfo {
        val obj = (decoder as? JsonDecoder)?.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")
        return YMFileInfoDownloadInfo(
            url = obj.flexibleString("url"),
            urls = obj.stringList("urls"),
            codec = obj.flexibleString("codec"),
            bitrate = obj.parseBitrateKbps(),
            quality = obj.flexibleString("quality"),
            directUrl = obj.flexibleString("direct-url", "directUrl"),
            key = obj.flexibleString("key"),
            transport = obj.flexibleString("transport")
        )
    }

    override fun serialize(encoder: Encoder, value: YMFileInfoDownloadInfo) {
        throw UnsupportedOperationException("YMFileInfoDownloadInfo is response-only")
    }
}

object YMFileInfoPayloadSerializer : KSerializer<YMFileInfoPayload> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMFileInfoPayload") {
        element<String?>("url", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMFileInfoPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")
        val nested = (obj["downloadInfo"] as? JsonObject)?.let {
            try {
                jsonDecoder.json.decodeFromJsonElement(YMFileInfoDownloadInfo.serializer(), it)
            } catch (_: Exception) {
                null
            }
        }
        return YMFileInfoPayload(
            downloadInfo = nested,
            url = obj.flexibleString("url"),
            urls = obj.stringList("urls"),
            codec = obj.flexibleString("codec"),
            bitrate = obj.parseBitrateKbps(),
            quality = obj.flexibleString("quality")
        )
    }

    override fun serialize(encoder: Encoder, value: YMFileInfoPayload) {
        throw UnsupportedOperationException("YMFileInfoPayload is response-only")
    }
}
