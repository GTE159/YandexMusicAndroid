package com.flow.yandexmusic.audio.service

import androidx.annotation.OptIn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.session.CacheBitmapLoader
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
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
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

    @Inject
    lateinit var okHttpClient: OkHttpClient

    private var mediaSession: MediaSession? = null
    private var remoteSyncPlayer: RemoteSyncPlayer? = null
    private var localSessionPlayer: FlowSessionPlayer? = null
    private var lastLikedButtonState: Boolean? = null
    private var bitmapExecutor: ListeningExecutorService? = null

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
            getOrCreateSessionPlayer(primaryPlayer)
        }

        val executor = MoreExecutors.listeningDecorator(Executors.newCachedThreadPool())
        bitmapExecutor = executor
        val artworkBitmapLoader = CacheBitmapLoader(
            DataSourceBitmapLoader(executor, OkHttpDataSource.Factory(okHttpClient))
        )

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
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .add(Player.COMMAND_GET_METADATA)
                    .add(Player.COMMAND_GET_TIMELINE)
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
            .setBitmapLoader(artworkBitmapLoader)
            .build()

        mediaSession = session
        addSession(session)
        playbackController.setSessionPlatformToken(session.platformToken)
        updateLikeButton(playbackController.isCurrentTrackLiked())

        orchestrator.setSessionPlayerSwapCallback { newActivePlayer ->
            if (!flowSyncCoordinator.isRemoteControlled) {
                val wrapped = getOrCreateSessionPlayer(newActivePlayer)
                if (mediaSession?.player !== wrapped) {
                    mediaSession?.player = wrapped
                }
                updateLikeButton(playbackController.isCurrentTrackLiked())
            }
        }
        flowSyncCoordinator.attachPlaybackServiceObserver(remotePlayer) { isRemote, activeRemote ->
            val targetPlayer: Player = if (isRemote && activeRemote != null) {
                activeRemote
            } else {
                getOrCreateSessionPlayer(orchestrator.activePlayer())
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        playbackController.markServiceCommandStarted()
        val session = mediaSession
        val startedInForeground = intent?.getBooleanExtra(EXTRA_STARTED_IN_FOREGROUND, false) == true
        if (startedInForeground) {
            // Ensure Android's foreground-service contract is satisfied synchronously on ID 1001;
            // Media3 replaces this notification in-place on DEFAULT_NOTIFICATION_ID as soon as active.
            if (!isPlaybackOngoing) {
                postFallbackForegroundNotification()
            } else if (session != null && session.player.mediaItemCount > 0) {
                onUpdateNotification(session, true)
            }
        }
        return result
    }

    private fun postFallbackForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null) {
            nm.cancel(LEGACY_FALLBACK_NOTIFICATION_ID)
            if (nm.getNotificationChannel(FALLBACK_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    FALLBACK_CHANNEL_ID,
                    "Воспроизведение",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(channel)
            }
        }
        val currentTrack = playbackController.currentTrack.value
        val title = currentTrack?.displayTitle?.takeIf { it.isNotBlank() } ?: "flow~"
        val subtitle = currentTrack?.artistsString?.takeIf { it.isNotBlank() } ?: "Загрузка трека…"
        val notification: Notification = NotificationCompat.Builder(this, FALLBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_flow)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSilent(true)
            .setOngoing(false)
            .build()
        ServiceCompat.startForeground(
            this,
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
    }

    private fun updateLikeButton(isLiked: Boolean) {
        if (lastLikedButtonState == isLiked) return
        val session = mediaSession ?: return
        lastLikedButtonState = isLiked
        val icon = if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        val likeButton = CommandButton.Builder(icon)
            .setDisplayName(if (isLiked) "Убрать лайк" else "Мне нравится")
            .setSessionCommand(SessionCommand(CUSTOM_COMMAND_TOGGLE_LIKE, Bundle.EMPTY))
            .build()
        session.setMediaButtonPreferences(ImmutableList.of(likeButton))
    }

    private fun getOrCreateSessionPlayer(delegate: Player): FlowSessionPlayer {
        val existing = localSessionPlayer
        if (existing != null && existing.wrappedDelegate === delegate) {
            return existing
        }
        return FlowSessionPlayer(
            delegate = delegate,
            onPlayAction = { playbackController.play() },
            onPauseAction = { playbackController.pause() },
            onSeekToSecondsAction = { sec -> playbackController.seekToSeconds(sec) },
            onNextAction = { playbackController.next() },
            onPreviousAction = { playbackController.previous() }
        ).also { created ->
            localSessionPlayer = created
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
        playbackController.setSessionPlatformToken(null)
        playbackController.setPlaybackServiceActive(false)
        flowSyncCoordinator.detachPlaybackServiceObserver()
        orchestrator.setSessionPlayerSwapCallback(null)
        playbackController.setSessionLikeStateObserver(null)
        localSessionPlayer = null
        lastLikedButtonState = null
        remoteSyncPlayer = null
        bitmapExecutor?.shutdownNow()
        bitmapExecutor = null
        mediaSession?.run {
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        const val CUSTOM_COMMAND_TOGGLE_LIKE = "com.flow.yandexmusic.TOGGLE_LIKE"
        const val EXTRA_STARTED_IN_FOREGROUND = "com.flow.yandexmusic.EXTRA_STARTED_IN_FOREGROUND"
        const val ACTION_START_PLAYBACK = "com.flow.yandexmusic.ACTION_START_PLAYBACK"
        private const val FALLBACK_CHANNEL_ID = "flow_playback_fallback"
        private const val LEGACY_FALLBACK_NOTIFICATION_ID = 47820
    }
}
