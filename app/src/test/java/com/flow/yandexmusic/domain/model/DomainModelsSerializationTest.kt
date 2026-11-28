package com.flow.yandexmusic.domain.model

import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelsSerializationTest {

    @Test
    fun `YMTrack decodes Int and String IDs, keeps slim primary album without artists, and formats cover`() {
        val jsonInt = """
            {
                "id": 12345678,
                "title": "Song with Int ID",
                "durationMs": 210000,
                "artists": [ { "id": 4321, "name": "Test Artist" } ],
                "albums": [
                    {
                        "id": 9876,
                        "title": "Test Album",
                        "year": 2024,
                        "artists": [ { "id": 4321, "name": "Duplicate Artist" } ]
                    },
                    { "id": 9999, "title": "Second Album" }
                ],
                "coverUri": "avatars.yandex.net/get-music-content/123/%%"
            }
        """.trimIndent()

        val track = YMJson.decodeFromString(YMTrack.serializer(), jsonInt)
        assertEquals("12345678", track.id)
        assertEquals("4321", track.artists.first().id)
        assertEquals(1, track.albums.size)
        assertEquals("9876", track.albums.first().id)
        assertNull(track.albums.first().artists)
        assertEquals("Test Album", track.primaryAlbumTitle)
        assertEquals("3:30", track.formattedDuration)
        assertEquals("12345678:9876", track.rotorTrackIdentifier)
        assertEquals(
            "https://avatars.yandex.net/get-music-content/123/100x100",
            track.coverUrl(YMCoverSize.SMALL)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/123/400x400",
            track.coverUrl(YMCoverSize.LARGE)
        )
    }

    @Test
    fun `YMResponse unwraps result and throws on API error payload`() {
        val okJson = """
            {
                "invocationInfo": { "req-id": "req-1", "exec-duration-millis": "158" },
                "result": { "id": 100, "title": "Wrapped Track" }
            }
        """.trimIndent()
        val okEnvelope = YMJson.decodeFromString(
            YMResponse.serializer(YMTrack.serializer()),
            okJson
        )
        val track = okEnvelope.unwrap()
        assertEquals("100", track.id)
        assertEquals(158, okEnvelope.invocationInfo?.execDurationMillis)

        val errJson = """
            {
                "error": { "name": "not-found", "message": "Track does not exist" }
            }
        """.trimIndent()
        val errEnvelope = YMJson.decodeFromString(
            YMResponse.serializer(YMTrack.serializer()),
            errJson
        )
        var threwServerError = false
        try {
            errEnvelope.unwrap()
        } catch (e: YMAPIException.ServerError) {
            threwServerError = true
            assertEquals("not-found", e.name)
        }
        assertTrue(threwServerError)
    }

    @Test
    fun `YMPlaylist cover itemsUri takes precedence over relative cover dir`() {
        val json = """
            {
                "uid": "123",
                "kind": 3,
                "title": "Playlist With Mosaic",
                "cover": {
                    "dir": "/get-music-user-playlist/123/mosaic.jpg",
                    "itemsUri": ["avatars.yandex.net/get-music-content/123/%%"]
                }
            }
        """.trimIndent()
        val playlist = YMJson.decodeFromString(YMPlaylist.serializer(), json)
        assertEquals("avatars.yandex.net/get-music-content/123/%%", playlist.coverUri)
        assertEquals(
            "https://avatars.yandex.net/get-music-content/123/200x200",
            playlist.coverUrl(YMCoverSize.MEDIUM)
        )
    }

    @Test
    fun `lossy decoding skips malformed items across album, artist, and chart`() {
        val albumJson = """
            {
                "id": "1",
                "title": "Lossy Album",
                "volumes": [
                    [
                        {"id": "t1", "title": "Track 1"},
                        {"broken": 123},
                        null,
                        {"id": "t2", "title": "Track 2"}
                    ]
                ]
            }
        """.trimIndent()
        val album = YMJson.decodeFromString(YMAlbumWithTracks.serializer(), albumJson)
        assertEquals(listOf("t1", "t2"), album.volumes.first().map { it.id })

        val artistJson = """
            {
                "artist": {"id": "art1", "name": "Artist 1"},
                "popularTracks": [
                    {"id": "t1", "title": "Track 1"},
                    {"corrupted": true},
                    {"id": "t3", "title": "Track 3"}
                ]
            }
        """.trimIndent()
        val artist = YMJson.decodeFromString(YMArtistBriefInfo.serializer(), artistJson)
        assertEquals(listOf("t1", "t3"), artist.popularTracks.map { it.id })

        val chartJson = """
            {
                "chart": {
                    "id": "world",
                    "title": "Top Chart",
                    "tracks": [
                        {"id": "c1", "track": {"id": "tr1", "title": "Hit 1"}},
                        null,
                        {"invalid": "data"},
                        {"id": "c2", "track": {"id": "tr2", "title": "Hit 2"}}
                    ]
                }
            }
        """.trimIndent()
        val chart = YMJson.decodeFromString(YMChartResponse.serializer(), chartJson)
        assertEquals(listOf("c1", "c2"), chart.chart?.tracks?.map { it.id })
    }

    @Test
    fun `YMAccountStatus evaluates subscription states accurately`() {
        val refNow = "2026-06-01T12:00:00Z"
        val account = YMAccountInfo(uid = "100", now = refNow)

        assertTrue(
            YMAccountStatus(account = account, plus = YMPlusInfo(hasPlus = true)).hasActiveSubscription
        )
        assertTrue(
            YMAccountStatus(
                account = account,
                plus = YMPlusInfo(hasPlus = false),
                subscription = YMSubscriptionInfo(
                    autoRenewable = listOf(YMAutoRenewableInfo(expires = "2026-07-01T00:00:00Z", finished = false))
                )
            ).hasActiveSubscription
        )
        assertTrue(
            YMAccountStatus(
                account = account,
                plus = YMPlusInfo(hasPlus = false),
                subscription = YMSubscriptionInfo(
                    familyAutoRenewable = listOf(YMAutoRenewableInfo(expires = null, finished = false))
                )
            ).hasActiveSubscription
        )
        assertTrue(
            YMAccountStatus(
                account = account,
                plus = YMPlusInfo(hasPlus = false),
                subscription = YMSubscriptionInfo(
                    nonAutoRenewable = YMNonAutoRenewableInfo(end = "2026-07-01T00:00:00Z")
                )
            ).hasActiveSubscription
        )
        assertFalse(
            YMAccountStatus(
                account = account,
                permissions = YMPermissionsInfo(until = "2026-05-01T00:00:00Z", values = listOf("play-full-tracks")),
                plus = YMPlusInfo(hasPlus = false)
            ).hasActiveSubscription
        )
        assertTrue(
            YMAccountStatus(
                account = account,
                permissions = YMPermissionsInfo(until = "2099-01-01T00:00:00Z", values = listOf("play-full-tracks"))
            ).hasActiveSubscription
        )
    }

    @Test
    fun `Rotor station kebab and camelCase decoding works`() {
        val json = """
            {
                "radio-session-id": "sess-99",
                "batch-id": "batch-77",
                "unknown-session": false,
                "sequence": [
                    {
                        "type": "track",
                        "track": { "id": 555, "title": "Pulse" },
                        "trackParameters": { "bpm": 128.4, "energy": 0.85 },
                        "waveText": "Высокая энергия"
                    }
                ]
            }
        """.trimIndent()
        val result = YMJson.decodeFromString(YMRotorStationTracksResult.serializer(), json)
        assertEquals("sess-99", result.radioSessionId)
        assertEquals("batch-77", result.batchId)
        assertEquals(false, result.unknownSession)
        assertEquals(1, result.sequence.size)
        assertEquals("555", result.sequence[0].track?.id)
        assertEquals(128.4, result.sequence[0].trackParameters?.bpm ?: 0.0, 0.001)
    }
}
