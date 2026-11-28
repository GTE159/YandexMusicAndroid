package com.flow.yandexmusic.domain.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import kotlin.random.Random

class OfflineCryptoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun encryptToFile_andDecryptRange_acrossChunkBoundaries_matchesPlaintext() {
        val key = OfflineCrypto.generateRandomAes256Key()
        val plaintext = Random(42).nextBytes(150_000) // spans 3 chunks (64KB + 64KB + remainder)
        val outFile = File(tempFolder.root, "99123.ymo")

        val header = OfflineCrypto.encryptToFile(
            inputStream = ByteArrayInputStream(plaintext),
            outputFile = outFile,
            trackId = "99123:888",
            key = key
        )

        assertEquals(150_000L, header.plaintextSize)
        assertEquals(3L, header.chunkCount)
        assertEquals(OfflineCrypto.DEFAULT_CHUNK_SIZE, header.chunkSize)

        // Probe spanning chunk 0 -> chunk 1 boundary
        val boundaryRange = OfflineCrypto.decryptRange(
            file = outFile,
            trackId = "99123",
            key = key,
            offset = 65_500L,
            requestedLength = 200
        )
        assertArrayEquals(plaintext.copyOfRange(65_500, 65_700), boundaryRange)

        // Exact 2-byte probe across 64KB seam
        val seamProbe = OfflineCrypto.decryptRange(
            file = outFile,
            trackId = "99123:888",
            key = key,
            offset = 65_535L,
            requestedLength = 2
        )
        assertArrayEquals(plaintext.copyOfRange(65_535, 65_537), seamProbe)

        // Tail clamp past EOF
        val tail = OfflineCrypto.decryptRange(
            file = outFile,
            trackId = "99123",
            key = key,
            offset = 149_950L,
            requestedLength = 500
        )
        assertEquals(50, tail.size)
        assertArrayEquals(plaintext.copyOfRange(149_950, 150_000), tail)

        // Offset >= EOF returns empty
        val beyond = OfflineCrypto.decryptRange(
            file = outFile,
            trackId = "99123",
            key = key,
            offset = 150_000L,
            requestedLength = 32
        )
        assertEquals(0, beyond.size)
    }

    @Test(expected = GeneralSecurityException::class)
    fun decryptRange_failsOnWrongTrackIdAad() {
        val key = OfflineCrypto.generateRandomAes256Key()
        val plaintext = ByteArray(1024) { it.toByte() }
        val outFile = File(tempFolder.root, "1001.ymo")
        OfflineCrypto.encryptToFile(ByteArrayInputStream(plaintext), outFile, "1001", key)

        OfflineCrypto.decryptRange(outFile, trackId = "9999", key = key, offset = 0L, requestedLength = 64)
    }

    @Test(expected = GeneralSecurityException::class)
    fun decryptRange_failsOnTamperedCiphertext() {
        val key = OfflineCrypto.generateRandomAes256Key()
        val plaintext = ByteArray(1024) { (it * 3).toByte() }
        val outFile = File(tempFolder.root, "2002.ymo")
        OfflineCrypto.encryptToFile(ByteArrayInputStream(plaintext), outFile, "2002", key)

        // Flip a byte inside chunk 0 ciphertext after header (32) + IV (12)
        RandomAccessFile(outFile, "rw").use { raf ->
            raf.seek(50L)
            val b = raf.readByte().toInt()
            raf.seek(50L)
            raf.writeByte(b xor 0xFF)
        }

        OfflineCrypto.decryptRange(outFile, trackId = "2002", key = key, offset = 0L, requestedLength = 128)
    }

    @Test
    fun smallDataSealAndOpen_verifiesAad() {
        val key = OfflineCrypto.generateRandomAes256Key()
        val lrcBytes = "[00:10.00]Строчка текста".toByteArray(Charsets.UTF_8)
        val aad = "lyrics|555".toByteArray(Charsets.UTF_8)

        val sealed = OfflineCrypto.sealSmallData(lrcBytes, key, aad)
        val opened = OfflineCrypto.openSmallData(sealed, key, aad)
        assertArrayEquals(lrcBytes, opened)

        var threw = false
        try {
            OfflineCrypto.openSmallData(sealed, key, "lyrics|999".toByteArray(Charsets.UTF_8))
        } catch (_: GeneralSecurityException) {
            threw = true
        }
        assertTrue(threw)
    }
}
