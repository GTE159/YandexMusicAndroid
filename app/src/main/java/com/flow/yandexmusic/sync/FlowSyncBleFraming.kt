package com.flow.yandexmusic.sync

import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class FlowSyncBleFramingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Application-layer AES-256-GCM E2EE state for a single authenticated BLE GATT session.
 */
class FlowSyncBleCrypto(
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
            update("flowsync-v2-ble".toByteArray(Charsets.UTF_8))
        }.digest()
        keySpec = SecretKeySpec(digest, "AES")
    }

    fun encrypt(plaintext: ByteArray, flags: Int): ByteArray {
        val counter: Long
        synchronized(lock) {
            txCounter += 1L
            counter = txCounter
        }
        val nonce = makeNonce(txDirection, counter)
        val aad = byteArrayOf(FlowSyncBleFraming.MAGIC_BYTE, (flags and 0xFF).toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val cipherAndTag = cipher.doFinal(plaintext)
        return ByteArray(nonce.size + cipherAndTag.size).apply {
            System.arraycopy(nonce, 0, this, 0, nonce.size)
            System.arraycopy(cipherAndTag, 0, this, nonce.size, cipherAndTag.size)
        }
    }

    fun decrypt(payload: ByteArray, flags: Int): ByteArray {
        if (payload.size < 28) {
            throw FlowSyncBleFramingException("Encrypted BLE payload too short")
        }
        val nonce = payload.copyOfRange(0, 12)
        if (nonce[0] != rxDirection) {
            throw FlowSyncBleFramingException("BLE packet direction mismatch")
        }
        val counter = readLongBE(nonce, 4)
        synchronized(lock) {
            if (counter <= lastAcceptedRxCounter) {
                throw FlowSyncBleFramingException("BLE replay packet rejected")
            }
        }

        val cipherAndTag = payload.copyOfRange(12, payload.size)
        val aad = byteArrayOf(FlowSyncBleFraming.MAGIC_BYTE, (flags and 0xFF).toByte())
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
        val nonce = ByteArray(12)
        nonce[0] = direction
        for (i in 0 until 8) {
            nonce[4 + i] = ((counter ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
        return nonce
    }

    private fun readLongBE(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return value
    }

    companion object {
        const val DIRECTION_MAC_TO_ANDROID: Byte = 0x01
        const val DIRECTION_ANDROID_TO_MAC: Byte = 0x02
    }
}

/**
 * Cross-platform binary framing for FlowSync v2 BLE GATT (Raw DEFLATE RFC 1951 + AES-256-GCM + 8B BE chunking).
 */
object FlowSyncBleFraming {
    const val MAGIC_BYTE: Byte = 0xF2.toByte()
    const val HEADER_SIZE: Int = 8
    const val FLAG_COMPRESSED: Int = 0x01
    const val FLAG_ENCRYPTED: Int = 0x02
    const val FLAG_HIGH_PRIORITY: Int = 0x04
    const val COMPRESSION_THRESHOLD_BYTES: Int = 160
    const val MAX_ASSEMBLED_BYTES: Int = 512 * 1024
    const val MAX_DECOMPRESSED_BYTES: Int = 1024 * 1024

    fun attPayloadLimit(negotiatedMtu: Int): Int =
        (negotiatedMtu - 3).coerceIn(20, 512)

    fun encode(
        envelopeData: ByteArray,
        highPriority: Boolean,
        msgSeq: Int,
        negotiatedMtu: Int,
        crypto: FlowSyncBleCrypto?
    ): List<ByteArray> {
        var body = envelopeData
        var flags = if (highPriority) FLAG_HIGH_PRIORITY else 0

        if (envelopeData.size >= COMPRESSION_THRESHOLD_BYTES) {
            val compressed = runCatching { compressRawDeflate(envelopeData) }.getOrNull()
            if (compressed != null && compressed.size < envelopeData.size) {
                body = compressed
                flags = flags or FLAG_COMPRESSED
            }
        }

        if (crypto != null) {
            flags = flags or FLAG_ENCRYPTED
            body = crypto.encrypt(body, flags)
        }

        if (body.size > MAX_ASSEMBLED_BYTES) {
            throw FlowSyncBleFramingException("BLE payload exceeds safety limit: ${body.size}")
        }

        val chunkDataMax = maxOf(12, attPayloadLimit(negotiatedMtu) - HEADER_SIZE)
        val totalChunks = maxOf(1, (body.size + chunkDataMax - 1) / chunkDataMax)
        if (totalChunks > 65535) {
            throw FlowSyncBleFramingException("BLE message exceeds maximum chunk count: $totalChunks")
        }

        val seqMasked = msgSeq and 0xFFFF
        val chunks = ArrayList<ByteArray>(totalChunks)
        for (chunkIndex in 0 until totalChunks) {
            val start = chunkIndex * chunkDataMax
            val end = minOf(body.size, start + chunkDataMax)
            val sliceSize = end - start
            val frame = ByteArray(HEADER_SIZE + sliceSize)
            frame[0] = MAGIC_BYTE
            frame[1] = (flags and 0xFF).toByte()
            frame[2] = ((seqMasked ushr 8) and 0xFF).toByte()
            frame[3] = (seqMasked and 0xFF).toByte()
            frame[4] = ((chunkIndex ushr 8) and 0xFF).toByte()
            frame[5] = (chunkIndex and 0xFF).toByte()
            frame[6] = ((totalChunks ushr 8) and 0xFF).toByte()
            frame[7] = (totalChunks and 0xFF).toByte()
            if (sliceSize > 0) {
                System.arraycopy(body, start, frame, HEADER_SIZE, sliceSize)
            }
            chunks.add(frame)
        }
        return chunks
    }

    fun compressRawDeflate(data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ true)
        return try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream(data.size)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) {
                    out.write(buf, 0, count)
                } else if (deflater.needsInput()) {
                    break
                }
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun decompressRawDeflate(data: ByteArray, maxOutputBytes: Int = MAX_DECOMPRESSED_BYTES): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val inflater = Inflater(/* nowrap = */ true)
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(minOf(data.size * 2, maxOutputBytes))
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count > 0) {
                    if (out.size() + count > maxOutputBytes) {
                        throw FlowSyncBleFramingException("Decompressed BLE payload exceeds safety limit")
                    }
                    out.write(buf, 0, count)
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw FlowSyncBleFramingException("Truncated or invalid Raw DEFLATE stream")
                    }
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}

/**
 * Reassembles fragmented FlowSync v2 BLE frames, enforcing concurrency, size, timeout, E2EE, and decompression limits.
 */
class FlowSyncBleReassembler(
    private val elapsedMsProvider: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
    }
) {
    private data class PartialMessage(
        val flags: Int,
        val totalChunks: Int,
        val createdAtMs: Long,
        val chunks: MutableMap<Int, ByteArray> = HashMap(),
        var accumulatedBytes: Int = 0
    )

    private val partialMessages = HashMap<Int, PartialMessage>()
    private val lock = Any()

    val activeBufferCount: Int
        get() = synchronized(lock) { partialMessages.size }

    fun reset() {
        synchronized(lock) {
            partialMessages.clear()
        }
    }

    fun feed(chunk: ByteArray, crypto: FlowSyncBleCrypto?): ByteArray? {
        if (chunk.size < FlowSyncBleFraming.HEADER_SIZE) return null
        if (chunk[0] != FlowSyncBleFraming.MAGIC_BYTE) return null

        val flags = chunk[1].toInt() and 0xFF
        val msgSeq = ((chunk[2].toInt() and 0xFF) shl 8) or (chunk[3].toInt() and 0xFF)
        val chunkIndex = ((chunk[4].toInt() and 0xFF) shl 8) or (chunk[5].toInt() and 0xFF)
        val totalChunks = ((chunk[6].toInt() and 0xFF) shl 8) or (chunk[7].toInt() and 0xFF)

        if (totalChunks == 0 || chunkIndex >= totalChunks) return null

        val nowMs = elapsedMsProvider()
        val slice = chunk.copyOfRange(FlowSyncBleFraming.HEADER_SIZE, chunk.size)

        val assembled: ByteArray = synchronized(lock) {
            pruneExpiredLocked(nowMs)

            var entry = partialMessages[msgSeq]
            if (entry == null) {
                if (partialMessages.size >= MAX_CONCURRENT_MESSAGES) {
                    val oldestKey = partialMessages.entries.minByOrNull { it.value.createdAtMs }?.key
                    if (oldestKey != null) partialMessages.remove(oldestKey)
                }
                entry = PartialMessage(
                    flags = flags,
                    totalChunks = totalChunks,
                    createdAtMs = nowMs
                )
                partialMessages[msgSeq] = entry
            }

            if (entry.totalChunks != totalChunks || entry.flags != flags) {
                partialMessages.remove(msgSeq)
                return null
            }
            if (entry.chunks.containsKey(chunkIndex)) {
                return null
            }
            if (entry.accumulatedBytes + slice.size > FlowSyncBleFraming.MAX_ASSEMBLED_BYTES) {
                partialMessages.remove(msgSeq)
                return null
            }

            entry.chunks[chunkIndex] = slice
            entry.accumulatedBytes += slice.size

            if (entry.chunks.size < entry.totalChunks) {
                return null
            }

            partialMessages.remove(msgSeq)
            val out = ByteArray(entry.accumulatedBytes)
            var offset = 0
            for (idx in 0 until entry.totalChunks) {
                val part = entry.chunks[idx] ?: return null
                System.arraycopy(part, 0, out, offset, part.size)
                offset += part.size
            }
            out
        }

        var payload = assembled
        if ((flags and FlowSyncBleFraming.FLAG_ENCRYPTED) != 0) {
            if (crypto == null) {
                throw FlowSyncBleFramingException("Encrypted BLE frame received without active session crypto")
            }
            payload = crypto.decrypt(payload, flags)
        }

        if ((flags and FlowSyncBleFraming.FLAG_COMPRESSED) != 0) {
            payload = FlowSyncBleFraming.decompressRawDeflate(
                payload,
                maxOutputBytes = FlowSyncBleFraming.MAX_DECOMPRESSED_BYTES
            )
        }

        return payload
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val it = partialMessages.entries.iterator()
        while (it.hasNext()) {
            val (_, entry) = it.next()
            if (nowMs - entry.createdAtMs > MESSAGE_TIMEOUT_MS) {
                it.remove()
            }
        }
    }

    companion object {
        const val MAX_CONCURRENT_MESSAGES = 8
        const val MESSAGE_TIMEOUT_MS = 10_000L
    }
}
