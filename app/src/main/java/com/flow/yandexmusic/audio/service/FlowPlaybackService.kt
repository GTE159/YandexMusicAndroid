package com.flow.yandexmusic.audio.service

import androidx.annotation.OptIn

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.flow.yandexmusic.MainActivity
import com.flow.yandexmusic.R
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Background playback MediaSessionService integrating dual-ExoPlayer crossfade,
 * custom Like command button, notification artwork, and lockscreen/BT controls.
 */
@AndroidEntryPoint
@OptIn(UnstableApi::class)
class FlowPlaybackService : MediaSessionService() {

    @Inject
    lateinit var orchestrator: CrossfadeOrchestrator

    @Inject
    lateinit var playbackController: PlaybackController

    @Inject
    lateinit var flowSyncCoordinator: FlowSyncCoordinator

    private var mediaSession: MediaSession? = null
    private var remoteSyncPlayer: RemoteSyncPlayer? = null

    @UnstableApi
    override fun onCreate() {
        super.onCreate()

        val notificationProvider = DefaultMediaNotificationProvider(this).apply {
            setSmallIcon(R.drawable.ic_stat_flow)
        }
        setMediaNotificationProvider(notificationProvider)
        playbackController.setPlaybackServiceActive(true)

        val primaryPlayer = orchestrator.ensureInitialized()
        val remotePlayer = RemoteSyncPlayer(
            delegate = flowSyncCoordinator,
            looper = Looper.getMainLooper()
        )
        remoteSyncPlayer = remotePlayer
        val initialSessionPlayer: Player = if (flowSyncCoordinator.isRemoteControlled) {
            remotePlayer
        } else {
            createSessionPlayer(primaryPlayer)
        }

        val launchIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val callback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val base = super.onConnect(session, controller)
                val sessionCommands = base.availableSessionCommands.buildUpon()
                    .add(SessionCommand(CUSTOM_COMMAND_TOGGLE_LIKE, Bundle.EMPTY))
                    .build()
                val playerCommands = base.availablePlayerCommands.buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(playerCommands)
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction == CUSTOM_COMMAND_TOGGLE_LIKE) {
                    playbackController.toggleLikeCurrentTrack()
                    updateLikeButton(playbackController.isCurrentTrackLiked())
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }
        }

        val session = MediaSession.Builder(this, initialSessionPlayer)
            .setId("flow_yandex_music_session")
            .setSessionActivity(launchIntent)
            .setCallback(callback)
            .build()

        mediaSession = session
        updateLikeButton(playbackController.isCurrentTrackLiked())

        orchestrator.setSessionPlayerSwapCallback { newActivePlayer ->
            if (!flowSyncCoordinator.isRemoteControlled) {
                mediaSession?.player = createSessionPlayer(newActivePlayer)
                updateLikeButton(playbackController.isCurrentTrackLiked())
            }
        }
        flowSyncCoordinator.attachPlaybackServiceObserver(remotePlayer) { isRemote, activeRemote ->
            val targetPlayer: Player = if (isRemote && activeRemote != null) {
                activeRemote
            } else {
                createSessionPlayer(orchestrator.activePlayer())
            }
            if (mediaSession?.player !== targetPlayer) {
                mediaSession?.player = targetPlayer
            }
            updateLikeButton(playbackController.isCurrentTrackLiked())
        }
        playbackController.setSessionLikeStateObserver { liked ->
            updateLikeButton(liked)
        }
    }

    private fun updateLikeButton(isLiked: Boolean) {
        val session = mediaSession ?: return
        val icon = if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        val likeButton = CommandButton.Builder(icon)
            .setDisplayName(if (isLiked) "Убрать лайк" else "Мне нравится")
            .setSessionCommand(SessionCommand(CUSTOM_COMMAND_TOGGLE_LIKE, Bundle.EMPTY))
            .build()
        session.setMediaButtonPreferences(ImmutableList.of(likeButton))
    }

    private fun createSessionPlayer(delegate: Player): Player {
        return object : ForwardingPlayer(delegate) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun play() {
                playbackController.play()
            }

            override fun pause() {
                playbackController.pause()
            }

            override fun seekToNext() {
                playbackController.next()
            }

            override fun seekToNextMediaItem() {
                playbackController.next()
            }

            override fun seekToPrevious() {
                playbackController.previous()
            }

            override fun seekToPreviousMediaItem() {
                playbackController.previous()
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        playbackController.setPlaybackServiceActive(false)
        flowSyncCoordinator.detachPlaybackServiceObserver()
        orchestrator.setSessionPlayerSwapCallback(null)
        playbackController.setSessionLikeStateObserver(null)
        remoteSyncPlayer = null
        mediaSession?.run {
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        const val CUSTOM_COMMAND_TOGGLE_LIKE = "com.flow.yandexmusic.TOGGLE_LIKE"
    }
}
