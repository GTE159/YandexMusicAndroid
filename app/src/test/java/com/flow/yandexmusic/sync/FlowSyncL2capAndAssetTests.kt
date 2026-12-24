package com.flow.yandexmusic.sync

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class FlowSyncL2capAndAssetTests {

    @Test
    fun l2capRoundTrip32KbJpegAndCompressedLrc() {
        val secret = Base64.getEncoder().encodeToString(ByteArray(32) { 0x5A })
        val nonce = "test-l2cap-nonce-123"
        val tx = FlowSyncL2capCrypto(secret, nonce, isServer = true)
        val rx = FlowSyncL2capCrypto(secret, nonce, isServer = false)

        // 1) 32 KB JPEG -> FLAG_COMPRESSED == 0
        val jpegBytes = ByteArray(32 * 1024) { (it and 0xFF).toByte() }
        val coverMeta = L2capAssetMeta(
            requestId = "req-cover-1",
            kind = FlowSyncAssetKind.COVER,
            trackId = "12345",
            coverUri = "avatars.yandex.net/get-music-content/1/2/%%",
            mimeType = "image/jpeg"
        )
        val coverFrame = FlowSyncL2capFraming.encodeAssetData(coverMeta, jpegBytes, tx)
        assertEquals(FlowSyncL2capFraming.MAGIC_BYTE, coverFrame[0])
        assertEquals(FlowSyncL2capFraming.FRAME_ASSET_DATA, coverFrame[1].toInt() and 0xFF)
        assertNotEquals(0, coverFrame[2].toInt() and FlowSyncL2capFraming.FLAG_ENCRYPTED)
        assertEquals(0, coverFrame[2].toInt() and FlowSyncL2capFraming.FLAG_COMPRESSED)

        val bodyLen1 = ((coverFrame[4].toInt() and 0xFF) shl 24) or
            ((coverFrame[5].toInt() and 0xFF) shl 16) or
            ((coverFrame[6].toInt() and 0xFF) shl 8) or
            (coverFrame[7].toInt() and 0xFF)
        val decoded1 = FlowSyncL2capFraming.decodeFrame(
            frameType = coverFrame[1].toInt() and 0xFF,
            flags = coverFrame[2].toInt() and 0xFF,
            encryptedBody = coverFrame.copyOfRange(8, 8 + bodyLen1),
            crypto = rx
        ) as FlowSyncL2capDecodedFrame.AssetData
        assertEquals(coverMeta, decoded1.meta)
        assertArrayEquals(jpegBytes, decoded1.data)

        // 2) LRC text -> FLAG_COMPRESSED == 1
        val lrcBytes = "[00:12.34] La la la FlowSync v2.1\n".repeat(30).toByteArray(Charsets.UTF_8)
        val lrcMeta = L2capAssetMeta(
            requestId = "req-lrc-1",
            kind = FlowSyncAssetKind.LYRICS_LRC,
            trackId = "12345",
            coverUri = null,
            mimeType = "text/plain; charset=utf-8"
        )
        val lrcFrame = FlowSyncL2capFraming.encodeAssetData(lrcMeta, lrcBytes, tx)
        assertNotEquals(0, lrcFrame[2].toInt() and FlowSyncL2capFraming.FLAG_COMPRESSED)

        val bodyLen2 = ((lrcFrame[4].toInt() and 0xFF) shl 24) or
            ((lrcFrame[5].toInt() and 0xFF) shl 16) or
            ((lrcFrame[6].toInt() and 0xFF) shl 8) or
            (lrcFrame[7].toInt() and 0xFF)
        val decoded2 = FlowSyncL2capFraming.decodeFrame(
            frameType = lrcFrame[1].toInt() and 0xFF,
            flags = lrcFrame[2].toInt() and 0xFF,
            encryptedBody = lrcFrame.copyOfRange(8, 8 + bodyLen2),
            crypto = rx
        ) as FlowSyncL2capDecodedFrame.AssetData
        assertEquals(lrcMeta, decoded2.meta)
        assertArrayEquals(lrcBytes, decoded2.data)
    }

    @Test
    fun l2capRejectsReplayWrongDirectionAndOversizedBody() {
        val secret = Base64.getEncoder().encodeToString(ByteArray(32) { 0x3C })
        val nonce = "nonce-sec"
        val tx = FlowSyncL2capCrypto(secret, nonce, isServer = true)
        val rx = FlowSyncL2capCrypto(secret, nonce, isServer = false)

        val meta = L2capAssetMeta("r1", FlowSyncAssetKind.COVER_THUMB, "1", mimeType = "image/jpeg")
        val frame = FlowSyncL2capFraming.encodeAssetData(meta, byteArrayOf(1, 2, 3), tx)
        val body = frame.copyOfRange(8, frame.size)
        val flags = frame[2].toInt() and 0xFF

        FlowSyncL2capFraming.decodeFrame(FlowSyncL2capFraming.FRAME_ASSET_DATA, flags, body, rx)

        // Replay must fail
        var replayFailed = false
        try {
            FlowSyncL2capFraming.decodeFrame(FlowSyncL2capFraming.FRAME_ASSET_DATA, flags, body, rx)
        } catch (_: FlowSyncBleFramingException) {
            replayFailed = true
        }
        assertTrue(replayFailed)

        // Wrong direction
        var wrongDirFailed = false
        try {
            FlowSyncL2capFraming.decodeFrame(FlowSyncL2capFraming.FRAME_ASSET_DATA, flags, body, tx)
        } catch (_: FlowSyncBleFramingException) {
            wrongDirFailed = true
        }
        assertTrue(wrongDirFailed)

        // Oversized > 256 KB
        var oversizedFailed = false
        try {
            FlowSyncL2capFraming.decodeFrame(
                FlowSyncL2capFraming.FRAME_ASSET_DATA,
                FlowSyncL2capFraming.FLAG_ENCRYPTED,
                ByteArray(FlowSyncL2capFraming.MAX_ENCRYPTED_BODY_BYTES + 1),
                rx
            )
        } catch (_: FlowSyncBleFramingException) {
            oversizedFailed = true
        }
        assertTrue(oversizedFailed)
    }

    @Test
    fun assetManagerDeduplicatesCachesNotFoundAndSkipsBusyHandoff() = runBlocking {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "flowsync_asset_test_${UUID.randomUUID()}")
        try {
            val mgr = FlowSyncAssetManager(
                cacheDir = tmpDir,
                offlineStorageStore = null,
                flowImagePipeline = null,
                networkClient = null,
                okHttpClient = null
            )
            val requestCount = AtomicInteger(0)
            mgr.requestSender = { req ->
                requestCount.incrementAndGet()
                launch {
                    delay(30L)
                    when (req.trackId) {
                        "100" -> mgr.handleIncomingAssetResponse(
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
                        "404" -> mgr.handleIncomingAssetResponse(
                            AssetResponsePayload(
                                requestId = req.requestId,
                                kind = req.kind,
                                trackId = req.trackId,
                                coverUri = req.coverUri,
                                found = false,
                                errorReason = "NOT_FOUND"
                            )
                        )
                        "503" -> mgr.handleIncomingAssetResponse(
                            AssetResponsePayload(
                                requestId = req.requestId,
                                kind = req.kind,
                                trackId = req.trackId,
                                coverUri = req.coverUri,
                                found = false,
                                errorReason = "BUSY_HANDOFF"
                            )
                        )
                    }
                }
                true
            }

            // 1) 3 parallel requests -> 1 asset_request
            val d1 = async { mgr.fetchCoverFromPeer("100", "uri/100", preferL2cap = false) }
            val d2 = async { mgr.fetchCoverFromPeer("100", "uri/100", preferL2cap = false) }
            val d3 = async { mgr.fetchCoverFromPeer("100", "uri/100", preferL2cap = false) }
            val (r1, r2, r3) = listOf(d1.await(), d2.await(), d3.await())
            assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), r1)
            assertArrayEquals(r1, r2)
            assertArrayEquals(r1, r3)
            assertEquals(1, requestCount.get())

            // 2) NOT_FOUND cached -> second call does not send
            assertNull(mgr.fetchCoverFromPeer("404", "uri/404", preferL2cap = false))
            val afterNf1 = requestCount.get()
            assertNull(mgr.fetchCoverFromPeer("404", "uri/404", preferL2cap = false))
            assertEquals(afterNf1, requestCount.get())

            // 3) BUSY_HANDOFF NOT cached -> second call sends
            assertNull(mgr.fetchCoverFromPeer("503", "uri/503", preferL2cap = false))
            val afterBh1 = requestCount.get()
            assertNull(mgr.fetchCoverFromPeer("503", "uri/503", preferL2cap = false))
            assertEquals(afterBh1 + 1, requestCount.get())

            // 4) Full HTTPS cover URLs with different sizes normalize to same key and reuse cached cover
            val norm400 = FlowSyncAssetManager.AssetKey.normalizeCoverUri("https://avatars.yandex.net/get-music-content/1/2/400x400")
            val norm100 = FlowSyncAssetManager.AssetKey.normalizeCoverUri("https://avatars.yandex.net/get-music-content/1/2/100x100")
            assertEquals("avatars.yandex.net/get-music-content/1/2/%%", norm400)
            assertEquals(norm400, norm100)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun prepareCoverForRequestSkipsCompressionOnLanAndEnforcesBleLimits() = runBlocking {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "flowsync_cover_chan_test_${UUID.randomUUID()}")
        try {
            val mgr = FlowSyncAssetManager(
                cacheDir = tmpDir,
                offlineStorageStore = null,
                flowImagePipeline = null,
                networkClient = null,
                okHttpClient = null
            )

            // 120 KB cover (> 48 KB BLE_L2CAP limit, <= 512 KB LAN passthrough limit)
            val mediumCoverBytes = ByteArray(120 * 1024) { (it and 0x7F).toByte() }
            mgr.requestSender = { req ->
                mgr.handleIncomingAssetResponse(
                    AssetResponsePayload(
                        requestId = req.requestId,
                        kind = req.kind,
                        trackId = req.trackId,
                        coverUri = req.coverUri,
                        found = true,
                        mimeType = "image/jpeg",
                        dataBase64 = Base64.getEncoder().encodeToString(mediumCoverBytes)
                    )
                )
                true
            }
            assertNotNull(mgr.fetchCoverFromPeer("track-lan", "avatars.yandex.net/get-music-content/9/9/%%", preferL2cap = false))

            val encoderCalls = mutableListOf<Pair<Int, Int>>()
            mgr.coverEncoder = { _, maxDim, quality ->
                encoderCalls.add(maxDim to quality)
                val size = when {
                    maxDim >= 600 -> 180 * 1024
                    maxDim <= 192 -> 10 * 1024
                    else -> 32 * 1024
                }
                ByteArray(size) { 0x42 }
            }

            val req = AssetRequestPayload(
                requestId = "r-1",
                kind = FlowSyncAssetKind.COVER,
                trackId = "track-lan",
                coverUri = "avatars.yandex.net/get-music-content/9/9/%%",
                maxDimensionPx = 320,
                preferL2cap = true
            )

            // LAN: must NOT compress or resize <= 512 KB source
            val lanPrepared = mgr.prepareCoverForRequest(req, FlowSyncAssetManager.CoverTransferChannel.LAN)
            assertNotNull(lanPrepared)
            assertArrayEquals(mediumCoverBytes, lanPrepared!!.jpegBytes)
            assertTrue(encoderCalls.isEmpty())

            // BLE_L2CAP: <= 320px and <= 48 KB
            val l2capPrepared = mgr.prepareCoverForRequest(req, FlowSyncAssetManager.CoverTransferChannel.BLE_L2CAP)
            assertNotNull(l2capPrepared)
            assertTrue(l2capPrepared!!.jpegBytes.size <= 48 * 1024)
            assertTrue(encoderCalls.last().first <= 320)

            // BLE_GATT: <= 192px and <= 14 KB
            val gattPrepared = mgr.prepareCoverForRequest(req, FlowSyncAssetManager.CoverTransferChannel.BLE_GATT)
            assertNotNull(gattPrepared)
            assertTrue(gattPrepared!!.jpegBytes.size <= 14 * 1024)
            assertTrue(encoderCalls.last().first <= 192)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
