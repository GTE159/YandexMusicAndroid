package com.flow.yandexmusic.audio.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.flow.yandexmusic.MainActivity
import com.flow.yandexmusic.R
import com.flow.yandexmusic.audio.state.FlowRepeatMode
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.sync.PlaybackStateSnapshot
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.Executors
import javax.inject.Inject

/**
 * Background playback MediaSessionService integrating a single permanent [FlowUnifiedSessionPlayer],
 * artwork preloading/decoding, custom Like command button, and clean Media3 notification/headset routing.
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
    lateinit var flowImagePipeline: FlowImagePipeline

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSession? = null
    private var unifiedSessionPlayer: FlowUnifiedSessionPlayer? = null
    private var lastLikedButtonState: Boolean? = null
    private var bitmapExecutor: ListeningExecutorService? = null
    private var sessionBitmapLoader: FlowSessionBitmapLoader? = null
    private var mediaButtonDispatcher: MediaButtonDispatchController? = null

    @UnstableApi
    override fun onCreate() {
        super.onCreate()

        val notificationProvider = DefaultMediaNotificationProvider(this).apply {
            setSmallIcon(R.drawable.ic_stat_flow)
        }
        setMediaNotificationProvider(notificationProvider)
        playbackController.setPlaybackServiceActive(true)
        orchestrator.ensureInitialized()

        val executor = MoreExecutors.listeningDecorator(Executors.newCachedThreadPool())
        bitmapExecutor = executor
        val artworkBitmapLoader = FlowSessionBitmapLoader(
            context = applicationContext,
            imagePipeline = flowImagePipeline,
            executor = executor
        )
        sessionBitmapLoader = artworkBitmapLoader

        val localDelegate = object : LocalSessionPlayerDelegate {
            override fun onPlay() = playbackController.play()
            override fun onPause() = playbackController.pause()
            override fun onSeekToSeconds(seconds: Double) = playbackController.seekToSeconds(seconds)
            override fun onNext() = playbackController.next()
            override fun onPrevious() = playbackController.previous()
            override fun onSetRepeatMode(mode: FlowRepeatMode) = playbackController.setRepeatMode(mode)
            override fun onToggleShuffle() = playbackController.toggleShuffle()
            override fun liveDurationMs(): Long = playbackController.localDurationMs()
        }

        val sessionPlayer = FlowUnifiedSessionPlayer.create(
            localDelegate = localDelegate,
            remoteDelegate = flowSyncCoordinator,
            bitmapLoader = artworkBitmapLoader,
            mainExecutor = ContextCompat.getMainExecutor(this),
            looper = Looper.getMainLooper()
        )
        unifiedSessionPlayer = sessionPlayer

        mediaButtonDispatcher = MediaButtonDispatchController(
            handler = mainHandler,
            onPlay = { sessionPlayer.play() },
            onPause = { sessionPlayer.pause() },
            onTogglePlayPause = {
                if (sessionPlayer.playWhenReady) {
                    sessionPlayer.pause()
                } else {
                    sessionPlayer.play()
                }
            },
            onNext = { sessionPlayer.seekToNext() },
            onPrevious = { sessionPlayer.seekToPrevious() }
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
                    .addAll(*UnifiedSessionCore.BASE_GUARANTEED_COMMANDS)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(playerCommands)
                    .build()
            }

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                mediaButtonEvent: Intent
            ): Boolean {
                if (mediaButtonEvent.action != Intent.ACTION_MEDIA_BUTTON) {
                    return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
                }
                val keyEvent = IntentCompat.getParcelableExtra(
                    mediaButtonEvent,
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent::class.java
                ) ?: return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)

                val keyCode = keyEvent.keyCode
                val isMediaKey = keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_STOP ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD ||
                    keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD

                if (!isMediaKey) {
                    return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
                }

                // Media3 1.8.0 handles PLAY_PAUSE/PLAY/PAUSE/STOP/NEXT/PREVIOUS/SKIP_* cleanly,
                // but drops single-tap KEYCODE_HEADSETHOOK in applyMediaButtonKeyEvent().
                // Intercept only HEADSETHOOK or cold-start events before notification controller connects.
                val needsLocalDispatch = keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                    session.mediaNotificationControllerInfo == null
                if (!needsLocalDispatch) {
                    return false
                }

                val dispatcher = mediaButtonDispatcher
                    ?: return super.onMediaButtonEvent(session, controllerInfo, mediaButtonEvent)
                val isLegacyController =
                    controllerInfo.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
                return dispatcher.handleKeyEvent(
                    action = keyEvent.action,
                    keyCode = keyEvent.keyCode,
                    repeatCount = keyEvent.repeatCount,
                    enableDoubleTapDetection = isLegacyController
                )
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

        val session = MediaSession.Builder(this, sessionPlayer)
            .setId("flow_yandex_music_session")
            .setSessionActivity(launchIntent)
            .setCallback(callback)
            .setBitmapLoader(artworkBitmapLoader)
            .build()

        mediaSession = session
        addSession(session)
        playbackController.setSessionPlatformToken(session.platformToken)
        playbackController.setSessionArtworkPreloader { uri ->
            sessionBitmapLoader?.preload(uri)
        }
        updateLikeButton(playbackController.isCurrentTrackLiked())

        playbackController.setLocalSessionStateObserver { mirror, switchToLocal ->
            sessionPlayer.syncLocalState(mirror, switchToLocal = switchToLocal)
            if (mirror.track != null) {
                cancelLegacyFallbackNotification()
            }
        }
        playbackController.setSessionLikeStateObserver { liked ->
            updateLikeButton(liked)
        }

        flowSyncCoordinator.attachUnifiedSessionObserver(
            object : FlowSyncCoordinator.UnifiedSessionSyncObserver {
                override fun onSwitchToLocalMode() {
                    sessionPlayer.syncLocalState(
                        mirror = playbackController.buildLocalSessionMirror(),
                        switchToLocal = true
                    )
                    updateLikeButton(playbackController.isCurrentTrackLiked())
                }

                override fun onRemoteSnapshot(
                    snapshot: PlaybackStateSnapshot,
                    compensatedPositionMs: Long,
                    preserveVolume: Boolean,
                    switchToRemote: Boolean
                ) {
                    sessionPlayer.updateRemoteSnapshot(
                        snapshot = snapshot,
                        compensatedPositionMs = compensatedPositionMs,
                        preserveVolume = preserveVolume,
                        switchToRemote = switchToRemote
                    )
                    if (snapshot.currentTrack != null) {
                        cancelLegacyFallbackNotification()
                    }
                    updateLikeButton(snapshot.currentTrack?.isLiked ?: false)
                }

                override fun onRemoteTrackArtwork(trackId: String, jpegBytes: ByteArray) {
                    sessionPlayer.updateRemoteTrackArtwork(trackId, jpegBytes)
                }

                override fun onRemoteInterpolatedPosition(positionMs: Long) {
                    sessionPlayer.updateRemoteInterpolatedPosition(positionMs)
                }

                override fun onRemoteMarkPaused() {
                    sessionPlayer.markRemotePaused()
                }

                override fun onRemoteClearState() {
                    sessionPlayer.clearRemoteState()
                }
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        playbackController.markServiceCommandStarted()
        val session = mediaSession
        val startedInForeground = intent?.getBooleanExtra(EXTRA_STARTED_IN_FOREGROUND, false) == true
        if (startedInForeground && !isPlaybackOngoing) {
            if (session != null && session.player.mediaItemCount > 0) {
                cancelLegacyFallbackNotification()
                onUpdateNotification(session, true)
            } else {
                postColdStartFallbackNotification()
            }
        }
        return result
    }

    private fun postColdStartFallbackNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(FALLBACK_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                FALLBACK_CHANNEL_ID,
                "Воспроизведение",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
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
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            LEGACY_FALLBACK_NOTIFICATION_ID,
            notification,
            fgType
        )
    }

    private fun cancelLegacyFallbackNotification() {
        getSystemService(NotificationManager::class.java)?.cancel(LEGACY_FALLBACK_NOTIFICATION_ID)
    }

    private fun updateLikeButton(isLiked: Boolean) {
        if (Looper.myLooper() != mainHandler.looper) {
            mainHandler.post { updateLikeButton(isLiked) }
            return
        }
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

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        mediaButtonDispatcher?.clearPendingPlayPause()
        mediaButtonDispatcher = null
        playbackController.setSessionPlatformToken(null)
        playbackController.setPlaybackServiceActive(false)
        flowSyncCoordinator.detachPlaybackServiceObserver()
        playbackController.setSessionLikeStateObserver(null)
        playbackController.setLocalSessionStateObserver(null)
        playbackController.setSessionArtworkPreloader(null)
        sessionBitmapLoader = null
        unifiedSessionPlayer = null
        lastLikedButtonState = null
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
