package com.flow.yandexmusic.data.network

import android.util.Xml
import com.flow.yandexmusic.domain.crypto.YMAudioURLSigner
import com.flow.yandexmusic.domain.model.OfflineLyricsEnvelope
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMAccountStatus
import com.flow.yandexmusic.domain.model.YMAlbumWithTracks
import com.flow.yandexmusic.domain.model.YMArtistBriefInfo
import com.flow.yandexmusic.domain.model.YMAudioCodecPreference
import com.flow.yandexmusic.domain.model.YMAudioQualityPreset
import com.flow.yandexmusic.domain.model.YMChartItem
import com.flow.yandexmusic.domain.model.YMDownloadInfo
import com.flow.yandexmusic.domain.model.YMFileInfoPayload
import com.flow.yandexmusic.domain.model.YMFullSearchResult
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMLikesLibraryResponse
import com.flow.yandexmusic.domain.model.YMLyrics
import com.flow.yandexmusic.domain.model.YMLyricsDownloadResponse
import com.flow.yandexmusic.domain.model.YMPlaylist
import com.flow.yandexmusic.domain.model.YMResolvedAudioStream
import com.flow.yandexmusic.domain.model.YMResponse
import com.flow.yandexmusic.domain.model.YMSearchResponse
import com.flow.yandexmusic.domain.model.YMStreamData
import com.flow.yandexmusic.domain.model.YMSyncedLyrics
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMTrackCreditItem
import com.flow.yandexmusic.domain.model.YMTrackSupplement
import com.flow.yandexmusic.domain.model.rfc3986Encode
import com.flow.yandexmusic.domain.model.selectBestAudioDownloadInfo
import com.flow.yandexmusic.domain.model.selectDownloadInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xml.sax.InputSource
import java.io.StringReader
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import javax.xml.parsers.DocumentBuilderFactory

interface OfflineLyricsLookup {
    suspend fun loadLyrics(cleanTrackId: String): OfflineLyricsEnvelope?
}

@Singleton
class TokenHolder @Inject constructor() {
    private val tokenRef = AtomicReference<String?>(null)

    fun get(): String? = tokenRef.get()

    fun set(token: String?) {
        tokenRef.set(token?.takeIf { it.isNotBlank() })
    }
}

class YandexApiHeadersInterceptor(
    private val trustedHost: String,
    private val tokenHolder: TokenHolder
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val url = original.url
        val isTrusted = isTrustedApiHost(url)

        val builder = original.newBuilder()
        if (original.header("Accept") == null) {
            builder.header("Accept", "application/json")
        }
        if (original.header("Accept-Language") == null) {
            builder.header("Accept-Language", YMNetworkClient.ACCEPT_LANGUAGE)
        }

        if (isTrusted) {
            if (original.header("User-Agent") == null) {
                builder.header("User-Agent", YMNetworkClient.USER_AGENT)
            }
            if (original.header("X-Yandex-Music-Client") == null) {
                builder.header("X-Yandex-Music-Client", YMNetworkClient.CLIENT_HEADER)
            }
            val token = tokenHolder.get()
            if (!token.isNullOrEmpty() && original.header("Authorization") == null) {
                builder.header("Authorization", "OAuth $token")
            }
        }

        return chain.proceed(builder.build())
    }

    private fun isTrustedApiHost(url: HttpUrl): Boolean {
        val host = url.host.lowercase()
        val targetHost = trustedHost.lowercase()
        if (host != targetHost) return false
        return url.scheme.equals("https", ignoreCase = true) ||
            host == "localhost" ||
            host == "127.0.0.1"
    }
}

@Singleton
class YMNetworkClient(
    private val okHttpClient: OkHttpClient,
    private val api: YandexMusicApi,
    private val tokenHolder: TokenHolder,
    @PublishedApi internal val json: Json = YMJson,
    baseUrlString: String = DEFAULT_BASE_URL
) {
    @Inject
    constructor(
        okHttpClient: OkHttpClient,
        api: YandexMusicApi,
        tokenHolder: TokenHolder,
        json: Json
    ) : this(
        okHttpClient = okHttpClient,
        api = api,
        tokenHolder = tokenHolder,
        json = json,
        baseUrlString = DEFAULT_BASE_URL
    )
    val baseUrl: HttpUrl = baseUrlString.trimEnd('/').let {
        "$it/".toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid base URL: $baseUrlString")
    }

    @Volatile
    var offlineLyricsLookup: OfflineLyricsLookup? = null

    private data class CachedStreamInfos(
        val timestampMs: Long,
        val infos: List<YMDownloadInfo>
    )

    private val streamCacheMutex = Mutex()
    private val streamInfosCache = LinkedHashMap<String, CachedStreamInfos>(32, 0.75f, true)

    private val lyricsCacheMutex = Mutex()
    private val lyricsLrcCache = LinkedHashMap<String, YMSyncedLyrics>(16, 0.75f, true)

    @Volatile
    var peerLyricsFallback: (suspend (cleanTrackId: String, wantLrc: Boolean) -> String?)? = null

    fun setTokenImmediate(newToken: String?) {
        tokenHolder.set(newToken)
    }

    suspend fun setToken(newToken: String?) {
        tokenHolder.set(newToken)
        if (newToken.isNullOrBlank()) {
            streamCacheMutex.withLock { streamInfosCache.clear() }
        }
    }

    fun currentToken(): String? = tokenHolder.get()

    suspend fun clearCache() {
        withContext(Dispatchers.IO) {
            runCatching { okHttpClient.cache?.evictAll() }
        }
        streamCacheMutex.withLock { streamInfosCache.clear() }
        lyricsCacheMutex.withLock { lyricsLrcCache.clear() }
    }

    // MARK: - Generic Request Pipeline

    suspend inline fun <reified T> request(
        endpoint: String,
        method: String = "GET",
        queryParams: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        noCache: Boolean = false
    ): T {
        return requestWithSerializer(
            serializer = json.serializersModule.serializer<T>(),
            endpoint = endpoint,
            method = method,
            queryParams = queryParams,
            body = body,
            headers = headers,
            noCache = noCache
        )
    }

    suspend fun <T> requestWithSerializer(
        serializer: KSerializer<T>,
        endpoint: String,
        method: String = "GET",
        queryParams: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        noCache: Boolean = false
    ): T {
        val (data, _) = performRawRequest(
            endpoint = endpoint,
            method = method,
            queryParams = queryParams,
            body = body,
            headers = headers,
            noCache = noCache
        )
        val rawText = data.toString(Charsets.UTF_8)
        val envelopeSerializer = YMResponse.serializer(serializer)
        val envelope = runCatching { json.decodeFromString(envelopeSerializer, rawText) }.getOrNull()
        if (envelope != null) {
            return envelope.unwrap()
        }
        return try {
            json.decodeFromString(serializer, rawText)
        } catch (e: Exception) {
            throw YMAPIException.DecodingError(e.message ?: e::class.java.simpleName)
        }
    }

    suspend fun performRawRequest(
        endpoint: String,
        method: String = "GET",
        queryParams: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        noCache: Boolean = false
    ): Pair<ByteArray, Int> = withContext(Dispatchers.IO) {
        val rawUrl = if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            endpoint
        } else {
            val cleanBase = baseUrl.toString().trimEnd('/')
            val cleanPath = if (endpoint.startsWith("/")) endpoint else "/$endpoint"
            cleanBase + cleanPath
        }

        val parsedBase = rawUrl.toHttpUrlOrNull() ?: throw YMAPIException.InvalidUrl(rawUrl)
        val finalUrl = if (queryParams.isNotEmpty()) {
            val existingEncoded = parsedBase.encodedQuery
            val extraEncoded = queryParams.joinToString("&") { (k, v) ->
                "${rfc3986Encode(k)}=${rfc3986Encode(v)}"
            }
            val combinedQuery = when {
                existingEncoded.isNullOrEmpty() -> extraEncoded
                else -> "$existingEncoded&$extraEncoded"
            }
            val urlWithQuery = parsedBase.newBuilder().encodedQuery(combinedQuery).build()
            urlWithQuery
        } else {
            parsedBase
        }

        val requestBuilder = Request.Builder().url(finalUrl)
        if (noCache) {
            requestBuilder.cacheControl(CacheControl.FORCE_NETWORK)
        }

        val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            ?: "application/json"

        val requestBody = when {
            body != null -> body.toRequestBody(contentType.toMediaType())
            method.equals("POST", ignoreCase = true) ||
                method.equals("PUT", ignoreCase = true) ||
                method.equals("PATCH", ignoreCase = true) -> ByteArray(0).toRequestBody(contentType.toMediaType())
            else -> null
        }

        requestBuilder.method(method.uppercase(), requestBody)
        headers.forEach { (k, v) -> requestBuilder.header(k, v) }

        val response = okHttpClient.newCall(requestBuilder.build()).execute()
        response.use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (resp.code == 401) {
                throw YMAPIException.Unauthorized
            }
            if (resp.code !in 200..299) {
                throw YMAPIException.HttpError(resp.code, bytes.toString(Charsets.UTF_8).take(1024))
            }
            bytes to resp.code
        }
    }

    // MARK: - Account Status

    suspend fun getAccountStatus(): YMAccountStatus {
        return request(endpoint = "/account/status", noCache = true)
    }

    // MARK: - Audio Stream Extraction

    suspend fun getDownloadInfo(trackId: String): List<YMDownloadInfo> {
        val cleanId = OfflineTrackID.clean(trackId)
        return request(endpoint = "/tracks/${escapePath(cleanId)}/download-info")
    }

    suspend fun fetchStreamData(downloadInfoUrl: String): YMStreamData {
        val parsed = downloadInfoUrl.toHttpUrlOrNull() ?: throw YMAPIException.InvalidUrl(downloadInfoUrl)
        val hasFormat = parsed.queryParameterNames.contains("format")
        val targetUrl = if (hasFormat) {
            parsed.toString()
        } else {
            parsed.newBuilder().addQueryParameter("format", "json").build().toString()
        }

        val (data, _) = performRawRequest(endpoint = targetUrl)
        val text = data.toString(Charsets.UTF_8)

        runCatching { json.decodeFromString<YMStreamData>(text) }.getOrNull()?.let { return it }
        runCatching {
            val env = json.decodeFromString(YMResponse.serializer(YMStreamData.serializer()), text)
            env.result
        }.getOrNull()?.let { return it }

        parseStorageXml(text)?.let { return it }
        throw YMAPIException.DecodingError("Unable to decode YMStreamData from storage endpoint")
    }

    internal fun parseStorageXml(xmlText: String): YMStreamData? {
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xmlText)))
            fun tagValue(tagName: String): String? =
                doc.getElementsByTagName(tagName)?.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

            val host = tagValue("host") ?: return null
            val path = tagValue("path") ?: return null
            val ts = tagValue("ts") ?: return null
            val s = tagValue("s") ?: return null
            val region = tagValue("region")?.toIntOrNull()
            YMStreamData(host = host, path = path, ts = ts, s = s, region = region)
        } catch (_: Exception) {
            null
        }
    }

    private data class FileInfoAttemptResult(
        val info: YMDownloadInfo?,
        val isUnauthorized: Boolean,
        val error: Throwable? = null
    )

    private fun isRecoverableNetworkOrServerError(error: Throwable?): Boolean {
        if (error == null) return false
        if (error is java.io.IOException || error.cause is java.io.IOException) return true
        if (error is YMAPIException.HttpError) {
            return error.statusCode == 429 || error.statusCode >= 500
        }
        return false
    }

    private fun pickMoreRelevantError(a: Throwable?, b: Throwable?): Throwable? {
        if (a == null) return b
        if (b == null) return a
        if (a is YMAPIException.Unauthorized) return a
        if (b is YMAPIException.Unauthorized) return b
        if (isRecoverableNetworkOrServerError(a)) return a
        if (isRecoverableNetworkOrServerError(b)) return b
        return b
    }

    private suspend fun fetchFileInfoStream(
        trackId: String,
        quality: String = "lossless",
        codecs: String,
        expectedBitrateHint: Int? = null,
        useDesktopClient: Boolean
    ): FileInfoAttemptResult {
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val cleanTrackId = OfflineTrackID.clean(trackId)
        val secretKey = if (useDesktopClient) {
            YMAudioURLSigner.DESKTOP_FILE_INFO_SECRET_KEY
        } else {
            YMAudioURLSigner.FILE_INFO_SECRET_KEY
        }
        val sign = YMAudioURLSigner.computeFileInfoSign(
            ts = ts,
            trackId = cleanTrackId,
            quality = quality,
            codecs = codecs,
            transports = "raw",
            secretKey = secretKey
        )

        val queryParams = listOf(
            "ts" to ts,
            "trackId" to cleanTrackId,
            "quality" to quality,
            "codecs" to codecs,
            "transports" to "raw",
            "sign" to sign
        )
        val headers = if (useDesktopClient) {
            mapOf("X-Yandex-Music-Client" to YMAudioURLSigner.DESKTOP_CLIENT_HEADER)
        } else {
            emptyMap()
        }

        return try {
            val (data, statusCode) = performRawRequest(
                endpoint = "/get-file-info",
                queryParams = queryParams,
                headers = headers,
                noCache = true
            )
            if (statusCode !in 200..299) {
                return FileInfoAttemptResult(
                    info = null,
                    isUnauthorized = false,
                    error = YMAPIException.HttpError(statusCode, "")
                )
            }
            val text = data.toString(Charsets.UTF_8)
            val payload: YMFileInfoPayload? = runCatching {
                json.decodeFromString(YMResponse.serializer(YMFileInfoPayload.serializer()), text).result
            }.getOrNull() ?: runCatching {
                json.decodeFromString<YMFileInfoPayload>(text)
            }.getOrNull()

            if (payload == null || payload.downloadInfo?.isEncrypted == true) {
                return FileInfoAttemptResult(null, false)
            }

            val directUrl = payload.downloadInfo?.effectiveUrlString
                ?: payload.url
                ?: payload.urls?.firstOrNull()
            if (directUrl.isNullOrBlank() || directUrl.toHttpUrlOrNull() == null) {
                return FileInfoAttemptResult(null, false)
            }

            val returnedCodec = (payload.downloadInfo?.codec ?: payload.codec ?: "mp3").lowercase()
            val returnedQuality = (payload.downloadInfo?.quality ?: payload.quality ?: quality).lowercase()
            val isFlacOrAlac = returnedCodec.contains("flac") || returnedCodec.contains("alac")
            val rawBitrate = payload.downloadInfo?.bitrate ?: payload.bitrate
            val resolvedBitrate = when {
                rawBitrate != null && rawBitrate > 0 -> rawBitrate
                expectedBitrateHint != null -> expectedBitrateHint
                isFlacOrAlac -> 1000
                else -> when (returnedQuality) {
                    "lossless", "hq", "high" -> if (returnedCodec.contains("mp3")) 320 else 256
                    "lq", "low" -> 64
                    else -> 192
                }
            }
            val isLossless = isFlacOrAlac || resolvedBitrate > 500
            FileInfoAttemptResult(
                info = YMDownloadInfo(
                    codec = returnedCodec,
                    bitrateInKbps = resolvedBitrate,
                    downloadInfoUrl = directUrl,
                    direct = true,
                    lossless = isLossless
                ),
                isUnauthorized = false,
                error = null
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: YMAPIException.Unauthorized) {
            FileInfoAttemptResult(null, isUnauthorized = true, error = YMAPIException.Unauthorized)
        } catch (e: Exception) {
            FileInfoAttemptResult(null, isUnauthorized = false, error = e)
        }
    }

    private suspend fun fetchFileInfoStreamWithFallback(
        trackId: String,
        quality: String = "lossless",
        codecs: String,
        expectedBitrateHint: Int? = null
    ): FileInfoAttemptResult {
        val desktop = fetchFileInfoStream(
            trackId = trackId,
            quality = quality,
            codecs = codecs,
            expectedBitrateHint = expectedBitrateHint,
            useDesktopClient = true
        )
        if (desktop.info != null) return desktop
        if (desktop.isUnauthorized) return desktop
        val mobile = fetchFileInfoStream(
            trackId = trackId,
            quality = quality,
            codecs = codecs,
            expectedBitrateHint = expectedBitrateHint,
            useDesktopClient = false
        )
        if (mobile.info != null) return mobile
        return FileInfoAttemptResult(
            info = null,
            isUnauthorized = mobile.isUnauthorized || desktop.isUnauthorized,
            error = pickMoreRelevantError(desktop.error, mobile.error)
        )
    }

    suspend fun resolveAudioStream(
        trackId: String,
        preset: YMAudioQualityPreset = YMAudioQualityPreset.HIGH_320,
        codecPreference: YMAudioCodecPreference = YMAudioCodecPreference.ANY,
        specificInfo: YMDownloadInfo? = null,
        forceRefresh: Boolean = false
    ): YMResolvedAudioStream {
        return resolveAudioStreamInternal(
            trackId = trackId,
            preset = preset,
            codecPreference = codecPreference,
            specificInfo = specificInfo,
            forceRefresh = forceRefresh,
            internalRetryDone = false
        )
    }

    private suspend fun resolveAudioStreamInternal(
        trackId: String,
        preset: YMAudioQualityPreset,
        codecPreference: YMAudioCodecPreference,
        specificInfo: YMDownloadInfo?,
        forceRefresh: Boolean,
        internalRetryDone: Boolean
    ): YMResolvedAudioStream {
        val cleanTrackId = OfflineTrackID.clean(trackId)
        if (forceRefresh) {
            streamCacheMutex.withLock { streamInfosCache.remove(cleanTrackId) }
        }

        val cachedInfos = if (!forceRefresh) {
            streamCacheMutex.withLock {
                val entry = streamInfosCache[cleanTrackId]
                val now = System.currentTimeMillis()
                if (entry != null && (now - entry.timestampMs) < STREAM_CACHE_TTL_MS && entry.infos.isNotEmpty()) {
                    entry.infos
                } else {
                    null
                }
            }
        } else {
            null
        }

        var lastRelevantError: Throwable? = null
        val allOptions: List<YMDownloadInfo> = if (cachedInfos != null) {
            cachedInfos
        } else {
            val gathered = coroutineScope {
                val catalogDeferred = async {
                    try {
                        val rawCatalog = getDownloadInfo(cleanTrackId)
                        rawCatalog.filter { !it.codec.lowercase().contains("flac") } to null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        emptyList<YMDownloadInfo>() to t
                    }
                }
                val flacDeferred = async {
                    fetchFileInfoStreamWithFallback(
                        trackId = cleanTrackId,
                        quality = "lossless",
                        codecs = "flac,flac-mp4",
                        expectedBitrateHint = 1000
                    )
                }

                val catalogResult = catalogDeferred.await()
                val flacResult = flacDeferred.await()
                val catalogError = catalogResult.second
                lastRelevantError = pickMoreRelevantError(catalogError, flacResult.error)

                val candidates = ArrayList<YMDownloadInfo>(8)
                flacResult.info?.let(candidates::add)
                candidates.addAll(catalogResult.first)

                val fallbackSpecs = determineFallbackFileInfoSpecs(
                    candidates = candidates,
                    catalogError = catalogError,
                    preset = preset,
                    codecPreference = codecPreference,
                    specificInfo = specificInfo
                )
                if (fallbackSpecs.isNotEmpty()) {
                    val extraResults = fallbackSpecs.map { (codecs, hint) ->
                        async {
                            fetchFileInfoStreamWithFallback(
                                trackId = cleanTrackId,
                                quality = "lossless",
                                codecs = codecs,
                                expectedBitrateHint = hint
                            )
                        }
                    }.map { it.await() }
                    for (res in extraResults) {
                        res.info?.let(candidates::add)
                        lastRelevantError = pickMoreRelevantError(lastRelevantError, res.error)
                    }
                }
                candidates
            }

            val dedupMap = LinkedHashMap<String, YMDownloadInfo>()
            val uniqueUrls = HashSet<String>()
            for (stream in gathered) {
                if (stream.isDirectCdnStream && !uniqueUrls.add(stream.downloadInfoUrl)) {
                    continue
                }
                val key = "${stream.codec.lowercase()}_${stream.bitrateInKbps}"
                val existing = dedupMap[key]
                if (existing == null || (!existing.isDirectCdnStream && stream.isDirectCdnStream)) {
                    dedupMap[key] = stream
                }
            }

            val sortedOptions = dedupMap.values.sortedWith(Comparator { a, b ->
                if (a.isLossless != b.isLossless) {
                    b.isLossless.compareTo(a.isLossless)
                } else if (a.bitrateInKbps != b.bitrateInKbps) {
                    b.bitrateInKbps.compareTo(a.bitrateInKbps)
                } else {
                    val aMp3 = a.codec.lowercase().contains("mp3")
                    val bMp3 = b.codec.lowercase().contains("mp3")
                    bMp3.compareTo(aMp3)
                }
            })

            if (sortedOptions.isNotEmpty()) {
                streamCacheMutex.withLock {
                    if (streamInfosCache.size > 100) {
                        val now = System.currentTimeMillis()
                        val iterator = streamInfosCache.entries.iterator()
                        while (iterator.hasNext()) {
                            if (now - iterator.next().value.timestampMs >= STREAM_CACHE_TTL_MS) {
                                iterator.remove()
                            }
                        }
                        if (streamInfosCache.size > 100) {
                            streamInfosCache.clear()
                        }
                    }
                    streamInfosCache[cleanTrackId] = CachedStreamInfos(System.currentTimeMillis(), sortedOptions)
                }
            }
            sortedOptions
        }

        val selected: YMDownloadInfo = when {
            specificInfo != null -> {
                allOptions.firstOrNull { it.matchesVariant(specificInfo) }
                    ?: if (specificInfo.isDirectCdnStream && !forceRefresh) {
                        return resolveAudioStreamInternal(
                            trackId = trackId,
                            preset = preset,
                            codecPreference = codecPreference,
                            specificInfo = specificInfo,
                            forceRefresh = true,
                            internalRetryDone = internalRetryDone
                        )
                    } else {
                        specificInfo
                    }
            }
            else -> allOptions.selectDownloadInfo(preset = preset, codecPreference = codecPreference)
                ?: allOptions.selectBestAudioDownloadInfo()
                ?: run {
                    val err = lastRelevantError
                    if (err is YMAPIException.Unauthorized) {
                        throw YMAPIException.Unauthorized
                    }
                    if (forceRefresh && !internalRetryDone && isRecoverableNetworkOrServerError(err)) {
                        delay(400L)
                        return resolveAudioStreamInternal(
                            trackId = trackId,
                            preset = preset,
                            codecPreference = codecPreference,
                            specificInfo = specificInfo,
                            forceRefresh = true,
                            internalRetryDone = true
                        )
                    }
                    if (isRecoverableNetworkOrServerError(err) && err != null) {
                        throw err
                    }
                    throw YMAPIException.DecodingError("No suitable audio stream found for track $trackId")
                }
        }

        val finalUrl = if (selected.isDirectCdnStream) {
            selected.downloadInfoUrl
        } else {
            val streamData = fetchStreamData(selected.downloadInfoUrl)
            YMAudioURLSigner.signStream(streamData)
                ?: throw YMAPIException.DecodingError("Failed to compute signed stream URL")
        }

        return YMResolvedAudioStream(
            url = finalUrl,
            downloadInfo = selected,
            allAvailableInfos = allOptions
        )
    }

    private fun determineFallbackFileInfoSpecs(
        candidates: List<YMDownloadInfo>,
        catalogError: Throwable?,
        preset: YMAudioQualityPreset,
        codecPreference: YMAudioCodecPreference,
        specificInfo: YMDownloadInfo?
    ): List<Pair<String, Int>> {
        val specs = LinkedHashMap<String, Int>()

        if (specificInfo != null) {
            val hasDirectMatch = candidates.any {
                it.matchesVariant(specificInfo) && (!specificInfo.isDirectCdnStream || it.isDirectCdnStream)
            }
            if (!hasDirectMatch && !specificInfo.isLossless) {
                val c = specificInfo.codec.lowercase()
                when {
                    c.contains("mp3") -> specs["mp3"] = 320
                    c.contains("he-aac") -> specs["he-aac,he-aac-mp4"] = 64
                    c.contains("aac") -> specs["aac,aac-mp4"] = 256
                    else -> {
                        specs["mp3"] = 320
                        specs["aac,aac-mp4"] = 256
                    }
                }
            }
            return specs.entries.map { it.key to it.value }
        }

        val nonLossless = candidates.filter { !it.isLossless }
        if (catalogError != null || nonLossless.isEmpty()) {
            specs["mp3"] = 320
            specs["aac,aac-mp4"] = 256
            if (preset == YMAudioQualityPreset.LOW_64 || codecPreference == YMAudioCodecPreference.HE_AAC) {
                specs["he-aac,he-aac-mp4"] = 64
            }
        } else {
            when (codecPreference) {
                YMAudioCodecPreference.MP3 -> {
                    if (nonLossless.none { it.codec.lowercase().contains("mp3") }) {
                        specs["mp3"] = 320
                    }
                }
                YMAudioCodecPreference.AAC -> {
                    if (nonLossless.none { val c = it.codec.lowercase(); c.contains("aac") && !c.contains("he-aac") }) {
                        specs["aac,aac-mp4"] = 256
                    }
                }
                YMAudioCodecPreference.HE_AAC -> {
                    if (nonLossless.none { val c = it.codec.lowercase(); c.contains("he-aac") || c.contains("aac-mp4") }) {
                        specs["he-aac,he-aac-mp4"] = 64
                    }
                }
                YMAudioCodecPreference.FLAC,
                YMAudioCodecPreference.ANY -> Unit
            }
            if (preset == YMAudioQualityPreset.HIGH_320 &&
                codecPreference == YMAudioCodecPreference.ANY &&
                nonLossless.none { it.bitrateInKbps >= 320 }
            ) {
                specs["mp3"] = 320
            } else if (preset == YMAudioQualityPreset.LOW_64 &&
                codecPreference == YMAudioCodecPreference.ANY &&
                nonLossless.none { it.bitrateInKbps <= 96 }
            ) {
                specs["he-aac,he-aac-mp4"] = 64
            }
        }
        return specs.entries.map { it.key to it.value }
    }

    // MARK: - Tracks & AI Credits

    suspend fun fetchTracks(trackIds: List<String>): List<YMTrack> {
        if (trackIds.isEmpty()) return emptyList()
        val allTracks = ArrayList<YMTrack>(trackIds.size)
        var lastError: Throwable? = null
        for (chunk in trackIds.chunked(50)) {
            val body = formEncodedBytes("track-ids" to chunk.joinToString(","))
            try {
                val fetched: List<YMTrack> = request(
                    endpoint = "/tracks",
                    method = "POST",
                    body = body,
                    headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
                    noCache = true
                )
                allTracks.addAll(fetched)
            } catch (t: Throwable) {
                lastError = t
            }
        }
        if (allTracks.isEmpty() && lastError != null) {
            throw lastError
        }
        return allTracks
    }

    suspend fun fetchTrackCredits(trackId: String): List<YMTrackCreditItem> {
        val numericId = OfflineTrackID.clean(trackId)
        if (numericId.isBlank()) return emptyList()
        val result: com.flow.yandexmusic.domain.model.YMTrackCreditsResult = request(
            endpoint = "/tracks/${escapePath(numericId)}/credits"
        )
        return result.credits ?: emptyList()
    }

    // MARK: - Likes

    suspend fun fetchLikedTracks(uid: String): YMLikesLibraryResponse {
        return request(
            endpoint = "/users/${escapePath(uid)}/likes/tracks",
            noCache = true
        )
    }

    suspend fun addLikes(uid: String, formPairs: List<Pair<String, String>>) {
        performRawRequest(
            endpoint = "/users/${escapePath(uid)}/likes/tracks/add-multiple",
            method = "POST",
            body = rawFormEncodedBytes(formPairs),
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
    }

    suspend fun removeLikes(uid: String, formPairs: List<Pair<String, String>>) {
        performRawRequest(
            endpoint = "/users/${escapePath(uid)}/likes/tracks/remove",
            method = "POST",
            body = rawFormEncodedBytes(formPairs),
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
    }

    // MARK: - Playlists

    suspend fun fetchUserPlaylists(uid: String, noCache: Boolean = true): List<YMPlaylist> {
        return request(
            endpoint = "/users/${escapePath(uid)}/playlists/list",
            noCache = noCache
        )
    }

    suspend fun fetchPlaylistDetails(uid: String, kind: Int, noCache: Boolean = true): YMPlaylist {
        return request(
            endpoint = "/users/${escapePath(uid)}/playlists/$kind",
            noCache = noCache
        )
    }

    suspend fun createPlaylist(
        uid: String,
        title: String,
        description: String? = null,
        visibility: String = "public"
    ): YMPlaylist {
        val trimmedTitle = title.trim()
        val normalizedVisibility = if (visibility.equals("private", ignoreCase = true)) "private" else "public"
        val pairs = mutableListOf(
            "title" to trimmedTitle,
            "visibility" to normalizedVisibility
        )
        val trimmedDesc = description?.trim()
        if (!trimmedDesc.isNullOrEmpty()) {
            pairs.add("description" to trimmedDesc)
        }
        var created: YMPlaylist = request(
            endpoint = "/users/${escapePath(uid)}/playlists/create",
            method = "POST",
            body = formEncodedBytes(pairs),
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
        if (!trimmedDesc.isNullOrEmpty() && created.description.isNullOrEmpty()) {
            runCatching {
                updatePlaylistDescription(uid, created.kind, trimmedDesc)
            }.onSuccess { created = it }
        }
        return created
    }

    suspend fun updatePlaylistName(uid: String, kind: Int, title: String): YMPlaylist {
        return request(
            endpoint = "/users/${escapePath(uid)}/playlists/$kind/name",
            method = "POST",
            body = formEncodedBytes("value" to title.trim()),
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
    }

    suspend fun updatePlaylistDescription(uid: String, kind: Int, description: String): YMPlaylist {
        return request(
            endpoint = "/users/${escapePath(uid)}/playlists/$kind/description",
            method = "POST",
            body = formEncodedBytes("value" to description.trim()),
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
    }

    suspend fun updatePlaylistVisibility(uid: String, kind: Int, visibility: String): YMPlaylist {
        val normalizedVisibility = if (visibility.equals("private", ignoreCase = true)) "private" else "public"
        return request(
            endpoint = "/users/${escapePath(uid)}/playlists/$kind/visibility",
            method = "POST",
            body = formEncodedBytes("value" to normalizedVisibility),
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
    }

    suspend fun deletePlaylist(uid: String, kind: Int) {
        val (data, _) = performRawRequest(
            endpoint = "/users/${escapePath(uid)}/playlists/$kind/delete",
            method = "POST",
            headers = mapOf("Content-Type" to FORM_CONTENT_TYPE),
            noCache = true
        )
        val env = runCatching {
            json.decodeFromString(YMResponse.serializer(kotlinx.serialization.serializer<String>()), data.toString(Charsets.UTF_8))
        }.getOrNull()
        if (env?.error != null) {
            env.unwrap()
        }
    }

    @Serializable
    private data class DiffTrackPayload(val id: String, val albumId: String? = null)

    @Serializable
    private data class InsertDiffPayload(val op: String, val at: Int, val tracks: List<DiffTrackPayload>)

    @Serializable
    private data class DeleteDiffPayload(val op: String, val from: Int, val to: Int)

    suspend fun addTracksToPlaylist(
        uid: String,
        kind: Int,
        revision: Int,
        tracks: List<YMTrack>,
        atIndex: Int = 0
    ): YMPlaylist {
        val diffTracks = tracks.map { track ->
            val parts = track.id.split(':', limit = 2)
            val cleanId = parts[0]
            val albumId = track.primaryAlbumId ?: parts.getOrNull(1)
            DiffTrackPayload(id = cleanId, albumId = albumId)
        }
        val diffJson = json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(InsertDiffPayload.serializer()),
            listOf(InsertDiffPayload(op = "insert", at = atIndex.coerceAtLeast(0), tracks = diffTracks))
        )
        return postPlaylistDiff(uid, kind, revision, diffJson)
    }

    suspend fun removeTrackFromPlaylist(
        uid: String,
        kind: Int,
        revision: Int,
        atIndex: Int
    ): YMPlaylist {
        if (atIndex < 0) {
            throw YMAPIException.ServerError("invalid-index", "Invalid track index")
        }
        val diffJson = json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(DeleteDiffPayload.serializer()),
            listOf(DeleteDiffPayload(op = "delete", from = atIndex, to = atIndex + 1))
        )
        return postPlaylistDiff(uid, kind, revision, diffJson)
    }

    private suspend fun postPlaylistDiff(
        uid: String,
        kind: Int,
        revision: Int,
        diffJson: String
    ): YMPlaylist {
        val body = formEncodedBytes(
            listOf(
                "kind" to kind.toString(),
                "diff" to diffJson,
                "revision" to revision.toString()
            )
        )
        val headers = mapOf("Content-Type" to FORM_CONTENT_TYPE)
        return try {
            request(
                endpoint = "/users/${escapePath(uid)}/playlists/$kind/change-relative",
                method = "POST",
                body = body,
                headers = headers,
                noCache = true
            )
        } catch (e: YMAPIException.HttpError) {
            if (e.statusCode == 404 || e.statusCode == 405) {
                request(
                    endpoint = "/users/${escapePath(uid)}/playlists/$kind/change",
                    method = "POST",
                    body = body,
                    headers = headers,
                    noCache = true
                )
            } else {
                throw e
            }
        }
    }

    // MARK: - Search & Catalog & Lyrics

    suspend fun fetchArtistTracks(artistId: String, page: Int = 0, pageSize: Int = 20): List<YMTrack> {
        val response: com.flow.yandexmusic.domain.model.YMArtistTracksResponse = request(
            endpoint = "/artists/${escapePath(artistId)}/tracks",
            queryParams = listOf("page" to page.toString(), "page-size" to pageSize.toString())
        )
        return response.tracks
    }

    suspend fun fetchArtistBriefInfo(artistId: String): YMArtistBriefInfo {
        return request(endpoint = "/artists/${escapePath(artistId)}/brief-info")
    }

    suspend fun fetchAlbumWithTracks(albumId: String): YMAlbumWithTracks {
        return request(endpoint = "/albums/${escapePath(albumId)}/with-tracks")
    }

    suspend fun fetchChart(): List<YMChartItem> {
        val response: com.flow.yandexmusic.domain.model.YMChartResponse = request(endpoint = "/landing3/chart")
        return response.chart?.tracks ?: emptyList()
    }

    suspend fun fetchTrackSupplement(
        trackId: String,
        allowPeerFallback: Boolean = true
    ): YMTrackSupplement {
        val numericId = OfflineTrackID.clean(trackId)
        return try {
            request(endpoint = "/tracks/${escapePath(trackId)}/supplement")
        } catch (e: Throwable) {
            val offlinePlain = offlineLyricsLookup?.loadLyrics(numericId)?.plain
            if (!offlinePlain.isNullOrEmpty()) {
                YMTrackSupplement(
                    id = numericId,
                    lyrics = YMLyrics(lyrics = offlinePlain, fullLyrics = offlinePlain)
                )
            } else {
                val peerPlain = if (allowPeerFallback) {
                    runCatching { peerLyricsFallback?.invoke(numericId, false) }.getOrNull()
                } else {
                    null
                }
                if (!peerPlain.isNullOrEmpty()) {
                    YMTrackSupplement(
                        id = numericId,
                        lyrics = YMLyrics(lyrics = peerPlain, fullLyrics = peerPlain)
                    )
                } else {
                    throw e
                }
            }
        }
    }

    suspend fun fetchTrackLyricsRawLRC(
        trackId: String,
        allowPeerFallback: Boolean = true
    ): String? {
        val numericId = OfflineTrackID.clean(trackId)
        val timestamp = System.currentTimeMillis() / 1000L
        val sign = YMAudioURLSigner.computeLyricsSign(trackId = numericId, timestamp = timestamp)
        val envelope: YMLyricsDownloadResponse = try {
            request(
                endpoint = "/tracks/${escapePath(numericId)}/lyrics",
                queryParams = listOf(
                    "format" to "LRC",
                    "timeStamp" to timestamp.toString(),
                    "sign" to sign
                ),
                noCache = true
            )
        } catch (_: Throwable) {
            return null
        }

        var downloadUrl = envelope.downloadUrl?.takeIf { it.isNotBlank() } ?: return null
        if (downloadUrl.startsWith("http://")) {
            downloadUrl = "https://" + downloadUrl.removePrefix("http://")
        }
        val s3Url = downloadUrl.toHttpUrlOrNull() ?: return null

        return withContext(Dispatchers.IO) {
            // Direct request to S3 without Authorization/OAuth headers (handled by YandexApiHeadersInterceptor host check)
            val s3Req = Request.Builder()
                .url(s3Url)
                .get()
                .build()
            runCatching {
                okHttpClient.newCall(s3Req).execute().use { resp ->
                    if (resp.code in 200..299) {
                        resp.body?.string()
                    } else {
                        null
                    }
                }
            }.getOrNull()
        }
    }

    private suspend fun cacheSyncedLyrics(lrcContent: String, numericId: String): YMSyncedLyrics? {
        val synced = YMSyncedLyrics.parse(lrcContent)
        if (synced.isEmpty) return null
        lyricsCacheMutex.withLock {
            lyricsLrcCache[numericId] = synced
            while (lyricsLrcCache.size > 12) {
                val eldestKey = lyricsLrcCache.keys.firstOrNull() ?: break
                lyricsLrcCache.remove(eldestKey)
            }
        }
        return synced
    }

    suspend fun fetchTrackLyricsLRC(trackId: String): YMSyncedLyrics? {
        val numericId = OfflineTrackID.clean(trackId)
        lyricsCacheMutex.withLock {
            lyricsLrcCache[numericId]
        }?.let { return it }

        offlineLyricsLookup?.loadLyrics(numericId)?.lrc?.let { offlineLrc ->
            cacheSyncedLyrics(offlineLrc, numericId)?.let { return it }
        }

        val rawLrc = fetchTrackLyricsRawLRC(numericId, allowPeerFallback = false)
            ?: runCatching { peerLyricsFallback?.invoke(numericId, true) }.getOrNull()
            ?: return null
        return cacheSyncedLyrics(rawLrc, numericId)
    }

    suspend fun fetchSimilarTracks(trackId: String): List<YMTrack> {
        val result: YMSimilarTracksResult = request(endpoint = "/tracks/${escapePath(trackId)}/similar")
        return result.similarTracks
    }

    private suspend fun fetchSearchAllPageZero(trimmed: String): Pair<YMSearchResponse, List<YMTrack>> {
        val response: YMSearchResponse = request(
            endpoint = "/search",
            queryParams = listOf(
                "text" to trimmed,
                "type" to "all",
                "page" to "0",
                "nocorrect" to "false"
            )
        )
        val directTracks = response.tracks?.results ?: emptyList()

        var matchingArtistId: String? = null
        if (response.best?.type == "artist" && response.best.result?.id != null) {
            matchingArtistId = response.best.result.id
        } else {
            val firstArtist = response.artists?.results?.firstOrNull()
            if (firstArtist != null) {
                val artistName = firstArtist.name.lowercase()
                val q = trimmed.lowercase()
                if (artistName == q || artistName.contains(q) || q.contains(artistName)) {
                    matchingArtistId = firstArtist.id
                }
            }
        }

        if (matchingArtistId != null) {
            val artistTracks = runCatching {
                fetchArtistTracks(artistId = matchingArtistId, page = 0, pageSize = 20)
            }.getOrDefault(emptyList())
            if (artistTracks.isNotEmpty()) {
                val combined = ArrayList<YMTrack>(artistTracks.size + directTracks.size)
                val seen = HashSet<String>()
                for (t in artistTracks) {
                    if (seen.add(t.id)) combined.add(t)
                }
                for (t in directTracks) {
                    if (seen.add(t.id)) combined.add(t)
                }
                return response to combined
            }
        }
        return response to directTracks
    }

    suspend fun searchAll(query: String, page: Int = 0): YMFullSearchResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return YMFullSearchResult()
        }
        return if (page == 0) {
            val (response, tracks) = fetchSearchAllPageZero(trimmed)
            val directAlbums = (response.albums?.results ?: emptyList()).toMutableList()
            val directArtists = (response.artists?.results ?: emptyList()).toMutableList()

            val seenAlbumIds = directAlbums.map { it.id }.toHashSet()
            for (track in tracks) {
                val album = track.albums.firstOrNull() ?: continue
                if (seenAlbumIds.add(album.id)) directAlbums.add(album)
            }

            val seenArtistIds = directArtists.map { it.id }.toHashSet()
            for (track in tracks) {
                for (artist in track.artists) {
                    if (seenArtistIds.add(artist.id)) directArtists.add(artist)
                }
            }

            YMFullSearchResult(
                tracks = tracks,
                artists = directArtists.take(16),
                albums = directAlbums.take(16)
            )
        } else {
            YMFullSearchResult(
                tracks = searchTracks(query = trimmed, page = page),
                artists = emptyList(),
                albums = emptyList()
            )
        }
    }

    suspend fun searchTracks(query: String, page: Int = 0): List<YMTrack> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return if (page == 0) {
            fetchSearchAllPageZero(trimmed).second
        } else {
            val response: YMSearchResponse = request(
                endpoint = "/search",
                queryParams = listOf(
                    "text" to trimmed,
                    "type" to "track",
                    "page" to page.toString(),
                    "nocorrect" to "false"
                )
            )
            response.tracks?.results ?: emptyList()
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.music.yandex.net"
        const val USER_AGENT = "Yandex-Music-API"
        const val CLIENT_HEADER = "YandexMusicAndroid/24023621"
        const val ACCEPT_LANGUAGE = "ru"
        private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=utf-8"
        private const val STREAM_CACHE_TTL_MS = 120_000L

        fun escapePath(segment: String): String = rfc3986Encode(segment)

        fun formEncodedBytes(vararg pairs: Pair<String, String>): ByteArray =
            formEncodedBytes(pairs.toList())

        fun formEncodedBytes(pairs: List<Pair<String, String>>): ByteArray {
            val encoded = pairs.joinToString("&") { (k, v) ->
                "${rfc3986Encode(k)}=${rfc3986Encode(v)}"
            }
            return encoded.toByteArray(Charsets.UTF_8)
        }

        fun rawFormEncodedBytes(pairs: List<Pair<String, String>>): ByteArray {
            val encoded = pairs.joinToString("&") { (k, v) -> "$k=$v" }
            return encoded.toByteArray(Charsets.UTF_8)
        }
    }
}
