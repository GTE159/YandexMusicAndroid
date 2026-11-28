package com.flow.yandexmusic.data.repository

import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
import com.flow.yandexmusic.data.network.TokenHolder
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.network.YandexApiHeadersInterceptor
import com.flow.yandexmusic.data.network.YandexMusicApi
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMPlaylist
import com.flow.yandexmusic.domain.model.YMTrack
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

class PlaylistsRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var repo: PlaylistsRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val tokenHolder = TokenHolder().apply { set("y0_playlist_test") }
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
        val client = YMNetworkClient(okHttp, api, tokenHolder, YMJson, baseUrl)
        repo = PlaylistsRepository(client, CurrentUserIdProvider { "12345" })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun addTracks_retriesAutomaticallyWithFreshRevisionOn409Conflict() = runBlocking {
        val revisionsPosted = CopyOnWriteArrayList<String>()
        var attempts = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/users/12345/playlists/1001/change-relative" -> {
                        val decoded = URLDecoder.decode(request.body.readUtf8(), "UTF-8")
                        val rev = decoded.substringAfter("revision=").substringBefore("&")
                        revisionsPosted.add(rev)
                        attempts++
                        if (attempts == 1) {
                            MockResponse().setResponseCode(409).setBody("""{"error":"wrong-revision"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"result":{"uid":"12345","kind":1001,"title":"Fav","revision":6,"trackCount":2}}"""
                            )
                        }
                    }
                    path == "/users/12345/playlists/1001" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"result":{"uid":"12345","kind":1001,"title":"Fav","revision":5,"trackCount":1,"tracks":[{"id":"10","track":{"id":"10","title":"Old"}}]}}"""
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val initialPlaylist = YMPlaylist(uid = "12345", kind = 1001, title = "Fav", revision = 2, trackCount = 0)
        val added = repo.addTracks(initialPlaylist, listOf(YMTrack(id = "20", title = "New")))

        assertNotNull(added)
        assertEquals(6, added?.revision)
        assertEquals(listOf("2", "5"), revisionsPosted)
    }

    @Test
    fun removeTrack_resolvesUpdatedIndexAfter412AndDeletesCleanTrackId() = runBlocking {
        val postedBodies = CopyOnWriteArrayList<String>()
        var removeAttempt = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/users/12345/playlists/1002/change-relative" -> {
                        val decoded = URLDecoder.decode(request.body.readUtf8(), "UTF-8")
                        postedBodies.add(decoded)
                        removeAttempt++
                        if (removeAttempt == 1) {
                            MockResponse().setResponseCode(412).setBody("""{"error":"wrong-revision"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"result":{"uid":"12345","kind":1002,"title":"Mix","revision":9,"trackCount":1}}"""
                            )
                        }
                    }
                    path == "/users/12345/playlists/1002" -> {
                        // Target track "888" moved from index 0 to index 1!
                        MockResponse().setResponseCode(200).setBody(
                            """{"result":{"uid":"12345","kind":1002,"title":"Mix","revision":8,"trackCount":2,"tracks":[{"id":"111","track":{"id":"111","title":"Other"}},{"id":"888","track":{"id":"888","title":"Target"}}]}}"""
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val stalePlaylist = YMPlaylist(
            uid = "12345",
            kind = 1002,
            title = "Mix",
            revision = 3,
            trackCount = 1,
            tracks = listOf(com.flow.yandexmusic.domain.model.YMTrackShort(id = "888"))
        )
        val result = repo.removeTrack(
            playlist = stalePlaylist,
            track = YMTrack(id = "888:555", title = "Target"),
            atIndexHint = 0
        )

        assertNotNull(result)
        assertEquals(9, result?.revision)
        assertEquals(2, postedBodies.size)
        assertTrue(postedBodies[0].contains("\"from\":0"))
        assertTrue(postedBodies[1].contains("\"from\":1"))
        assertTrue(postedBodies[1].contains("\"to\":2"))
        assertTrue(postedBodies[1].contains("revision=8"))
    }
}
