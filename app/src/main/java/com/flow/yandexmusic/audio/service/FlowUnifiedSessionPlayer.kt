package com.flow.yandexmusic.audio.service

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.flow.yandexmusic.audio.state.FlowRepeatMode
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMCoverURLBuilder
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.sync.FlowSyncRepeatMode
import com.flow.yandexmusic.sync.PlaybackStateSnapshot
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executor
import kotlin.math.roundToInt

interface RemoteSyncPlayerDelegate {
    fun onRemotePlay()
    fun onRemotePause()
    fun onRemoteNext()
    fun onRemotePrevious()
    fun onRemoteSeek(positionMs: Long)
    fun onRemoteSetVolume(volume: Float)
    fun onRemoteAdjustVolume(delta: Float)
    fun onRemoteSetRepeatMode(mode: FlowSyncRepeatMode)
    fun onRemoteToggleShuffle()
}

internal interface LocalSessionPlayerDelegate {
    fun onPlay()
    fun onPause()
    fun onSeekToSeconds(seconds: Double)
    fun onNext()
    fun onPrevious()
    fun onSetRepeatMode(mode: FlowRepeatMode)
    fun onToggleShuffle()
    fun liveDurationMs(): Long
}

internal interface SessionArtworkLoaderBridge {
    fun peekCachedBytes(uriString: String): ByteArray?
    fun loadAsyncBytes(
        uriString: String,
        onLoaded: (ByteArray) -> Unit,
        onFailed: () -> Unit
    ): CancellableArtworkHandle?

    fun cacheBytesForRemote(jpegBytes: ByteArray) {}
}

internal fun interface CancellableArtworkHandle {
    fun cancel()
}

internal enum class UnifiedSessionMode {
    LOCAL,
    REMOTE
}

internal data class LocalPlaybackMirror(
    val track: YMTrack? = null,
    val artworkUri: String? = null,
    val isResolvingTrack: Boolean = false,
    val exoPlaybackState: Int = Player.STATE_IDLE,
    val exoPlayWhenReady: Boolean = false,
    val intentPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val repeatMode: FlowRepeatMode = FlowRepeatMode.OFF,
    val isShuffleEnabled: Boolean = false
)

internal data class RemotePlaybackMirror(
    val snapshot: PlaybackStateSnapshot? = null,
    val anchorPositionMs: Long = 0L,
    val anchorPlaying: Boolean = false,
    val anchorRate: Float = 0f,
    val lastNonZeroVolume: Float = 0.5f,
    val cachedArtworkTrackId: String? = null,
    val cachedArtworkBytes: ByteArray? = null
)

internal data class UnifiedSessionStateModel(
    val mode: UnifiedSessionMode,
    val itemUid: String?,
    val mediaId: String?,
    val title: String?,
    val artist: String?,
    val albumTitle: String?,
    val artworkUri: String?,
    val artworkBytes: ByteArray?,
    val durationMs: Long,
    val playbackState: Int,
    val playWhenReady: Boolean,
    val isLoading: Boolean,
    val playbackRate: Float,
    val repeatMode: Int,
    val shuffleModeEnabled: Boolean,
    val isRemoteDevice: Boolean,
    val isVolumeFixed: Boolean,
    val volumeSteps: Int,
    val anchorPositionMs: Long
)

/**
 * Pure JVM-testable state and artwork coordinator for [FlowUnifiedSessionPlayer].
 * Keeps all track/artwork/mode transitions atomic so Media3 never observes transient
 * empty `STATE_IDLE` playlists or stale artwork futures during Handoff or track skips.
 */
internal class UnifiedSessionCore(
    private val localDelegate: LocalSessionPlayerDelegate,
    private val remoteDelegate: RemoteSyncPlayerDelegate,
    private val artworkBridge: SessionArtworkLoaderBridge?,
    private val onInvalidate: () -> Unit
) {
    var mode: UnifiedSessionMode = UnifiedSessionMode.LOCAL
        private set

    private var localMirror = LocalPlaybackMirror()
    private var remoteMirror = RemotePlaybackMirror()

    private var activeArtworkTrackId: String? = null
    private var activeArtworkUri: String? = null
    private var activeArtworkBytes: ByteArray? = null
    private var artworkGeneration: Long = 0L
    private var pendingArtworkHandle: CancellableArtworkHandle? = null

    fun currentMode(): UnifiedSessionMode = mode

    fun syncLocalState(mirror: LocalPlaybackMirror, switchToLocal: Boolean = false) {
        localMirror = mirror
        if (switchToLocal) {
            mode = UnifiedSessionMode.LOCAL
        }
        if (mode == UnifiedSessionMode.LOCAL) {
            refreshArtworkForActiveTrack(
                trackId = mirror.track?.cleanTrackId,
                uriString = mirror.artworkUri
            )
            onInvalidate()
        }
    }

    fun updateRemoteSnapshot(
        snapshot: PlaybackStateSnapshot,
        compensatedPositionMs: Long,
        preserveVolume: Boolean = false,
        switchToRemote: Boolean = true
    ) {
        val prevSnapshot = remoteMirror.snapshot
        val effectiveSnapshot = if (preserveVolume && prevSnapshot != null) {
            snapshot.copy(volume = prevSnapshot.volume)
        } else {
            snapshot
        }
        val rate = if (effectiveSnapshot.isPlaying) {
            effectiveSnapshot.playbackRate.toFloat().takeIf { it > 0f } ?: 1f
        } else {
            0f
        }
        val nextLastNonZero = if (effectiveSnapshot.volume > 0.01f) {
            effectiveSnapshot.volume
        } else {
            remoteMirror.lastNonZeroVolume
        }
        remoteMirror = remoteMirror.copy(
            snapshot = effectiveSnapshot,
            anchorPositionMs = compensatedPositionMs.coerceAtLeast(0L),
            anchorPlaying = effectiveSnapshot.isPlaying,
            anchorRate = rate,
            lastNonZeroVolume = nextLastNonZero
        )
        if (switchToRemote) {
            mode = UnifiedSessionMode.REMOTE
        }
        if (mode == UnifiedSessionMode.REMOTE) {
            val track = effectiveSnapshot.currentTrack
            val cleanId = track?.id?.let { OfflineTrackID.clean(it) }
            val coverUrl = YMCoverURLBuilder.buildUrl(track?.coverUri, YMCoverSize.ARTWORK)
            refreshArtworkForActiveTrack(trackId = cleanId, uriString = coverUrl)
            onInvalidate()
        }
    }

    fun updateRemoteTrackArtwork(trackId: String, jpegBytes: ByteArray) {
        val cleanId = OfflineTrackID.clean(trackId)
        remoteMirror = remoteMirror.copy(
            cachedArtworkTrackId = cleanId,
            cachedArtworkBytes = jpegBytes
        )
        artworkBridge?.cacheBytesForRemote(jpegBytes)
        if (mode == UnifiedSessionMode.REMOTE) {
            val currentRemoteId = remoteMirror.snapshot?.currentTrack?.id?.let { OfflineTrackID.clean(it) }
            if (currentRemoteId == cleanId) {
                activeArtworkTrackId = cleanId
                activeArtworkBytes = jpegBytes
                onInvalidate()
            }
        }
    }

    fun applyOptimisticRemotePlayWhenReady(playing: Boolean) {
        val snap = remoteMirror.snapshot ?: return
        val rate = if (playing) {
            snap.playbackRate.toFloat().takeIf { it > 0f } ?: 1f
        } else {
            0f
        }
        remoteMirror = remoteMirror.copy(
            snapshot = snap.copy(isPlaying = playing, playbackRate = rate.toDouble()),
            anchorPlaying = playing,
            anchorRate = rate
        )
        if (mode == UnifiedSessionMode.REMOTE) {
            onInvalidate()
        }
    }

    fun markRemotePaused() {
        val snap = remoteMirror.snapshot
        remoteMirror = remoteMirror.copy(
            snapshot = snap?.copy(isPlaying = false, playbackRate = 0.0),
            anchorPlaying = false,
            anchorRate = 0f
        )
        if (mode == UnifiedSessionMode.REMOTE) {
            onInvalidate()
        }
    }

    fun clearRemoteState() {
        remoteMirror = RemotePlaybackMirror()
        if (mode == UnifiedSessionMode.REMOTE) {
            pendingArtworkHandle?.cancel()
            pendingArtworkHandle = null
            activeArtworkTrackId = null
            activeArtworkUri = null
            activeArtworkBytes = null
            onInvalidate()
        }
    }

    fun updateRemoteInterpolatedPosition(positionMs: Long) {
        remoteMirror = remoteMirror.copy(anchorPositionMs = positionMs.coerceAtLeast(0L))
        if (mode == UnifiedSessionMode.REMOTE) {
            onInvalidate()
        }
    }

    private fun refreshArtworkForActiveTrack(trackId: String?, uriString: String?) {
        if (trackId == null) {
            if (activeArtworkTrackId != null || activeArtworkUri != null || activeArtworkBytes != null) {
                pendingArtworkHandle?.cancel()
                pendingArtworkHandle = null
                artworkGeneration++
                activeArtworkTrackId = null
                activeArtworkUri = null
                activeArtworkBytes = null
            }
            return
        }

        if (mode == UnifiedSessionMode.REMOTE &&
            remoteMirror.cachedArtworkTrackId == trackId &&
            remoteMirror.cachedArtworkBytes?.isNotEmpty() == true
        ) {
            pendingArtworkHandle?.cancel()
            pendingArtworkHandle = null
            artworkGeneration++
            activeArtworkTrackId = trackId
            activeArtworkUri = uriString
            activeArtworkBytes = remoteMirror.cachedArtworkBytes
            return
        }

        if (activeArtworkTrackId == trackId && activeArtworkUri == uriString) {
            return
        }

        pendingArtworkHandle?.cancel()
        pendingArtworkHandle = null
        val gen = ++artworkGeneration
        activeArtworkTrackId = trackId
        activeArtworkUri = uriString
        activeArtworkBytes = null

        if (uriString.isNullOrBlank()) {
            return
        }

        val syncHit = artworkBridge?.peekCachedBytes(uriString)
        if (syncHit != null && syncHit.isNotEmpty()) {
            activeArtworkBytes = syncHit
            return
        }

        pendingArtworkHandle = artworkBridge?.loadAsyncBytes(
            uriString = uriString,
            onLoaded = { bytes ->
                if (artworkGeneration == gen &&
                    activeArtworkTrackId == trackId &&
                    activeArtworkUri == uriString &&
                    bytes.isNotEmpty()
                ) {
                    pendingArtworkHandle = null
                    activeArtworkBytes = bytes
                    onInvalidate()
                }
            },
            onFailed = {
                if (artworkGeneration == gen) {
                    pendingArtworkHandle = null
                }
            }
        )
    }

    fun buildStateModel(): UnifiedSessionStateModel {
        if (mode == UnifiedSessionMode.REMOTE) {
            val snap = remoteMirror.snapshot
            val track = snap?.currentTrack
            val cleanId = track?.id?.let { OfflineTrackID.clean(it) }
            val coverUrl = YMCoverURLBuilder.buildUrl(track?.coverUri, YMCoverSize.ARTWORK)
            val artworkBytes = when {
                cleanId != null &&
                    remoteMirror.cachedArtworkTrackId == cleanId &&
                    remoteMirror.cachedArtworkBytes?.isNotEmpty() == true -> remoteMirror.cachedArtworkBytes
                cleanId != null && activeArtworkTrackId == cleanId -> activeArtworkBytes
                else -> null
            }
            val durationMs = when {
                snap != null && snap.durationMs > 0L -> snap.durationMs
                track != null && track.durationMs > 0L -> track.durationMs
                else -> 0L
            }
            val playbackState = when {
                track == null -> Player.STATE_IDLE
                snap.isBuffering -> Player.STATE_BUFFERING
                else -> Player.STATE_READY
            }
            val volumeSteps = ((snap?.volume ?: 1f).coerceIn(0f, 1f) * VOLUME_STEPS.toFloat())
                .roundToInt()
                .coerceIn(0, VOLUME_STEPS)
            val repeatMode = when (snap?.repeatMode) {
                FlowSyncRepeatMode.ALL -> Player.REPEAT_MODE_ALL
                FlowSyncRepeatMode.ONE -> Player.REPEAT_MODE_ONE
                FlowSyncRepeatMode.OFF, null -> Player.REPEAT_MODE_OFF
            }
            return UnifiedSessionStateModel(
                mode = UnifiedSessionMode.REMOTE,
                itemUid = track?.let { "REMOTE:${it.id}" },
                mediaId = cleanId,
                title = track?.let {
                    if (!it.version.isNullOrBlank()) "${it.title} (${it.version})" else it.title
                },
                artist = track?.artistNames?.joinToString(", ")?.ifBlank { "Mac · flow~" },
                albumTitle = snap?.let { "Mac · ${it.audioOutputInfo.deviceName}" },
                artworkUri = coverUrl,
                artworkBytes = artworkBytes,
                durationMs = durationMs,
                playbackState = playbackState,
                playWhenReady = remoteMirror.anchorPlaying,
                isLoading = snap?.isBuffering == true,
                playbackRate = if (remoteMirror.anchorRate > 0f) remoteMirror.anchorRate else 1f,
                repeatMode = repeatMode,
                shuffleModeEnabled = snap?.isShuffled == true,
                isRemoteDevice = true,
                isVolumeFixed = snap?.isVolumeFixed == true,
                volumeSteps = volumeSteps,
                anchorPositionMs = remoteMirror.anchorPositionMs
            )
        }

        // LOCAL mode
        val mirror = localMirror
        val track = mirror.track
        val cleanId = track?.cleanTrackId
        val playWhenReady = when {
            track == null -> false
            !mirror.isResolvingTrack && mirror.exoPlaybackState != Player.STATE_IDLE -> mirror.exoPlayWhenReady
            else -> mirror.intentPlaying
        }
        val playbackState = when {
            track == null -> Player.STATE_IDLE
            mirror.isResolvingTrack -> Player.STATE_BUFFERING
            mirror.exoPlaybackState == Player.STATE_IDLE -> {
                if (mirror.intentPlaying) Player.STATE_BUFFERING else Player.STATE_READY
            }
            else -> mirror.exoPlaybackState
        }
        val isLoading = track != null && (
            (mirror.isResolvingTrack && playWhenReady) ||
                (mirror.exoPlaybackState == Player.STATE_BUFFERING && playWhenReady)
            )
        val durationMs = when {
            mirror.durationMs > 0L -> mirror.durationMs
            track != null && (track.durationMs ?: 0) > 0 -> track.durationMs!!.toLong()
            else -> 0L
        }
        val repeatMode = when (mirror.repeatMode) {
            FlowRepeatMode.ALL -> Player.REPEAT_MODE_ALL
            FlowRepeatMode.ONE -> Player.REPEAT_MODE_ONE
            FlowRepeatMode.OFF -> Player.REPEAT_MODE_OFF
        }
        val artworkBytes = if (cleanId != null && activeArtworkTrackId == cleanId) activeArtworkBytes else null
        return UnifiedSessionStateModel(
            mode = UnifiedSessionMode.LOCAL,
            itemUid = cleanId?.let { "LOCAL:$it" },
            mediaId = cleanId,
            title = track?.displayTitle,
            artist = track?.artistsString,
            albumTitle = track?.primaryAlbumTitle,
            artworkUri = mirror.artworkUri,
            artworkBytes = artworkBytes,
            durationMs = durationMs,
            playbackState = playbackState,
            playWhenReady = playWhenReady,
            isLoading = isLoading,
            playbackRate = 1f,
            repeatMode = repeatMode,
            shuffleModeEnabled = mirror.isShuffleEnabled,
            isRemoteDevice = false,
            isVolumeFixed = false,
            volumeSteps = 0,
            anchorPositionMs = mirror.positionMs
        )
    }

    fun handleSetPlayWhenReady(playWhenReady: Boolean) {
        if (mode == UnifiedSessionMode.REMOTE) {
            applyOptimisticRemotePlayWhenReady(playWhenReady)
            if (playWhenReady) remoteDelegate.onRemotePlay() else remoteDelegate.onRemotePause()
        } else {
            if (playWhenReady) localDelegate.onPlay() else localDelegate.onPause()
        }
    }

    fun handleStop() {
        handleSetPlayWhenReady(false)
    }

    fun handlePrepare() {
        if (mode == UnifiedSessionMode.LOCAL && localMirror.track != null && localMirror.exoPlaybackState == Player.STATE_IDLE) {
            // Do not auto-start playback on prepare alone; controller prepares on play().
        }
    }

    fun handleSeek(positionMs: Long, seekCommand: Int) {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> handleNext()

            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> handlePrevious()

            else -> {
                val safePos = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
                if (mode == UnifiedSessionMode.REMOTE) {
                    remoteMirror = remoteMirror.copy(anchorPositionMs = safePos)
                    onInvalidate()
                    remoteDelegate.onRemoteSeek(safePos)
                } else {
                    localDelegate.onSeekToSeconds(safePos / 1000.0)
                }
            }
        }
    }

    fun handleNext() {
        if (mode == UnifiedSessionMode.REMOTE) {
            remoteDelegate.onRemoteNext()
        } else {
            localDelegate.onNext()
        }
    }

    fun handlePrevious() {
        if (mode == UnifiedSessionMode.REMOTE) {
            remoteDelegate.onRemotePrevious()
        } else {
            localDelegate.onPrevious()
        }
    }

    fun handleSetRepeatMode(repeatMode: Int) {
        val mappedSync = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> FlowSyncRepeatMode.ALL
            Player.REPEAT_MODE_ONE -> FlowSyncRepeatMode.ONE
            else -> FlowSyncRepeatMode.OFF
        }
        if (mode == UnifiedSessionMode.REMOTE) {
            remoteDelegate.onRemoteSetRepeatMode(mappedSync)
        } else {
            localDelegate.onSetRepeatMode(mappedSync.toFlowRepeatMode())
        }
    }

    fun handleSetShuffleModeEnabled(enabled: Boolean) {
        if (mode == UnifiedSessionMode.REMOTE) {
            remoteDelegate.onRemoteToggleShuffle()
        } else {
            localDelegate.onToggleShuffle()
        }
    }

    fun handleSetDeviceVolume(deviceVolume: Int) {
        if (mode != UnifiedSessionMode.REMOTE || remoteMirror.snapshot?.isVolumeFixed == true) return
        val normalized = (deviceVolume.coerceIn(0, VOLUME_STEPS) / VOLUME_STEPS.toFloat()).coerceIn(0f, 1f)
        applyOptimisticRemoteVolume(normalized)
        remoteDelegate.onRemoteSetVolume(normalized)
    }

    fun handleIncreaseDeviceVolume() {
        if (mode != UnifiedSessionMode.REMOTE || remoteMirror.snapshot?.isVolumeFixed == true) return
        val cur = remoteMirror.snapshot?.volume ?: 1f
        applyOptimisticRemoteVolume((cur + VOLUME_STEP_DELTA).coerceIn(0f, 1f))
        remoteDelegate.onRemoteAdjustVolume(VOLUME_STEP_DELTA)
    }

    fun handleDecreaseDeviceVolume() {
        if (mode != UnifiedSessionMode.REMOTE || remoteMirror.snapshot?.isVolumeFixed == true) return
        val cur = remoteMirror.snapshot?.volume ?: 1f
        applyOptimisticRemoteVolume((cur - VOLUME_STEP_DELTA).coerceIn(0f, 1f))
        remoteDelegate.onRemoteAdjustVolume(-VOLUME_STEP_DELTA)
    }

    fun handleSetDeviceMuted(muted: Boolean) {
        if (mode != UnifiedSessionMode.REMOTE || remoteMirror.snapshot?.isVolumeFixed == true) return
        val target = if (muted) 0f else remoteMirror.lastNonZeroVolume
        applyOptimisticRemoteVolume(target)
        remoteDelegate.onRemoteSetVolume(target)
    }

    private fun applyOptimisticRemoteVolume(normalized: Float) {
        val clamped = normalized.coerceIn(0f, 1f)
        remoteMirror = remoteMirror.copy(
            snapshot = remoteMirror.snapshot?.copy(volume = clamped),
            lastNonZeroVolume = if (clamped > 0.01f) clamped else remoteMirror.lastNonZeroVolume
        )
        onInvalidate()
    }

    companion object {
        const val ROUTING_CONTROLLER_ID = "flow_mac_remote"
        const val VOLUME_STEPS = 20
        const val VOLUME_STEP_DELTA = 1f / VOLUME_STEPS.toFloat()

        val BASE_GUARANTEED_COMMANDS = intArrayOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_DEVICE_VOLUME
        )

        @Suppress("DEPRECATION")
        val REMOTE_VOLUME_COMMANDS = intArrayOf(
            Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
            Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
            Player.COMMAND_SET_DEVICE_VOLUME,
            Player.COMMAND_ADJUST_DEVICE_VOLUME
        )

        fun commandIdsFor(isRemote: Boolean, isVolumeFixed: Boolean): Set<Int> {
            val result = LinkedHashSet<Int>(BASE_GUARANTEED_COMMANDS.size + REMOTE_VOLUME_COMMANDS.size)
            BASE_GUARANTEED_COMMANDS.forEach { result.add(it) }
            if (isRemote && !isVolumeFixed) {
                REMOTE_VOLUME_COMMANDS.forEach { result.add(it) }
            }
            return result
        }

        @androidx.annotation.OptIn(UnstableApi::class)
        fun buildCommands(isRemote: Boolean, isVolumeFixed: Boolean): Player.Commands {
            val builder = Player.Commands.Builder().addAll(*BASE_GUARANTEED_COMMANDS)
            if (isRemote && !isVolumeFixed) {
                builder.addAll(*REMOTE_VOLUME_COMMANDS)
            }
            return builder.build()
        }
    }
}

/**
 * Single permanent Media3 [Player] passed to `MediaSession.Builder` in [FlowPlaybackService].
 *
 * Wraps an internal [SimpleBasePlayer] for atomic `LOCAL`/`REMOTE` state snapshots,
 * `DeviceInfo` switching, live position extrapolation, and synchronous artwork metadata updates,
 * while overriding `seekToNext`/`seekToPrevious`/`stop` directly on [ForwardingPlayer] so single-item
 * playlists never swallow Next/Prev or strand playback in `STATE_IDLE`.
 */
@UnstableApi
internal class FlowUnifiedSessionPlayer private constructor(
    private val basePlayer: UnifiedSimpleBasePlayer,
    private val core: UnifiedSessionCore,
    private val mainHandler: Handler
) : ForwardingPlayer(basePlayer) {

    companion object {
        fun create(
            localDelegate: LocalSessionPlayerDelegate,
            remoteDelegate: RemoteSyncPlayerDelegate,
            bitmapLoader: FlowSessionBitmapLoader?,
            mainExecutor: Executor,
            looper: Looper = Looper.getMainLooper()
        ): FlowUnifiedSessionPlayer {
            val mainHandler = Handler(looper)
            val artworkBridge = bitmapLoader?.let { loader ->
                object : SessionArtworkLoaderBridge {
                    override fun peekCachedBytes(uriString: String): ByteArray? {
                        return loader.peekCachedArtwork(Uri.parse(uriString))?.jpegBytes
                    }

                    override fun loadAsyncBytes(
                        uriString: String,
                        onLoaded: (ByteArray) -> Unit,
                        onFailed: () -> Unit
                    ): CancellableArtworkHandle {
                        val future = loader.loadArtworkWithBytes(Uri.parse(uriString))
                        var cancelled = false
                        future.addListener({
                            if (cancelled) return@addListener
                            try {
                                val loaded = future.get()
                                loader.cacheDecodedBytes(loaded.jpegBytes, loaded.bitmap)
                                onLoaded(loaded.jpegBytes)
                            } catch (_: Throwable) {
                                onFailed()
                            }
                        }, mainExecutor)
                        return CancellableArtworkHandle {
                            cancelled = true
                            future.cancel(false)
                        }
                    }

                    override fun cacheBytesForRemote(jpegBytes: ByteArray) {
                        if (jpegBytes.isNotEmpty()) {
                            loader.decodeBitmap(jpegBytes)
                        }
                    }
                }
            }

            lateinit var base: UnifiedSimpleBasePlayer
            val core = UnifiedSessionCore(
                localDelegate = localDelegate,
                remoteDelegate = remoteDelegate,
                artworkBridge = artworkBridge,
                onInvalidate = { base.triggerInvalidateState() }
            )
            base = UnifiedSimpleBasePlayer(core, looper)
            return FlowUnifiedSessionPlayer(base, core, mainHandler)
        }
    }

    fun syncLocalState(mirror: LocalPlaybackMirror, switchToLocal: Boolean = false) {
        runOnMain { core.syncLocalState(mirror, switchToLocal) }
    }

    fun updateRemoteSnapshot(
        snapshot: PlaybackStateSnapshot,
        compensatedPositionMs: Long,
        preserveVolume: Boolean = false,
        switchToRemote: Boolean = true
    ) {
        runOnMain { core.updateRemoteSnapshot(snapshot, compensatedPositionMs, preserveVolume, switchToRemote) }
    }

    fun updateRemoteTrackArtwork(trackId: String, jpegBytes: ByteArray) {
        runOnMain { core.updateRemoteTrackArtwork(trackId, jpegBytes) }
    }

    fun applyOptimisticRemotePlayWhenReady(playing: Boolean) {
        runOnMain { core.applyOptimisticRemotePlayWhenReady(playing) }
    }

    fun markRemotePaused() {
        runOnMain { core.markRemotePaused() }
    }

    fun clearRemoteState() {
        runOnMain { core.clearRemoteState() }
    }

    fun updateRemoteInterpolatedPosition(positionMs: Long) {
        runOnMain { core.updateRemoteInterpolatedPosition(positionMs) }
    }

    override fun getAvailableCommands(): Player.Commands {
        val model = core.buildStateModel()
        return UnifiedSessionCore.buildCommands(
            isRemote = model.isRemoteDevice,
            isVolumeFixed = model.isVolumeFixed
        )
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return getAvailableCommands().contains(command)
    }

    override fun stop() {
        core.handleStop()
    }

    override fun seekToNext() {
        core.handleNext()
    }

    override fun seekToNextMediaItem() {
        core.handleNext()
    }

    override fun seekToPrevious() {
        core.handlePrevious()
    }

    override fun seekToPreviousMediaItem() {
        core.handlePrevious()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class UnifiedSimpleBasePlayer(
        private val core: UnifiedSessionCore,
        looper: Looper
    ) : SimpleBasePlayer(looper) {

        private val localAudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        fun triggerInvalidateState() {
            invalidateState()
        }

        override fun getState(): State {
            val model = core.buildStateModel()
            val commands = UnifiedSessionCore.buildCommands(
                isRemote = model.isRemoteDevice,
                isVolumeFixed = model.isVolumeFixed
            )

            val mediaItems = if (model.itemUid != null && model.mediaId != null) {
                val meta = MediaMetadata.Builder()
                    .setTitle(model.title)
                    .setArtist(model.artist)
                    .setAlbumTitle(model.albumTitle)
                    .apply {
                        val bytes = model.artworkBytes
                        if (bytes != null && bytes.isNotEmpty()) {
                            setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        }
                        if (!model.artworkUri.isNullOrBlank()) {
                            setArtworkUri(Uri.parse(model.artworkUri))
                        }
                        if (model.durationMs > 0L) {
                            setDurationMs(model.durationMs)
                        }
                    }
                    .build()

                val mediaItem = MediaItem.Builder()
                    .setMediaId(model.mediaId)
                    .setMediaMetadata(meta)
                    .build()

                val durationUs = if (model.durationMs > 0L) model.durationMs * 1000L else C.TIME_UNSET
                listOf(
                    MediaItemData.Builder(model.itemUid)
                        .setMediaItem(mediaItem)
                        .setMediaMetadata(meta)
                        .setDurationUs(durationUs)
                        .setIsSeekable(durationUs != C.TIME_UNSET && durationUs > 0L)
                        .build()
                )
            } else {
                emptyList()
            }

            val deviceInfo = if (model.isRemoteDevice) {
                DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                    .setMinVolume(0)
                    .setMaxVolume(UnifiedSessionCore.VOLUME_STEPS)
                    .setRoutingControllerId(UnifiedSessionCore.ROUTING_CONTROLLER_ID)
                    .build()
            } else {
                DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_LOCAL).build()
            }

            val posSupplier = if (model.playbackState == Player.STATE_READY &&
                model.playWhenReady &&
                model.playbackRate > 0f
            ) {
                PositionSupplier.getExtrapolating(model.anchorPositionMs, model.playbackRate)
            } else {
                PositionSupplier.getConstant(model.anchorPositionMs)
            }

            return State.Builder()
                .setAvailableCommands(commands)
                .setPlaylist(mediaItems)
                .setCurrentMediaItemIndex(if (mediaItems.isEmpty()) C.INDEX_UNSET else 0)
                .setContentPositionMs(posSupplier)
                .setPlaybackState(model.playbackState)
                .setPlayWhenReady(model.playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setIsLoading(model.isLoading)
                .setPlaybackParameters(PlaybackParameters(model.playbackRate))
                .setRepeatMode(model.repeatMode)
                .setShuffleModeEnabled(model.shuffleModeEnabled)
                .setAudioAttributes(localAudioAttributes)
                .setDeviceInfo(deviceInfo)
                .setDeviceVolume(model.volumeSteps)
                .setIsDeviceMuted(model.isRemoteDevice && model.volumeSteps == 0)
                .build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            core.handleSetPlayWhenReady(playWhenReady)
            return Futures.immediateVoidFuture()
        }

        override fun handlePrepare(): ListenableFuture<*> {
            core.handlePrepare()
            return Futures.immediateVoidFuture()
        }

        override fun handleStop(): ListenableFuture<*> {
            core.handleStop()
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(
            mediaItemIndex: Int,
            positionMs: Long,
            seekCommand: Int
        ): ListenableFuture<*> {
            core.handleSeek(positionMs, seekCommand)
            return Futures.immediateVoidFuture()
        }

        override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
            core.handleSetRepeatMode(repeatMode)
            return Futures.immediateVoidFuture()
        }

        override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
            core.handleSetShuffleModeEnabled(shuffleModeEnabled)
            return Futures.immediateVoidFuture()
        }

        override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
            core.handleSetDeviceVolume(deviceVolume)
            return Futures.immediateVoidFuture()
        }

        override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
            core.handleIncreaseDeviceVolume()
            return Futures.immediateVoidFuture()
        }

        override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
            core.handleDecreaseDeviceVolume()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetDeviceMuted(muted: Boolean, flags: Int): ListenableFuture<*> {
            core.handleSetDeviceMuted(muted)
            return Futures.immediateVoidFuture()
        }
    }
}
