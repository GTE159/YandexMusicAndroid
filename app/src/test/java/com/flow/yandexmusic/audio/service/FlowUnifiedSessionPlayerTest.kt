package com.flow.yandexmusic.audio.service

import androidx.media3.common.Player
import com.flow.yandexmusic.audio.state.FlowRepeatMode
import com.flow.yandexmusic.domain.model.YMArtist
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.sync.AudioOutputInfoDTO
import com.flow.yandexmusic.sync.FlowSyncRepeatMode
import com.flow.yandexmusic.sync.PlaybackStateSnapshot
import com.flow.yandexmusic.sync.SyncTrackDTO
import com.google.common.util.concurrent.MoreExecutors
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class FlowUnifiedSessionPlayerTest {

    private class RecordingLocalDelegate : LocalSessionPlayerDelegate {
        var playCalls = 0
        var pauseCalls = 0
        var nextCalls = 0
        var prevCalls = 0
        val seeks = mutableListOf<Double>()
        var repeatCalls = 0
        var shuffleCalls = 0
        var durationMs = 180_000L

        override fun onPlay() { playCalls++ }
        override fun onPause() { pauseCalls++ }
        override fun onSeekToSeconds(seconds: Double) { seeks += seconds }
        override fun onNext() { nextCalls++ }
        override fun onPrevious() { prevCalls++ }
        override fun onSetRepeatMode(mode: FlowRepeatMode) { repeatCalls++ }
        override fun onToggleShuffle() { shuffleCalls++ }
        override fun liveDurationMs(): Long = durationMs
    }

    private class RecordingRemoteDelegate : RemoteSyncPlayerDelegate {
        var playCalls = 0
        var pauseCalls = 0
        var nextCalls = 0
        var prevCalls = 0
        val seeks = mutableListOf<Long>()
        val volumes = mutableListOf<Float>()

        override fun onRemotePlay() { playCalls++ }
        override fun onRemotePause() { pauseCalls++ }
        override fun onRemoteNext() { nextCalls++ }
        override fun onRemotePrevious() { prevCalls++ }
        override fun onRemoteSeek(positionMs: Long) { seeks += positionMs }
        override fun onRemoteSetVolume(volume: Float) { volumes += volume }
        override fun onRemoteAdjustVolume(delta: Float) {}
        override fun onRemoteSetRepeatMode(mode: FlowSyncRepeatMode) {}
        override fun onRemoteToggleShuffle() {}
    }

    private class FakeArtworkBridge : SessionArtworkLoaderBridge {
        val syncCache = mutableMapOf<String, ByteArray>()
        val pendingCallbacks = mutableMapOf<String, (ByteArray) -> Unit>()
        var cancelledUris = mutableListOf<String>()

        override fun peekCachedBytes(uriString: String): ByteArray? = syncCache[uriString]

        override fun loadAsyncBytes(
            uriString: String,
            onLoaded: (ByteArray) -> Unit,
            onFailed: () -> Unit
        ): CancellableArtworkHandle {
            pendingCallbacks[uriString] = onLoaded
            return CancellableArtworkHandle {
                cancelledUris += uriString
                pendingCallbacks.remove(uriString)
            }
        }
    }

    private fun sampleTrack(id: String, title: String, coverUri: String? = null) = YMTrack(
        id = id,
        title = title,
        durationMs = 180_000,
        artists = listOf(YMArtist(id = "1", name = "Test Artist")),
        coverUri = coverUri
    )

    private fun sampleRemoteSnapshot(id: String, title: String, isPlaying: Boolean = true): PlaybackStateSnapshot {
        return PlaybackStateSnapshot(
            activeOwnerId = "mac-1",
            isPlaying = isPlaying,
            isBuffering = false,
            positionMs = 25_000L,
            durationMs = 200_000L,
            playbackRate = if (isPlaying) 1.0 else 0.0,
            volume = 0.5f,
            isVolumeFixed = false,
            repeatMode = FlowSyncRepeatMode.OFF,
            isShuffled = false,
            audioOutputInfo = AudioOutputInfoDTO.DEFAULT_BUILT_IN,
            currentTrack = SyncTrackDTO(
                id = id,
                title = title,
                artistNames = listOf("Mac Artist"),
                durationMs = 200_000L,
                coverUri = "avatars.yandex.net/get-music-content/1/1/%%"
            )
        )
    }

    @Test
    fun switchRemoteLocalRemote_preservesItemAndSwitchesDeviceInfoAndTransportRouting() {
        val local = RecordingLocalDelegate()
        val remote = RecordingRemoteDelegate()
        var invalidations = 0
        val core = UnifiedSessionCore(
            localDelegate = local,
            remoteDelegate = remote,
            artworkBridge = null,
            onInvalidate = { invalidations++ }
        )

        // 1. REMOTE mode
        core.updateRemoteSnapshot(
            snapshot = sampleRemoteSnapshot("101", "Remote Track", isPlaying = true),
            compensatedPositionMs = 25_000L,
            switchToRemote = true
        )
        val remoteModel = core.buildStateModel()
        assertEquals(UnifiedSessionMode.REMOTE, remoteModel.mode)
        assertTrue(remoteModel.isRemoteDevice)
        assertEquals("101", remoteModel.mediaId)
        assertEquals("REMOTE:101", remoteModel.itemUid)
        @Suppress("DEPRECATION")
        assertTrue(
            Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS in
                UnifiedSessionCore.commandIdsFor(remoteModel.isRemoteDevice, remoteModel.isVolumeFixed)
        )

        core.handleNext()
        core.handlePrevious()
        core.handleStop()
        core.handleSeek(42_000L, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        assertEquals(1, remote.nextCalls)
        assertEquals(1, remote.prevCalls)
        assertEquals(1, remote.pauseCalls)
        assertEquals(listOf(42_000L), remote.seeks)

        // 2. Switch to LOCAL mode
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("202", "Local Track"),
                artworkUri = "https://avatars.yandex.net/202/300x300",
                exoPlaybackState = Player.STATE_READY,
                exoPlayWhenReady = true,
                intentPlaying = true,
                positionMs = 12_000L,
                durationMs = 180_000L
            ),
            switchToLocal = true
        )
        val localModel = core.buildStateModel()
        assertEquals(UnifiedSessionMode.LOCAL, localModel.mode)
        assertFalse(localModel.isRemoteDevice)
        assertEquals("202", localModel.mediaId)
        assertEquals("LOCAL:202", localModel.itemUid)
        @Suppress("DEPRECATION")
        assertFalse(
            Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS in
                UnifiedSessionCore.commandIdsFor(localModel.isRemoteDevice, localModel.isVolumeFixed)
        )

        core.handleSetPlayWhenReady(false)
        core.handleSetPlayWhenReady(true)
        core.handleStop()
        core.handleNext()
        core.handlePrevious()
        core.handleSeek(15_000L, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        assertEquals(1, local.playCalls)
        assertEquals(2, local.pauseCalls)
        assertEquals(1, local.nextCalls)
        assertEquals(1, local.prevCalls)
        assertEquals(listOf(15.0), local.seeks)

        // 3. Switch back to REMOTE mode
        core.updateRemoteSnapshot(
            snapshot = sampleRemoteSnapshot("303", "Mac Track Back", isPlaying = false),
            compensatedPositionMs = 10_000L,
            switchToRemote = true
        )
        val remoteAgain = core.buildStateModel()
        assertEquals(UnifiedSessionMode.REMOTE, remoteAgain.mode)
        assertTrue(remoteAgain.isRemoteDevice)
        assertEquals("303", remoteAgain.mediaId)
        assertTrue(invalidations >= 4)
    }

    @Test
    fun artworkTransition_clearsOldArtworkImmediately_updatesOnAsyncLoad_andIgnoresStaleCallback() {
        val local = RecordingLocalDelegate()
        val remote = RecordingRemoteDelegate()
        val bridge = FakeArtworkBridge()
        var invalidations = 0
        val core = UnifiedSessionCore(
            localDelegate = local,
            remoteDelegate = remote,
            artworkBridge = bridge,
            onInvalidate = { invalidations++ }
        )

        val art1 = byteArrayOf(1, 2, 3, 4)
        val art2 = byteArrayOf(5, 6, 7, 8)
        val uri1 = "https://avatars.yandex.net/track1/300x300"
        val uri2 = "https://avatars.yandex.net/track2/300x300"
        val uri3 = "https://avatars.yandex.net/track3/300x300"

        // Track 1 hits sync cache
        bridge.syncCache[uri1] = art1
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("1", "T1"),
                artworkUri = uri1,
                exoPlaybackState = Player.STATE_READY,
                exoPlayWhenReady = true,
                intentPlaying = true
            ),
            switchToLocal = true
        )
        assertArrayEquals(art1, core.buildStateModel().artworkBytes)

        // Switch to Track 2 (uncached): old artworkBytes must be cleared immediately, artworkUri set
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("2", "T2"),
                artworkUri = uri2,
                exoPlaybackState = Player.STATE_READY,
                exoPlayWhenReady = true,
                intentPlaying = true
            )
        )
        val model2Before = core.buildStateModel()
        assertEquals(uri2, model2Before.artworkUri)
        assertNull(model2Before.artworkBytes)
        assertNotNull(bridge.pendingCallbacks[uri2])

        // Async load for Track 2 completes -> artworkBytes updated + invalidated
        val invBefore = invalidations
        bridge.pendingCallbacks.remove(uri2)!!.invoke(art2)
        assertArrayEquals(art2, core.buildStateModel().artworkBytes)
        assertEquals(invBefore + 1, invalidations)

        // Start Track 3 (uncached), capture stale callback from Track 3, then switch to Track 4 before Track 3 finishes
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("3", "T3"),
                artworkUri = uri3,
                exoPlaybackState = Player.STATE_READY,
                exoPlayWhenReady = true,
                intentPlaying = true
            )
        )
        val staleCallbackForTrack3 = bridge.pendingCallbacks[uri3]!!
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("4", "T4"),
                artworkUri = "https://avatars.yandex.net/track4/300x300",
                exoPlaybackState = Player.STATE_READY,
                exoPlayWhenReady = true,
                intentPlaying = true
            )
        )
        assertTrue(uri3 in bridge.cancelledUris)

        // Even if stale Track 3 callback fires late, it must NOT overwrite Track 4 artwork
        staleCallbackForTrack3.invoke(byteArrayOf(9, 9, 9))
        assertNull(core.buildStateModel().artworkBytes)
    }

    @Test
    fun localIdleWithActiveTrack_avoidsEmptyIdleOrInfiniteSpinner() {
        val core = UnifiedSessionCore(
            localDelegate = RecordingLocalDelegate(),
            remoteDelegate = RecordingRemoteDelegate(),
            artworkBridge = null,
            onInvalidate = {}
        )

        // Paused during handoff/swap -> STATE_READY, not STATE_IDLE or STATE_BUFFERING
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("500", "Handoff Track"),
                exoPlaybackState = Player.STATE_IDLE,
                intentPlaying = false
            ),
            switchToLocal = true
        )
        val pausedModel = core.buildStateModel()
        assertEquals(Player.STATE_READY, pausedModel.playbackState)
        assertFalse(pausedModel.isLoading)

        // Playing intent while ExoPlayer still preparing -> STATE_BUFFERING
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("500", "Handoff Track"),
                exoPlaybackState = Player.STATE_IDLE,
                intentPlaying = true
            )
        )
        val playingModel = core.buildStateModel()
        assertEquals(Player.STATE_BUFFERING, playingModel.playbackState)
        assertTrue(playingModel.playWhenReady)
    }

    @Test
    fun artworkEngine_cacheDecodedBytes_makesSubsequentDecodeImmediateDoneFuture() {
        val executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
        try {
            val engine = ArtworkBitmapLoaderEngine(
                executor = executor,
                isEntryValid = { it.isNotEmpty() },
                normalizeEntry = { it },
                syncMemoryLookup = { null },
                asyncKeyLoader = { "async" },
                byteArrayDecoder = { data -> "decoded:${data.size}" }
            )
            val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
            engine.cacheDecodedBytes(jpegBytes, "prewarmed-bitmap")

            val future = engine.decodeBytes(jpegBytes)
            assertTrue(future.isDone)
            assertEquals("prewarmed-bitmap", future.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun resolvingTrackWithPlayIntent_reportsBufferingAndLoadingForForegroundEngagement() {
        val core = UnifiedSessionCore(
            localDelegate = RecordingLocalDelegate(),
            remoteDelegate = RecordingRemoteDelegate(),
            artworkBridge = null,
            onInvalidate = {}
        )
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("777", "Starting Track"),
                isResolvingTrack = true,
                exoPlaybackState = Player.STATE_IDLE,
                intentPlaying = true
            ),
            switchToLocal = true
        )
        val model = core.buildStateModel()
        assertEquals(Player.STATE_BUFFERING, model.playbackState)
        assertTrue(model.playWhenReady)
        assertTrue(model.isLoading)
        assertEquals("777", model.mediaId)

        // When user hits pause during resolving, isLoading clears while staying in BUFFERING (no empty IDLE)
        core.syncLocalState(
            LocalPlaybackMirror(
                track = sampleTrack("777", "Starting Track"),
                isResolvingTrack = true,
                exoPlaybackState = Player.STATE_IDLE,
                intentPlaying = false
            )
        )
        val pausedResolving = core.buildStateModel()
        assertEquals(Player.STATE_BUFFERING, pausedResolving.playbackState)
        assertFalse(pausedResolving.playWhenReady)
        assertFalse(pausedResolving.isLoading)
    }

    @Test
    fun flowUnifiedSessionPlayer_doesNotOverrideAddListenerWithPartialKotlinDelegate() {
        // Guards against Kotlin KT-4779 bug where `Player.Listener by target` silently drops
        // Java default methods (onTimelineChanged, onPlaybackStateChanged, onMediaMetadataChanged, ...),
        // which causes Media3 MediaNotificationManager to hide the notification completely.
        val declared = FlowUnifiedSessionPlayer::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse(
            "FlowUnifiedSessionPlayer must inherit ForwardingPlayer.addListener (ForwardingListener) instead of custom delegation",
            "addListener" in declared
        )
        assertFalse(
            "FlowUnifiedSessionPlayer must inherit ForwardingPlayer.removeListener",
            "removeListener" in declared
        )
    }
}
