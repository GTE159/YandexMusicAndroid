package com.flow.yandexmusic.data.rotor

import com.flow.yandexmusic.data.network.TokenHolder
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.network.YandexApiHeadersInterceptor
import com.flow.yandexmusic.data.network.YandexMusicApi
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMRotorAPIMode
import com.flow.yandexmusic.domain.model.YMRotorDiagnostics
import com.flow.yandexmusic.domain.model.YMRotorEventType
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import java.util.concurrent.CopyOnWriteArrayList

class RotorServiceFallbackTest {

    private lateinit var server: MockWebServer
    private lateinit var diagnostics: RecordingDiagnosticsSink
    private lateinit var modeProvider: FakeModeProvider
    private lateinit var rotorService: RotorService

    private class RecordingDiagnosticsSink : RotorDiagnosticsSink {
        val updates = CopyOnWriteArrayList<YMRotorDiagnostics>()
        override fun recordUpdate(updated: YMRotorDiagnostics) {
            updates.add(updated)
        }
        override fun reset() {
            updates.clear()
        }
    }

    private class FakeModeProvider(var mode: YMRotorAPIMode = YMRotorAPIMode.AUTO) : RotorApiModeProvider {
        override suspend fun currentRotorApiMode(): YMRotorAPIMode = mode
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        diagnostics = RecordingDiagnosticsSink()
        modeProvider = FakeModeProvider()

        val tokenHolder = TokenHolder().apply { set("y0_rotor_test") }
        val baseUrl = server.url("/").toString().trimEnd('/')
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(YandexApiHeadersInterceptor(server.hostName, tokenHolder))
            .build()
        val api = Retrofit.Builder()
            .baseUrl("$baseUrl/")
            .client(okHttp)
            .addConverterFactory(YMJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)
        val networkClient = YMNetworkClient(okHttp, api, tokenHolder, YMJson, baseUrl)
        rotorService = RotorService(networkClient, diagnostics, modeProvider, YMJson)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun trackJson(id: String, title: String) =
        """{"track":{"id":"$id","title":"$title","available":true,"artists":[{"id":"1","name":"Artist"}],"albums":[{"id":"2","title":"Album"}]}}"""

    @Test
    fun startNewWaveSession_degradesGracefullyThroughFourLevelsToBaseV1Rescue() = runBlocking {
        val pathsRequested = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                pathsRequested.add(path)
                return when {
                    path.startsWith("/rotor/session/new") -> MockResponse().setResponseCode(500).setBody("""{"error":"internal"}""")
                    path.startsWith("/rotor/station/genre%3Arock/tracks") || path.startsWith("/rotor/station/genre:rock/tracks") ->
                        MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}""")
                    path.startsWith("/rotor/station/user%3Aonyourwave/tracks") || path.startsWith("/rotor/station/user:onyourwave/tracks") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"result":{"batch-id":"b-rescue","sequence":[${trackJson("555", "Rescue Track")}]}}"""
                        )
                    else -> MockResponse().setResponseCode(200).setBody("""{"result":{}}""")
                }
            }
        }

        val customStationContext = YMWaveContext(
            title = "Рок",
            subtitle = "Рок",
            seeds = listOf("genre:rock"),
            fallbackStationId = "genre:rock"
        )
        val res = rotorService.startNewWaveSession(customStationContext, YMWaveVibePreset.DEFAULT_WAVE)

        assertFalse(res.usedV2Session)
        assertEquals(1, res.tracks.size)
        assertEquals("555", res.tracks.first().cleanTrackId)
        val lastDiag = diagnostics.updates.last()
        assertEquals(4, lastDiag.activeLevel)
        assertTrue(lastDiag.isFallbackActive)
        // Two /rotor/session/new attempts (Level 1 + Level 2), then Level 3 genre:rock, then Level 4 user:onyourwave
        assertEquals(2, pathsRequested.count { it.startsWith("/rotor/session/new") })
    }

    @Test
    fun fetchNextWaveTracks_recreatesSessionOnUnknownSession_andSendsFeedback() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths.add(path)
                return when {
                    path == "/rotor/session/new" -> MockResponse().setResponseCode(200).setBody(
                        """{"result":{"radioSessionId":"sess-fresh","batchId":"batch-1","sequence":[${trackJson("10", "First")}]}}"""
                    )
                    path == "/rotor/session/sess-fresh/tracks" -> MockResponse().setResponseCode(200).setBody(
                        """{"result":{"unknownSession":true,"sequence":[]}}"""
                    )
                    path.endsWith("/feedback") -> MockResponse().setResponseCode(200).setBody("""{"result":"ok"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val initial = rotorService.startNewWaveSession(YMWaveContext.MyWaveDefault, YMWaveVibePreset.DEFAULT_WAVE)
        assertTrue(initial.usedV2Session)
        assertEquals("sess-fresh", initial.sessionId)

        val next = rotorService.fetchNextWaveTracks(
            context = YMWaveContext.MyWaveDefault,
            vibe = YMWaveVibePreset.DEFAULT_WAVE,
            queueTrackIds = listOf("10")
        )
        assertTrue(next.tracks.isNotEmpty())
        assertTrue(paths.count { it == "/rotor/session/new" } >= 2)

        rotorService.sendFeedback(YMRotorEventType.LIKE, track = YMTrack(id = "10", title = "First"))
        assertTrue(paths.any { it == "/rotor/session/sess-fresh/feedback" })
    }

    @Test
    fun getDashboardStations_usesEmergencyStationsWhenApiReturnsTooFew() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"result":{"dashboardId":"d1","stations":[{"station":{"id":{"type":"genre","tag":"jazz"},"name":"Джаз"}}]}}"""
            )
        )

        val stations = rotorService.getDashboardStations(forceRefresh = true)
        assertTrue(stations.size >= 6)
        assertTrue(stations.any { it.id == "genre:jazz" })
        assertTrue(stations.any { it.id == "genre:rock" })
    }
}
