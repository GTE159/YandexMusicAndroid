@file:OptIn(ExperimentalSerializationApi::class)

package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder

val YMJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

enum class YMCoverSize(val rawValue: String) {
    SMALL("100x100"),
    MEDIUM("200x200"),
    ARTWORK("300x300"),
    LARGE("400x400")
}

object YMCoverURLBuilder {
    /**
     * Converts avatars.yandex.net template URL into a full concrete HTTPS image URL.
     * Replaces `%%` with the target size (e.g. "100x100" or "400x400").
     */
    fun buildUrl(coverUri: String?, size: YMCoverSize = YMCoverSize.MEDIUM): String? {
        val raw = coverUri?.trim() ?: return null
        if (raw.isEmpty()) return null

        // Relative path without host (e.g. "/get-music-user-playlist/...") is not valid
        if (raw.startsWith("/") && !raw.startsWith("//")) {
            return null
        }

        var uri = raw.replace("%%", size.rawValue)
        uri = when {
            uri.startsWith("http://") -> "https://" + uri.removePrefix("http://")
            uri.startsWith("//") -> "https:$uri"
            !uri.startsWith("https://") -> "https://$uri"
            else -> uri
        }

        return validateHttpsUrl(uri) ?: run {
            val encoded = uri.replace(" ", "%20")
            validateHttpsUrl(encoded)
        }
    }

    private fun validateHttpsUrl(candidate: String): String? {
        return try {
            val parsed = URI(candidate)
            val host = parsed.host
            if (host.isNullOrBlank()) null else parsed.toString()
        } catch (_: Exception) {
            null
        }
    }
}

object FlexibleStringSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("FlexibleString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonNull) {
                throw SerializationException("Expected String or number, got null")
            }
            if (element is JsonPrimitive) {
                return element.content
            }
            throw SerializationException("Expected primitive for FlexibleString, got $element")
        }
        return decoder.decodeString()
    }

    override fun serialize(encoder: Encoder, value: String) {
        encoder.encodeString(value)
    }
}

object FlexibleNullableStringSerializer : KSerializer<String?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("FlexibleNullableString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String? {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonNull) return null
            return (element as? JsonPrimitive)?.contentOrNull
        }
        return try {
            decoder.decodeString()
        } catch (_: Exception) {
            null
        }
    }

    override fun serialize(encoder: Encoder, value: String?) {
        if (value == null) {
            encoder.encodeNull()
        } else {
            encoder.encodeString(value)
        }
    }
}

object FlexibleNullableIntSerializer : KSerializer<Int?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("FlexibleNullableInt", PrimitiveKind.INT)

    override fun deserialize(decoder: Decoder): Int? {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonNull) return null
            val prim = element as? JsonPrimitive ?: return null
            return prim.content.toIntOrNull()
                ?: prim.content.toDoubleOrNull()?.toInt()
        }
        return try {
            decoder.decodeInt()
        } catch (_: Exception) {
            null
        }
    }

    override fun serialize(encoder: Encoder, value: Int?) {
        if (value == null) encoder.encodeNull() else encoder.encodeInt(value)
    }
}

class LossyListSerializer<T>(
    private val elementSerializer: KSerializer<T>
) : KSerializer<List<T>> {
    private val listSerializer = ListSerializer(elementSerializer)
    override val descriptor: SerialDescriptor = listSerializer.descriptor

    override fun deserialize(decoder: Decoder): List<T> {
        if (decoder !is JsonDecoder) {
            return listSerializer.deserialize(decoder)
        }
        val element = decoder.decodeJsonElement()
        val array = element as? JsonArray ?: return emptyList()
        val result = ArrayList<T>(array.size)
        for (item in array) {
            if (item is JsonNull) continue
            try {
                result.add(decoder.json.decodeFromJsonElement(elementSerializer, item))
            } catch (_: Exception) {
                // Skip malformed or unknown list items without failing the whole array
            }
        }
        return result
    }

    override fun serialize(encoder: Encoder, value: List<T>) {
        listSerializer.serialize(encoder, value)
    }
}

internal fun JsonObject.flexibleString(vararg keys: String): String? {
    for (key in keys) {
        val el = this[key] ?: continue
        if (el is JsonNull) continue
        val prim = el as? JsonPrimitive ?: continue
        val content = prim.contentOrNull
        if (content != null) return content
    }
    return null
}

internal fun JsonObject.flexibleInt(vararg keys: String): Int? {
    for (key in keys) {
        val el = this[key] ?: continue
        if (el is JsonNull) continue
        val prim = el as? JsonPrimitive ?: continue
        val raw = prim.contentOrNull ?: continue
        raw.toIntOrNull()?.let { return it }
        raw.toDoubleOrNull()?.let { return it.toInt() }
    }
    return null
}

internal fun JsonObject.flexibleBoolean(vararg keys: String): Boolean? {
    for (key in keys) {
        val el = this[key] ?: continue
        if (el is JsonNull) continue
        val prim = el as? JsonPrimitive ?: continue
        val raw = prim.contentOrNull?.lowercase() ?: continue
        if (raw == "true") return true
        if (raw == "false") return false
    }
    return null
}

internal fun <T> JsonDecoder.decodeLossyArray(
    obj: JsonObject,
    key: String,
    serializer: KSerializer<T>
): List<T> {
    val array = obj[key] as? JsonArray ?: return emptyList()
    val result = ArrayList<T>(array.size)
    for (item in array) {
        if (item is JsonNull) continue
        try {
            result.add(json.decodeFromJsonElement(serializer, item))
        } catch (_: Exception) {
            // Skip malformed element
        }
    }
    return result
}

internal fun rfc3986Encode(value: String): String {
    return URLEncoder.encode(value, "UTF-8")
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~")
}

// MARK: - API Response Envelope

@Immutable
@Serializable
data class YMInvocationInfo(
    @JsonNames("req-id")
    val reqId: String? = null,
    val hostname: String? = null,
    @JsonNames("exec-duration-millis")
    @Serializable(with = FlexibleNullableIntSerializer::class)
    val execDurationMillis: Int? = null
)

@Immutable
@Serializable(with = YMAPIErrorPayloadSerializer::class)
data class YMAPIErrorPayload(
    val name: String? = null,
    val message: String? = null
)

object YMAPIErrorPayloadSerializer : KSerializer<YMAPIErrorPayload> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMAPIErrorPayload") {
        element<String?>("name", isOptional = true)
        element<String?>("message", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMAPIErrorPayload {
        if (decoder is JsonDecoder) {
            val el = decoder.decodeJsonElement()
            return when (el) {
                is JsonObject -> YMAPIErrorPayload(
                    name = el.flexibleString("name"),
                    message = el.flexibleString("message")
                )
                is JsonPrimitive -> YMAPIErrorPayload(
                    name = el.contentOrNull,
                    message = el.contentOrNull
                )
                else -> YMAPIErrorPayload()
            }
        }
        return YMAPIErrorPayload()
    }

    override fun serialize(encoder: Encoder, value: YMAPIErrorPayload) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    value.name?.let { put("name", it) }
                    value.message?.let { put("message", it) }
                }
            )
        }
    }
}

@Immutable
@Serializable
data class YMResponse<T>(
    val invocationInfo: YMInvocationInfo? = null,
    val result: T? = null,
    val error: YMAPIErrorPayload? = null,
    @JsonNames("error-description")
    val errorDescription: String? = null
) {
    fun unwrap(): T {
        error?.let { err ->
            throw YMAPIException.ServerError(
                name = err.name ?: "unknown_error",
                apiMessage = err.message ?: errorDescription ?: "No error message provided."
            )
        }
        errorDescription?.let { desc ->
            throw YMAPIException.ServerError(
                name = "unknown_error",
                apiMessage = desc
            )
        }
        return result ?: throw YMAPIException.EmptyResult
    }
}

sealed class YMAPIException(message: String) : Exception(message) {
    class InvalidUrl(val url: String) : YMAPIException("Invalid URL: $url")
    data object Unauthorized : YMAPIException("Unauthorized (401). Invalid or expired OAuth token.") {
        private fun readResolve(): Any = Unauthorized
    }
    class ServerError(val name: String, val apiMessage: String) :
        YMAPIException("Yandex Music API error [$name]: $apiMessage")
    class HttpError(val statusCode: Int, val body: String? = null) :
        YMAPIException("HTTP Error $statusCode")
    data object EmptyResult : YMAPIException("Response returned empty result with no error.") {
        private fun readResolve(): Any = EmptyResult
    }
    data object StreamExpired : YMAPIException("Audio stream link expired (CDN 401/403).") {
        private fun readResolve(): Any = StreamExpired
    }
    class DecodingError(val details: String) :
        YMAPIException("Failed to decode response: $details")
}
