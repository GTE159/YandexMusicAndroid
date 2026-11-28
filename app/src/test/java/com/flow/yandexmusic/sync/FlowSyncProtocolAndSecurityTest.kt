package com.flow.yandexmusic.sync

import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.domain.model.YMAlbum
import com.flow.yandexmusic.domain.model.YMArtist
import com.flow.yandexmusic.domain.model.YMTrack
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class FlowSyncProtocolAndSecurityTest {

    @Test
    fun `FlowSyncEnvelope round-trips all 15 payload types with exact macOS JSON keys`() {
        val track = SyncTrackDTO(
            id = "12345678",
            albumId = "9876",
            title = "Midnight City",
            version = "Remastered",
            artistNames = listOf("M83"),
            artistIds = listOf("4321"),
            coverUri = "avatars.yandex.net/get-music-content/123/%%",
            durationMs = 243000L,
            hasLyrics = true,
            isLiked = true
        )

        val rotor = RotorSyncDTO.create(
            isWaveActive = true,
            protocolMode = RotorProtocolModeDTO.AUTO,
            sessionId = "sess-1",
            batchId = "batch-1",
            context = WaveContextDTO(
                title = "Моя волна",
                subtitle = "Персональный поток",
                seeds = listOf("user:onyourwave"),
                fallbackStationId = "user:onyourwave"
            ),
            vibe = "energetic",
            activeSavedWaveId = "wave-42",
            excludedTrackIds = listOf("1", "2"),
            recentSeenTrackIds = listOf("12345678")
        )

        val snapshot = PlaybackStateSnapshot(
            activeOwnerId = "mac-1",
            isPlaying = true,
            isBuffering = false,
            positionMs = 45000L,
            durationMs = 243000L,
            playbackRate = 1.0,
            volume = 0.8f,
            isVolumeFixed = false,
            repeatMode = FlowSyncRepeatMode.ALL,
            isShuffled = true,
            lastPlayActionAtMs = 1732740000000L,
            audioOutputInfo = AudioOutputInfoDTO(
                deviceName = "USB DAC",
                transport = AudioTransportKindDTO.USB,
                codecDisplay = "FLAC",
                sampleRateHz = 96000,
                bitDepth = 24,
                isBitPerfect = true
            ),
            currentTrack = track,
            queueVersion = 7L,
            currentQueueIndex = 0,
            totalQueueCount = 1,
            queueWindowStart = 0,
            queueWindow = listOf(track),
            rotorState = rotor
        )

        val payloads = listOf(
            FlowSyncPayload.PairRequest(
                PairRequestPayload("and-1", "Pixel 9", "abcdef123456", "11:22:33:44:55:66", "654321")
            ),
            FlowSyncPayload.PairConfirm(
                PairConfirmPayload(true, "mac-1", "MacBook Pro", "AA:BB:CC:DD:EE:FF", "secret==", null)
            ),
            FlowSyncPayload.AuthChallenge(
                AuthChallengePayload("nonce==", "mac-1", 1)
            ),
            FlowSyncPayload.AuthResponse(
                AuthResponsePayload("and-1", "Pixel 9", "abcdef123456", null, "hmac==")
            ),
            FlowSyncPayload.AuthOk(
                AuthOkPayload(snapshot, FlowSyncCapabilities())
            ),
            FlowSyncPayload.StateSync(snapshot),
            FlowSyncPayload.Command(
                CommandPayload.playTrackContext(listOf(track), startIndex = 0, sourceTitle = "Избранное")
            ),
            FlowSyncPayload.HandoffPrepare(
                HandoffPreparePayload(
                    targetOwnerId = "mac-1",
                    snapshot = snapshot,
                    transferHeadphones = true,
                    headphoneMode = HeadphoneMode.SINGLE_POINT_AUTO,
                    headphoneMac = "AA:BB:CC:DD:EE:FF",
                    headphoneName = "WH-1000XM5",
                    timeoutMs = 7000
                )
            ),
            FlowSyncPayload.HandoffReady(
                HandoffReadyPayload(true, "12345678", 45000L, true)
            ),
            FlowSyncPayload.HandoffCommit(
                HandoffCommitPayload("mac-1", 45200L, true, null)
            ),
            FlowSyncPayload.HandoffAbort(
                HandoffAbortPayload(HandoffAbortReason.HEADPHONES_CONNECT_TIMEOUT, "and-1", "BT timeout")
            ),
            FlowSyncPayload.Ping(PingPayload(1732740000000L)),
            FlowSyncPayload.Pong(PongPayload(1732740000000L, 1732740000010L)),
            FlowSyncPayload.Ack(AckPayload("ok", "seek")),
            FlowSyncPayload.Error(ErrorPayload("INVALID_COMMAND", "Bad payload", true))
        )

        for (payload in payloads) {
            val env = FlowSyncEnvelope.of(
                senderId = "mac-1",
                stateRevision = 42L,
                msgId = "msg-${payload.messageType.rawValue}",
                sentAtMs = 1732740000000L,
                payload = payload
            )
            val encoded = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env)
            val decoded = FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), encoded)
            assertEquals(env, decoded)
            assertEquals(payload.messageType, decoded.type)
        }

        // Verify exact contract JSON keys on state_sync
        val stateJson = FlowSyncJson.encodeToString(
            FlowSyncEnvelope.serializer(),
            FlowSyncEnvelope.of(senderId = "mac-1", stateRevision = 42L, payload = FlowSyncPayload.StateSync(snapshot))
        )
        val root = FlowSyncJson.parseToJsonElement(stateJson).jsonObject
        assertEquals(1, root["v"]?.jsonPrimitive?.int)
        assertEquals("state_sync", root["type"]?.jsonPrimitive?.content)
        assertEquals(42L, root["stateRevision"]?.jsonPrimitive?.long)
        assertTrue(root["replyTo"] is JsonNull)
        val p = root["payload"]!!.jsonObject
        assertEquals("mac-1", p["activeOwnerId"]?.jsonPrimitive?.content)
        assertEquals(1.0, p["playbackRate"]?.jsonPrimitive?.double ?: 0.0, 0.0001)
        assertEquals(true, p["isShuffled"]?.jsonPrimitive?.boolean)
        assertEquals(false, p["isVolumeFixed"]?.jsonPrimitive?.boolean)
        assertEquals(7L, p["queueVersion"]?.jsonPrimitive?.long)
        assertEquals("energetic", p["rotorState"]?.jsonObject?.get("vibe")?.jsonPrimitive?.content)
    }

    @Test
    fun `All CommandPayload actions serialize with exact macOS action raw values`() {
        val expected = listOf(
            CommandPayload.play() to "play",
            CommandPayload.pause() to "pause",
            CommandPayload.togglePlayPause() to "togglePlayPause",
            CommandPayload.next() to "next",
            CommandPayload.previous() to "previous",
            CommandPayload.seek(12000L) to "seek",
            CommandPayload.setVolume(0.5f) to "setVolume",
            CommandPayload.adjustVolume(-0.1f) to "adjustVolume",
            CommandPayload.setRepeat(FlowSyncRepeatMode.ONE) to "setRepeat",
            CommandPayload.toggleShuffle() to "toggleShuffle",
            CommandPayload.playQueueIndex(3) to "playQueueIndex",
            CommandPayload.playTrackContext(emptyList(), 0, "Album") to "playTrackContext",
            CommandPayload.startWave(WaveContextDTO("W", "S", listOf("user:onyourwave")), "calm") to "startWave",
            CommandPayload.changeWaveVibe("sad") to "changeWaveVibe",
            CommandPayload.waveTuning(WaveTuningSignalDTO.MORE_LIKE_THIS) to "waveTuning",
            CommandPayload.toggleLike("123", "456") to "toggleLike"
        )

        for ((cmd, raw) in expected) {
            val encoded = FlowSyncJson.encodeToString(CommandPayload.serializer(), cmd)
            val obj = FlowSyncJson.parseToJsonElement(encoded) as JsonObject
            assertEquals(raw, obj["action"]?.jsonPrimitive?.content)
            val decoded = FlowSyncJson.decodeFromString(CommandPayload.serializer(), encoded)
            assertEquals(cmd, decoded)
        }
    }

    @Test
    fun `YMTrack converts to SyncTrackDTO and back preserving metadata`() {
        val ymTrack = YMTrack(
            id = "1001",
            title = "Starlight",
            version = "Live",
            durationMs = 240000,
            artists = listOf(YMArtist(id = "55", name = "Muse")),
            albums = listOf(YMAlbum(id = "77", title = "Black Holes", coverUri = "avatars.yandex.net/1/%%")),
            lyricsAvailable = true
        )

        val dto = SyncTrackDTO.fromTrack(ymTrack, hasLyrics = true, isLiked = true)
        assertEquals("1001", dto.id)
        assertEquals("77", dto.albumId)
        assertEquals(listOf("Muse"), dto.artistNames)
        assertEquals(listOf("55"), dto.artistIds)
        assertEquals("avatars.yandex.net/1/%%", dto.coverUri)
        assertEquals(240000L, dto.durationMs)
        assertTrue(dto.hasLyrics)
        assertTrue(dto.isLiked)

        val restored = dto.toYMTrack()
        assertEquals("1001", restored.id)
        assertEquals("77", restored.primaryAlbumId)
        assertEquals("Muse", restored.artists.first().name)
        assertEquals("55", restored.artists.first().id)
        assertEquals(240000, restored.durationMs)
    }

    @Test
    fun `Queue windowing slices index-5 to index+25 and omits when unchanged`() {
        val tracks = (0 until 3000).map { i ->
            YMTrack(id = "$i", title = "Track $i", durationMs = 180000)
        }

        val mid = FlowSyncQueueWindow.slice(tracks, currentIndex = 100, includeWindow = true, likedTrackIds = setOf("100"))
        assertEquals(100, mid.currentQueueIndex)
        assertEquals(3000, mid.totalQueueCount)
        assertEquals(95, mid.queueWindowStart)
        assertEquals(31, mid.queueWindow?.size)
        assertEquals("95", mid.queueWindow?.first()?.id)
        assertEquals("125", mid.queueWindow?.last()?.id)
        assertTrue(mid.queueWindow?.first { it.id == "100" }?.isLiked == true)

        val head = FlowSyncQueueWindow.slice(tracks, currentIndex = 2, includeWindow = true)
        assertEquals(0, head.queueWindowStart)
        assertEquals(28, head.queueWindow?.size)

        val tail = FlowSyncQueueWindow.slice(tracks, currentIndex = 2998, includeWindow = true)
        assertEquals(2993, tail.queueWindowStart)
        assertEquals(7, tail.queueWindow?.size)

        val unchanged = FlowSyncQueueWindow.slice(tracks, currentIndex = 101, includeWindow = false)
        assertNull(unchanged.queueWindow)
        assertEquals(3000, unchanged.totalQueueCount)
    }

    @Test
    fun `RotorSyncDTO caps excludedTrackIds at 30 and recentSeenTrackIds at 100`() {
        val dto = RotorSyncDTO.create(
            isWaveActive = true,
            context = WaveContextDTO("Моя волна", "", listOf("user:onyourwave")),
            excludedTrackIds = (1..50).map { it.toString() },
            recentSeenTrackIds = (1..150).map { it.toString() }
        )
        assertEquals(30, dto.excludedTrackIds.size)
        assertEquals("21", dto.excludedTrackIds.first())
        assertEquals(100, dto.recentSeenTrackIds.size)
        assertEquals("51", dto.recentSeenTrackIds.first())
    }

    @Test
    fun `FlowSyncRevisionGuard rejects stale stateRevision values`() {
        val guard = FlowSyncRevisionGuard()
        assertTrue(guard.shouldAccept(1L))
        assertTrue(guard.shouldAccept(5L))
        assertFalse(guard.shouldAccept(4L))
        assertFalse(guard.shouldAccept(0L))
        assertTrue(guard.shouldAccept(5L))
        assertTrue(guard.shouldAccept(6L))
        assertEquals(6L, guard.lastAppliedRevision)
    }

    @Test
    fun `uidHash and HMAC-SHA256 match canonical protocol formula`() {
        val uidHash = FlowSyncCrypto.computeUidHash(" 123456789 ")
        assertEquals(12, uidHash.length)
        assertEquals("15e2b0d3c338", uidHash)
        assertEquals("", FlowSyncCrypto.computeUidHash("   "))

        val secretBytes = ByteArray(32) { it.toByte() }
        val secretB64 = Base64.getEncoder().encodeToString(secretBytes)
        val nonce = "nonceValue123456"
        val deviceId = "android-uuid-1"
        val hmac = FlowSyncCrypto.computeAuthHMAC(secretB64, nonce, deviceId, uidHash)
        assertNotNull(hmac)

        val expectedMac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secretBytes, "HmacSHA256"))
        }.doFinal((nonce + deviceId + uidHash).toByteArray(Charsets.UTF_8))
        assertEquals(Base64.getEncoder().encodeToString(expectedMac), hmac)
        assertTrue(FlowSyncCrypto.verifyAuthHMAC(secretB64, nonce, deviceId, uidHash, hmac!!))
        assertFalse(FlowSyncCrypto.verifyAuthHMAC(secretB64, "tampered", deviceId, uidHash, hmac))
    }

    @Test
    fun `MdnsDiscoveryManager TXT parsing matches or flags account mismatch`() {
        val localHash = FlowSyncCrypto.computeUidHash("999888")
        val matching = MdnsDiscoveryManager.parseDiscoveredPeer(
            serviceName = "MacBook Pro (abc)",
            host = "192.168.1.50",
            port = 51234,
            attributes = mapOf(
                "v" to "1".toByteArray(),
                "id" to "mac-uuid".toByteArray(),
                "name" to "MacBook Pro".toByteArray(),
                "platform" to "macos".toByteArray(),
                "uidHash" to localHash.toByteArray(),
                "mac" to "AA:BB:CC:DD:EE:FF".toByteArray()
            ),
            localUidHash = localHash
        )
        assertNotNull(matching)
        assertTrue(matching!!.matchesAccount)
        assertFalse(matching.accountMismatch)
        assertEquals("AA:BB:CC:DD:EE:FF", matching.macAddress)

        val mismatched = MdnsDiscoveryManager.parseDiscoveredPeer(
            serviceName = "Other Mac",
            host = "192.168.1.51",
            port = 51235,
            attributes = mapOf(
                "id" to "mac-other".toByteArray(),
                "name" to "Other Mac".toByteArray(),
                "uidHash" to "deadbeef1234".toByteArray()
            ),
            localUidHash = localHash
        )
        assertNotNull(mismatched)
        assertFalse(mismatched!!.matchesAccount)
        assertTrue(mismatched.accountMismatch)
    }

    @Test
    fun `WakeOnLanSender builds valid 102-byte Magic Packet and rejects invalid MAC`() {
        val packet = WakeOnLanSender.buildMagicPacket("AA:BB:CC:DD:EE:FF")
        assertEquals(102, packet.size)
        for (i in 0 until 6) {
            assertEquals(0xFF.toByte(), packet[i])
        }
        val expectedMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        for (rep in 0 until 16) {
            val slice = packet.copyOfRange(6 + rep * 6, 12 + rep * 6)
            assertArrayEquals(expectedMac, slice)
        }

        val failed = runCatching { WakeOnLanSender.buildMagicPacket("invalid-mac") }
        assertTrue(failed.isFailure)
    }

    @Test
    fun `SavedWavesSync and AudioPoolSync payloads round-trip cleanly across Kotlin and Swift contract`() {
        val wavesEnv = FlowSyncEnvelope.of(
            senderId = "android-1",
            stateRevision = 9L,
            payload = FlowSyncPayload.SavedWavesSync(
                SavedWavesSyncPayload(
                    presets = listOf(
                        SavedWavePresetDTO(
                            id = "11111111-1111-1111-1111-111111111111",
                            ownerUid = "777",
                            name = "Синхронизированная",
                            iconRaw = "moon.stars.fill",
                            baseContextSeeds = listOf("user:onyourwave"),
                            baseContextTitle = "Моя волна",
                            baseFallbackStationId = "user:onyourwave",
                            vibeRaw = "default",
                            anchorTracks = listOf(
                                SavedWaveAnchorDTO(
                                    id = "42",
                                    albumId = "99",
                                    title = "Track",
                                    artistName = "Artist"
                                )
                            ),
                            createdAtMs = 1_700_000_000_000L,
                            updatedAtMs = 1_700_000_005_000L
                        )
                    ),
                    deletedPresets = listOf(SavedWaveTombstoneDTO(id = "22222222-2222-2222-2222-222222222222", deletedAtMs = 1_700_000_006_000L))
                )
            )
        )
        val rawWaves = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), wavesEnv)
        val decodedWaves = FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), rawWaves)
        assertTrue(decodedWaves.payload is FlowSyncPayload.SavedWavesSync)
        val wavesPayload = (decodedWaves.payload as FlowSyncPayload.SavedWavesSync).value
        assertEquals(1, wavesPayload.presets.size)
        assertEquals("Синхронизированная", wavesPayload.presets.first().name)
        assertEquals(1, wavesPayload.deletedPresets.size)

        val poolEnv = FlowSyncEnvelope.of(
            senderId = "mac-1",
            stateRevision = 10L,
            payload = FlowSyncPayload.AudioPoolSync(
                AudioPoolSyncPayload(
                    devices = listOf(
                        SharedAudioDeviceDTO(
                            id = "bt:AA:BB:CC:DD:EE:FF",
                            name = "Sony WF-C500",
                            transport = AudioTransportKindDTO.BLUETOOTH,
                            hostPlatform = "both",
                            bluetoothMac = "AA:BB:CC:DD:EE:FF",
                            isConnectedOnMac = true,
                            isConnectedOnAndroid = false,
                            isSelected = true
                        )
                    ),
                    selectedHeadphoneMac = "AA:BB:CC:DD:EE:FF",
                    selectedHeadphoneName = "Sony WF-C500"
                )
            )
        )
        val rawPool = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), poolEnv)
        val decodedPool = FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), rawPool)
        assertTrue(decodedPool.payload is FlowSyncPayload.AudioPoolSync)
        val poolPayload = (decodedPool.payload as FlowSyncPayload.AudioPoolSync).value
        assertEquals("Sony WF-C500", poolPayload.devices.first().name)
        assertEquals("AA:BB:CC:DD:EE:FF", poolPayload.selectedHeadphoneMac)
    }

    @Test
    fun `HandoffReadyPayload and HandoffCommitPayload preserve optional bluetoothReleased compatibility`() {
        val readyWithFlag = FlowSyncEnvelope.of(
            senderId = "mac-1",
            stateRevision = 11L,
            payload = FlowSyncPayload.HandoffReady(
                HandoffReadyPayload(
                    ready = true,
                    preparedPositionMs = 4200L,
                    bluetoothReleased = true
                )
            )
        )
        val rawReady = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), readyWithFlag)
        val decodedReady = FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), rawReady)
        assertEquals(true, (decodedReady.payload as FlowSyncPayload.HandoffReady).value.bluetoothReleased)

        val legacyReadyJson = """{"ready":true,"preparedPositionMs":4200}"""
        val decodedLegacy = FlowSyncJson.decodeFromString(HandoffReadyPayload.serializer(), legacyReadyJson)
        assertNull(decodedLegacy.bluetoothReleased)

        val commitWithFlag = HandoffCommitPayload(
            newOwnerId = "android-1",
            exactPositionMs = 5500L,
            wasPlaying = true,
            bluetoothReleased = false
        )
        val rawCommit = FlowSyncJson.encodeToString(HandoffCommitPayload.serializer(), commitWithFlag)
        val decodedCommit = FlowSyncJson.decodeFromString(HandoffCommitPayload.serializer(), rawCommit)
        assertEquals(false, decodedCommit.bluetoothReleased)
    }
}
