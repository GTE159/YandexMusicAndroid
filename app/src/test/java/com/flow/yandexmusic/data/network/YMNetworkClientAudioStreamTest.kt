package com.flow.yandexmusic.data.network

import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMAudioCodecPreference
import com.flow.yandexmusic.domain.model.YMAudioQualityPreset
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

class YMNetworkClientAudioStreamTest {
    private lateinit var apiServer: MockWebServer
    private lateinit var s3Server: MockWebServer
    private lateinit var tokenHolder: TokenHolder
    private lateinit var client: YMNetworkClient

    @Before
    fun setUp() {
        apiServer = MockWebServer()
        apiServer.start()
        s3Server = MockWebServer()
        s3Server.start()

        tokenHolder = TokenHolder().apply { set("y0_test_secret_token") }
        val baseUrl = apiServer.url("/").toString().trimEnd('/')
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(YandexApiHeadersInterceptor(apiServer.hostName, tokenHolder))
            .build()
        val api = Retrofit.Builder()
            .baseUrl("$baseUrl/")
            .client(okHttp)
            .addConverterFactory(YMJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)

        client = YMNetworkClient(
            okHttpClient = okHttp,
            api = api,
            tokenHolder = tokenHolder,
            json = YMJson,
            baseUrlString = baseUrl
        )
    }

    @After
    fun tearDown() {
        apiServer.shutdown()
        s3Server.shutdown()
    }

    @Test
    fun fetchStreamData_parsesStorageXmlAndJson() = runBlocking {
        apiServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    <download-info>
                        <host>s999sas.storage.yandex.net</host>
                        <path>/rmusic/U2FsdGVkX1/track.mp3</path>
                        <ts>00062e91</ts>
                        <s>salt-secret</s>
                        <region>213</region>
                    </download-info>
                    """.trimIndent()
                )
        )

        val storageUrl = apiServer.url("/download-info/storage-1").toString()
        val streamData = client.fetchStreamData(storageUrl)
        assertEquals("s999sas.storage.yandex.net", streamData.host)
        assertEquals("/rmusic/U2FsdGVkX1/track.mp3", streamData.path)
        assertEquals("00062e91", streamData.ts)
        assertEquals("salt-secret", streamData.s)
        assertEquals(213, streamData.region)
        val req = apiServer.takeRequest()
        assertTrue(req.path?.contains("format=json") == true)
        assertEquals("OAuth y0_test_secret_token", req.getHeader("Authorization"))
    }

    @Test
    fun fetchTrackLyricsRawLRC_stripsOAuthHeaderForExternalS3Host() = runBlocking {
        // Use distinct IP loopback vs localhost or distinct MockWebServer on different port?
        // Note: YandexApiHeadersInterceptor checks host equality AND MockWebServer default host is localhost for both.
        // Verify interceptor specifically when host differs from trustedHost:
        val s3DirectClient = OkHttpClient.Builder()
            .addInterceptor(YandexApiHeadersInterceptor("api.music.yandex.net", tokenHolder))
            .build()
        val isolatedClient = YMNetworkClient(
            okHttpClient = s3DirectClient,
            api = Retrofit.Builder()
                .baseUrl("https://api.music.yandex.net/")
                .client(s3DirectClient)
                .addConverterFactory(YMJson.asConverterFactory("application/json".toMediaType()))
                .build()
                .create(YandexMusicApi::class.java),
            tokenHolder = tokenHolder,
            json = YMJson,
            baseUrlString = "https://api.music.yandex.net"
        )

        val s3Url = s3Server.url("/lyrics/track.lrc").toString()
        val req = okhttp3.Request.Builder().url(s3Url).build()
        s3Server.enqueue(MockResponse().setResponseCode(200).setBody("[00:12.30]Привет"))
        s3DirectClient.newCall(req).execute().use { resp ->
            assertEquals("[00:12.30]Привет", resp.body?.string())
        }
        val recordedS3 = s3Server.takeRequest()
        assertNull(recordedS3.getHeader("Authorization"))
        assertNull(recordedS3.getHeader("X-Yandex-Music-Client"))
    }

    @Test
    fun resolveAudioStream_prefersDirectFileInfoLosslessStreamOverCatalog() = runBlocking {
        val cdnLosslessUrl = "https://music-v2.strm.yandex.net/music-v2/raw/flac-stream.mp4"
        apiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/tracks/777/download-info") -> {
                        val storageUrl = apiServer.url("/storage/mp3-320").toString()
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "invocationInfo":{"req-id":"1"},
                              "result":[
                                {"codec":"mp3","bitrateInKbps":320,"gain":false,"preview":false,"downloadInfoUrl":"$storageUrl"}
                              ]
                            }
                            """.trimIndent()
                        )
                    }
                    path.startsWith("/get-file-info") && path.contains("codecs=flac") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "result":{
                                "downloadInfo":{
                                  "codec":"flac-mp4",
                                  "bitrate":1411000,
                                  "quality":"lossless",
                                  "direct-url":"$cdnLosslessUrl",
                                  "transport":"raw"
                                }
                              }
                            }
                            """.trimIndent()
                        )
                    }
                    path.startsWith("/get-file-info") -> {
                        MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolved = client.resolveAudioStream(
            trackId = "777:999",
            preset = YMAudioQualityPreset.LOSSLESS,
            codecPreference = YMAudioCodecPreference.ANY
        )

        assertEquals(cdnLosslessUrl, resolved.url)
        assertTrue(resolved.downloadInfo.isLossless)
        assertEquals(1411, resolved.downloadInfo.bitrateInKbps)
        assertEquals("flac-mp4", resolved.downloadInfo.codec)
        assertNotNull(resolved.allAvailableInfos.firstOrNull { it.bitrateInKbps == 320 })
    }

    @Test
    fun resolveAudioStream_skipsRedundantFileInfoCallsWhenCatalogSatisfiesPreset() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        val storageUrl = apiServer.url("/storage/mp3-320").toString()
        apiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                synchronized(requestedPaths) { requestedPaths.add(path) }
                return when {
                    path.startsWith("/tracks/888/download-info") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "invocationInfo":{"req-id":"1"},
                              "result":[
                                {"codec":"mp3","bitrateInKbps":320,"gain":false,"preview":false,"downloadInfoUrl":"$storageUrl"}
                              ]
                            }
                            """.trimIndent()
                        )
                    }
                    path.startsWith("/storage/mp3-320") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"host":"s1.storage.yandex.net","path":"/track.mp3","ts":"00062e91","s":"secret"}"""
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolved = client.resolveAudioStream(
            trackId = "888",
            preset = YMAudioQualityPreset.HIGH_320,
            codecPreference = YMAudioCodecPreference.ANY
        )

        assertEquals("mp3", resolved.downloadInfo.codec)
        assertEquals(320, resolved.downloadInfo.bitrateInKbps)
        // Only download-info, flac /get-file-info (desktop+mobile), and storage fetch — no mp3/aac/he-aac /get-file-info storm
        assertTrue(requestedPaths.none { it.contains("codecs=mp3") || it.contains("codecs=aac") || it.contains("codecs=he-aac") })
    }

    @Test
    fun resolveAudioStream_propagatesHttp429InsteadOfMaskingAsDecodingError() = runBlocking {
        apiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(429).setBody("""{"error":"rate_limited"}""")
            }
        }

        var thrown: Throwable? = null
        try {
            client.resolveAudioStream(
                trackId = "999",
                preset = YMAudioQualityPreset.HIGH_320,
                codecPreference = YMAudioCodecPreference.ANY
            )
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue(thrown is com.flow.yandexmusic.domain.model.YMAPIException.HttpError)
        assertEquals(429, (thrown as com.flow.yandexmusic.domain.model.YMAPIException.HttpError).statusCode)
    }
}
