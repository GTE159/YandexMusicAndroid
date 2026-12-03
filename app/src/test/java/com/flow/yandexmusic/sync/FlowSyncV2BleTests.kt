package com.flow.yandexmusic.sync

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FlowSyncV2BleTests {

    private companion object {
        const val FIXED_SECRET_BASE64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
        const val FIXED_NONCE = "Zmxvd3N5bmNub25jZTE2"
        val FIXED_VECTOR_JSON = """
            {"v":1,"type":"command","msgId":"vec-1","replyTo":null,"senderId":"android-1","stateRevision":42,"sentAtMs":1700000000000,"payload":{"action":"play","note":"Cross-platform FlowSync v2 Raw DEFLATE + AES-256-GCM test vector repeated repeated repeated repeated repeated"}}
        """.trimIndent()
    }

    @Test
    fun smallPacketRoundTripsWithoutCompression() {
        val smallJson = """{"v":1,"type":"ping","msgId":"m1","senderId":"mac-1","stateRevision":1,"sentAtMs":100,"payload":{"clientTimeMs":100}}"""
            .toByteArray(Charsets.UTF_8)
        assertTrue(smallJson.size < FlowSyncBleFraming.COMPRESSION_THRESHOLD_BYTES)

        val txCrypto = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = true)
        val rxCrypto = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = false)

        val chunks = FlowSyncBleFraming.encode(
            envelopeData = smallJson,
            highPriority = true,
            msgSeq = 7,
            negotiatedMtu = 247,
            crypto = txCrypto
        )
        assertEquals(1, chunks.size)
        val flags = chunks[0][1].toInt() and 0xFF
        assertEquals(0, flags and FlowSyncBleFraming.FLAG_COMPRESSED)
        assertNotEquals(0, flags and FlowSyncBleFraming.FLAG_ENCRYPTED)
        assertNotEquals(0, flags and FlowSyncBleFraming.FLAG_HIGH_PRIORITY)

        val reassembler = FlowSyncBleReassembler()
        val decoded = reassembler.feed(chunks[0], rxCrypto)
        assertArrayEquals(smallJson, decoded)
    }

    @Test
    fun largeSnapshotWith31TracksRoundTripsWithRawDeflate() {
        val tracks = (0 until 31).map { idx ->
            SyncTrackDTO(
                id = "track-$idx",
                albumId = "album-$idx",
                title = "Song Title $idx with enough characters to compress",
                version = null,
                artistNames = listOf("Artist $idx"),
                artistIds = listOf("artist-$idx"),
                coverUri = "avatars.yandex.net/get-music-content/$idx/%%",
                durationMs = 210_000L,
                hasLyrics = true,
                isLiked = idx % 2 == 0
            )
        }
        val snapshot = PlaybackStateSnapshot(
            activeOwnerId = "mac-1",
            isPlaying = true,
            isBuffering = false,
            positionMs = 45_000L,
            durationMs = 210_000L,
            playbackRate = 1.0,
            volume = 0.75f,
            isVolumeFixed = false,
            repeatMode = FlowSyncRepeatMode.OFF,
            isShuffled = false,
            currentTrack = tracks.first(),
            queueWindowStart = 0,
            queueWindow = tracks,
            totalQueueCount = 31,
            queueVersion = 3L,
            audioOutputInfo = AudioOutputInfoDTO(
                deviceName = "Built-in Output",
                transport = AudioTransportKindDTO.BUILT_IN
            )
        )
        val env = FlowSyncEnvelope.of(
            senderId = "mac-1",
            stateRevision = 10L,
            sentAtMs = 123_456L,
            payload = FlowSyncPayload.StateSync(snapshot)
        )
        val jsonBytes = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env).toByteArray(Charsets.UTF_8)
        assertTrue(jsonBytes.size > 4000)

        val txCrypto = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = true)
        val rxCrypto = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = false)

        val chunks = FlowSyncBleFraming.encode(
            envelopeData = jsonBytes,
            highPriority = false,
            msgSeq = 12,
            negotiatedMtu = 185,
            crypto = txCrypto
        )
        assertTrue(chunks.size >= 2)
        assertNotEquals(0, (chunks[0][1].toInt() and 0xFF) and FlowSyncBleFraming.FLAG_COMPRESSED)

        val reassembler = FlowSyncBleReassembler()
        var decoded: ByteArray? = null
        for (chunk in chunks) {
            decoded = reassembler.feed(chunk, rxCrypto)
        }
        assertArrayEquals(jsonBytes, decoded)
    }

    @Test
    fun crossPlatformVectorMatchesRawDeflateAesGcmAndHeader() {
        val jsonBytes = FIXED_VECTOR_JSON.toByteArray(Charsets.UTF_8)
        val rawDeflate = FlowSyncBleFraming.compressRawDeflate(jsonBytes)
        // Raw DEFLATE RFC 1951 has NO 0x78 zlib header
        assertNotEquals(0x78.toByte(), rawDeflate[0])
        assertTrue(rawDeflate.size < jsonBytes.size)

        val androidTx = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = false)
        val macRx = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = true)

        val chunks = FlowSyncBleFraming.encode(
            envelopeData = jsonBytes,
            highPriority = true,
            msgSeq = 0x0102,
            negotiatedMtu = 247,
            crypto = androidTx
        )
        assertEquals(1, chunks.size)
        val frame = chunks[0]
        assertEquals(0xF2.toByte(), frame[0])
        assertEquals(0x07.toByte(), frame[1]) // COMPRESSED | ENCRYPTED | HIGH_PRIORITY
        assertEquals(0x01.toByte(), frame[2])
        assertEquals(0x02.toByte(), frame[3])
        assertEquals(0x00.toByte(), frame[4])
        assertEquals(0x00.toByte(), frame[5])
        assertEquals(0x00.toByte(), frame[6])
        assertEquals(0x01.toByte(), frame[7])
        // Nonce direction byte for Android->Mac must be 0x02, counter 1
        assertEquals(0x02.toByte(), frame[8])
        assertEquals(0x01.toByte(), frame[19])

        val reassembler = FlowSyncBleReassembler()
        val decoded = reassembler.feed(frame, macRx)
        assertArrayEquals(jsonBytes, decoded)
    }

    @Test
    fun minimumMtu23SplitsIntoMoreThan300Chunks() {
        var state = 0x123456789ABCDEF0L
        val raw = ByteArray(3800) {
            state = state xor (state shl 13)
            state = state xor (state ushr 7)
            state = state xor (state shl 17)
            (state and 0xFFL).toByte()
        }
        val chunks = FlowSyncBleFraming.encode(
            envelopeData = raw,
            highPriority = false,
            msgSeq = 99,
            negotiatedMtu = 23,
            crypto = null
        )
        assertTrue(chunks.size > 300)
        chunks.forEach { assertTrue(it.size <= 20) }

        val reassembler = FlowSyncBleReassembler()
        var decoded: ByteArray? = null
        for (chunk in chunks.reversed()) {
            decoded = reassembler.feed(chunk, null)
        }
        assertArrayEquals(raw, decoded)
    }

    @Test
    fun reassemblerHandlesOutOfOrderDuplicatesBadMagicAndExpiredBuffers() {
        val payload = ByteArray(120) { 0x41 }
        val chunks = FlowSyncBleFraming.encode(
            envelopeData = payload,
            highPriority = false,
            msgSeq = 5,
            negotiatedMtu = 23,
            crypto = null
        )
        assertEquals(10, chunks.size)

        var nowMs = 1_000L
        val reassembler = FlowSyncBleReassembler { nowMs }

        val badMagic = chunks[0].copyOf().apply { this[0] = 0xAA.toByte() }
        assertNull(reassembler.feed(badMagic, null))
        assertEquals(0, reassembler.activeBufferCount)

        assertNull(reassembler.feed(chunks[0], null))
        assertEquals(1, reassembler.activeBufferCount)

        nowMs = 15_000L
        val small = FlowSyncBleFraming.encode(byteArrayOf(1, 2, 3), false, 6, 247, null)[0]
        assertArrayEquals(byteArrayOf(1, 2, 3), reassembler.feed(small, null))
        assertEquals(0, reassembler.activeBufferCount)

        nowMs = 20_000L
        assertNull(reassembler.feed(chunks[2], null))
        assertNull(reassembler.feed(chunks[2], null)) // duplicate ignored
        var out: ByteArray? = null
        for (idx in chunks.indices) {
            if (idx == 2) continue
            out = reassembler.feed(chunks[idx], null)
        }
        assertArrayEquals(payload, out)
    }

    @Test
    fun replayProtectionRejectsSameOrLowerRxCounter() {
        val tx = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = true)
        val rx = FlowSyncBleCrypto(FIXED_SECRET_BASE64, FIXED_NONCE, isServer = false)
        val json = """{"v":1}""".toByteArray(Charsets.UTF_8)

        val chunks1 = FlowSyncBleFraming.encode(json, true, 1, 247, tx)
        val chunks2 = FlowSyncBleFraming.encode(json, true, 2, 247, tx)

        val reassembler = FlowSyncBleReassembler()
        assertArrayEquals(json, reassembler.feed(chunks2[0], rx))

        try {
            reassembler.feed(chunks1[0], rx)
            fail("Expected replay exception for lower counter")
        } catch (_: FlowSyncBleFramingException) {
            // expected
        }
        try {
            reassembler.feed(chunks2[0], rx)
            fail("Expected replay exception for duplicate counter")
        } catch (_: FlowSyncBleFramingException) {
            // expected
        }
    }

    private class FakeTransport : FlowSyncTransport {
        private val _state = MutableStateFlow<FlowSyncTransportState>(FlowSyncTransportState.Stopped)
        override val state: StateFlow<FlowSyncTransportState> = _state.asStateFlow()

        private val _events = MutableSharedFlow<FlowSyncTransportEvent>(extraBufferCapacity = 32)
        override val events: Flow<FlowSyncTransportEvent> = _events.asSharedFlow()

        val sent = mutableListOf<FlowSyncEnvelope>()
        var connectCalls: Int = 0

        override suspend fun connect(endpoint: FlowSyncEndpoint) {
            connectCalls += 1
            _state.value = FlowSyncTransportState.Connecting
        }

        override suspend fun pair(endpoint: FlowSyncEndpoint, pin: String) {
            _state.value = FlowSyncTransportState.Pairing(endpoint.deviceId, endpoint.displayName)
        }

        override suspend fun disconnect(reason: String?) {
            _state.value = FlowSyncTransportState.Stopped
        }

        override suspend fun send(envelope: FlowSyncEnvelope) {
            sent.add(envelope)
        }

        suspend fun emit(event: FlowSyncTransportEvent) {
            _events.emit(event)
        }
    }

    @Test
    fun hybridTransportSwitchesSeamlesslyAndDeduplicatesMsgId() = runBlocking {
        val lan = FakeTransport()
        val ble = FakeTransport()
        val hybrid = HybridFlowSyncTransport(
            context = null,
            lanClient = lan,
            bleClient = ble,
            wifiAvailableProvider = { false },
            lanFailoverDelayMs = 100L,
            lanDisconnectGraceMs = 100L,
            bleUpgradeCloseDelayMs = 50L
        )

        val collected = mutableListOf<FlowSyncTransportEvent>()
        val job = launch {
            hybrid.events.collect { collected.add(it) }
        }

        val endpoint = FlowSyncEndpoint("mac-1", "MacBook", "192.168.1.10", 47821, "abc")
        hybrid.connect(endpoint)
        delay(20)

        val snap = PlaybackStateSnapshot.empty("mac-1")
        val caps = FlowSyncCapabilities(supportsBleTransport = true)
        ble.emit(FlowSyncTransportEvent.PeerConnected("mac-1", "MacBook", snap, caps))
        delay(30)
        assertEquals(FlowSyncChannelKind.BLE, hybrid.activeChannel.value)

        // Seamless upgrade BLE -> LAN
        lan.emit(FlowSyncTransportEvent.PeerConnected("mac-1", "MacBook", snap, caps))
        delay(30)
        assertEquals(FlowSyncChannelKind.LAN, hybrid.activeChannel.value)

        // Duplicate msgId across LAN & BLE
        val cmd = FlowSyncEnvelope.of(
            senderId = "mac-1",
            msgId = "dup-msg-1",
            payload = FlowSyncPayload.Command(CommandPayload.next())
        )
        lan.emit(FlowSyncTransportEvent.MessageReceived("mac-1", cmd))
        ble.emit(FlowSyncTransportEvent.MessageReceived("mac-1", cmd))
        delay(30)

        val disconnectEvents = collected.filterIsInstance<FlowSyncTransportEvent.PeerDisconnected>()
        assertTrue(disconnectEvents.isEmpty())

        val msgEvents = collected.filterIsInstance<FlowSyncTransportEvent.MessageReceived>()
            .filter { it.envelope.msgId == "dup-msg-1" }
        assertEquals(1, msgEvents.size)

        job.cancel()
        hybrid.disconnect("TEST_END")
    }

    @Test
    fun mergeDiscoveredPeersCombinesLanAndBleByDeviceId() {
        val lan = listOf(
            DiscoveredFlowSyncPeer(
                serviceName = "Mac",
                deviceId = "mac-1",
                displayName = "MacBook Pro",
                platform = "macos",
                host = "192.168.1.50",
                port = 47821,
                uidHash = "abcdef123456",
                matchesAccount = true,
                availableViaLan = true,
                availableViaBle = false
            )
        )
        val ble = listOf(
            DiscoveredFlowSyncPeer(
                serviceName = "ble:mac-1",
                deviceId = "mac-1",
                displayName = "MacBook Pro",
                platform = "macos",
                host = "",
                port = 47821,
                uidHash = "abcdef123456",
                matchesAccount = true,
                availableViaLan = false,
                availableViaBle = true,
                bleAddress = "AA:BB:CC:DD:EE:FF"
            ),
            DiscoveredFlowSyncPeer(
                serviceName = "ble:mac-2",
                deviceId = "mac-2",
                displayName = "Mac Studio",
                platform = "macos",
                host = "",
                port = 47821,
                uidHash = "abcdef123456",
                matchesAccount = true,
                availableViaLan = false,
                availableViaBle = true,
                bleAddress = "11:22:33:44:55:66"
            )
        )

        val merged = FlowSyncCoordinator.mergeDiscoveredPeers(lan, ble)
        assertEquals(2, merged.size)
        val first = merged.first { it.deviceId == "mac-1" }
        assertTrue(first.availableViaLan)
        assertTrue(first.availableViaBle)
        assertEquals("192.168.1.50", first.host)
        assertEquals("AA:BB:CC:DD:EE:FF", first.bleAddress)

        val second = merged.first { it.deviceId == "mac-2" }
        assertFalse(second.availableViaLan)
        assertTrue(second.availableViaBle)
    }

    @Test
    fun hybridTransportWifiLossFailoverAndWifiReturnUpgrade() = runBlocking {
        var wifiAvailable = true
        val lan = FakeTransport()
        val ble = FakeTransport()
        val hybrid = HybridFlowSyncTransport(
            context = null,
            lanClient = lan,
            bleClient = ble,
            wifiAvailableProvider = { wifiAvailable },
            lanFailoverDelayMs = 5_000L,
            lanDisconnectGraceMs = 100L,
            bleUpgradeCloseDelayMs = 50L
        )

        val endpoint = FlowSyncEndpoint("mac-1", "MacBook", "192.168.1.10", 47821, "a1b2c3d4e5f6")
        val snap = PlaybackStateSnapshot.empty("mac-1")
        val caps = FlowSyncCapabilities(supportsBleTransport = true)

        hybrid.connect(endpoint)
        delay(20)
        lan.emit(FlowSyncTransportEvent.PeerConnected("mac-1", "MacBook", snap, caps))
        delay(20)
        assertEquals(FlowSyncChannelKind.LAN, hybrid.activeChannel.value)

        // Emulate Wi-Fi loss -> immediate failover to BLE, even if LAN emits multiple Reconnecting states
        wifiAvailable = false
        hybrid.handleWifiLost()
        delay(20)
        assertEquals(1, ble.connectCalls)

        lan.emit(FlowSyncTransportEvent.StateChanged(FlowSyncTransportState.Reconnecting(1, "lost")))
        lan.emit(FlowSyncTransportEvent.StateChanged(FlowSyncTransportState.Reconnecting(2, "lost")))
        delay(20)
        assertEquals(1, ble.connectCalls)

        ble.emit(FlowSyncTransportEvent.PeerConnected("mac-1", "MacBook", snap, caps))
        lan.emit(FlowSyncTransportEvent.PeerDisconnected("mac-1", "WIFI_LOST", null))
        delay(30)
        assertEquals(FlowSyncChannelKind.BLE, hybrid.activeChannel.value)

        // Emulate Wi-Fi return + endpoint update -> automatic upgrade BLE -> LAN
        val lanConnectsBefore = lan.connectCalls
        wifiAvailable = true
        hybrid.handleWifiAvailable()
        hybrid.updateEndpointAndReconnectIfNeeded(endpoint.copy(host = "192.168.1.25"))
        delay(20)
        assertTrue(lan.connectCalls > lanConnectsBefore)

        lan.emit(FlowSyncTransportEvent.PeerConnected("mac-1", "MacBook", snap, caps))
        delay(30)
        assertEquals(FlowSyncChannelKind.LAN, hybrid.activeChannel.value)

        hybrid.disconnect("TEST_END")
    }

    @Test
    fun bleDiscoveryFlwPrefixMatchesFourAndSixCharPrefixes() {
        val fullUidHash = "a1b2c3d4e5f6"
        assertTrue(BleDiscoveryManager.flwPrefixMatches("a1b2", fullUidHash))
        assertTrue(BleDiscoveryManager.flwPrefixMatches("A1B2", fullUidHash))
        assertTrue(BleDiscoveryManager.flwPrefixMatches("a1b2c3", fullUidHash))
        assertFalse(BleDiscoveryManager.flwPrefixMatches("ffff", fullUidHash))
        assertFalse(BleDiscoveryManager.flwPrefixMatches("a1b", fullUidHash))
        assertEquals("a1b2", BleDiscoveryManager.parseFlwPrefix("FLW:a1b2"))
    }
}
