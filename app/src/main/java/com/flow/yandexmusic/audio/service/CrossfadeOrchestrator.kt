package com.flow.yandexmusic.audio.service

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.flow.yandexmusic.audio.datasource.OfflineEncryptedDataSource
import com.flow.yandexmusic.audio.dsp.EqualizerParameterBridge
import com.flow.yandexmusic.audio.dsp.TenBandEqAudioProcessor
import com.flow.yandexmusic.audio.output.AndroidAudioDeviceManager
import com.flow.yandexmusic.data.local.SecureVault
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

interface OrchestratorListener {
    fun onTrackEnded(isPrimaryPlayer: Boolean)
    fun onPlayerError(exception: PlaybackException)
    fun onPlayingChanged(isPlaying: Boolean)
    fun onIsLoadingChanged(isLoading: Boolean)
    fun onCrossfadeTransitionCompleted(incomingTrackId: String)
    fun onExternalPauseRequested()
    fun onExternalPlayRequested()
    fun onActivePlayerStateChanged() {}
}

/**
 * Dual-ExoPlayer engine host supporting zero-gap equal-power crossfades, unified AudioFocus
 * across player swaps, headset/noisy pause, shared OkHttp/Offline .ymo DataSource, and per-pipeline
 * 10-band Biquad EQ AudioProcessors.
 */
@Singleton
@OptIn(UnstableApi::class)
class CrossfadeOrchestrator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val secureVault: SecureVault,
    private val equalizerBridge: EqualizerParameterBridge,
    private val audioDeviceManager: AndroidAudioDeviceManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var playerA: ExoPlayer? = null
    private var playerB: ExoPlayer? = null
    private var activeIsA: Boolean = true
    private var activeMediaItemId: String? = null

    private var listener: OrchestratorListener? = null
    private var sessionPlayerSwapCallback: ((Player) -> Unit)? = null

    private var crossfadeJob: Job? = null
    private var preloadedMediaItem: MediaItem? = null
    private var preloadedForTrackId: String? = null

    var isCrossfading: Boolean = false
        private set

    private var userVolume: Float = 1f
    private var wasPausedByTransientFocusLoss: Boolean = false
    private var hasAudioFocus: Boolean = false
    private var noisyReceiverRegistered: Boolean = false
    private var suppressNoisyUntilElapsedMs: Long = 0L
    private var handoffStandbyTargetVolume: Float = 1f

    private val audioOkHttpClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .cache(null)
            .retryOnConnectionFailure(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val compositeDataSourceFactory: DataSource.Factory by lazy {
        val okHttpFactory = OkHttpDataSource.Factory(audioOkHttpClient)
        val offlineFactory = OfflineEncryptedDataSource.Factory(secureVault) { cleanId ->
            File(File(context.filesDir, "offline_cache/audio"), "$cleanId.ymo")
        }
        DataSource.Factory {
            RoutingDataSource(
                okHttp = okHttpFactory.createDataSource(),
                offline = offlineFactory.createDataSource()
            )
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                wasPausedByTransientFocusLoss = false
                listener?.onExternalPauseRequested()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (activePlayer().isPlaying || isCrossfading) {
                    wasPausedByTransientFocusLoss = true
                    listener?.onExternalPauseRequested()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                applyScaledVolume(0.25f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                applyScaledVolume(1f)
                if (wasPausedByTransientFocusLoss) {
                    wasPausedByTransientFocusLoss = false
                    listener?.onExternalPlayRequested()
                }
            }
        }
    }

    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AndroidAudioAttributes.Builder()
                    .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                    .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (android.os.SystemClock.elapsedRealtime() < suppressNoisyUntilElapsedMs) {
                    return
                }
                wasPausedByTransientFocusLoss = false
                listener?.onExternalPauseRequested()
            }
        }
    }

    fun suppressNoisyForHandoff(durationMs: Long = 3_000L) {
        suppressNoisyUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(0L)
    }

    fun setListener(orchestratorListener: OrchestratorListener?) {
        listener = orchestratorListener
    }

    fun setSessionPlayerSwapCallback(callback: ((Player) -> Unit)?) {
        sessionPlayerSwapCallback = callback
    }

    private fun ensurePlayersCreated() {
        if (playerA == null || playerB == null) {
            playerA = createExoPlayer().also { audioDeviceManager.applyToPlayer(it) }
            playerB = createExoPlayer().also { audioDeviceManager.applyToPlayer(it) }
            audioDeviceManager.setRoutingListener {
                playerA?.let(audioDeviceManager::applyToPlayer)
                playerB?.let(audioDeviceManager::applyToPlayer)
            }
        }
    }

    private fun currentActivePlayerOrNull(): ExoPlayer? =
        if (activeIsA) playerA else playerB

    fun ensureInitialized(): Player {
        ensurePlayersCreated()
        return currentActivePlayerOrNull()!!
    }

    fun activePlayer(): ExoPlayer {
        ensurePlayersCreated()
        return currentActivePlayerOrNull()!!
    }

    fun standbyPlayer(): ExoPlayer {
        ensurePlayersCreated()
        return if (activeIsA) playerB!! else playerA!!
    }

    fun loadAndPlay(mediaItem: MediaItem, seekPositionMs: Long? = null, autoPlay: Boolean = true) {
        ensureInitialized()
        cancelCrossfade(stopOutgoing = true)
        preloadedMediaItem = null
        preloadedForTrackId = null

        val primary = activePlayer()
        activeMediaItemId = mediaItem.mediaId
        primary.volume = userVolume
        primary.playWhenReady = autoPlay
        primary.setMediaItem(mediaItem)
        if (seekPositionMs != null && seekPositionMs > 0L) {
            primary.seekTo(seekPositionMs)
        }
        primary.prepare()
        if (autoPlay) {
            requestAudioFocus()
            registerNoisyReceiver()
            primary.play()
        } else {
            primary.pause()
        }
        listener?.onActivePlayerStateChanged()
    }

    fun prepareNextItem(mediaItem: MediaItem) {
        ensureInitialized()
        if (isCrossfading) return
        if (preloadedForTrackId == mediaItem.mediaId && preloadedMediaItem?.localConfiguration?.uri == mediaItem.localConfiguration?.uri) {
            return
        }
        preloadedMediaItem = mediaItem
        preloadedForTrackId = mediaItem.mediaId
        val standby = standbyPlayer()
        standby.playWhenReady = false
        standby.volume = 0f
        standby.setMediaItem(mediaItem)
        standby.prepare()
    }

    /**
     * Promotes an already-prepared standby player to active immediately (e.g. on natural track end
     * while the screen is off), avoiding a fresh network resolution round-trip during Doze.
     */
    fun promotePreparedNext(expectedMediaId: String, autoPlay: Boolean = true): Boolean {
        ensureInitialized()
        if (isCrossfading) return false
        if (preloadedForTrackId != expectedMediaId) return false
        val incoming = standbyPlayer()
        if (incoming.mediaItemCount == 0 ||
            incoming.playbackState == Player.STATE_IDLE ||
            incoming.playerError != null
        ) {
            return false
        }

        val outgoing = activePlayer()
        preloadedMediaItem = null
        preloadedForTrackId = null

        activeIsA = !activeIsA
        activeMediaItemId = expectedMediaId

        incoming.volume = userVolume
        sessionPlayerSwapCallback?.invoke(incoming)
        if (autoPlay && requestAudioFocus()) {
            registerNoisyReceiver()
            incoming.play()
        }

        outgoing.pause()
        outgoing.stop()
        outgoing.clearMediaItems()
        outgoing.volume = userVolume
        listener?.onActivePlayerStateChanged()
        return true
    }

    fun clearPreloadedNext() {
        if (isCrossfading) return
        preloadedMediaItem = null
        preloadedForTrackId = null
        standbyPlayer().stop()
        standbyPlayer().clearMediaItems()
    }

    suspend fun prepareHandoffItem(
        mediaItem: MediaItem,
        seekPositionMs: Long,
        waitForReadyMs: Long = 1_200L
    ) {
        ensureInitialized()
        if (isCrossfading) return
        preloadedMediaItem = mediaItem
        preloadedForTrackId = mediaItem.mediaId
        val standby = standbyPlayer()
        standby.playWhenReady = false
        standby.volume = 0f
        standby.setMediaItem(mediaItem)
        if (seekPositionMs > 0L) {
            standby.seekTo(seekPositionMs)
        }
        standby.prepare()

        if (waitForReadyMs > 0L) {
            val deadline = android.os.SystemClock.elapsedRealtime() + waitForReadyMs
            while (standby.playbackState == Player.STATE_BUFFERING &&
                android.os.SystemClock.elapsedRealtime() < deadline
            ) {
                delay(25L)
            }
        }
    }

    fun discardPreparedHandoff() {
        clearPreloadedNext()
    }

    suspend fun fadeOutAndPauseForHandoff(durationMs: Long = 150L) {
        crossfadeJob?.cancel()
        crossfadeJob = null
        isCrossfading = false
        val primary = currentActivePlayerOrNull()
        val standby = if (activeIsA) playerB else playerA
        val startVol = primary?.volume ?: userVolume
        if (primary != null && primary.isPlaying && durationMs > 0L && startVol > 0.01f) {
            val steps = 6
            val stepDelay = (durationMs / steps).coerceAtLeast(15L)
            for (i in 1..steps) {
                val frac = 1f - (i.toFloat() / steps.toFloat())
                primary.volume = (startVol * frac).coerceIn(0f, 1f)
                delay(stepDelay)
            }
        }
        primary?.pause()
        primary?.stop()
        primary?.clearMediaItems()
        primary?.volume = userVolume
        standby?.pause()
        standby?.stop()
        standby?.clearMediaItems()
        standby?.volume = userVolume
        preloadedMediaItem = null
        preloadedForTrackId = null
        activeMediaItemId = null
        abandonAudioFocus()
        unregisterNoisyReceiver()
        // Allow AudioFlinger to close AudioTrack cleanly before Bluetooth A2DP teardown
        delay(200L)
    }

    suspend fun loadAndFadeInForHandoff(
        mediaItem: MediaItem,
        seekPositionMs: Long,
        autoPlay: Boolean,
        fadeInMs: Long = 150L
    ): Boolean {
        ensureInitialized()
        if (isCrossfading) {
            cancelCrossfade(stopOutgoing = true)
        }

        val standby = standbyPlayer()
        val canPromoteStandby = preloadedForTrackId == mediaItem.mediaId &&
            standby.mediaItemCount > 0 &&
            standby.currentMediaItem?.localConfiguration?.uri == mediaItem.localConfiguration?.uri

        val target: ExoPlayer
        if (canPromoteStandby) {
            val oldPrimary = activePlayer()
            oldPrimary.pause()
            oldPrimary.stop()
            oldPrimary.clearMediaItems()
            activeIsA = !activeIsA
            target = standby
        } else {
            standby.pause()
            standby.stop()
            standby.clearMediaItems()
            target = activePlayer()
            target.setMediaItem(mediaItem)
            target.prepare()
        }

        preloadedMediaItem = null
        preloadedForTrackId = null
        activeMediaItemId = mediaItem.mediaId

        if (seekPositionMs > 0L) {
            target.seekTo(seekPositionMs)
        }

        if (autoPlay) {
            suppressNoisyForHandoff(3_000L)
            var focusGranted = requestAudioFocus()
            if (!focusGranted) {
                delay(200L)
                focusGranted = requestAudioFocus()
            }
            if (!focusGranted) {
                target.volume = userVolume
                target.pause()
                if (canPromoteStandby) {
                    sessionPlayerSwapCallback?.invoke(target)
                }
                listener?.onActivePlayerStateChanged()
                return false
            }
            registerNoisyReceiver()
            target.volume = if (fadeInMs > 0L) 0f else userVolume
            if (canPromoteStandby) {
                sessionPlayerSwapCallback?.invoke(target)
            }
            target.play()
            listener?.onActivePlayerStateChanged()
            if (fadeInMs > 0L) {
                val steps = 5
                val stepDelay = (fadeInMs / steps).coerceAtLeast(15L)
                for (i in 1..steps) {
                    val frac = i.toFloat() / steps.toFloat()
                    target.volume = (userVolume * frac).coerceIn(0f, 1f)
                    delay(stepDelay)
                }
            }
            target.volume = userVolume
            listener?.onActivePlayerStateChanged()
            return true
        } else {
            target.volume = userVolume
            target.pause()
            if (canPromoteStandby) {
                sessionPlayerSwapCallback?.invoke(target)
            }
            listener?.onActivePlayerStateChanged()
            return true
        }
    }

    fun getVolume(): Float = userVolume

    fun setVolume(volume: Float) {
        userVolume = volume.coerceIn(0f, 1f)
        if (!isCrossfading) {
            playerA?.volume = userVolume
            playerB?.volume = userVolume
        }
    }

    fun abandonAudioFocusForRemoteMode() {
        abandonAudioFocus()
        unregisterNoisyReceiver()
        listener?.onActivePlayerStateChanged()
    }

    fun startEqualPowerCrossfade(
        nextMediaItem: MediaItem,
        durationSeconds: Double
    ): Boolean {
        ensureInitialized()
        if (isCrossfading || durationSeconds <= 0.1) return false
        if (!requestAudioFocus()) return false

        val outgoing = activePlayer()
        val incoming = standbyPlayer()

        val alreadyPrepared = preloadedForTrackId == nextMediaItem.mediaId &&
            incoming.mediaItemCount > 0 &&
            incoming.currentMediaItem?.localConfiguration?.uri == nextMediaItem.localConfiguration?.uri

        if (!alreadyPrepared) {
            incoming.setMediaItem(nextMediaItem)
            incoming.prepare()
        }

        preloadedMediaItem = null
        preloadedForTrackId = null

        activeIsA = !activeIsA
        activeMediaItemId = nextMediaItem.mediaId
        isCrossfading = true

        incoming.volume = 0f
        sessionPlayerSwapCallback?.invoke(incoming)
        incoming.play()
        listener?.onActivePlayerStateChanged()

        val totalMs = (durationSeconds * 1000.0).toLong().coerceAtLeast(250L)
        crossfadeJob = scope.launch {
            val stepMs = 40L
            val startedAt = System.currentTimeMillis()
            while (isActive) {
                val elapsed = System.currentTimeMillis() - startedAt
                val fraction = (elapsed.toDouble() / totalMs.toDouble()).coerceIn(0.0, 1.0)
                val outGain = cos(fraction * (PI / 2.0)).toFloat().coerceIn(0f, 1f)
                val inGain = sin(fraction * (PI / 2.0)).toFloat().coerceIn(0f, 1f)
                outgoing.volume = userVolume * outGain
                incoming.volume = userVolume * inGain
                if (fraction >= 1.0) break
                delay(stepMs)
            }
            outgoing.pause()
            outgoing.stop()
            outgoing.clearMediaItems()
            outgoing.volume = userVolume
            incoming.volume = userVolume
            isCrossfading = false
            listener?.onCrossfadeTransitionCompleted(nextMediaItem.mediaId)
        }
        return true
    }

    fun play(): Boolean {
        ensureInitialized()
        if (!requestAudioFocus()) return false
        registerNoisyReceiver()
        val primary = activePlayer()
        if (primary.playbackState == Player.STATE_ENDED) {
            primary.seekTo(0L)
        } else if (primary.playbackState == Player.STATE_IDLE && primary.mediaItemCount > 0) {
            primary.prepare()
        }
        primary.play()
        if (isCrossfading) {
            val standby = standbyPlayer()
            if (standby.playbackState == Player.STATE_IDLE && standby.mediaItemCount > 0) {
                standby.prepare()
            }
            standby.play()
        }
        listener?.onActivePlayerStateChanged()
        return true
    }

    fun pause() {
        wasPausedByTransientFocusLoss = false
        playerA?.pause()
        playerB?.pause()
        unregisterNoisyReceiver()
        listener?.onActivePlayerStateChanged()
    }

    fun seekTo(positionMs: Long) {
        if (isCrossfading) {
            cancelCrossfade(stopOutgoing = true)
        }
        activePlayer().seekTo(positionMs.coerceAtLeast(0L))
        listener?.onActivePlayerStateChanged()
    }

    fun cancelCrossfade(stopOutgoing: Boolean) {
        crossfadeJob?.cancel()
        crossfadeJob = null
        if (!isCrossfading && !stopOutgoing) return
        isCrossfading = false
        val standby = standbyPlayer()
        if (stopOutgoing) {
            standby.pause()
            standby.stop()
            standby.clearMediaItems()
        }
        standby.volume = userVolume
        activePlayer().volume = userVolume
    }

    fun stopAndClear() {
        cancelCrossfade(stopOutgoing = true)
        preloadedMediaItem = null
        preloadedForTrackId = null
        activeMediaItemId = null
        playerA?.pause()
        playerA?.stop()
        playerA?.clearMediaItems()
        playerB?.pause()
        playerB?.stop()
        playerB?.clearMediaItems()
        abandonAudioFocus()
        unregisterNoisyReceiver()
        listener?.onActivePlayerStateChanged()
    }

    fun release() {
        stopAndClear()
        playerA?.release()
        playerB?.release()
        playerA = null
        playerB = null
    }

    fun currentPositionMs(): Long = playerA?.let { activePlayer().currentPosition } ?: 0L
    fun durationMs(): Long = playerA?.let { activePlayer().duration.coerceAtLeast(0L) } ?: 0L
    fun bufferedPositionMs(): Long = playerA?.let { activePlayer().bufferedPosition.coerceAtLeast(0L) } ?: 0L
    fun isPlaying(): Boolean = playerA?.let { activePlayer().isPlaying } ?: false

    private fun applyScaledVolume(scale: Float) {
        if (!isCrossfading) {
            playerA?.volume = userVolume * scale
            playerB?.volume = userVolume * scale
        }
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val am = audioManager ?: return true
        val result = am.requestAudioFocus(focusRequest)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        audioManager?.abandonAudioFocusRequest(focusRequest)
        hasAudioFocus = false
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiverRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        runCatching { context.unregisterReceiver(noisyReceiver) }
        noisyReceiverRegistered = false
    }

    private fun createExoPlayer(): ExoPlayer {
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(TenBandEqAudioProcessor(equalizerBridge)))
                    .build()
            }
        }

        val mediaAudioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 90_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000
            )
            .setBackBuffer(/* backBufferDurationMs = */ 5_000, /* retainBackBufferFromKeyframe = */ false)
            .build()

        val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(6) {
            override fun getMinimumLoadableRetryCount(dataType: Int): Int = 6

            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val invalidResponse = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
                    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()
                if (invalidResponse != null && invalidResponse.responseCode in setOf(401, 403, 404, 410, 416)) {
                    return C.TIME_UNSET
                }
                return (loadErrorInfo.errorCount * 750L).coerceAtMost(4_000L)
            }
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(compositeDataSourceFactory)
            .setLoadErrorHandlingPolicy(loadErrorPolicy)

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(mediaAudioAttributes, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val isPrimary = exo === currentActivePlayerOrNull()
                if (!isPrimary) return
                listener?.onActivePlayerStateChanged()
                if (playbackState == Player.STATE_ENDED) {
                    listener?.onTrackEnded(isPrimaryPlayer = true)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (exo === currentActivePlayerOrNull()) {
                    listener?.onActivePlayerStateChanged()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (exo === currentActivePlayerOrNull() || isCrossfading) {
                    listener?.onPlayingChanged(isPlaying)
                    listener?.onActivePlayerStateChanged()
                }
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                if (exo === currentActivePlayerOrNull()) {
                    listener?.onIsLoadingChanged(isLoading)
                    listener?.onActivePlayerStateChanged()
                }
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                if (exo === currentActivePlayerOrNull()) {
                    listener?.onActivePlayerStateChanged()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (exo === currentActivePlayerOrNull()) {
                    listener?.onActivePlayerStateChanged()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (exo === currentActivePlayerOrNull()) {
                    listener?.onPlayerError(error)
                }
            }
        })

        return exo
    }

    private class RoutingDataSource(
        private val okHttp: DataSource,
        private val offline: DataSource
    ) : DataSource {
        private var current: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            okHttp.addTransferListener(transferListener)
            offline.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val target = if (dataSpec.uri.scheme == OfflineEncryptedDataSource.SCHEME) offline else okHttp
            current = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return current?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        override fun getUri() = current?.uri

        override fun getResponseHeaders(): Map<String, List<String>> {
            return current?.responseHeaders ?: emptyMap()
        }

        override fun close() {
            try {
                current?.close()
            } finally {
                current = null
            }
        }
    }
}
