package com.flow.yandexmusic.audio.datasource

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.domain.crypto.OfflineCrypto
import com.flow.yandexmusic.domain.model.OfflineTrackID
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import javax.crypto.SecretKey

/**
 * Media3 DataSource supporting encrypted .ymo offline containers via custom scheme:
 * `flow-offline://<cleanTrackId>?file=<urlEncodedAbsolutePath>` or `flow-offline://<cleanTrackId>`.
 * Buffers one decrypted 64KB chunk at a time for fast sequential reads and exact O(1) random seeks.
 */
@OptIn(UnstableApi::class)
class OfflineEncryptedDataSource(
    private val keyProvider: () -> SecretKey,
    private val fallbackFileResolver: (String) -> File
) : BaseDataSource(/* isNetwork = */ false) {

    class Factory(
        private val secureVault: SecureVault,
        private val fallbackFileResolver: (String) -> File
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return OfflineEncryptedDataSource(
                keyProvider = { secureVault.getOrCreateOfflineAudioKey() },
                fallbackFileResolver = fallbackFileResolver
            )
        }
    }

    private var currentUri: Uri? = null
    private var raf: RandomAccessFile? = null
    private var header: OfflineCrypto.YmoHeader? = null
    private var cleanTrackId: String = ""
    private var position: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    private var cachedChunkIndex: Long = -1L
    private var cachedChunkData: ByteArray? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val uri = dataSpec.uri
        currentUri = uri

        val trackId = uri.host?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringBefore('.')?.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing trackId in offline URI: $uri")
        cleanTrackId = OfflineTrackID.clean(trackId)

        val explicitPath = uri.getQueryParameter("file")
        val targetFile = if (!explicitPath.isNullOrBlank()) File(explicitPath) else fallbackFileResolver(cleanTrackId)
        if (!targetFile.exists()) {
            throw IOException("Offline file not found: ${targetFile.absolutePath}")
        }

        val openedRaf = RandomAccessFile(targetFile, "r")
        try {
            val headerBytes = ByteArray(OfflineCrypto.HEADER_SIZE)
            openedRaf.readFully(headerBytes)
            val parsedHeader = OfflineCrypto.parseHeader(headerBytes)

            val startPos = dataSpec.position
            if (startPos < 0L || startPos > parsedHeader.plaintextSize) {
                throw EOFException("Position $startPos beyond plaintextSize ${parsedHeader.plaintextSize}")
            }

            raf = openedRaf
            header = parsedHeader
            position = startPos
            cachedChunkIndex = -1L
            cachedChunkData = null

            val available = parsedHeader.plaintextSize - startPos
            bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length, available)
            } else {
                available
            }

            opened = true
            transferStarted(dataSpec)
            return bytesRemaining
        } catch (t: Throwable) {
            runCatching { openedRaf.close() }
            if (t is IOException) throw t
            throw IOException("Failed to open encrypted offline stream for $cleanTrackId", t)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val activeRaf = raf ?: throw IOException("DataSource not opened")
        val activeHeader = header ?: throw IOException("Header unavailable")
        val maxRead = minOf(length.toLong(), bytesRemaining).toInt()
        if (maxRead <= 0) return C.RESULT_END_OF_INPUT

        return try {
            val chunkSize = activeHeader.chunkSize.toLong()
            val chunkIndex = position / chunkSize
            val offsetInChunk = (position % chunkSize).toInt()

            val chunkPlaintext = if (chunkIndex == cachedChunkIndex && cachedChunkData != null) {
                cachedChunkData!!
            } else {
                val decoded = OfflineCrypto.decryptSingleChunk(
                    raf = activeRaf,
                    header = activeHeader,
                    trackId = cleanTrackId,
                    chunkIndex = chunkIndex,
                    key = keyProvider()
                )
                cachedChunkIndex = chunkIndex
                cachedChunkData = decoded
                decoded
            }

            val availableInChunk = chunkPlaintext.size - offsetInChunk
            if (availableInChunk <= 0) {
                bytesRemaining = 0L
                return C.RESULT_END_OF_INPUT
            }

            val toCopy = minOf(maxRead, availableInChunk)
            System.arraycopy(chunkPlaintext, offsetInChunk, buffer, offset, toCopy)
            position += toCopy
            bytesRemaining -= toCopy
            bytesTransferred(toCopy)
            toCopy
        } catch (t: Throwable) {
            if (t is IOException) throw t
            throw IOException("Decrypt error during offline playback", t)
        }
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        cachedChunkIndex = -1L
        cachedChunkData = null
        header = null
        cleanTrackId = ""
        try {
            raf?.close()
        } finally {
            raf = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    companion object {
        const val SCHEME = "flow-offline"

        fun buildUri(cleanTrackId: String, file: File): Uri {
            return Uri.Builder()
                .scheme(SCHEME)
                .authority(OfflineTrackID.clean(cleanTrackId))
                .appendQueryParameter("file", file.absolutePath)
                .build()
        }
    }
}
