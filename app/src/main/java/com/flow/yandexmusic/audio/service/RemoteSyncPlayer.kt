package com.flow.yandexmusic.audio.service

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.flow.yandexmusic.domain.model.YMCoverURLBuilder
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.sync.FlowSyncRepeatMode
import com.flow.yandexmusic.sync.PlaybackStateSnapshot
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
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

/**
 * Media3 [SimpleBasePlayer] representing the active macOS playback session when Android acts as
 * Remote Controller (`activeOwnerId == macDeviceId`).
 *
 * Exposes `PLAYBACK_TYPE_REMOTE` so lockscreen transport controls, notification artwork, and
 * physical hardware volume rocker keys control the Mac cleanly while keeping [FlowPlaybackService]
 * in foreground against Android Doze.
 */
@OptIn(UnstableApi::class)
class RemoteSyncPlayer(
    private val delegate: RemoteSyncPlayerDelegate,
    looper: Looper = Looper.getMainLooper()
) : SimpleBasePlayer(looper) {

    private val mainHandler = Handler(looper)
    private var currentSnapshot: PlaybackStateSnapshot? = null
    private var anchorPositionMs: Long = 0L
    private var anchorPlaying: Boolean = false
    private var anchorRate: Float = 0f
    private var lastNonZeroVolume: Float = 0.5f
    private var cachedArtworkTrackId: String? = null
    private var cachedArtworkBytes: ByteArray? = null

    fun updateCurrentTrackArtwork(trackId: String, jpegBytes: ByteArray) {
        val cleanId = trackId.substringBefore(':')
        val update = Runnable {
            cachedArtworkTrackId = cleanId
            cachedArtworkBytes = jpegBytes
            invalidateState()
        }
        if (Looper.myLooper() == mainHandler.looper) {
            update.run()
        } else {
            mainHandler.post(update)
        }
    }

    fun updateFromSnapshot(
        snapshot: PlaybackStateSnapshot,
        compensatedPositionMs: Long,
        preserveVolume: Boolean = false
    ) {
        val update = Runnable {
            val effectiveSnapshot = if (preserveVolume && currentSnapshot != null) {
                snapshot.copy(volume = currentSnapshot!!.volume)
            } else {
                snapshot
            }
            currentSnapshot = effectiveSnapshot
            anchorPositionMs = compensatedPositionMs.coerceAtLeast(0L)
            anchorPlaying = effectiveSnapshot.isPlaying
            anchorRate = if (effectiveSnapshot.isPlaying) {
                effectiveSnapshot.playbackRate.toFloat().takeIf { it > 0f } ?: 1f
            } else {
                0f
            }
            if (effectiveSnapshot.volume > 0.01f) {
                lastNonZeroVolume = effectiveSnapshot.volume
            }
            invalidateState()
        }
        if (Looper.myLooper() == mainHandler.looper) {
            update.run()
        } else {
            mainHandler.post(update)
        }
    }

    fun updateInterpolatedPosition(positionMs: Long) {
        val update = Runnable {
            anchorPositionMs = positionMs.coerceAtLeast(0L)
            invalidateState()
        }
        if (Looper.myLooper() == mainHandler.looper) {
            update.run()
        } else {
            mainHandler.post(update)
        }
    }

    override fun getState(): State {
        val snap = currentSnapshot
        val commandsBuilder = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_DEVICE_VOLUME
        )
        @Suppress("DEPRECATION")
        if (snap?.isVolumeFixed != true) {
            commandsBuilder.add(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS)
            commandsBuilder.add(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS)
            commandsBuilder.add(Player.COMMAND_SET_DEVICE_VOLUME)
            commandsBuilder.add(Player.COMMAND_ADJUST_DEVICE_VOLUME)
        }

        val track = snap?.currentTrack
        val mediaItems = if (track != null) {
            val coverUrl = YMCoverURLBuilder.buildUrl(track.coverUri, YMCoverSize.ARTWORK)
            val meta = MediaMetadata.Builder()
                .setTitle(
                    if (!track.version.isNullOrBlank()) "${track.title} (${track.version})" else track.title
                )
                .setArtist(
                    track.artistNames.joinToString(", ").ifBlank { "Mac · flow~" }
                )
                .setAlbumTitle("Mac · ${snap.audioOutputInfo.deviceName}")
                .apply {
                    val cleanTrackId = track.id.substringBefore(':')
                    val localArt = if (cachedArtworkTrackId == cleanTrackId) cachedArtworkBytes else null
                    if (localArt != null && localArt.isNotEmpty()) {
                        setArtworkData(localArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    } else if (!coverUrl.isNullOrBlank()) {
                        setArtworkUri(Uri.parse(coverUrl))
                    }
                }
                .build()

            val mediaItem = MediaItem.Builder()
                .setMediaId(track.id.substringBefore(':'))
                .setMediaMetadata(meta)
                .build()

            val durationUs = if (snap.durationMs > 0L) {
                snap.durationMs * 1000L
            } else if (track.durationMs > 0L) {
                track.durationMs * 1000L
            } else {
                C.TIME_UNSET
            }

            listOf(
                MediaItemData.Builder("remote:${track.id}")
                    .setMediaItem(mediaItem)
                    .setMediaMetadata(meta)
                    .setDurationUs(durationUs)
                    .setIsSeekable(durationUs != C.TIME_UNSET)
                    .build()
            )
        } else {
            emptyList()
        }

        val playbackState = when {
            track == null -> Player.STATE_IDLE
            snap.isBuffering -> Player.STATE_BUFFERING
            else -> Player.STATE_READY
        }

        val volumeSteps = ((snap?.volume ?: 1f).coerceIn(0f, 1f) * VOLUME_STEPS.toFloat())
            .roundToInt()
            .coerceIn(0, VOLUME_STEPS)
        val deviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
            .setMinVolume(0)
            .setMaxVolume(VOLUME_STEPS)
            .setRoutingControllerId(ROUTING_CONTROLLER_ID)
            .build()

        val repeatMode = when (snap?.repeatMode) {
            FlowSyncRepeatMode.ALL -> Player.REPEAT_MODE_ALL
            FlowSyncRepeatMode.ONE -> Player.REPEAT_MODE_ONE
            FlowSyncRepeatMode.OFF, null -> Player.REPEAT_MODE_OFF
        }

        val posSupplier = if (anchorPlaying && anchorRate > 0f) {
            PositionSupplier.getExtrapolating(anchorPositionMs, anchorRate)
        } else {
            PositionSupplier.getConstant(anchorPositionMs)
        }

        return State.Builder()
            .setAvailableCommands(commandsBuilder.build())
            .setPlaylist(mediaItems)
            .setCurrentMediaItemIndex(if (mediaItems.isEmpty()) C.INDEX_UNSET else 0)
            .setContentPositionMs(posSupplier)
            .setPlaybackState(playbackState)
            .setPlayWhenReady(anchorPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setIsLoading(snap?.isBuffering == true)
            .setPlaybackParameters(PlaybackParameters(if (anchorRate > 0f) anchorRate else 1f))
            .setRepeatMode(repeatMode)
            .setShuffleModeEnabled(snap?.isShuffled == true)
            .setDeviceInfo(deviceInfo)
            .setDeviceVolume(volumeSteps)
            .setIsDeviceMuted(volumeSteps == 0)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) {
            delegate.onRemotePlay()
        } else {
            delegate.onRemotePause()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> delegate.onRemoteNext()

            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> delegate.onRemotePrevious()

            else -> {
                val safePos = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
                anchorPositionMs = safePos
                delegate.onRemoteSeek(safePos)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        if (currentSnapshot?.isVolumeFixed != true) {
            val normalized = (deviceVolume.coerceIn(0, VOLUME_STEPS) / VOLUME_STEPS.toFloat()).coerceIn(0f, 1f)
            applyOptimisticVolume(normalized)
            delegate.onRemoteSetVolume(normalized)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        if (currentSnapshot?.isVolumeFixed != true) {
            val cur = currentSnapshot?.volume ?: 1f
            applyOptimisticVolume((cur + VOLUME_STEP_DELTA).coerceIn(0f, 1f))
            delegate.onRemoteAdjustVolume(VOLUME_STEP_DELTA)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        if (currentSnapshot?.isVolumeFixed != true) {
            val cur = currentSnapshot?.volume ?: 1f
            applyOptimisticVolume((cur - VOLUME_STEP_DELTA).coerceIn(0f, 1f))
            delegate.onRemoteAdjustVolume(-VOLUME_STEP_DELTA)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceMuted(muted: Boolean, flags: Int): ListenableFuture<*> {
        if (currentSnapshot?.isVolumeFixed != true) {
            val target = if (muted) 0f else lastNonZeroVolume
            applyOptimisticVolume(target)
            delegate.onRemoteSetVolume(target)
        }
        return Futures.immediateVoidFuture()
    }

    private fun applyOptimisticVolume(normalized: Float) {
        val clamped = normalized.coerceIn(0f, 1f)
        if (clamped > 0.01f) {
            lastNonZeroVolume = clamped
        }
        currentSnapshot = currentSnapshot?.copy(volume = clamped)
        invalidateState()
    }

    companion object {
        private const val ROUTING_CONTROLLER_ID = "flow_mac_remote"
        private const val VOLUME_STEPS = 20
        private const val VOLUME_STEP_DELTA = 1f / VOLUME_STEPS.toFloat()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        val mapped = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> FlowSyncRepeatMode.ALL
            Player.REPEAT_MODE_ONE -> FlowSyncRepeatMode.ONE
            else -> FlowSyncRepeatMode.OFF
        }
        delegate.onRemoteSetRepeatMode(mapped)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        delegate.onRemoteToggleShuffle()
        return Futures.immediateVoidFuture()
    }
}
