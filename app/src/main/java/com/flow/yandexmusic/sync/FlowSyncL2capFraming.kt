package com.flow.yandexmusic.sync

import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class FlowSyncL2capHelloPayload(
    val deviceId: String,
    val nonce: String
)

@Serializable
data class FlowSyncL2capErrorPayload(
    val requestId: String,
    val reason: String
)

sealed interface FlowSyncL2capDecodedFrame {
    data class Hello(val payload: FlowSyncL2capHelloPayload) : FlowSyncL2capDecodedFrame
    data class AssetData(val meta: L2capAssetMeta, val data: ByteArray) : FlowSyncL2capDecodedFrame
    data class AssetError(val payload: FlowSyncL2capErrorPayload) : FlowSyncL2capDecodedFrame
    data class Close(val reason: String?) : FlowSyncL2capDecodedFrame
}

/**
 * Application-layer AES-256-GCM E2EE state for a single BLE L2CAP CoC session.
 * Uses a distinct key derivation label (`flowsync-v2-l2cap`) and direction bytes (`0x11` / `0x12`)
 * so nonce counters never collide with BLE GATT framing.
 */
class FlowSyncL2capCrypto(
    sharedSecretBase64: String,
    challengeNonce: String,
    isServer: Boolean = false
) {
    private val keySpec: SecretKeySpec
    private val txDirection: Byte = if (isServer) DIRECTION_MAC_TO_ANDROID else DIRECTION_ANDROID_TO_MAC
    private val rxDirection: Byte = if (isServer) DIRECTION_ANDROID_TO_MAC else DIRECTION_MAC_TO_ANDROID
    private var txCounter: Long = 0L
    private var lastAcceptedRxCounter: Long = 0L
    private val lock = Any()

    init {
        val secretBytes = runCatching {
            Base64.getDecoder().decode(sharedSecretBase64.trim())
        }.getOrNull() ?: throw FlowSyncBleFramingException("Invalid FlowSync shared secret")
        if (secretBytes.isEmpty()) {
            throw FlowSyncBleFramingException("Empty FlowSync shared secret")
        }
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(secretBytes)
            update(challengeNonce.toByteArray(Charsets.UTF_8))
            update("flowsync-v2-l2cap".toByteArray(Charsets.UTF_8))
        }.digest()
        keySpec = SecretKeySpec(digest, "AES")
    }

    fun encrypt(plaintext: ByteArray, frameType: Int, flags: Int): ByteArray {
        val counter: Long
        synchronized(lock) {
            txCounter += 1L
            counter = txCounter
        }
        val nonce = makeNonce(txDirection, counter)
        val aad = byteArrayOf(
            FlowSyncL2capFraming.MAGIC_BYTE,
            (frameType and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
            0x00
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val cipherAndTag = cipher.doFinal(plaintext)
        return ByteArray(nonce.size + cipherAndTag.size).apply {
            System.arraycopy(nonce, 0, this, 0, nonce.size)
            System.arraycopy(cipherAndTag, 0, this, nonce.size, cipherAndTag.size)
        }
    }

    fun decrypt(payload: ByteArray, frameType: Int, flags: Int): ByteArray {
        if (payload.size < 28) {
            throw FlowSyncBleFramingException("Encrypted L2CAP payload too short")
        }
        val direction = payload[0]
        if (direction != rxDirection) {
            throw FlowSyncBleFramingException("L2CAP packet direction mismatch")
        }
        var counter = 0L
        for (i in 4 until 12) {
            counter = (counter shl 8) or (payload[i].toLong() and 0xFFL)
        }
        synchronized(lock) {
            if (counter <= lastAcceptedRxCounter) {
                throw FlowSyncBleFramingException("L2CAP replay packet rejected")
            }
        }
        val nonce = payload.copyOfRange(0, 12)
        val cipherAndTag = payload.copyOfRange(12, payload.size)
        val aad = byteArrayOf(
            FlowSyncL2capFraming.MAGIC_BYTE,
            (frameType and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
            0x00
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val plaintext = cipher.doFinal(cipherAndTag)
        synchronized(lock) {
            if (counter > lastAcceptedRxCounter) {
                lastAcceptedRxCounter = counter
            }
        }
        return plaintext
    }

    private fun makeNonce(direction: Byte, counter: Long): ByteArray {
        val out = ByteArray(12)
        out[0] = direction
        out[1] = 0
        out[2] = 0
        out[3] = 0
        var c = counter
        for (i in 11 downTo 4) {
            out[i] = (c and 0xFFL).toByte()
            c = c ushr 8
        }
        return out
    }

    companion object {
        const val DIRECTION_MAC_TO_ANDROID: Byte = 0x11
        const val DIRECTION_ANDROID_TO_MAC: Byte = 0x12
    }
}

/**
 * Bit-exact L2CAP CoC length-prefixed framing (`0xF3` magic) shared between macOS and Android.
 */
object FlowSyncL2capFraming {
    const val MAGIC_BYTE: Byte = 0xF3.toByte()
    const val HEADER_LENGTH: Int = 8
    const val FRAME_HELLO: Int = 0x01
    const val FRAME_ASSET_DATA: Int = 0x02
    const val FRAME_ASSET_ERROR: Int = 0x03
    const val FRAME_CLOSE: Int = 0x04

    const val FLAG_COMPRESSED: Int = 0x01
    const val FLAG_ENCRYPTED: Int = 0x02

    const val MAX_ENCRYPTED_BODY_BYTES: Int = 256 * 1024
    const val MAX_DECOMPRESSED_BYTES: Int = 512 * 1024

    fun encodeFrame(
        frameType: Int,
        plaintext: ByteArray,
        compress: Boolean,
        crypto: FlowSyncL2capCrypto
    ): ByteArray {
        var flags = FLAG_ENCRYPTED
        var bodyPlain = plaintext
        if (compress && plaintext.isNotEmpty()) {
            val compressed = runCatching { FlowSyncBleFraming.compressRawDeflate(plaintext) }.getOrNull()
            if (compressed != null && compressed.size < plaintext.size) {
                bodyPlain = compressed
                flags = flags or FLAG_COMPRESSED
            }
        }

        val encrypted = crypto.encrypt(bodyPlain, frameType, flags)
        if (encrypted.size > MAX_ENCRYPTED_BODY_BYTES) {
            throw FlowSyncBleFramingException("L2CAP encrypted body exceeds 256 KB safety limit")
        }

        return ByteArray(HEADER_LENGTH + encrypted.size).apply {
            this[0] = MAGIC_BYTE
            this[1] = (frameType and 0xFF).toByte()
            this[2] = (flags and 0xFF).toByte()
            this[3] = 0x00
            val len = encrypted.size
            this[4] = ((len ushr 24) and 0xFF).toByte()
            this[5] = ((len ushr 16) and 0xFF).toByte()
            this[6] = ((len ushr 8) and 0xFF).toByte()
            this[7] = (len and 0xFF).toByte()
            System.arraycopy(encrypted, 0, this, HEADER_LENGTH, encrypted.size)
        }
    }

    fun encodeHello(payload: FlowSyncL2capHelloPayload, crypto: FlowSyncL2capCrypto): ByteArray {
        val data = FlowSyncJson.encodeToString(FlowSyncL2capHelloPayload.serializer(), payload)
            .toByteArray(Charsets.UTF_8)
        return encodeFrame(FRAME_HELLO, data, compress = false, crypto = crypto)
    }

    fun encodeAssetData(
        meta: L2capAssetMeta,
        rawBytes: ByteArray,
        crypto: FlowSyncL2capCrypto
    ): ByteArray {
        val metaBytes = FlowSyncJson.encodeToString(L2capAssetMeta.serializer(), meta)
            .toByteArray(Charsets.UTF_8)
        if (metaBytes.size > 0xFFFF) {
            throw FlowSyncBleFramingException("L2CAP asset metadata exceeds 64 KB")
        }
        val out = ByteArrayOutputStream(2 + metaBytes.size + rawBytes.size)
        out.write((metaBytes.size ushr 8) and 0xFF)
        out.write(metaBytes.size and 0xFF)
        out.write(metaBytes)
        out.write(rawBytes)
        val shouldCompress = meta.kind == FlowSyncAssetKind.LYRICS_LRC ||
            meta.kind == FlowSyncAssetKind.LYRICS_PLAIN
        return encodeFrame(FRAME_ASSET_DATA, out.toByteArray(), compress = shouldCompress, crypto = crypto)
    }

    fun encodeAssetError(payload: FlowSyncL2capErrorPayload, crypto: FlowSyncL2capCrypto): ByteArray {
        val data = FlowSyncJson.encodeToString(FlowSyncL2capErrorPayload.serializer(), payload)
            .toByteArray(Charsets.UTF_8)
        return encodeFrame(FRAME_ASSET_ERROR, data, compress = false, crypto = crypto)
    }

    fun encodeClose(reason: String?, crypto: FlowSyncL2capCrypto): ByteArray {
        val data = (reason ?: "").toByteArray(Charsets.UTF_8)
        return encodeFrame(FRAME_CLOSE, data, compress = false, crypto = crypto)
    }

    fun decodeFrame(
        frameType: Int,
        flags: Int,
        encryptedBody: ByteArray,
        crypto: FlowSyncL2capCrypto
    ): FlowSyncL2capDecodedFrame {
        if ((flags and FLAG_ENCRYPTED) == 0) {
            throw FlowSyncBleFramingException("L2CAP frame missing encrypted flag")
        }
        if (encryptedBody.size > MAX_ENCRYPTED_BODY_BYTES) {
            throw FlowSyncBleFramingException("L2CAP encrypted body exceeds 256 KB safety limit")
        }

        var plaintext = crypto.decrypt(encryptedBody, frameType, flags)
        if ((flags and FLAG_COMPRESSED) != 0) {
            plaintext = FlowSyncBleFraming.decompressRawDeflate(plaintext, MAX_DECOMPRESSED_BYTES)
        }

        return when (frameType) {
            FRAME_HELLO -> {
                val hello = FlowSyncJson.decodeFromString(
                    FlowSyncL2capHelloPayload.serializer(),
                    plaintext.decodeToString()
                )
                FlowSyncL2capDecodedFrame.Hello(hello)
            }
            FRAME_ASSET_DATA -> {
                if (plaintext.size < 2) {
                    throw FlowSyncBleFramingException("L2CAP ASSET_DATA truncated")
                }
                val metaLen = ((plaintext[0].toInt() and 0xFF) shl 8) or (plaintext[1].toInt() and 0xFF)
                if (plaintext.size < 2 + metaLen) {
                    throw FlowSyncBleFramingException("L2CAP ASSET_DATA metadata truncated")
                }
                val metaJson = plaintext.copyOfRange(2, 2 + metaLen).decodeToString()
                val meta = FlowSyncJson.decodeFromString(L2capAssetMeta.serializer(), metaJson)
                val rawBytes = plaintext.copyOfRange(2 + metaLen, plaintext.size)
                FlowSyncL2capDecodedFrame.AssetData(meta, rawBytes)
            }
            FRAME_ASSET_ERROR -> {
                val err = FlowSyncJson.decodeFromString(
                    FlowSyncL2capErrorPayload.serializer(),
                    plaintext.decodeToString()
                )
                FlowSyncL2capDecodedFrame.AssetError(err)
            }
            FRAME_CLOSE -> {
                val reason = plaintext.decodeToString().takeIf { it.isNotEmpty() }
                FlowSyncL2capDecodedFrame.Close(reason)
            }
            else -> throw FlowSyncBleFramingException("Unknown L2CAP frameType=$frameType")
        }
    }
}
