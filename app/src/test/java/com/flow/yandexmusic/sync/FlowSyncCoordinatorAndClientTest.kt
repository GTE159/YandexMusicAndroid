package com.flow.yandexmusic.sync

import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.UUID

class FlowSyncCoordinatorAndClientTest {

    private class InMemoryVaultStorage : FlowSyncVaultStorage {
        private var deviceId = "android-test-uuid"
        private var peersJson: String? = null
        override fun getOrCreateFlowSyncDeviceId(): String = deviceId
        override fun getFlowSyncPairedPeersJson(): String? = peersJson
        override fun saveFlowSyncPairedPeersJson(json: String) {
            peersJson = json
        }
        override fun clearFlowSyncPairedPeers() {
            peersJson = null
        }
    }

    @Test
    fun `computeCompensatedPositionMs compensates RTT and elapsed time only while playing`() {
        val playingPos = FlowSyncCoordinator.computeCompensatedPositionMs(
            snapshotPositionMs = 10_000L,
            durationMs = 180_000L,
            isPlaying = true,
            rttMs = 40.0,
            elapsedSinceAnchorMs = 500L,
            playbackRate = 1.0
        )
        assertEquals(10_520L, playingPos)

        val pausedPos = FlowSyncCoordinator.computeCompensatedPositionMs(
            snapshotPositionMs = 10_000L,
            durationMs = 180_000L,
            isPlaying = false,
            rttMs = 40.0,
            elapsedSinceAnchorMs = 5_000L,
            playbackRate = 0.0
        )
        assertEquals(10_000L, pausedPos)

        val clampedPos = FlowSyncCoordinator.computeCompensatedPositionMs(
            snapshotPositionMs = 179_500L,
            durationMs = 180_000L,
            isPlaying = true,
            rttMs = 100.0,
            elapsedSinceAnchorMs = 2_000L,
            playbackRate = 1.0
        )
        assertEquals(180_000L, clampedPos)
    }

    @Test
    fun `resolveReconnectOwner follows Last Active Play Wins`() {
        val localIdle = PlaybackStateSnapshot.empty("android-1")
        val remotePlaying = PlaybackStateSnapshot.empty("mac-1").copy(
            isPlaying = true,
            lastPlayActionAtMs = 2_000L
        )
        assertEquals(
            "mac-1",
            FlowSyncCoordinator.resolveReconnectOwner(localIdle, remotePlaying, "android-1", "mac-1")
        )

        val localPlayingNewer = PlaybackStateSnapshot.empty("android-1").copy(
            isPlaying = true,
            lastPlayActionAtMs = 5_000L
        )
        assertEquals(
            "android-1",
            FlowSyncCoordinator.resolveReconnectOwner(localPlayingNewer, remotePlaying, "android-1", "mac-1")
        )

        val remotePlayingNewer = remotePlaying.copy(lastPlayActionAtMs = 9_000L)
        assertEquals(
            "mac-1",
            FlowSyncCoordinator.resolveReconnectOwner(localPlayingNewer, remotePlayingNewer, "android-1", "mac-1")
        )

        // Deterministic tie-breaker when timestamps are equal: min(localDeviceId, remoteDeviceId)
        val tiedLocal = PlaybackStateSnapshot.empty("mac-1").copy(isPlaying = true, lastPlayActionAtMs = 5_000L)
        val tiedRemote = PlaybackStateSnapshot.empty("android-1").copy(isPlaying = true, lastPlayActionAtMs = 5_000L)
        assertEquals(
            "android-1",
            FlowSyncCoordinator.resolveReconnectOwner(tiedLocal, tiedRemote, "mac-1", "android-1")
        )
        assertEquals(
            "android-1",
            FlowSyncCoordinator.resolveReconnectOwner(tiedRemote, tiedLocal, "android-1", "mac-1")
        )
    }

    @Test
    fun `FlowSyncClient completes PIN pairing, saves secret, and authenticates reconnect via HMAC`() = runBlocking {
        val server = MockWebServer()
        val sharedSecretBytes = ByteArray(32) { (it + 7).toByte() }
        val sharedSecretB64 = Base64.getEncoder().encodeToString(sharedSecretBytes)
        val uid = "5551234"
        val uidHash = FlowSyncCrypto.computeUidHash(uid)
        val serverId = "mac-server-1"
        val nonce = "bm9uY2UtMTYtYnl0ZXM="

        val receivedPairPin = CompletableDeferred<String>()
        val receivedAuthHmac = CompletableDeferred<String>()

        // 1st connection: pairing
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val challenge = FlowSyncEnvelope.of(
                        senderId = serverId,
                        payload = FlowSyncPayload.AuthChallenge(AuthChallengePayload(nonce, serverId))
                    )
                    webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), challenge))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), text)
                    val req = (env.payload as FlowSyncPayload.PairRequest).value
                    receivedPairPin.complete(req.pin)
                    val confirm = FlowSyncEnvelope.of(
                        senderId = serverId,
                        replyTo = env.msgId,
                        payload = FlowSyncPayload.PairConfirm(
                            PairConfirmPayload(
                                accepted = true,
                                serverDeviceId = serverId,
                                serverName = "MacBook Pro",
                                serverMacAddress = "AA:BB:CC:DD:EE:FF",
                                sharedSecret = sharedSecretB64
                            )
                        )
                    )
                    webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), confirm))
                    val authOk = FlowSyncEnvelope.of(
                        senderId = serverId,
                        stateRevision = 1L,
                        payload = FlowSyncPayload.AuthOk(
                            AuthOkPayload(
                                stateSnapshot = PlaybackStateSnapshot.empty(serverId),
                                capabilities = FlowSyncCapabilities()
                            )
                        )
                    )
                    webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), authOk))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            })
        )

        // 2nd connection: reconnect challenge-response
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val challenge = FlowSyncEnvelope.of(
                        senderId = serverId,
                        payload = FlowSyncPayload.AuthChallenge(AuthChallengePayload(nonce, serverId))
                    )
                    webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), challenge))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), text)
                    val resp = (env.payload as FlowSyncPayload.AuthResponse).value
                    receivedAuthHmac.complete(resp.hmac)
                    val verified = FlowSyncCrypto.verifyAuthHMAC(
                        sharedSecretBase64 = sharedSecretB64,
                        nonce = nonce,
                        deviceId = resp.deviceId,
                        uidHash = resp.uidHash,
                        candidateHmacBase64 = resp.hmac
                    )
                    if (verified) {
                        val authOk = FlowSyncEnvelope.of(
                            senderId = serverId,
                            stateRevision = 2L,
                            payload = FlowSyncPayload.AuthOk(
                                AuthOkPayload(
                                    stateSnapshot = PlaybackStateSnapshot.empty(serverId).copy(isPlaying = true),
                                    capabilities = FlowSyncCapabilities()
                                )
                            )
                        )
                        webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), authOk))
                    } else {
                        webSocket.close(FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED, "INVALID_HMAC")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            })
        )

        server.start()
        try {
            val storage = InMemoryVaultStorage()
            val keyStore = FlowSyncKeyStore(storage)
            val client = FlowSyncClient(
                context = null,
                keyStore = keyStore,
                userIdProvider = CurrentUserIdProvider { uid }
            )
            val endpoint = FlowSyncEndpoint(
                deviceId = serverId,
                displayName = "MacBook Pro",
                host = server.hostName,
                port = server.port,
                uidHash = uidHash,
                macAddress = "AA:BB:CC:DD:EE:FF"
            )

            val pairedDeferred = CompletableDeferred<PairedPeerRecord>()
            val connectedDeferred = CompletableDeferred<FlowSyncTransportEvent.PeerConnected>()
            val job1 = launch {
                client.events.collect { ev ->
                    if (ev is FlowSyncTransportEvent.PeerPaired && !pairedDeferred.isCompleted) {
                        pairedDeferred.complete(ev.peer)
                    }
                    if (ev is FlowSyncTransportEvent.PeerConnected && !connectedDeferred.isCompleted) {
                        connectedDeferred.complete(ev)
                    }
                }
            }

            client.pair(endpoint, "123456")
            withTimeout(5_000L) {
                assertEquals("123456", receivedPairPin.await())
                val peer = pairedDeferred.await()
                assertEquals(sharedSecretB64, peer.sharedSecret)
                val connected = connectedDeferred.await()
                assertEquals(serverId, connected.peerId)
            }
            job1.cancel()
            client.disconnect("TEST_SWITCH")

            val reconnectedDeferred = CompletableDeferred<FlowSyncTransportEvent.PeerConnected>()
            val job2 = launch {
                val ev = client.events.filterIsInstance<FlowSyncTransportEvent.PeerConnected>().first()
                reconnectedDeferred.complete(ev)
            }

            client.connect(endpoint)
            withTimeout(5_000L) {
                val hmac = receivedAuthHmac.await()
                assertNotNull(hmac)
                val reconnected = reconnectedDeferred.await()
                assertTrue(reconnected.initialSnapshot.isPlaying)
            }
            job2.cancel()
            client.disconnect("DONE")
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `FlowSyncClient rejects account mismatch close code 4002 without reconnect loop`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.close(FlowSyncConstants.CLOSE_CODE_ACCOUNT_MISMATCH, "ACCOUNT_MISMATCH")
                }
            })
        )
        server.start()
        try {
            val storage = InMemoryVaultStorage()
            val keyStore = FlowSyncKeyStore(storage)
            val client = FlowSyncClient(
                context = null,
                keyStore = keyStore,
                userIdProvider = CurrentUserIdProvider { "111" }
            )
            val endpoint = FlowSyncEndpoint(
                deviceId = "mac-1",
                displayName = "Mac",
                host = server.hostName,
                port = server.port,
                uidHash = "deadbeef1234"
            )
            val rejected = withTimeout(5_000L) {
                var result: FlowSyncTransportEvent.AuthenticationRejected? = null
                val job = launch {
                    result = client.events.filterIsInstance<FlowSyncTransportEvent.AuthenticationRejected>().first()
                }
                client.connect(endpoint)
                job.join()
                result
            }
            assertEquals(FlowSyncConstants.CLOSE_CODE_ACCOUNT_MISMATCH, rejected?.closeCode)
            assertTrue(client.state.value is FlowSyncTransportState.Failed)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `FlowSyncClient treats auth timeout 4003 as transient reconnect rather than fatal auth failure`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.close(FlowSyncConstants.CLOSE_CODE_AUTH_TIMEOUT, "AUTH_TIMEOUT")
                }
            })
        )
        server.start()
        try {
            val storage = InMemoryVaultStorage()
            val keyStore = FlowSyncKeyStore(storage)
            val client = FlowSyncClient(
                context = null,
                keyStore = keyStore,
                userIdProvider = CurrentUserIdProvider { "111" }
            )
            val endpoint = FlowSyncEndpoint(
                deviceId = "mac-1",
                displayName = "Mac",
                host = server.hostName,
                port = server.port,
                uidHash = "deadbeef1234"
            )
            val authRejectedEvents = mutableListOf<FlowSyncTransportEvent.AuthenticationRejected>()
            val reconnectingDeferred = CompletableDeferred<FlowSyncTransportState.Reconnecting>()
            val job = launch {
                client.events.collect { ev ->
                    if (ev is FlowSyncTransportEvent.AuthenticationRejected) {
                        authRejectedEvents.add(ev)
                    } else if (ev is FlowSyncTransportEvent.StateChanged && ev.state is FlowSyncTransportState.Reconnecting) {
                        reconnectingDeferred.complete(ev.state as FlowSyncTransportState.Reconnecting)
                    }
                }
            }
            client.connect(endpoint)
            val reconnecting = withTimeout(5_000L) { reconnectingDeferred.await() }
            assertEquals(1, reconnecting.attempt)
            assertTrue(authRejectedEvents.isEmpty())
            job.cancel()
            client.disconnect("DONE")
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `resolvePeerCoverFileForChannel returns null on LAN and NONE and returns file only on BLE`() = runBlocking {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "flowsync_coord_cover_test_${UUID.randomUUID()}")
        try {
            val mgr = FlowSyncAssetManager(
                cacheDir = tmpDir,
                offlineStorageStore = null,
                flowImagePipeline = null,
                networkClient = null,
                okHttpClient = null
            )
            val coverUri = "avatars.yandex.net/get-music-content/7/7/%%"
            mgr.requestSender = { req ->
                mgr.handleIncomingAssetResponse(
                    AssetResponsePayload(
                        requestId = req.requestId,
                        kind = req.kind,
                        trackId = req.trackId,
                        coverUri = req.coverUri,
                        found = true,
                        mimeType = "image/jpeg",
                        dataBase64 = Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
                    )
                )
                true
            }
            assertNotNull(mgr.fetchCoverFromPeer("777", coverUri, preferL2cap = false))

            assertNull(FlowSyncCoordinator.resolvePeerCoverFileForChannel(FlowSyncChannelKind.LAN, mgr, coverUri, "777"))
            assertNull(FlowSyncCoordinator.resolvePeerCoverFileForChannel(FlowSyncChannelKind.NONE, mgr, coverUri, "777"))
            val bleFile = FlowSyncCoordinator.resolvePeerCoverFileForChannel(FlowSyncChannelKind.BLE, mgr, coverUri, "777")
            assertNotNull(bleFile)
            assertTrue(bleFile!!.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `shouldRestoreLocalOnPeerDisconnect returns true after disconnect grace`() {
        assertTrue(FlowSyncCoordinator.shouldRestoreLocalOnPeerDisconnect())
    }
}
