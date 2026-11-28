package com.flow.yandexmusic.domain.crypto

import com.flow.yandexmusic.domain.model.OfflineTrackID
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM chunked offline container format ("YMO1") with O(1) random-access range decryption
 * and small-blob authenticated encryption ("YMS1") for offline lyrics/metadata.
 */
object OfflineCrypto {
    const val MAGIC_YMO1 = "YMO1"
    const val MAGIC_YMS1 = "YMS1"
    const val HEADER_SIZE = 32
    const val DEFAULT_CHUNK_SIZE = 64 * 1024 // 64 KB
    const val IV_SIZE = 12
    const val TAG_SIZE_BITS = 128
    const val TAG_SIZE_BYTES = 16

    private val secureRandom = SecureRandom()

    data class YmoHeader(
        val version: Int,
        val chunkSize: Int,
        val plaintextSize: Long,
        val chunkCount: Long
    ) {
        val encryptedChunkStride: Long
            get() = IV_SIZE.toLong() + chunkSize.toLong() + TAG_SIZE_BYTES.toLong()
    }

    fun generateRandomAes256Key(): SecretKey {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return SecretKeySpec(bytes, "AES")
    }

    fun aadForChunk(trackId: String, chunkIndex: Long): ByteArray {
        val cleanId = OfflineTrackID.clean(trackId)
        return "$cleanId|$chunkIndex".toByteArray(Charsets.UTF_8)
    }

    fun encodeHeader(plaintextSize: Long, chunkSize: Int = DEFAULT_CHUNK_SIZE): ByteArray {
        require(plaintextSize >= 0) { "plaintextSize must be >= 0" }
        require(chunkSize > 0) { "chunkSize must be > 0" }
        val chunkCount = if (plaintextSize == 0L) 0L else (plaintextSize + chunkSize - 1L) / chunkSize
        val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(MAGIC_YMO1.toByteArray(Charsets.US_ASCII))
        buf.put(1.toByte()) // version
        buf.put(0.toByte()) // flags
        buf.putShort(0)     // reserved
        buf.putInt(chunkSize)
        buf.putLong(plaintextSize)
        buf.putLong(chunkCount)
        buf.putInt(0)       // reserved
        return buf.array()
    }

    fun parseHeader(headerBytes: ByteArray): YmoHeader {
        require(headerBytes.size >= HEADER_SIZE) { "Header too short: ${headerBytes.size}" }
        val buf = ByteBuffer.wrap(headerBytes, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val magicBytes = ByteArray(4)
        buf.get(magicBytes)
        val magic = magicBytes.toString(Charsets.US_ASCII)
        require(magic == MAGIC_YMO1) { "Invalid YMO magic: $magic" }
        val version = buf.get().toInt() and 0xFF
        require(version == 1) { "Unsupported YMO version: $version" }
        buf.get() // flags
        buf.short // reserved
        val chunkSize = buf.int
        require(chunkSize > 0) { "Invalid chunkSize: $chunkSize" }
        val plaintextSize = buf.long
        require(plaintextSize >= 0) { "Invalid plaintextSize: $plaintextSize" }
        val chunkCount = buf.long
        val expectedCount = if (plaintextSize == 0L) 0L else (plaintextSize + chunkSize - 1L) / chunkSize
        require(chunkCount == expectedCount) { "Corrupted YMO header chunkCount=$chunkCount expected=$expectedCount" }
        return YmoHeader(version, chunkSize, plaintextSize, chunkCount)
    }

    fun readHeader(file: File): YmoHeader {
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(HEADER_SIZE)
            raf.readFully(buf)
            return parseHeader(buf)
        }
    }

    /**
     * Encrypts [inputStream] into [outputFile] in [chunkSize]-byte AES-256-GCM frames.
     * Supports unknown stream length by tracking plaintext bytes read and writing the final header back.
     */
    fun encryptToFile(
        inputStream: InputStream,
        outputFile: File,
        trackId: String,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ): YmoHeader {
        val cleanId = OfflineTrackID.clean(trackId)
        val tmpFile = File(outputFile.parentFile, "${outputFile.name}.tmp")
        tmpFile.parentFile?.mkdirs()

        var totalPlaintext = 0L
        var chunkIndex = 0L

        RandomAccessFile(tmpFile, "rw").use { raf ->
            raf.setLength(0L)
            raf.write(ByteArray(HEADER_SIZE))

            val chunkBuf = ByteArray(chunkSize)
            val iv = ByteArray(IV_SIZE)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")

            while (true) {
                var filled = 0
                while (filled < chunkSize) {
                    val read = inputStream.read(chunkBuf, filled, chunkSize - filled)
                    if (read < 0) break
                    filled += read
                }
                if (filled == 0) break

                secureRandom.nextBytes(iv)
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, iv))
                cipher.updateAAD(aadForChunk(cleanId, chunkIndex))
                val ciphertext = cipher.doFinal(chunkBuf, 0, filled)

                raf.write(iv)
                raf.write(ciphertext)

                totalPlaintext += filled
                chunkIndex++
            }

            val headerBytes = encodeHeader(plaintextSize = totalPlaintext, chunkSize = chunkSize)
            raf.seek(0L)
            raf.write(headerBytes)
        }

        if (outputFile.exists()) {
            outputFile.delete()
        }
        check(tmpFile.renameTo(outputFile)) { "Failed to rename ${tmpFile.absolutePath} to ${outputFile.absolutePath}" }
        return readHeader(outputFile)
    }

    /**
     * Encrypts an exact byte array into [outputStream] (useful in tests or in-memory buffers).
     */
    fun encryptBytes(
        plaintext: ByteArray,
        trackId: String,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ): ByteArray {
        val cleanId = OfflineTrackID.clean(trackId)
        val header = encodeHeader(plaintext.size.toLong(), chunkSize)
        val out = java.io.ByteArrayOutputStream(HEADER_SIZE + plaintext.size + 64)
        out.write(header)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(IV_SIZE)
        var offset = 0
        var chunkIndex = 0L
        while (offset < plaintext.size) {
            val len = minOf(chunkSize, plaintext.size - offset)
            secureRandom.nextBytes(iv)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, iv))
            cipher.updateAAD(aadForChunk(cleanId, chunkIndex))
            val encrypted = cipher.doFinal(plaintext, offset, len)
            out.write(iv)
            out.write(encrypted)
            offset += len
            chunkIndex++
        }
        return out.toByteArray()
    }

    /**
     * Decrypts a single full chunk from [raf] with known [header].
     */
    fun decryptSingleChunk(
        raf: RandomAccessFile,
        header: YmoHeader,
        trackId: String,
        chunkIndex: Long,
        key: SecretKey
    ): ByteArray {
        require(chunkIndex in 0 until header.chunkCount) { "chunkIndex $chunkIndex out of bounds 0..${header.chunkCount}" }
        val chunkOffsetInFile = HEADER_SIZE.toLong() + chunkIndex * header.encryptedChunkStride
        val chunkPlainLen = if (chunkIndex == header.chunkCount - 1L) {
            (header.plaintextSize - chunkIndex * header.chunkSize).toInt()
        } else {
            header.chunkSize
        }

        val iv = ByteArray(IV_SIZE)
        val encPayload = ByteArray(chunkPlainLen + TAG_SIZE_BYTES)
        synchronized(raf) {
            raf.seek(chunkOffsetInFile)
            raf.readFully(iv)
            raf.readFully(encPayload)
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, iv))
        cipher.updateAAD(aadForChunk(trackId, chunkIndex))
        return cipher.doFinal(encPayload)
    }

    /**
     * Random-access range decryption `[offset, offset + requestedLength)`.
     * Clamps automatically at EOF. Fails on ciphertext or header tampering.
     */
    fun decryptRange(
        file: File,
        trackId: String,
        key: SecretKey,
        offset: Long,
        requestedLength: Int
    ): ByteArray {
        if (requestedLength <= 0 || offset < 0L) return ByteArray(0)
        RandomAccessFile(file, "r").use { raf ->
            val headerBytes = ByteArray(HEADER_SIZE)
            raf.readFully(headerBytes)
            val header = parseHeader(headerBytes)
            if (offset >= header.plaintextSize || header.plaintextSize == 0L) {
                return ByteArray(0)
            }

            val endOffset = minOf(header.plaintextSize, offset + requestedLength.toLong())
            val resultSize = (endOffset - offset).toInt()
            val result = ByteArray(resultSize)

            var currentPos = offset
            var outPos = 0
            while (currentPos < endOffset) {
                val chunkIdx = currentPos / header.chunkSize
                val inChunkOffset = (currentPos % header.chunkSize).toInt()
                val decryptedChunk = decryptSingleChunk(raf, header, trackId, chunkIdx, key)
                val availableInChunk = decryptedChunk.size - inChunkOffset
                val toCopy = minOf(availableInChunk, resultSize - outPos)
                System.arraycopy(decryptedChunk, inChunkOffset, result, outPos, toCopy)
                currentPos += toCopy
                outPos += toCopy
            }
            return result
        }
    }

    fun sealSmallData(
        plaintext: ByteArray,
        key: SecretKey,
        aad: ByteArray? = null
    ): ByteArray {
        val iv = ByteArray(IV_SIZE)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, iv))
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val encrypted = cipher.doFinal(plaintext)
        val out = ByteArray(4 + IV_SIZE + encrypted.size)
        System.arraycopy(MAGIC_YMS1.toByteArray(Charsets.US_ASCII), 0, out, 0, 4)
        System.arraycopy(iv, 0, out, 4, IV_SIZE)
        System.arraycopy(encrypted, 0, out, 4 + IV_SIZE, encrypted.size)
        return out
    }

    fun openSmallData(
        sealed: ByteArray,
        key: SecretKey,
        aad: ByteArray? = null
    ): ByteArray {
        require(sealed.size > 4 + IV_SIZE + TAG_SIZE_BYTES) { "Sealed small blob too short" }
        val magic = String(sealed, 0, 4, Charsets.US_ASCII)
        require(magic == MAGIC_YMS1) { "Invalid YMS1 magic: $magic" }
        val iv = sealed.copyOfRange(4, 4 + IV_SIZE)
        val ciphertext = sealed.copyOfRange(4 + IV_SIZE, sealed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, iv))
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(ciphertext)
    }
}
