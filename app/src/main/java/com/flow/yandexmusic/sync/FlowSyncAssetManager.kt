package com.flow.yandexmusic.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.offline.OfflineStorageStore
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMCoverURLBuilder
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages bidirectional FlowSync v2.1 asset transfer (JPEG covers & LRC/Plain lyrics):
 * - Sender-side local/offline/Coil lookup + 4s network fallback + JPEG resizing/compression
 * - Requester-side in-flight deduplication, 5-minute negative cache (excluding `BUSY_HANDOFF`),
 *   1-cover / 1-lyrics concurrency cap, and 15 MB LRU disk/memory cache.
 */
@Singleton
class FlowSyncAssetManager internal constructor(
    private val cacheDir: File,
    private val offlineStorageStore: OfflineStorageStore?,
    private val flowImagePipeline: FlowImagePipeline?,
    private val networkClient: YMNetworkClient?,
    private val okHttpClient: OkHttpClient?,
    private val maxDiskBytes: Long = 15L * 1024L * 1024L,
    private val notFoundTtlMs: Long = 300_000L,
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() }
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        offlineStorageStore: OfflineStorageStore,
        flowImagePipeline: FlowImagePipeline,
        networkClient: YMNetworkClient,
        okHttpClient: OkHttpClient
    ) : this(
        cacheDir = File(context.cacheDir, "flowsync_peer_covers"),
        offlineStorageStore = offlineStorageStore,
        flowImagePipeline = flowImagePipeline,
        networkClient = networkClient,
        okHttpClient = okHttpClient
    )

    data class AssetKey(
        val kind: FlowSyncAssetKind,
        val trackId: String,
        val coverUri: String
    ) {
        companion object {
            fun normalizeCoverUri(coverUri: String?): String {
                val raw = coverUri?.trim().orEmpty()
                if (raw.isEmpty()) return ""
                val withoutScheme = raw.removePrefix("https://").removePrefix("http://").removePrefix("//")
                val sizedSuffix = Regex("/\\d+x\\d+(?:_[a-zA-Z0-9]+)?$")
                return if (withoutScheme.contains("avatars.", ignoreCase = true) && sizedSuffix.containsMatchIn(withoutScheme)) {
                    withoutScheme.replace(sizedSuffix, "/%%")
                } else {
                    raw
                }
            }

            fun of(kind: FlowSyncAssetKind, trackId: String, coverUri: String?): AssetKey =
                AssetKey(kind, OfflineTrackID.clean(trackId), normalizeCoverUri(coverUri))
        }
    }

    sealed interface AssetFetchOutcome {
        data class Bytes(val data: ByteArray, val file: File?) : AssetFetchOutcome
        data class Text(val text: String) : AssetFetchOutcome
        data class Failed(val reason: String) : AssetFetchOutcome
    }

    data class PreparedCover(
        val jpegBytes: ByteArray,
        val mimeType: String = "image/jpeg"
    )

    private data class PendingRequest(
        val key: AssetKey,
        val deferred: CompletableDeferred<AssetFetchOutcome>
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val memoryCoverCache = LinkedHashMap<AssetKey, ByteArray>(150, 0.75f, true)
    private val memoryLyricsCache = LinkedHashMap<AssetKey, String>(50, 0.75f, true)
    private val notFoundCache = ConcurrentHashMap<AssetKey, Long>()
    private val inFlightDeferreds = ConcurrentHashMap<AssetKey, CompletableDeferred<AssetFetchOutcome>>()
    private val pendingByRequestId = ConcurrentHashMap<String, PendingRequest>()

    private var activeCoverKey: AssetKey? = null
    private var activeCoverJob: Job? = null
    private var activeLyricsKey: AssetKey? = null
    private var activeLyricsJob: Job? = null

    @Volatile
    var requestSender: (suspend (AssetRequestPayload) -> Boolean)? = null

    internal var coverEncoder: (source: ByteArray, maxDimension: Int, quality: Int) -> ByteArray? = ::encodeResizedJpeg

    init {
        cacheDir.mkdirs()
    }

    fun coverCacheFile(trackId: String, coverUri: String?): File =
        diskFile(AssetKey.of(FlowSyncAssetKind.COVER, trackId, coverUri), "jpg")

    fun findCachedCoverFileByUri(coverUri: String?, trackId: String? = null): File? {
        val normUri = AssetKey.normalizeCoverUri(coverUri)
        if (normUri.isBlank()) return null
        if (!trackId.isNullOrBlank()) {
            val direct = diskFile(AssetKey.of(FlowSyncAssetKind.COVER, trackId, normUri), "jpg")
            if (direct.exists() && direct.length() > 0L) return direct
        }
        val keyMatch = synchronized(memoryCoverCache) {
            memoryCoverCache.keys.firstOrNull { it.kind == FlowSyncAssetKind.COVER && it.coverUri == normUri }
        }
        if (keyMatch != null) {
            val f = diskFile(keyMatch, "jpg")
            if (f.exists() && f.length() > 0L) return f
        }
        val anyTrackFile = diskFile(AssetKey(FlowSyncAssetKind.COVER, "cover", normUri), "jpg")
        if (anyTrackFile.exists() && anyTrackFile.length() > 0L) return anyTrackFile
        return null
    }

    suspend fun fetchCoverFromPeer(
        trackId: String,
        coverUri: String?,
        preferL2cap: Boolean,
        maxDimensionPx: Int = 320
    ): ByteArray? {
        val key = AssetKey.of(FlowSyncAssetKind.COVER, trackId, coverUri)
        getCachedCover(key)?.let { return it }
        val outcome = fetchAsset(key, maxDimensionPx = maxDimensionPx, preferL2cap = preferL2cap)
        return (outcome as? AssetFetchOutcome.Bytes)?.data
    }

    suspend fun fetchLyricsFromPeer(
        trackId: String,
        wantLrc: Boolean,
        preferL2cap: Boolean
    ): String? {
        val kind = if (wantLrc) FlowSyncAssetKind.LYRICS_LRC else FlowSyncAssetKind.LYRICS_PLAIN
        val key = AssetKey.of(kind, trackId, null)
        getCachedLyrics(key)?.let { return it }
        val outcome = fetchAsset(key, maxDimensionPx = null, preferL2cap = preferL2cap)
        return (outcome as? AssetFetchOutcome.Text)?.text
    }

    fun cancelStaleCoverRequests(exceptTrackId: String?) {
        val cleanKeep = exceptTrackId?.let { OfflineTrackID.clean(it) }
        val current = activeCoverKey
        if (current != null && (cleanKeep == null || current.trackId != cleanKeep)) {
            activeCoverJob?.cancel()
            inFlightDeferreds.remove(current)?.complete(AssetFetchOutcome.Failed("CANCELLED"))
            activeCoverKey = null
        }
    }

    private suspend fun fetchAsset(
        key: AssetKey,
        maxDimensionPx: Int?,
        preferL2cap: Boolean
    ): AssetFetchOutcome {
        val now = elapsedMsProvider()
        val nfExpiry = notFoundCache[key]
        if (nfExpiry != null) {
            if (nfExpiry > now) {
                return AssetFetchOutcome.Failed("NOT_FOUND_CACHED")
            }
            notFoundCache.remove(key)
        }

        inFlightDeferreds[key]?.let { existing ->
            return existing.await()
        }

        val deferred = CompletableDeferred<AssetFetchOutcome>()
        val prev = inFlightDeferreds.putIfAbsent(key, deferred)
        if (prev != null) {
            return prev.await()
        }

        val isCover = key.kind == FlowSyncAssetKind.COVER || key.kind == FlowSyncAssetKind.COVER_THUMB
        mutex.withLock {
            if (isCover) {
                if (activeCoverKey != null && activeCoverKey != key && activeCoverKey!!.trackId != key.trackId) {
                    activeCoverJob?.cancel()
                    inFlightDeferreds.remove(activeCoverKey)?.complete(AssetFetchOutcome.Failed("CANCELLED"))
                }
                activeCoverKey = key
            } else {
                if (activeLyricsKey != null && activeLyricsKey != key) {
                    activeLyricsJob?.cancel()
                    inFlightDeferreds.remove(activeLyricsKey)?.complete(AssetFetchOutcome.Failed("CANCELLED"))
                }
                activeLyricsKey = key
            }
        }

        val reqId = UUID.randomUUID().toString()
        val reqPayload = AssetRequestPayload(
            requestId = reqId,
            kind = key.kind,
            trackId = key.trackId,
            coverUri = key.coverUri.ifBlank { null },
            maxDimensionPx = maxDimensionPx,
            preferL2cap = preferL2cap
        )

        val job = scope.launch {
            val sender = requestSender
            if (sender == null) {
                deferred.complete(AssetFetchOutcome.Failed("NO_SENDER"))
                return@launch
            }
            val pendingDeferred = CompletableDeferred<AssetFetchOutcome>()
            pendingByRequestId[reqId] = PendingRequest(key, pendingDeferred)
            val sent = runCatching { sender(reqPayload) }.getOrDefault(false)
            if (!sent) {
                pendingByRequestId.remove(reqId)
                deferred.complete(AssetFetchOutcome.Failed("SEND_FAILED"))
                return@launch
            }
            val result = withTimeoutOrNull(15_000L) {
                pendingDeferred.await()
            } ?: AssetFetchOutcome.Failed("TIMEOUT")
            pendingByRequestId.remove(reqId)
            deferred.complete(result)
        }

        mutex.withLock {
            if (isCover) activeCoverJob = job else activeLyricsJob = job
        }

        return try {
            deferred.await()
        } finally {
            inFlightDeferreds.remove(key, deferred)
            pendingByRequestId.remove(reqId)
        }
    }

    // MARK: - Incoming Responses (GATT/LAN + L2CAP)

    fun handleIncomingAssetResponse(response: AssetResponsePayload) {
        if (!response.found) {
            val reason = response.errorReason ?: "NOT_FOUND"
            if (reason == "NOT_FOUND") {
                val key = AssetKey.of(response.kind, response.trackId, response.coverUri)
                notFoundCache[key] = elapsedMsProvider() + notFoundTtlMs
            }
            pendingByRequestId.remove(response.requestId)?.deferred?.complete(AssetFetchOutcome.Failed(reason))
            return
        }

        if (response.deliveredViaL2cap) {
            return
        }

        val text = response.textContent
        if (!text.isNullOrEmpty()) {
            val key = AssetKey.of(response.kind, response.trackId, response.coverUri)
            storeLyrics(key, text)
            pendingByRequestId.remove(response.requestId)?.deferred?.complete(AssetFetchOutcome.Text(text))
            return
        }

        val b64 = response.dataBase64
        if (!b64.isNullOrBlank()) {
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val key = AssetKey.of(response.kind, response.trackId, response.coverUri)
                val file = storeCover(key, bytes)
                pendingByRequestId.remove(response.requestId)?.deferred?.complete(AssetFetchOutcome.Bytes(bytes, file))
                return
            }
        }

        pendingByRequestId.remove(response.requestId)?.deferred?.complete(AssetFetchOutcome.Failed("EMPTY_PAYLOAD"))
    }

    fun handleIncomingL2capAsset(meta: L2capAssetMeta, data: ByteArray) {
        val key = AssetKey.of(meta.kind, meta.trackId, meta.coverUri)
        if (meta.kind == FlowSyncAssetKind.LYRICS_LRC || meta.kind == FlowSyncAssetKind.LYRICS_PLAIN) {
            val text = data.decodeToString()
            if (text.isEmpty()) {
                pendingByRequestId.remove(meta.requestId)?.deferred?.complete(AssetFetchOutcome.Failed("EMPTY_TEXT"))
                return
            }
            storeLyrics(key, text)
            pendingByRequestId.remove(meta.requestId)?.deferred?.complete(AssetFetchOutcome.Text(text))
        } else {
            if (data.isEmpty()) {
                pendingByRequestId.remove(meta.requestId)?.deferred?.complete(AssetFetchOutcome.Failed("EMPTY_DATA"))
                return
            }
            val file = storeCover(key, data)
            pendingByRequestId.remove(meta.requestId)?.deferred?.complete(AssetFetchOutcome.Bytes(data, file))
        }
    }

    fun handleIncomingL2capError(requestId: String, reason: String) {
        val pending = pendingByRequestId.remove(requestId)
        if (reason == "NOT_FOUND" && pending != null) {
            notFoundCache[pending.key] = elapsedMsProvider() + notFoundTtlMs
        }
        pending?.deferred?.complete(AssetFetchOutcome.Failed(reason))
    }

    // MARK: - Sender-Side Preparation

    enum class CoverTransferChannel {
        LAN,
        BLE_L2CAP,
        BLE_GATT
    }

    suspend fun prepareCoverForRequest(
        request: AssetRequestPayload,
        isBleWithoutL2cap: Boolean
    ): PreparedCover? = prepareCoverForRequest(
        request = request,
        channel = if (isBleWithoutL2cap) CoverTransferChannel.BLE_GATT else CoverTransferChannel.BLE_L2CAP
    )

    suspend fun prepareCoverForRequest(
        request: AssetRequestPayload,
        channel: CoverTransferChannel
    ): PreparedCover? = withContext(Dispatchers.IO) {
        val cleanId = OfflineTrackID.clean(request.trackId)
        val coverUri = request.coverUri?.takeIf { it.isNotBlank() }

        // 1. Offline cover file
        var rawBytes: ByteArray? = offlineStorageStore?.resolveCoverFile(cleanId)
            ?.takeIf { it.exists() }
            ?.let { runCatching { it.readBytes() }.getOrNull() }

        // 2. Peer cover cache
        if (rawBytes == null && coverUri != null) {
            rawBytes = getCachedCover(AssetKey.of(FlowSyncAssetKind.COVER, cleanId, coverUri))
        }

        // 3. Coil disk cache / Network (4s timeout)
        if (rawBytes == null && coverUri != null) {
            val coverSize = if (channel == CoverTransferChannel.LAN && request.kind != FlowSyncAssetKind.COVER_THUMB) {
                YMCoverSize.LARGE
            } else {
                YMCoverSize.ARTWORK
            }
            val url = YMCoverURLBuilder.buildUrl(coverUri, coverSize)
            if (url != null) {
                rawBytes = readFromCoilDiskCache(url) ?: fetchUrlWithTimeout(url, 4_000L)
            }
        }

        val source = rawBytes ?: return@withContext null

        if (channel == CoverTransferChannel.LAN && request.kind != FlowSyncAssetKind.COVER_THUMB) {
            if (source.size <= 512 * 1024) {
                return@withContext PreparedCover(source)
            }
            val lanJpeg = coverEncoder(
                source,
                maxOf(request.maxDimensionPx ?: 600, 600),
                92
            )
            return@withContext lanJpeg?.let { PreparedCover(it) }
        }

        val isBleWithoutL2cap = channel == CoverTransferChannel.BLE_GATT
        val maxDim: Int
        val maxBytes: Int
        val quality1: Int
        if (request.kind == FlowSyncAssetKind.COVER_THUMB) {
            maxDim = 96
            maxBytes = 6 * 1024
            quality1 = 65
        } else if (isBleWithoutL2cap) {
            maxDim = minOf(request.maxDimensionPx ?: 192, 192)
            maxBytes = 14 * 1024
            quality1 = 65
        } else {
            maxDim = minOf(request.maxDimensionPx ?: 320, 320)
            maxBytes = 48 * 1024
            quality1 = 78
        }

        val jpeg1 = coverEncoder(source, maxDim, quality1)
        if (jpeg1 != null && jpeg1.size <= maxBytes) {
            return@withContext PreparedCover(jpeg1)
        }

        val quality2 = if (isBleWithoutL2cap) 50 else 62
        val jpeg2 = coverEncoder(source, maxDim, quality2)
        if (jpeg2 != null && jpeg2.size <= maxBytes) {
            return@withContext PreparedCover(jpeg2)
        }

        val smallerDim = when {
            request.kind == FlowSyncAssetKind.COVER_THUMB -> 72
            isBleWithoutL2cap -> 160
            else -> 256
        }
        val jpeg3 = coverEncoder(source, smallerDim, quality2)
        if (jpeg3 != null && jpeg3.size <= maxBytes) {
            return@withContext PreparedCover(jpeg3)
        }
        null
    }

    suspend fun prepareLyricsForRequest(request: AssetRequestPayload): String? {
        val cleanId = OfflineTrackID.clean(request.trackId)
        val offline = offlineStorageStore?.loadLyrics(cleanId)
        return when (request.kind) {
            FlowSyncAssetKind.LYRICS_LRC -> {
                offline?.lrc?.takeIf { it.isNotBlank() }
                    ?: runCatching { networkClient?.fetchTrackLyricsRawLRC(cleanId, allowPeerFallback = false) }.getOrNull()
            }
            FlowSyncAssetKind.LYRICS_PLAIN -> {
                offline?.plain?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        val l = networkClient?.fetchTrackSupplement(cleanId, allowPeerFallback = false)?.lyrics
                        l?.fullLyrics?.takeIf { it.isNotBlank() } ?: l?.lyrics
                    }.getOrNull()
            }
            FlowSyncAssetKind.COVER, FlowSyncAssetKind.COVER_THUMB -> null
        }
    }

    private fun readFromCoilDiskCache(url: String): ByteArray? {
        val diskCache = flowImagePipeline?.imageLoader?.value?.diskCache ?: return null
        return runCatching {
            diskCache.openSnapshot(url)?.use { snap ->
                snap.data.toFile().readBytes()
            }
        }.getOrNull()
    }

    private suspend fun fetchUrlWithTimeout(url: String, timeoutMs: Long): ByteArray? {
        val client = okHttpClient ?: return null
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder().url(url).get().build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.bytes() else null
                    }
                }.getOrNull()
            }
        }
    }

    // MARK: - Bounded LRU Cache

    private fun diskFile(key: AssetKey, ext: String): File {
        val raw = "${key.kind.rawValue}_${key.trackId}_${key.coverUri}"
        val safe = raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(120)
        return File(cacheDir, "$safe.$ext")
    }

    private fun getCachedCover(key: AssetKey): ByteArray? {
        synchronized(memoryCoverCache) {
            memoryCoverCache[key]?.let { return it }
        }
        val file = diskFile(key, "jpg")
        if (file.exists()) {
            val bytes = runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (bytes != null) {
                file.setLastModified(System.currentTimeMillis())
                synchronized(memoryCoverCache) { memoryCoverCache[key] = bytes }
                return bytes
            }
        }
        return null
    }

    private fun getCachedLyrics(key: AssetKey): String? {
        synchronized(memoryLyricsCache) {
            memoryLyricsCache[key]?.let { return it }
        }
        val file = diskFile(key, "txt")
        if (file.exists()) {
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (text != null) {
                file.setLastModified(System.currentTimeMillis())
                synchronized(memoryLyricsCache) { memoryLyricsCache[key] = text }
                return text
            }
        }
        return null
    }

    private fun storeCover(key: AssetKey, bytes: ByteArray): File {
        synchronized(memoryCoverCache) {
            memoryCoverCache[key] = bytes
            while (memoryCoverCache.size > 150) {
                val eldest = memoryCoverCache.keys.firstOrNull() ?: break
                memoryCoverCache.remove(eldest)
            }
        }
        val file = diskFile(key, "jpg")
        runCatching {
            file.writeBytes(bytes)
            file.setLastModified(System.currentTimeMillis())
        }
        enforceDiskBudget()
        return file
    }

    private fun storeLyrics(key: AssetKey, text: String) {
        synchronized(memoryLyricsCache) {
            memoryLyricsCache[key] = text
            while (memoryLyricsCache.size > 50) {
                val eldest = memoryLyricsCache.keys.firstOrNull() ?: break
                memoryLyricsCache.remove(eldest)
            }
        }
        val file = diskFile(key, "txt")
        runCatching {
            file.writeText(text, Charsets.UTF_8)
            file.setLastModified(System.currentTimeMillis())
        }
        enforceDiskBudget()
    }

    private fun enforceDiskBudget() {
        val files = cacheDir.listFiles()?.toList().orEmpty()
        var total = files.sumOf { it.length() }
        if (total <= maxDiskBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= maxDiskBytes) break
            val len = f.length()
            if (f.delete()) {
                total -= len
            }
        }
    }

    companion object {
        fun encodeResizedJpeg(source: ByteArray, maxDimension: Int, quality: Int): ByteArray? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            val maxOrig = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxOrig / (sampleSize * 2) >= maxDimension) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(source, 0, source.size, decodeOpts) ?: return null

            val scaled = if (maxOf(decoded.width, decoded.height) > maxDimension) {
                val ratio = maxDimension.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val w = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val h = (decoded.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, w, h, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val out = ByteArrayOutputStream()
            val ok = scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), out)
            scaled.recycle()
            return if (ok) out.toByteArray() else null
        }
    }
}
