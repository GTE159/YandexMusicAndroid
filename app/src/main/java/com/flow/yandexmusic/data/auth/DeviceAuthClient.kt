package com.flow.yandexmusic.data.auth

import androidx.compose.runtime.Immutable
import com.flow.yandexmusic.domain.crypto.TokenExtractor
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.rfc3986Encode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

@Immutable
@Serializable
data class YMDeviceCodeResponse(
    @SerialName("device_code")
    val deviceCode: String,
    @SerialName("user_code")
    val userCode: String,
    @SerialName("verification_url")
    val verificationUrl: String,
    val interval: Int = 5,
    @SerialName("expires_in")
    val expiresIn: Int = 300,
    val usedMinimalScope: Boolean = true
) {
    val sanitizedIntervalSec: Int get() = max(2, interval)
    val sanitizedExpiresInSec: Int get() = max(30, expiresIn)

    fun withUsedMinimalScope(flag: Boolean): YMDeviceCodeResponse = copy(usedMinimalScope = flag)
}

@Immutable
@Serializable
data class YMOAuthTokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("token_type")
    val tokenType: String? = null,
    @SerialName("expires_in")
    val expiresIn: Int? = null,
    @SerialName("refresh_token")
    val refreshToken: String? = null
)

@Serializable
data class YMOAuthErrorPayload(
    val error: String? = null,
    @SerialName("error_description")
    val errorDescription: String? = null
)

sealed interface YMDevicePollResult {
    data class Authorized(val token: YMOAuthTokenResponse) : YMDevicePollResult
    data object Pending : YMDevicePollResult
    data object SlowDown : YMDevicePollResult
    data object Expired : YMDevicePollResult
    data object Denied : YMDevicePollResult
}

sealed class YMDeviceAuthException(message: String) : Exception(message) {
    data object InvalidUrl : YMDeviceAuthException("Некорректный адрес сервера авторизации.")
    data object InvalidScope : YMDeviceAuthException("Сервер отклонил ограниченный набор прав.")
    data object Expired : YMDeviceAuthException("Срок действия кода истёк. Запросите новый код.")
    data object AccessDenied : YMDeviceAuthException("Вход отклонён на странице подтверждения.")
    class ServerError(val code: String, val description: String?) : YMDeviceAuthException(
        if (!description.isNullOrBlank()) {
            "Ошибка Яндекс OAuth ($code): $description"
        } else {
            "Ошибка Яндекс OAuth: $code"
        }
    )

    class NetworkError(val details: String) : YMDeviceAuthException("Ошибка сети: $details")
}

@Immutable
sealed interface YMDeviceAuthState {
    data object Idle : YMDeviceAuthState
    data object RequestingCode : YMDeviceAuthState
    data class AwaitingConfirmation(
        val code: YMDeviceCodeResponse,
        val expiresAtEpochMs: Long
    ) : YMDeviceAuthState
    data object VerifyingToken : YMDeviceAuthState
    data object Expired : YMDeviceAuthState
    data class Failed(val message: String) : YMDeviceAuthState
}

/**
 * Encapsulates Yandex OAuth 2.0 Device Flow (`POST /device/code` & `POST /token`)
 * with automatic `invalid_scope` fallback and cacheless OkHttp calls.
 */
@Singleton
class DeviceAuthClient @Inject constructor(
    sharedOkHttpClient: OkHttpClient,
    private val json: Json = YMJson
) {
    private val oauthBaseUrl: HttpUrl = TokenExtractor.OAUTH_BASE_URL.toHttpUrlOrNull()
        ?: throw IllegalStateException("Invalid OAuth base URL")
    private val httpClient: OkHttpClient = sharedOkHttpClient.newBuilder()
        .cache(null)
        .build()

    constructor(
        okHttpClient: OkHttpClient,
        json: Json = YMJson,
        baseUrlOverride: String
    ) : this(okHttpClient, json) {
        this.overrideUrl = baseUrlOverride.trimEnd('/').toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid OAuth override URL: $baseUrlOverride")
    }

    private var overrideUrl: HttpUrl? = null

    private fun effectiveBaseUrl(): HttpUrl = overrideUrl ?: oauthBaseUrl

    suspend fun requestDeviceCode(
        deviceId: String,
        deviceName: String,
        clientId: String = TokenExtractor.OAUTH_CLIENT_ID,
        preferMinimalScope: Boolean = true
    ): YMDeviceCodeResponse {
        if (preferMinimalScope) {
            return try {
                performDeviceCodeRequest(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    clientId = clientId,
                    scope = TokenExtractor.MINIMAL_MUSIC_SCOPES
                )
            } catch (_: YMDeviceAuthException.InvalidScope) {
                performDeviceCodeRequest(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    clientId = clientId,
                    scope = null
                )
            }
        }
        return performDeviceCodeRequest(
            deviceId = deviceId,
            deviceName = deviceName,
            clientId = clientId,
            scope = null
        )
    }

    suspend fun pollDeviceToken(
        deviceCode: String,
        clientId: String = TokenExtractor.OAUTH_CLIENT_ID,
        clientSecret: String = TokenExtractor.OAUTH_CLIENT_SECRET
    ): YMDevicePollResult {
        val url = effectiveBaseUrl().newBuilder().addPathSegments("token").build()
        val body = formEncodedBytes(
            listOf(
                "grant_type" to "device_code",
                "code" to deviceCode,
                "client_id" to clientId,
                "client_secret" to clientSecret
            )
        )
        val (rawText, status) = executeFormPost(url, body)
        if (status in 200..299) {
            return try {
                val tokenResponse = json.decodeFromString<YMOAuthTokenResponse>(rawText)
                YMDevicePollResult.Authorized(tokenResponse)
            } catch (e: Exception) {
                throw YMDeviceAuthException.ServerError("decoding_error", e.message)
            }
        }

        val err = runCatching { json.decodeFromString<YMOAuthErrorPayload>(rawText) }.getOrNull()
        return when (err?.error?.lowercase()) {
            "authorization_pending" -> YMDevicePollResult.Pending
            "slow_down" -> YMDevicePollResult.SlowDown
            "expired_token" -> YMDevicePollResult.Expired
            "access_denied" -> YMDevicePollResult.Denied
            "invalid_scope" -> throw YMDeviceAuthException.InvalidScope
            else -> throw YMDeviceAuthException.ServerError(
                code = err?.error ?: "http_$status",
                description = err?.errorDescription
            )
        }
    }

    private suspend fun performDeviceCodeRequest(
        deviceId: String,
        deviceName: String,
        clientId: String,
        scope: String?
    ): YMDeviceCodeResponse {
        val url = effectiveBaseUrl().newBuilder().addPathSegments("device/code").build()
        val pairs = mutableListOf(
            "client_id" to clientId,
            "device_id" to deviceId,
            "device_name" to deviceName
        )
        if (!scope.isNullOrBlank()) {
            pairs.add("scope" to scope)
        }

        val (rawText, status) = executeFormPost(url, formEncodedBytes(pairs))
        if (status in 200..299) {
            return try {
                val parsed = json.decodeFromString<YMDeviceCodeResponse>(rawText)
                YMDeviceCodeResponse(
                    deviceCode = parsed.deviceCode,
                    userCode = parsed.userCode,
                    verificationUrl = parsed.verificationUrl,
                    interval = parsed.sanitizedIntervalSec,
                    expiresIn = parsed.sanitizedExpiresInSec,
                    usedMinimalScope = scope != null
                )
            } catch (e: Exception) {
                throw YMDeviceAuthException.ServerError("decoding_error", e.message)
            }
        }

        val err = runCatching { json.decodeFromString<YMOAuthErrorPayload>(rawText) }.getOrNull()
        if (err?.error.equals("invalid_scope", ignoreCase = true)) {
            throw YMDeviceAuthException.InvalidScope
        }
        throw YMDeviceAuthException.ServerError(
            code = err?.error ?: "http_$status",
            description = err?.errorDescription
        )
    }

    private suspend fun executeFormPost(url: HttpUrl, body: ByteArray): Pair<String, Int> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .post(body.toRequestBody(FORM_CONTENT_TYPE.toMediaType()))
                .header("Accept", "application/json")
                .build()
            try {
                httpClient.newCall(request).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    text to resp.code
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw YMDeviceAuthException.NetworkError(e.message ?: e::class.java.simpleName)
            }
        }

    private fun formEncodedBytes(pairs: List<Pair<String, String>>): ByteArray {
        return pairs.joinToString("&") { (k, v) ->
            "${rfc3986Encode(k)}=${rfc3986Encode(v)}"
        }.toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=utf-8"
    }
}
