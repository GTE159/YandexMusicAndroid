package com.flow.yandexmusic.audio.service

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.IdentityHashMap

/**
 * MediaSession [ForwardingPlayer] wrapper that delegates transport actions to [PlaybackController]
 * and preserves custom transport commands (such as [Player.COMMAND_SEEK_TO_NEXT] and
 * [Player.COMMAND_SEEK_TO_PREVIOUS]) across single-item ExoPlayer timeline updates.
 *
 * Raw [ForwardingPlayer] forwards `Player.Listener.onAvailableCommandsChanged` directly from the
 * delegate ExoPlayer, which clears Next/Prev when ExoPlayer holds a single MediaItem and causes
 * Media3's notification and legacy session stub to hide/reject skip controls.
 */
@UnstableApi
internal class FlowSessionPlayer(
    delegate: Player,
    private val onPlayAction: () -> Unit,
    private val onPauseAction: () -> Unit,
    private val onSeekToSecondsAction: (Double) -> Unit,
    private val onNextAction: () -> Unit,
    private val onPreviousAction: () -> Unit
) : ForwardingPlayer(delegate) {

    val wrappedDelegate: Player
        get() = wrappedPlayer

    private val listenerProxies = IdentityHashMap<Player.Listener, ListenerProxy>()

    override fun getAvailableCommands(): Player.Commands {
        return augmentAvailableCommands(super.getAvailableCommands())
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return if (command in GUARANTEED_SESSION_COMMANDS) {
            true
        } else {
            super.isCommandAvailable(command)
        }
    }

    override fun getMediaMetadata(): MediaMetadata {
        val base = super.getMediaMetadata()
        val itemMeta = super.getCurrentMediaItem()?.mediaMetadata ?: return base
        val needsTitle = base.title.isNullOrBlank() && !itemMeta.title.isNullOrBlank()
        val needsArtist = base.artist.isNullOrBlank() && !itemMeta.artist.isNullOrBlank()
        val needsAlbum = base.albumTitle.isNullOrBlank() && !itemMeta.albumTitle.isNullOrBlank()
        val needsArtwork = base.artworkUri == null && base.artworkData == null && itemMeta.artworkUri != null
        if (!needsTitle && !needsArtist && !needsAlbum && !needsArtwork) {
            return base
        }
        return base.buildUpon()
            .apply {
                if (needsTitle) setTitle(itemMeta.title)
                if (needsArtist) setArtist(itemMeta.artist)
                if (needsAlbum) setAlbumTitle(itemMeta.albumTitle)
                if (needsArtwork) setArtworkUri(itemMeta.artworkUri)
            }
            .build()
    }

    override fun addListener(listener: Player.Listener) {
        val proxy = synchronized(listenerProxies) {
            listenerProxies[listener]?.let { return }
            ListenerProxy(this, listener).also { created ->
                listenerProxies[listener] = created
            }
        }
        wrappedPlayer.addListener(proxy)
    }

    override fun removeListener(listener: Player.Listener) {
        val proxy = synchronized(listenerProxies) {
            listenerProxies.remove(listener)
        }
        if (proxy != null) {
            wrappedPlayer.removeListener(proxy)
        } else {
            super.removeListener(listener)
        }
    }

    override fun play() {
        onPlayAction()
    }

    override fun pause() {
        onPauseAction()
    }

    override fun stop() {
        onPauseAction()
        super.stop()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            onPlayAction()
        } else {
            onPauseAction()
        }
    }

    override fun seekTo(positionMs: Long) {
        onSeekToSecondsAction(positionMs.coerceAtLeast(0L) / 1000.0)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        onSeekToSecondsAction(positionMs.coerceAtLeast(0L) / 1000.0)
    }

    override fun seekToDefaultPosition() {
        onSeekToSecondsAction(0.0)
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        onSeekToSecondsAction(0.0)
    }

    override fun seekToNext() {
        onNextAction()
    }

    override fun seekToNextMediaItem() {
        onNextAction()
    }

    override fun seekToPrevious() {
        onPreviousAction()
    }

    override fun seekToPreviousMediaItem() {
        onPreviousAction()
    }

    private class ListenerProxy(
        private val owner: FlowSessionPlayer,
        private val target: Player.Listener
    ) : Player.Listener by target {
        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            target.onAvailableCommandsChanged(augmentAvailableCommands(availableCommands))
        }

        override fun onEvents(player: Player, events: Player.Events) {
            target.onEvents(owner, events)
        }
    }

    companion object {
        internal val GUARANTEED_SESSION_COMMANDS = intArrayOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TIMELINE
        )

        fun augmentAvailableCommands(base: Player.Commands): Player.Commands {
            return base.buildUpon()
                .addAll(*GUARANTEED_SESSION_COMMANDS)
                .build()
        }
    }
}
