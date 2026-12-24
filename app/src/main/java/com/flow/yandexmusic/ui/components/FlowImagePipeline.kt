package com.flow.yandexmusic.ui.components

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.crossfade
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.offline.OfflineStorageStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

val LocalFlowImageLoader = staticCompositionLocalOf<ImageLoader?> { null }
val LocalFlowImagePipeline = staticCompositionLocalOf<FlowImagePipeline?> { null }
val LocalOfflineStorageStore = staticCompositionLocalOf<OfflineStorageStore?> { null }

/**
 * Shared Coil 3 pipeline sharing the app-wide OkHttpClient, bounded disk cache (40 MB),
 * and user-configurable MemoryCache (16 / 32 / 48 / 64 MB, default 32 MB).
 */
@Singleton
class FlowImagePipeline @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val settingsDataStore: SettingsDataStore,
    val offlineStorageStore: OfflineStorageStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var activeLimitMb: Int = 32
    private val _imageLoader = MutableStateFlow(buildLoader(32))
    val imageLoader: StateFlow<ImageLoader> = _imageLoader.asStateFlow()

    @Volatile
    var peerCoverFallback: (suspend (coverUrl: String) -> File?)? = null

    @Volatile
    var peerCoverFileResolver: ((coverUri: String?, offlineTrackId: String?) -> File?)? = null

    private val _peerCoverRevision = MutableStateFlow(0)
    val peerCoverRevision: StateFlow<Int> = _peerCoverRevision.asStateFlow()

    fun notifyPeerCoverUpdated() {
        _peerCoverRevision.value += 1
    }

    init {
        scope.launch {
            settingsDataStore.settingsFlow.collect { settings ->
                if (settings.imageMemoryCacheMB != activeLimitMb) {
                    rebuild(settings.imageMemoryCacheMB)
                }
            }
        }
    }

    fun clearAllImageCaches() {
        _imageLoader.value.memoryCache?.clear()
        runCatching { _imageLoader.value.diskCache?.clear() }
    }

    private fun rebuild(limitMb: Int) {
        val old = _imageLoader.value
        old.memoryCache?.clear()
        activeLimitMb = limitMb
        _imageLoader.value = buildLoader(limitMb)
    }

    private fun buildLoader(limitMb: Int): ImageLoader {
        val cacheDir = File(context.cacheDir, "ym_coil_images")
        return ImageLoader.Builder(context)
            .components {
                add(PeerCoverFallbackInterceptor())
                add(OkHttpNetworkFetcherFactory(callFactory = { okHttpClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(limitMb.toLong() * 1024L * 1024L)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.toOkioPath())
                    .maxSizeBytes(40L * 1024L * 1024L)
                    .build()
            }
            .build()
    }

    private inner class PeerCoverFallbackInterceptor : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val result = chain.proceed()
            if (result !is ErrorResult) return result
            val url = chain.request.data as? String ?: return result
            if (!url.contains("avatars.yandex.net", ignoreCase = true) &&
                !url.contains("avatars.mds.yandex.net", ignoreCase = true)
            ) {
                return result
            }
            val cachedBleFile = peerCoverFileResolver?.invoke(url, null)
            if (cachedBleFile != null && cachedBleFile.exists() && cachedBleFile.length() > 0L) {
                return chain.withRequest(
                    chain.request.newBuilder()
                        .data(cachedBleFile)
                        .build()
                ).proceed()
            }
            val fallback = peerCoverFallback ?: return result
            val localFile = runCatching { fallback(url) }.getOrNull() ?: return result
            if (!localFile.exists() || localFile.length() == 0L) return result
            notifyPeerCoverUpdated()
            return chain.withRequest(
                chain.request.newBuilder()
                    .data(localFile)
                    .build()
            ).proceed()
        }
    }
}
