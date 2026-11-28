package com.flow.yandexmusic.domain.crypto

import com.flow.yandexmusic.domain.model.YMStreamData
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs Yandex Music audio stream URLs, /get-file-info requests, and LRC lyrics requests.
 */
object YMAudioURLSigner {
    const val SECRET_SALT = "XGRlBW9FXlekgbPrRHuSiA"
    const val FILE_INFO_SECRET_KEY = "p93jhgh689SBReK6ghtw62"
    const val LYRICS_SECRET_KEY = "p93jhgh689SBReK6ghtw62"
    const val DESKTOP_FILE_INFO_SECRET_KEY = "kzqU4XhfCaY6B6JTHODeq5"
    const val DESKTOP_CLIENT_HEADER = "YandexMusicDesktopAppWindows/5.95.0"

    /**
     * Computes HMAC-SHA256 signature for GET /get-file-info.
     * Formula: Base64(HMAC_SHA256(key, "$ts$cleanTrackId$quality${codecs.replace(",","")}${transports.replace(",","")}")).take(43)
     */
    fun computeFileInfoSign(
        ts: String,
        trackId: String,
        quality: String,
        codecs: String = "flac,flac-mp4,mp3,aac,he-aac,aac-mp4",
        transports: String = "raw",
        secretKey: String = DESKTOP_FILE_INFO_SECRET_KEY
    ): String {
        val cleanTrackId = trackId.substringBefore(':')
        val codecsWithoutCommas = codecs.replace(",", "")
        val transportsWithoutCommas = transports.replace(",", "")
        val stringToSign = "$ts$cleanTrackId$quality$codecsWithoutCommas$transportsWithoutCommas"
        val macBytes = hmacSha256(secretKey, stringToSign)
        return Base64.getEncoder().encodeToString(macBytes).take(43)
    }

    /**
     * Computes HMAC-SHA256 signature for GET /tracks/{trackId}/lyrics?format=LRC.
     * Formula: standard Base64(HMAC_SHA256(key, "$numericTrackId$timestamp"))
     */
    fun computeLyricsSign(trackId: String, timestamp: Long): String {
        val numericTrackId = trackId.substringBefore(':')
        val message = "$numericTrackId$timestamp"
        val macBytes = hmacSha256(LYRICS_SECRET_KEY, message)
        return Base64.getEncoder().encodeToString(macBytes)
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Computes MD5 sign hash from path and salt 's':
     * md5Hex("XGRlBW9FXlekgbPrRHuSiA" + path.removePrefix("/") + s)
     */
    fun computeSign(path: String, s: String): String {
        val strippedPath = path.removePrefix("/")
        return md5Hex(SECRET_SALT + strippedPath + s)
    }

    /**
     * Generates direct HTTPS streaming URL:
     * https://{host}/get-mp3/{sign}/{ts}/{path.removePrefix("/")}
     */
    fun signStream(host: String, path: String, ts: String, s: String): String? {
        if (host.isBlank() || path.isBlank() || ts.isBlank()) return null
        val sign = computeSign(path = path, s = s)
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        return "https://$host/get-mp3/$sign/$ts$normalizedPath"
    }

    fun signStream(streamData: YMStreamData): String? =
        signStream(
            host = streamData.host,
            path = streamData.path,
            ts = streamData.ts,
            s = streamData.s
        )

    private fun hmacSha256(secretKey: String, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val keySpec = SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA256")
        mac.init(keySpec)
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }
}
