package com.flow.yandexmusic.audio.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import coil3.memory.MemoryCache
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Reusable bounded LRU + in-flight coalescing loader engine for artwork bitmaps.
 * Kept free of Android framework stubs so cache eviction, synchronous memory hits, and SHA-256
 * byte deduplication can be tested deterministically on the JVM.
 */
internal class ArtworkBitmapLoaderEngine<B : Any>(
    private val executor: ListeningExecutorService,
    private val isEntryValid: (B) -> Boolean,
    private val normalizeEntry: (B) -> B,
    private val syncMemoryLookup: (String) -> B?,
    private val asyncKeyLoader: (String) -> B,
    private val byteArrayDecoder: (ByteArray) -> B,
    maxUriEntries: Int = MAX_URI_CACHE_ENTRIES,
    maxBytesEntries: Int = MAX_BYTES_CACHE_ENTRIES
) {
    private val uriCache: MutableMap<String, B> = Collections.synchronizedMap(
        object : LinkedHashMap<String, B>(maxUriEntries + 4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, B>?): Boolean {
                return size > maxUriEntries
            }
        }
    )

    private val bytesCache: MutableMap<String, B> = Collections.synchronizedMap(
        object : LinkedHashMap<String, B>(maxBytesEntries + 4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, B>?): Boolean {
                return size > maxBytesEntries
            }
        }
    )

    private val inFlightKeyLoads = ConcurrentHashMap<String, ListenableFuture<B>>()

    fun loadByKey(key: String): ListenableFuture<B> {
        uriCache[key]?.takeIf(isEntryValid)?.let { cached ->
            return Futures.immediateFuture(cached)
        }

        syncMemoryLookup(key)?.takeIf(isEntryValid)?.let { syncHit ->
            val normalized = normalizeEntry(syncHit)
            uriCache[key] = normalized
            return Futures.immediateFuture(normalized)
        }

        inFlightKeyLoads[key]?.let { existing ->
            return existing
        }

        val future = SettableFuture.create<B>()
        val raced = inFlightKeyLoads.putIfAbsent(key, future)
        if (raced != null) {
            return raced
        }

        try {
            executor.execute {
                try {
                    val loaded = normalizeEntry(asyncKeyLoader(key))
                    uriCache[key] = loaded
                    future.set(loaded)
                } catch (t: Throwable) {
                    future.setException(t)
                } finally {
                    inFlightKeyLoads.remove(key, future)
                }
            }
        } catch (t: Throwable) {
            inFlightKeyLoads.remove(key, future)
            future.setException(t)
        }

        return future
    }

    fun peekCachedByKey(key: String?): B? {
        if (key.isNullOrBlank()) return null
        uriCache[key]?.takeIf(isEntryValid)?.let { return it }
        syncMemoryLookup(key)?.takeIf(isEntryValid)?.let { syncHit ->
            val normalized = normalizeEntry(syncHit)
            uriCache[key] = normalized
            return normalized
        }
        return null
    }

    fun cacheDecodedBytes(data: ByteArray, entry: B) {
        if (data.isEmpty() || !isEntryValid(entry)) return
        val key = byteArrayCacheKey(data)
        bytesCache[key] = normalizeEntry(entry)
    }

    fun preloadKey(key: String?) {
        if (key.isNullOrBlank()) return
        if (uriCache[key]?.let(isEntryValid) == true) return
        syncMemoryLookup(key)?.takeIf(isEntryValid)?.let { syncHit ->
            uriCache[key] = normalizeEntry(syncHit)
            return
        }
        loadByKey(key)
    }

    fun decodeBytes(data: ByteArray): ListenableFuture<B> {
        val key = byteArrayCacheKey(data)
        bytesCache[key]?.takeIf(isEntryValid)?.let { cached ->
            return Futures.immediateFuture(cached)
        }
        return executor.submit<B> {
            val decoded = normalizeEntry(byteArrayDecoder(data))
            bytesCache[key] = decoded
            decoded
        }
    }

    companion object {
        const val MAX_URI_CACHE_ENTRIES = 24
        const val MAX_BYTES_CACHE_ENTRIES = 8
        private const val HEX_CHARS = "0123456789abcdef"

        internal fun byteArrayCacheKey(data: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(data)
            val prefixHex = buildString(24) {
                for (i in 0 until minOf(12, digest.size)) {
                    val v = digest[i].toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
            return "${data.size}:$prefixHex"
        }
    }
}

/**
 * Media3 [BitmapLoader] backed by the app's Coil 3 [FlowImagePipeline], a bounded software-bitmap
 * LRU cache, and offline `file://` decoding.
 *
 * Synchronous cache hits resolve via [Futures.immediateFuture] so Media3 notification updates and
 * platform `MediaMetadataCompat` receive non-null artwork on the very first frame during track
 * switches, preventing async bitmap callbacks from being discarded by state/timeline updates.
 */
@UnstableApi
internal class FlowSessionBitmapLoader internal constructor(
    private val engine: ArtworkBitmapLoaderEngine<Bitmap>
) : BitmapLoader {

    internal data class LoadedArtwork(
        val bitmap: Bitmap,
        val jpegBytes: ByteArray
    )

    private val artworkBytesCache: MutableMap<String, LoadedArtwork> = Collections.synchronizedMap(
        object : LinkedHashMap<String, LoadedArtwork>(ArtworkBitmapLoaderEngine.MAX_URI_CACHE_ENTRIES + 4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LoadedArtwork>?): Boolean {
                return size > ArtworkBitmapLoaderEngine.MAX_URI_CACHE_ENTRIES
            }
        }
    )

    private var activePipeline: FlowImagePipeline? = null
    private var activeContext: Context? = null
    private var activeExecutor: ListeningExecutorService? = null

    constructor(
        context: Context,
        imagePipeline: FlowImagePipeline,
        executor: ListeningExecutorService
    ) : this(
        engine = ArtworkBitmapLoaderEngine(
            executor = executor,
            isEntryValid = { !it.isRecycled },
            normalizeEntry = ::ensureSoftwareBitmap,
            syncMemoryLookup = { uriKey -> lookupCoilMemoryCache(imagePipeline, uriKey) },
            asyncKeyLoader = { uriKey ->
                loadUriSync(context.applicationContext, imagePipeline, Uri.parse(uriKey))
            },
            byteArrayDecoder = { data ->
                decodeSoftwareBitmapFromBytes(data, MAX_ARTWORK_DIM_PX)
            }
        )
    ) {
        activePipeline = imagePipeline
        activeContext = context.applicationContext
        activeExecutor = executor
    }

    override fun supportsMimeType(mimeType: String): Boolean {
        return Util.isBitmapFactorySupportedMimeType(mimeType)
    }

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        return engine.decodeBytes(data)
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        return engine.loadByKey(uri.toString())
    }

    fun cacheDecodedBytes(jpegBytes: ByteArray, bitmap: Bitmap) {
        engine.cacheDecodedBytes(jpegBytes, bitmap)
    }

    fun peekCachedArtwork(uri: Uri?): LoadedArtwork? {
        val key = uri?.toString() ?: return null
        artworkBytesCache[key]?.takeIf { !it.bitmap.isRecycled }?.let { cached ->
            engine.cacheDecodedBytes(cached.jpegBytes, cached.bitmap)
            return cached
        }
        return null
    }

    fun loadArtworkWithBytes(uri: Uri): ListenableFuture<LoadedArtwork> {
        val key = uri.toString()
        peekCachedArtwork(uri)?.let { cached ->
            return Futures.immediateFuture(cached)
        }
        val exec = activeExecutor
        val future = SettableFuture.create<LoadedArtwork>()
        if (exec == null) {
            future.setException(IOException("Bitmap executor is not initialized"))
            return future
        }
        val bitmapFuture = loadBitmap(uri)
        bitmapFuture.addListener({
            try {
                val bitmap = ensureSoftwareBitmap(bitmapFuture.get())
                val jpeg = encodeBitmapToJpegBytes(bitmap)
                    ?: throw IOException("Failed to encode artwork to JPEG for $uri")
                val loaded = LoadedArtwork(bitmap = bitmap, jpegBytes = jpeg)
                artworkBytesCache[key] = loaded
                engine.cacheDecodedBytes(jpeg, bitmap)
                future.set(loaded)
            } catch (t: Throwable) {
                future.setException(t)
            }
        }, exec)
        return future
    }

    fun preload(uri: Uri?) {
        engine.preloadKey(uri?.toString())
    }

    internal companion object {
        const val MAX_ARTWORK_DIM_PX = 600

        private fun lookupCoilMemoryCache(imagePipeline: FlowImagePipeline, uriKey: String): Bitmap? {
            val memoryCache = imagePipeline.imageLoader.value.memoryCache ?: return null
            val direct = memoryCache[MemoryCache.Key(uriKey)]?.image?.toBitmap()
            if (direct != null && !direct.isRecycled) {
                return ensureSoftwareBitmap(direct)
            }
            val exactKey = memoryCache.keys.firstOrNull { it.key == uriKey }
            if (exactKey != null) {
                val candidate = memoryCache[exactKey]?.image?.toBitmap()
                if (candidate != null && !candidate.isRecycled) {
                    return ensureSoftwareBitmap(candidate)
                }
            }
            val variantKey = selectPreferredVariantKey(memoryCache.keys.map { it.key }, uriKey)
                ?: return null
            val matchedKey = memoryCache.keys.firstOrNull { it.key == variantKey } ?: return null
            val variantBitmap = memoryCache[matchedKey]?.image?.toBitmap() ?: return null
            return if (!variantBitmap.isRecycled) ensureSoftwareBitmap(variantBitmap) else null
        }

        internal fun selectPreferredVariantKey(cachedKeys: Iterable<String>, requestedUriKey: String): String? {
            if (!requestedUriKey.contains("avatars.", ignoreCase = true)) return null
            val prefix = requestedUriKey.substringBeforeLast('/', missingDelimiterValue = "")
            if (prefix.isBlank()) return null
            val preferredOrder = listOf("$prefix/400x400", "$prefix/300x300", "$prefix/200x200")
            val cachedSet = cachedKeys as? Set<String> ?: cachedKeys.toSet()
            return preferredOrder.firstOrNull { it in cachedSet }
        }

        private fun loadUriSync(
            context: Context,
            imagePipeline: FlowImagePipeline,
            uri: Uri
        ): Bitmap {
            if (uri.scheme == "file") {
                val path = uri.path ?: throw IOException("Missing file path for artwork URI")
                val file = File(path)
                if (!file.exists() || file.length() == 0L) {
                    throw IOException("Offline artwork file not found: $path")
                }
                return decodeSoftwareBitmapFromBytes(file.readBytes(), MAX_ARTWORK_DIM_PX)
            }

            val request = ImageRequest.Builder(context)
                .data(uri.toString())
                .size(MAX_ARTWORK_DIM_PX)
                .allowHardware(false)
                .build()
            val result = runBlocking {
                imagePipeline.imageLoader.value.execute(request)
            }
            return when (result) {
                is SuccessResult -> ensureSoftwareBitmap(result.image.toBitmap())
                is ErrorResult -> throw IOException(
                    "Coil failed loading session artwork for $uri",
                    result.throwable
                )
            }
        }

        internal fun ensureSoftwareBitmap(bitmap: Bitmap): Bitmap {
            if (bitmap.config == Bitmap.Config.HARDWARE) {
                return bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
            }
            return bitmap
        }

        internal fun decodeSoftwareBitmapFromBytes(data: ByteArray, maxDimPx: Int): Bitmap {
            if (data.isEmpty()) {
                throw IOException("Artwork byte array is empty")
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val maxSrc = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            if (maxSrc > maxDimPx && maxDimPx > 0) {
                while ((maxSrc / (sampleSize * 2)) >= maxDimPx) {
                    sampleSize *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            return BitmapFactory.decodeByteArray(data, 0, data.size, decodeOpts)
                ?: throw IOException("Failed to decode artwork bytes (${data.size} B)")
        }

        internal fun encodeBitmapToJpegBytes(bitmap: Bitmap, quality: Int = 90): ByteArray? {
            if (bitmap.isRecycled) return null
            val sw = ensureSoftwareBitmap(bitmap)
            val out = ByteArrayOutputStream()
            return if (sw.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                out.toByteArray()
            } else {
                null
            }
        }
    }
}
