package com.flow.yandexmusic.audio.state

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession as PlatformMediaSession
import android.net.Uri
import android.os.PowerManager
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.flow.yandexmusic.audio.datasource.OfflineEncryptedDataSource
import com.flow.yandexmusic.audio.dsp.EqualizerParameterBridge
import com.flow.yandexmusic.audio.dsp.EqualizerPresets
import com.flow.yandexmusic.audio.output.AndroidAudioDeviceManager
import com.flow.yandexmusic.audio.service.CrossfadeOrchestrator
import com.flow.yandexmusic.audio.service.FlowPlaybackService
import com.flow.yandexmusic.audio.service.LocalPlaybackMirror
import com.flow.yandexmusic.audio.service.OrchestratorListener
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.sync.FlowSyncConstants
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMAudioCodecPreference
import com.flow.yandexmusic.domain.model.YMAudioQualityPreset
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMDownloadInfo
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveTrackOutcome
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import com.flow.yandexmusic.sync.AudioOutputInfoDTO
import com.flow.yandexmusic.sync.AudioTransportKindDTO
import com.flow.yandexmusic.sync.CommandPayload
import com.flow.yandexmusic.sync.FlowSyncQueueWindow
import com.flow.yandexmusic.sync.FlowSyncRepeatMode
import com.flow.yandexmusic.sync.HandoffAbortReason
import com.flow.yandexmusic.sync.PlaybackStateSnapshot
import com.flow.yandexmusic.sync.RotorSyncDTO
import com.flow.yandexmusic.sync.SyncTrackDTO
import com.flow.yandexmusic.sync.WaveContextDTO
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

enum class FlowRepeatMode(val title: String) {
    OFF("Без повтора"),
    ALL("Повтор очереди"),
    ONE("Повтор трека");

    fun next(): FlowRepeatMode = when (this) {
        OFF -> ALL
        ALL -> ONE
        ONE -> OFF
    }
}

@Immutable
data class PlayerAudioFormatBadge(
    val codec: String,
    val bitrateKbps: Int,
    val isLossless: Boolean,
    val isOffline: Boolean,
    val isBitPerfectUsb: Boolean
)

/**
 * Clean public playback facade used by UI screens, ViewModels, Wave controller, and repositories.
 * Leaves room for future remote/Handoff extensions cleanly without coupling UI to ExoPlayer internals.
 */
@Singleton
class PlaybackController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val orchestrator: CrossfadeOrchestrator,
    private val networkClient: YMNetworkClient,
    private val settingsDataStore: SettingsDataStore,
    private val authService: AuthService,
    private val equalizerBridge: EqualizerParameterBridge,
    private val audioDeviceManager: AndroidAudioDeviceManager,
    val progressTracker: PlaybackProgressTracker
) : SessionLifecycleListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _queue = MutableStateFlow<List<YMTrack>>(emptyList())
    val queue: StateFlow<List<YMTrack>> = _queue.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _currentTrack = MutableStateFlow<YMTrack?>(null)
    val currentTrack: StateFlow<YMTrack?> = _currentTrack.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _isShuffleEnabled = MutableStateFlow(false)
    val isShuffleEnabled: StateFlow<Boolean> = _isShuffleEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(FlowRepeatMode.OFF)
    val repeatMode: StateFlow<FlowRepeatMode> = _repeatMode.asStateFlow()

    private val _isWaveMode = MutableStateFlow(false)
    val isWaveMode: StateFlow<Boolean> = _isWaveMode.asStateFlow()

    private val _activeWaveContext = MutableStateFlow<YMWaveContext>(YMWaveContext.MyWaveDefault)
    val activeWaveContext: StateFlow<YMWaveContext> = _activeWaveContext.asStateFlow()

    private val _activeWaveVibe = MutableStateFlow(YMWaveVibePreset.DEFAULT_WAVE)
    val activeWaveVibe: StateFlow<YMWaveVibePreset> = _activeWaveVibe.asStateFlow()

    private val _currentStreamInfo = MutableStateFlow<YMDownloadInfo?>(null)
    val currentStreamInfo: StateFlow<YMDownloadInfo?> = _currentStreamInfo.asStateFlow()

    private val _availableStreamInfos = MutableStateFlow<List<YMDownloadInfo>>(emptyList())
    val availableStreamInfos: StateFlow<List<YMDownloadInfo>> = _availableStreamInfos.asStateFlow()

    private val _isCurrentOffline = MutableStateFlow(false)
    val isCurrentOffline: StateFlow<Boolean> = _isCurrentOffline.asStateFlow()

    private val _showSubscriptionRequiredDialog = MutableStateFlow(false)
    val showSubscriptionRequiredDialog: StateFlow<Boolean> = _showSubscriptionRequiredDialog.asStateFlow()

    private val _audioFormatBadge = MutableStateFlow<PlayerAudioFormatBadge?>(null)
    val audioFormatBadge: StateFlow<PlayerAudioFormatBadge?> = _audioFormatBadge.asStateFlow()

    private val _isRemoteControlled = MutableStateFlow(false)
    val isRemoteControlledFlow: StateFlow<Boolean> = _isRemoteControlled.asStateFlow()
    val isRemoteControlled: Boolean
        get() = _isRemoteControlled.value

    private val _remoteOwnerName = MutableStateFlow<String?>(null)
    val remoteOwnerName: StateFlow<String?> = _remoteOwnerName.asStateFlow()

    private val _remoteOutputInfo = MutableStateFlow<AudioOutputInfoDTO?>(null)
    val remoteOutputInfo: StateFlow<AudioOutputInfoDTO?> = _remoteOutputInfo.asStateFlow()

    private val _remoteVolume = MutableStateFlow(1.0f)
    val remoteVolume: StateFlow<Float> = _remoteVolume.asStateFlow()

    private val _isRemoteVolumeFixed = MutableStateFlow(false)
    val isRemoteVolumeFixed: StateFlow<Boolean> = _isRemoteVolumeFixed.asStateFlow()

    private val _sessionPlatformToken = MutableStateFlow<PlatformMediaSession.Token?>(null)
    val sessionPlatformToken: StateFlow<PlatformMediaSession.Token?> = _sessionPlatformToken.asStateFlow()

    @Volatile
    var waveDelegate: PlaybackWaveDelegate? = null

    @Volatile
    var libraryDelegate: PlaybackLibraryDelegate? = null

    @Volatile
    var remoteCommandDelegate: PlaybackRemoteDelegate? = null

    var queueVersion: Long = 0L
        private set

    var lastPlayActionAtMs: Long? = null
        private set

    private var remoteQueueWindowStart: Int = 0
    private var preparedHandoffTrackId: String? = null
    private var preparedHandoffMedia: ResolvedTrackMedia? = null

    private var sessionLikeStateObserver: ((Boolean) -> Unit)? = null
    private var localSessionStateObserver: ((LocalPlaybackMirror, Boolean) -> Unit)? = null
    private var sessionArtworkPreloader: ((Uri?) -> Unit)? = null

    private var latestSettings: FlowUserSettings = FlowUserSettings()
    private var unshuffledQueue: List<YMTrack> = emptyList()
    private var manuallyPinnedWaveCleanIds: MutableSet<String> = mutableSetOf()
    private var continuationSource: QueueContinuationSource = QueueContinuationSource.None
    private var isContinuationFetching: Boolean = false
    private var pendingContinuationAdvance: Boolean = false
    private var pendingWaveAdvance: Boolean = false

    private var currentLoadJob: Job? = null
    private var prefetchJob: Job? = null
    private var progressPollingJob: Job? = null
    private var nextPreloadedItem: MediaItem? = null
    private var nextPreloadedCleanId: String? = null
    private var nextPreloadedInfo: YMDownloadInfo? = null
    private var nextPreloadedAllInfos: List<YMDownloadInfo> = emptyList()
    private var nextPreloadedOffline: Boolean = false

    private var retryCount: Int = 0
    private var playedSinceRetrySec: Double = 0.0
    private var suppressNextSkipTelemetry: Boolean = false
    private var accumulatedPlayedSec: Double = 0.0
    private var lastObservedTimeSec: Double = 0.0
    private var hasReportedStartForCurrentTrack: Boolean = false
    private var hasStartedService: Boolean = false
    private var mediaControllerFuture: ListenableFuture<MediaController>? = null
    private var boundMediaController: MediaController? = null
    private var transitionWakeLock: PowerManager.WakeLock? = null

    val isPendingWaveAdvance: Boolean
        get() = pendingWaveAdvance

    init {
        scope.launch {
            settingsDataStore.settingsFlow.collect { newSettings ->
                val prev = latestSettings
                latestSettings = newSettings
                val eqLockedRecently = (System.currentTimeMillis() - eqMutationTimestampMs) < 1_000L
                if (!eqLockedRecently) {
                    equalizerBridge.update(
                        isEnabled = newSettings.eqEnabled,
                        preampDb = newSettings.eqPreampDb,
                        bandGainsDb = newSettings.eqBandsDb,
                        isBypassedForBitPerfect = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive &&
                            newSettings.usbBitPerfectEnabled
                    )
                } else {
                    latestSettings = newSettings.copy(
                        eqEnabled = latestSettings.eqEnabled,
                        eqPresetId = latestSettings.eqPresetId,
                        eqPreampDb = latestSettings.eqPreampDb,
                        eqBandsDb = latestSettings.eqBandsDb
                    )
                }
                audioDeviceManager.configurePolicy(
                    preferredDeviceId = newSettings.preferredAudioDeviceId,
                    bitPerfectEnabled = newSettings.usbBitPerfectEnabled,
                    fixedVolumeEnabled = newSettings.usbFixedVolumeEnabled
                )

                val qualityChanged = prev.audioQualityPreset != newSettings.audioQualityPreset ||
                    prev.audioCodecPreference != newSettings.audioCodecPreference
                if (qualityChanged && _currentTrack.value != null && !_isCurrentOffline.value) {
                    reloadCurrentTrackStream(forceRefresh = false, autoPlay = _isPlaying.value)
                }
            }
        }

        scope.launch {
            audioDeviceManager.bitPerfectStatus.collect { bp ->
                equalizerBridge.setBitPerfectBypass(bp.isBitPerfectActive && latestSettings.usbBitPerfectEnabled)
                val badge = _audioFormatBadge.value
                if (badge != null) {
                    _audioFormatBadge.value = badge.copy(isBitPerfectUsb = bp.isBitPerfectActive)
                }
            }
        }

        orchestrator.setListener(object : OrchestratorListener {
            override fun onTrackEnded(isPrimaryPlayer: Boolean) {
                handleTrackNaturalEnd()
            }

            override fun onPlayerError(exception: PlaybackException) {
                handlePlayerError(exception)
            }

            override fun onPlayingChanged(isPlaying: Boolean) {
                if (isRemoteControlled) return
                val active = orchestrator.activePlayer()
                val bufferingIntent = active.playWhenReady &&
                    active.playbackState == Player.STATE_BUFFERING
                _isPlaying.value = isPlaying || orchestrator.isCrossfading || bufferingIntent
                if (_isPlaying.value) {
                    ensureProgressPolling()
                }
                if (isPlaying) {
                    releaseTransitionWakeLock()
                }
                notifyLocalSessionStateChanged()
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                if (isRemoteControlled) return
                if (!isLoading) {
                    _isLoading.value = false
                }
                notifyLocalSessionStateChanged()
            }

            override fun onActivePlayerStateChanged() {
                if (isRemoteControlled) return
                val active = orchestrator.activePlayer()
                val bufferingIntent = active.playWhenReady &&
                    active.playbackState == Player.STATE_BUFFERING
                _isPlaying.value = active.isPlaying || orchestrator.isCrossfading || bufferingIntent
                if (active.playbackState == Player.STATE_READY ||
                    active.playbackState == Player.STATE_ENDED ||
                    active.playbackState == Player.STATE_IDLE
                ) {
                    if (currentLoadJob?.isActive != true) {
                        _isLoading.value = false
                    }
                    if (active.isPlaying) {
                        releaseTransitionWakeLock()
                    }
                }
                if (_isPlaying.value) {
                    ensureProgressPolling()
                }
                notifyLocalSessionStateChanged()
            }

            override fun onCrossfadeTransitionCompleted(incomingTrackId: String) {
                commitCrossfadeToNextTrack(incomingTrackId)
            }

            override fun onExternalPauseRequested() {
                pause()
            }

            override fun onExternalPlayRequested() {
                play()
            }
        })
    }

    fun clearPendingWaveAdvance() {
        pendingWaveAdvance = false
    }

    fun setSessionLikeStateObserver(observer: ((Boolean) -> Unit)?) {
        sessionLikeStateObserver = observer
    }

    internal fun setLocalSessionStateObserver(observer: ((LocalPlaybackMirror, Boolean) -> Unit)?) {
        localSessionStateObserver = observer
    }

    fun setSessionArtworkPreloader(preloader: ((Uri?) -> Unit)?) {
        sessionArtworkPreloader = preloader
    }

    internal fun buildLocalSessionMirror(): LocalPlaybackMirror {
        val active = orchestrator.activePlayer()
        val track = _currentTrack.value
        val activeMediaId = active.currentMediaItem?.mediaId
        val resolving = track != null &&
            currentLoadJob?.isActive == true &&
            activeMediaId != track.cleanTrackId
        return LocalPlaybackMirror(
            track = track,
            artworkUri = track?.let { resolveTrackArtworkUri(it)?.toString() },
            isResolvingTrack = resolving,
            exoPlaybackState = active.playbackState,
            exoPlayWhenReady = active.playWhenReady,
            intentPlaying = _isPlaying.value,
            positionMs = orchestrator.currentPositionMs().coerceAtLeast(0L),
            durationMs = localDurationMs(),
            repeatMode = _repeatMode.value,
            isShuffleEnabled = _isShuffleEnabled.value
        )
    }

    private fun notifyLocalSessionStateChanged(switchToLocal: Boolean = false) {
        if (!switchToLocal && isRemoteControlled) return
        localSessionStateObserver?.invoke(buildLocalSessionMirror(), switchToLocal)
    }

    fun notifyLikeStateChanged(trackId: String) {
        val current = _currentTrack.value ?: return
        if (OfflineTrackID.clean(current.id) == OfflineTrackID.clean(trackId)) {
            sessionLikeStateObserver?.invoke(isCurrentTrackLiked())
        }
    }

    fun isCurrentTrackLiked(): Boolean {
        val current = _currentTrack.value ?: return false
        return libraryDelegate?.isLiked(current.id) ?: false
    }

    fun toggleLikeCurrentTrack() {
        val track = _currentTrack.value ?: return
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteToggleLike(track)
            return
        }
        scope.launch {
            libraryDelegate?.toggleLike(track)
            sessionLikeStateObserver?.invoke(isCurrentTrackLiked())
            remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
        }
    }

    fun dismissSubscriptionDialog() {
        _showSubscriptionRequiredDialog.value = false
    }

    fun checkSubscriptionEligibility(): Boolean {
        val allowed = authService.hasOfflinePlusEntitlement
        if (!allowed) {
            _showSubscriptionRequiredDialog.value = true
        }
        return allowed
    }

    fun playQueue(
        tracks: List<YMTrack>,
        startIndex: Int = 0,
        waveMode: Boolean = false,
        waveContext: YMWaveContext = YMWaveContext.MyWaveDefault,
        waveVibe: YMWaveVibePreset = YMWaveVibePreset.DEFAULT_WAVE,
        enableShuffle: Boolean = _isShuffleEnabled.value,
        continuation: QueueContinuationSource = QueueContinuationSource.None
    ) {
        val playable = tracks.filter { !it.isPlaceholder && !it.isSpacer }
        if (playable.isEmpty()) return

        if (isRemoteControlled) {
            val clamped = startIndex.coerceIn(0, playable.lastIndex)
            if (waveMode) {
                remoteCommandDelegate?.onRemoteCommand(
                    CommandPayload.startWave(
                        context = WaveContextDTO.fromWaveContext(waveContext),
                        vibe = waveVibe.rawValue
                    )
                )
            } else {
                val windowStart = (clamped - 25).coerceAtLeast(0)
                val windowEnd = (windowStart + 200).coerceAtMost(playable.size)
                val windowSlice = playable.subList(windowStart, windowEnd).map { track ->
                    SyncTrackDTO.fromTrack(
                        track = track,
                        isLiked = libraryDelegate?.isLiked(track.id) ?: false
                    )
                }
                val relativeStart = (clamped - windowStart).coerceIn(0, windowSlice.lastIndex)
                remoteCommandDelegate?.onRemoteCommand(
                    CommandPayload.playTrackContext(
                        tracks = windowSlice,
                        startIndex = relativeStart,
                        sourceTitle = if (waveContext != YMWaveContext.MyWaveDefault) waveContext.title else null
                    )
                )
            }
            return
        }

        val currentBefore = _currentTrack.value
        if (currentBefore != null && _isPlaying.value) {
            waveDelegate?.onTrackSkipped(currentBefore, accumulatedPlayedSec)
            if (_isWaveMode.value) {
                waveDelegate?.onWaveTrackOutcome(
                    currentBefore,
                    YMWaveTrackOutcome.Skipped(accumulatedPlayedSec)
                )
            }
        }
        suppressNextSkipTelemetry = true

        lastPlayActionAtMs = System.currentTimeMillis()
        queueVersion++
        _isWaveMode.value = waveMode
        _activeWaveContext.value = waveContext
        _activeWaveVibe.value = waveVibe
        manuallyPinnedWaveCleanIds.clear()
        continuationSource = if (waveMode) QueueContinuationSource.None else continuation
        pendingContinuationAdvance = false
        pendingWaveAdvance = false

        val clampedStart = startIndex.coerceIn(0, playable.lastIndex)
        if (!waveMode && enableShuffle) {
            unshuffledQueue = playable
            val anchor = playable[clampedStart]
            val rest = playable.filterIndexed { idx, _ -> idx != clampedStart }.shuffled()
            _queue.value = listOf(anchor) + rest
            _isShuffleEnabled.value = true
            playTrack(0)
        } else {
            unshuffledQueue = if (enableShuffle) playable else emptyList()
            _isShuffleEnabled.value = !waveMode && enableShuffle
            _queue.value = playable
            playTrack(clampedStart)
        }
    }

    fun playSingleTrack(track: YMTrack) {
        playQueue(listOf(track), startIndex = 0, waveMode = false, enableShuffle = false)
    }

    fun appendToQueue(newTracks: List<YMTrack>) {
        if (isRemoteControlled) return
        val valid = newTracks.filter { !it.isPlaceholder && !it.isSpacer }
        if (valid.isEmpty()) return
        val wasWaitingWave = pendingWaveAdvance
        pendingWaveAdvance = false

        val updated = _queue.value.toMutableList().apply { addAll(valid) }
        var newIdx = _currentIndex.value
        if (_isWaveMode.value && newIdx > 40) {
            val dropCount = newIdx - 10
            if (dropCount > 0 && dropCount < updated.size) {
                repeat(dropCount) { updated.removeAt(0) }
                newIdx -= dropCount
            }
        } else if (!_isWaveMode.value && _isShuffleEnabled.value) {
            unshuffledQueue = unshuffledQueue + valid
        }

        queueVersion++
        _currentIndex.value = newIdx
        _queue.value = updated

        if (_isWaveMode.value && wasWaitingWave && newIdx + 1 < updated.size) {
            playTrack(newIdx + 1)
        } else {
            remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
        }
    }

    fun insertNext(track: YMTrack) {
        if (isRemoteControlled) return
        val currentList = _queue.value.toMutableList()
        if (currentList.isEmpty()) {
            playSingleTrack(track)
            return
        }
        val insertIdx = (_currentIndex.value + 1).coerceAtMost(currentList.size)
        currentList.add(insertIdx, track)
        queueVersion++
        _queue.value = currentList
        if (insertIdx == _currentIndex.value + 1) {
            invalidatePreload()
        }
        if (!_isWaveMode.value && _isShuffleEnabled.value) {
            unshuffledQueue = unshuffledQueue + track
        }
        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
    }

    fun removeFromQueue(index: Int) {
        if (isRemoteControlled) {
            val list = _queue.value
            if (index !in list.indices || index == _currentIndex.value) return
            remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.removeQueueIndex(remoteQueueWindowStart + index)
            )
            val mutable = list.toMutableList().apply { removeAt(index) }
            if (index < _currentIndex.value) {
                _currentIndex.value = (_currentIndex.value - 1).coerceAtLeast(0)
            }
            _queue.value = mutable
            return
        }
        val list = _queue.value
        if (index !in list.indices || index == _currentIndex.value) return
        val mutable = list.toMutableList().apply { removeAt(index) }
        if (index < _currentIndex.value) {
            _currentIndex.value = (_currentIndex.value - 1).coerceAtLeast(0)
        }
        queueVersion++
        _queue.value = mutable
        if (index == _currentIndex.value + 1) {
            invalidatePreload()
        }
        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        if (isRemoteControlled) {
            val mutable = _queue.value.toMutableList()
            if (fromIndex !in mutable.indices || toIndex !in mutable.indices || fromIndex == toIndex) return
            remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.moveQueueItem(
                    fromIndex = remoteQueueWindowStart + fromIndex,
                    toIndex = remoteQueueWindowStart + toIndex
                )
            )
            val item = mutable.removeAt(fromIndex)
            mutable.add(toIndex, item)
            val cur = _currentIndex.value
            _currentIndex.value = when {
                cur == fromIndex -> toIndex
                fromIndex < cur && toIndex >= cur -> cur - 1
                fromIndex > cur && toIndex <= cur -> cur + 1
                else -> cur
            }
            _queue.value = mutable
            return
        }
        val mutable = _queue.value.toMutableList()
        if (fromIndex !in mutable.indices || toIndex !in mutable.indices || fromIndex == toIndex) return
        val item = mutable.removeAt(fromIndex)
        mutable.add(toIndex, item)
        val cur = _currentIndex.value
        _currentIndex.value = when {
            cur == fromIndex -> toIndex
            fromIndex < cur && toIndex >= cur -> cur - 1
            fromIndex > cur && toIndex <= cur -> cur + 1
            else -> cur
        }
        queueVersion++
        _queue.value = mutable
        invalidatePreload()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
    }

    fun injectTracksIntoActiveWave(rawTracks: List<YMTrack>): List<YMTrack> {
        if (!_isWaveMode.value) return emptyList()
        val valid = rawTracks.filter { !it.isPlaceholder && !it.isSpacer }
        if (valid.isEmpty()) return emptyList()

        val currentClean = _currentTrack.value?.cleanTrackId
        val list = _queue.value
        val curIdx = _currentIndex.value
        if (curIdx + 1 < list.size) {
            val upcomingClean = list.subList(curIdx + 1, list.size).map { it.cleanTrackId }.toSet()
            manuallyPinnedWaveCleanIds.retainAll(upcomingClean)
        } else {
            manuallyPinnedWaveCleanIds.clear()
        }

        val seenBatch = HashSet<String>()
        val accepted = ArrayList<YMTrack>(valid.size)
        val toInsert = ArrayList<YMTrack>(valid.size)
        for (track in valid) {
            val clean = track.cleanTrackId
            if (!seenBatch.add(clean)) continue
            accepted.add(track)
            if (clean != currentClean) {
                toInsert.add(track)
            }
        }

        if (list.isEmpty()) {
            if (toInsert.isNotEmpty()) {
                toInsert.forEach { manuallyPinnedWaveCleanIds.add(it.cleanTrackId) }
                _queue.value = toInsert
                _currentIndex.value = 0
                playTrack(0)
            }
            return accepted
        }

        if (toInsert.isNotEmpty()) {
            val insertCleanSet = toInsert.map { it.cleanTrackId }.toSet()
            val preservedPinned = if (curIdx + 1 < list.size) {
                list.subList(curIdx + 1, list.size).filter {
                    val c = it.cleanTrackId
                    manuallyPinnedWaveCleanIds.contains(c) && !insertCleanSet.contains(c)
                }
            } else {
                emptyList()
            }
            val prefix = list.subList(0, (curIdx + 1).coerceAtMost(list.size))
            toInsert.forEach { manuallyPinnedWaveCleanIds.add(it.cleanTrackId) }

            val hadPendingWave = pendingWaveAdvance
            pendingWaveAdvance = false
            _queue.value = prefix + preservedPinned + toInsert
            invalidatePreload()

            if (hadPendingWave && curIdx + 1 < _queue.value.size) {
                playTrack(curIdx + 1)
            }
        }
        return accepted
    }

    fun playTrack(index: Int) {
        val list = _queue.value
        if (index !in list.indices) return
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.playQueueIndex(remoteQueueWindowStart + index))
            return
        }
        if (!checkSubscriptionEligibility()) return

        orchestrator.cancelCrossfade(stopOutgoing = true)
        pendingWaveAdvance = false

        val previous = _currentTrack.value
        if (previous != null && _isPlaying.value && !suppressNextSkipTelemetry) {
            waveDelegate?.onTrackSkipped(previous, accumulatedPlayedSec)
            if (_isWaveMode.value) {
                waveDelegate?.onWaveTrackOutcome(
                    previous,
                    YMWaveTrackOutcome.Skipped(accumulatedPlayedSec)
                )
            }
        }
        suppressNextSkipTelemetry = false

        val nextTrack = list[index]
        lastPlayActionAtMs = System.currentTimeMillis()
        _currentIndex.value = index
        manuallyPinnedWaveCleanIds.remove(nextTrack.cleanTrackId)
        _currentTrack.value = nextTrack
        val matchesPreloaded = nextPreloadedCleanId == nextTrack.cleanTrackId && nextPreloadedItem != null
        if (!matchesPreloaded) {
            invalidatePreload()
        }
        retryCount = 0
        playedSinceRetrySec = 0.0
        accumulatedPlayedSec = 0.0
        lastObservedTimeSec = 0.0
        hasReportedStartForCurrentTrack = false
        progressTracker.reset()
        sessionArtworkPreloader?.invoke(resolveTrackArtworkUri(nextTrack))
        sessionLikeStateObserver?.invoke(isCurrentTrackLiked())
        notifyLocalSessionStateChanged()

        loadAndStartTrack(nextTrack, seekPositionMs = null, forceRefresh = false, autoPlay = true)

        if (_isWaveMode.value && (list.size - index) <= 2) {
            waveDelegate?.onQueueNeedsMoreTracks()
        } else {
            maybePrefetchContinuation()
        }
        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
    }

    fun togglePlayPause() {
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.togglePlayPause())
            return
        }
        if (_isPlaying.value) pause() else play()
    }

    fun play() {
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.play())
            return
        }
        val track = _currentTrack.value ?: return
        if (!checkSubscriptionEligibility()) return
        val active = orchestrator.activePlayer()
        if (active.mediaItemCount == 0 || active.playerError != null) {
            val resumeMs = (lastObservedTimeSec * 1000.0).toLong().coerceAtLeast(0L)
            loadAndStartTrack(track, seekPositionMs = resumeMs, forceRefresh = false, autoPlay = true)
            return
        }
        lastPlayActionAtMs = System.currentTimeMillis()
        ensureServiceStarted()
        val started = orchestrator.play()
        if (started) {
            _isPlaying.value = true
            ensureProgressPolling()
            remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
        } else {
            _isPlaying.value = orchestrator.isPlaying()
        }
        notifyLocalSessionStateChanged()
    }

    fun pause() {
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.pause())
            return
        }
        orchestrator.pause()
        _isPlaying.value = false
        releaseTransitionWakeLock()
        notifyLocalSessionStateChanged()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
    }

    fun seekToSeconds(seconds: Double) {
        val track = _currentTrack.value ?: return
        val dur = progressTracker.progress.value.durationSec
            .takeIf { it > 0.0 }
            ?: track.durationSeconds
        val targetSec = seconds.coerceIn(0.0, dur.coerceAtLeast(0.0))
        progressTracker.updateImmediateFromScrub(targetSec)
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteSeek((targetSec * 1000.0).toLong())
            return
        }
        orchestrator.seekTo((targetSec * 1000.0).toLong())
        lastObservedTimeSec = targetSec
        notifyLocalSessionStateChanged()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
    }

    fun next() {
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.next())
            return
        }
        val nextIdx = _currentIndex.value + 1
        val list = _queue.value
        when {
            nextIdx < list.size -> {
                pendingWaveAdvance = false
                pendingContinuationAdvance = false
                playTrack(nextIdx)
            }
            _isWaveMode.value -> {
                pendingWaveAdvance = true
                waveDelegate?.onQueueNeedsMoreTracks()
            }
            _repeatMode.value == FlowRepeatMode.ALL && list.isNotEmpty() -> {
                playTrack(0)
            }
            continuationSource != QueueContinuationSource.None -> {
                pendingContinuationAdvance = true
                maybePrefetchContinuation()
            }
        }
    }

    fun previous() {
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.previous())
            return
        }
        val elapsed = progressTracker.progress.value.currentTimeSec
        if (elapsed > 3.0) {
            seekToSeconds(0.0)
            return
        }
        val prevIdx = _currentIndex.value - 1
        if (prevIdx >= 0) {
            playTrack(prevIdx)
        } else if (_repeatMode.value == FlowRepeatMode.ALL && _queue.value.isNotEmpty()) {
            playTrack(_queue.value.lastIndex)
        } else {
            seekToSeconds(0.0)
        }
    }

    fun toggleShuffle() {
        if (_isWaveMode.value) return
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.toggleShuffle())
            return
        }
        val nextState = !_isShuffleEnabled.value
        _isShuffleEnabled.value = nextState
        val current = _currentTrack.value
        val curList = _queue.value
        if (curList.isEmpty()) return

        if (nextState) {
            unshuffledQueue = curList
            val currentClean = current?.cleanTrackId
            val rest = curList.filter { it.cleanTrackId != currentClean }.shuffled()
            _queue.value = if (current != null) listOf(current) + rest else rest
            _currentIndex.value = 0
        } else if (unshuffledQueue.isNotEmpty()) {
            val currentClean = current?.cleanTrackId
            _queue.value = unshuffledQueue
            _currentIndex.value = unshuffledQueue.indexOfFirst { it.cleanTrackId == currentClean }.coerceAtLeast(0)
            unshuffledQueue = emptyList()
        }
        queueVersion++
        invalidatePreload()
        notifyLocalSessionStateChanged()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
    }

    fun cycleRepeatMode() {
        val nextMode = _repeatMode.value.next()
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.setRepeat(FlowSyncRepeatMode.fromFlowRepeatMode(nextMode))
            )
            return
        }
        _repeatMode.value = nextMode
        notifyLocalSessionStateChanged()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
    }

    fun setRepeatMode(mode: FlowRepeatMode) {
        if (isRemoteControlled) {
            remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.setRepeat(FlowSyncRepeatMode.fromFlowRepeatMode(mode))
            )
            return
        }
        _repeatMode.value = mode
        notifyLocalSessionStateChanged()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
    }

    fun setVolumeNormalized(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        if (isRemoteControlled) {
            _remoteVolume.value = clamped
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.setVolume(clamped))
            return
        }
        orchestrator.setVolume(clamped)
        remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
    }

    fun adjustVolumeNormalized(delta: Float) {
        if (isRemoteControlled) {
            val next = (_remoteVolume.value + delta).coerceIn(0f, 1f)
            _remoteVolume.value = next
            remoteCommandDelegate?.onRemoteCommand(CommandPayload.adjustVolume(delta))
            return
        }
        setVolumeNormalized(orchestrator.getVolume() + delta)
    }

    fun selectStreamVariant(info: YMDownloadInfo) {
        val track = _currentTrack.value ?: return
        val currentPosMs = orchestrator.currentPositionMs()
        val wasPlaying = _isPlaying.value
        loadAndStartTrack(
            track = track,
            seekPositionMs = currentPosMs,
            forceRefresh = false,
            autoPlay = wasPlaying,
            specificVariant = info
        )
    }

    fun reloadCurrentTrackStream(forceRefresh: Boolean = false, autoPlay: Boolean = _isPlaying.value) {
        val track = _currentTrack.value ?: return
        val posMs = orchestrator.currentPositionMs()
        loadAndStartTrack(track = track, seekPositionMs = posMs, forceRefresh = forceRefresh, autoPlay = autoPlay)
    }

    private var eqMutationTimestampMs: Long = 0L

    fun updateEqualizer(
        enabled: Boolean,
        presetId: String,
        preampDb: Float,
        bandsDb: List<Float>
    ) {
        val normalizedBands = List(EqualizerPresets.BAND_COUNT) { idx ->
            (bandsDb.getOrNull(idx) ?: 0f).coerceIn(-12f, 12f)
        }
        val safePreamp = preampDb.coerceIn(-12f, 12f)
        eqMutationTimestampMs = System.currentTimeMillis()
        latestSettings = latestSettings.copy(
            eqEnabled = enabled,
            eqPresetId = presetId,
            eqPreampDb = safePreamp,
            eqBandsDb = normalizedBands
        )
        equalizerBridge.update(
            isEnabled = enabled,
            preampDb = safePreamp,
            bandGainsDb = normalizedBands,
            isBypassedForBitPerfect = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive &&
                latestSettings.usbBitPerfectEnabled
        )
        scope.launch {
            settingsDataStore.saveEqualizer(enabled, presetId, safePreamp, normalizedBands)
        }
    }

    fun updateEqualizerBand(bandIndex: Int, gainDb: Float) {
        if (bandIndex !in 0 until EqualizerPresets.BAND_COUNT) return
        val updated = MutableList(EqualizerPresets.BAND_COUNT) { idx ->
            (latestSettings.eqBandsDb.getOrNull(idx) ?: 0f).coerceIn(-12f, 12f)
        }
        updated[bandIndex] = gainDb.coerceIn(-12f, 12f)
        updateEqualizer(
            enabled = latestSettings.eqEnabled,
            presetId = "custom",
            preampDb = latestSettings.eqPreampDb,
            bandsDb = updated
        )
    }

    fun applyEqualizerPreset(presetId: String) {
        val preset = EqualizerPresets.byId(presetId) ?: return
        updateEqualizer(
            enabled = true,
            presetId = preset.id,
            preampDb = preset.preampDb,
            bandsDb = preset.bandGainsDb
        )
    }

    fun resetEqualizer() {
        updateEqualizer(
            enabled = latestSettings.eqEnabled,
            presetId = EqualizerPresets.FLAT.id,
            preampDb = 0f,
            bandsDb = EqualizerPresets.FLAT.bandGainsDb
        )
    }

    fun stopAndClear() {
        currentLoadJob?.cancel()
        prefetchJob?.cancel()
        progressPollingJob?.cancel()
        currentLoadJob = null
        prefetchJob = null
        progressPollingJob = null
        orchestrator.stopAndClear()
        _isPlaying.value = false
        _isLoading.value = false
        _errorMessage.value = null
        _currentTrack.value = null
        _queue.value = emptyList()
        _currentIndex.value = 0
        _isWaveMode.value = false
        _activeWaveContext.value = YMWaveContext.MyWaveDefault
        _activeWaveVibe.value = YMWaveVibePreset.DEFAULT_WAVE
        _isShuffleEnabled.value = false
        _isRemoteControlled.value = false
        _remoteOwnerName.value = null
        _remoteOutputInfo.value = null
        remoteQueueWindowStart = 0
        pendingWaveAdvance = false
        pendingContinuationAdvance = false
        continuationSource = QueueContinuationSource.None
        manuallyPinnedWaveCleanIds.clear()
        _errorMessage.value = null
        preparedHandoffTrackId = null
        preparedHandoffMedia = null
        unshuffledQueue = emptyList()
        manuallyPinnedWaveCleanIds.clear()
        continuationSource = QueueContinuationSource.None
        _currentStreamInfo.value = null
        _availableStreamInfos.value = emptyList()
        _audioFormatBadge.value = null
        _isCurrentOffline.value = false
        invalidatePreload()
        releaseTransitionWakeLock()
        progressTracker.reset()
        notifyLocalSessionStateChanged()
    }

    // MARK: - FlowSync Integration (Remote Mode & Handoff)

    fun setRemoteControlled(remote: Boolean, ownerName: String? = null) {
        if (remote) {
            currentLoadJob?.cancel()
            prefetchJob?.cancel()
            progressPollingJob?.cancel()
            currentLoadJob = null
            prefetchJob = null
            progressPollingJob = null
            suppressNextSkipTelemetry = true
            pendingWaveAdvance = false
            pendingContinuationAdvance = false
            preparedHandoffTrackId = null
            preparedHandoffMedia = null
            orchestrator.stopAndClear()
            _isRemoteControlled.value = true
            _remoteOwnerName.value = ownerName
            releaseTransitionWakeLock()
            ensureServiceStarted(allowForegroundStart = false)
        } else {
            _isRemoteControlled.value = false
            _remoteOwnerName.value = null
            _remoteOutputInfo.value = null
            remoteQueueWindowStart = 0
        }
    }

    fun applyRemoteSnapshot(
        snapshot: PlaybackStateSnapshot,
        interpolatedPositionSec: Double,
        preserveSeekPosition: Boolean = false,
        preserveVolume: Boolean = false,
        remotePeerName: String? = null
    ) {
        if (!isRemoteControlled) return
        _remoteOwnerName.value = remotePeerName ?: _remoteOwnerName.value
        _remoteOutputInfo.value = snapshot.audioOutputInfo
        if (!preserveVolume) {
            _remoteVolume.value = snapshot.volume.coerceIn(0f, 1f)
        }
        _isRemoteVolumeFixed.value = snapshot.isVolumeFixed
        _isPlaying.value = snapshot.isPlaying
        _isLoading.value = snapshot.isBuffering
        _repeatMode.value = snapshot.repeatMode.toFlowRepeatMode()
        _isShuffleEnabled.value = snapshot.isShuffled

        val rotor = snapshot.rotorState
        if (rotor != null) {
            _isWaveMode.value = rotor.isWaveActive
            _activeWaveContext.value = rotor.context.toWaveContext()
            _activeWaveVibe.value = YMWaveVibePreset.fromRawValue(rotor.vibe)
        } else {
            _isWaveMode.value = false
        }

        val remoteTrack = snapshot.currentTrack?.toYMTrack()
        _currentTrack.value = remoteTrack
        _isCurrentOffline.value = false

        val window = snapshot.queueWindow
        if (window != null) {
            remoteQueueWindowStart = snapshot.queueWindowStart
            _queue.value = window.map { it.toYMTrack() }
            val localIdx = (snapshot.currentQueueIndex - snapshot.queueWindowStart)
            _currentIndex.value = if (_queue.value.isEmpty()) 0 else localIdx.coerceIn(0, _queue.value.lastIndex)
        } else if (remoteTrack != null) {
            val matchedIdx = _queue.value.indexOfFirst { it.cleanTrackId == remoteTrack.cleanTrackId }
            if (matchedIdx >= 0) {
                _currentIndex.value = matchedIdx
            } else {
                remoteQueueWindowStart = snapshot.currentQueueIndex
                _queue.value = listOf(remoteTrack)
                _currentIndex.value = 0
            }
        }

        val outInfo = snapshot.audioOutputInfo
        _audioFormatBadge.value = PlayerAudioFormatBadge(
            codec = outInfo.codecDisplay ?: "MAC",
            bitrateKbps = 0,
            isLossless = outInfo.codecDisplay?.contains("FLAC", ignoreCase = true) == true ||
                outInfo.codecDisplay?.contains("ALAC", ignoreCase = true) == true ||
                (outInfo.bitDepth ?: 0) >= 24,
            isOffline = false,
            isBitPerfectUsb = outInfo.isBitPerfect
        )

        val durSec = when {
            snapshot.durationMs > 0L -> snapshot.durationMs / 1000.0
            remoteTrack != null -> remoteTrack.durationSeconds
            else -> 0.0
        }
        if (!preserveSeekPosition) {
            progressTracker.update(interpolatedPositionSec, durSec)
        }
        if (remoteTrack != null) {
            sessionArtworkPreloader?.invoke(resolveTrackArtworkUri(remoteTrack))
        }
        sessionLikeStateObserver?.invoke(snapshot.currentTrack?.isLiked ?: false)
        if (snapshot.isPlaying && !hasStartedService) {
            ensureServiceStarted(allowForegroundStart = true)
        }
    }

    suspend fun prepareForHandoff(track: YMTrack, positionMs: Long): HandoffAbortReason? {
        return try {
            val resolved = resolveTrackMediaItem(
                track = track,
                specificVariant = null,
                forceRefresh = false
            )
            preparedHandoffTrackId = track.cleanTrackId
            preparedHandoffMedia = resolved
            orchestrator.prepareHandoffItem(resolved.mediaItem, positionMs.coerceAtLeast(0L))
            null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            preparedHandoffTrackId = null
            preparedHandoffMedia = null
            val isNetworkFailure = t is java.io.IOException ||
                t is java.net.UnknownHostException ||
                t is java.net.ConnectException ||
                t is java.net.SocketTimeoutException ||
                t.cause is java.io.IOException
            if (isNetworkFailure) HandoffAbortReason.OFFLINE_NO_NETWORK else HandoffAbortReason.STREAM_ERROR
        }
    }

    suspend fun commitPreparedHandoff(
        snapshot: PlaybackStateSnapshot,
        exactPositionMs: Long,
        shouldPlay: Boolean,
        fadeInMs: Long = 150L
    ) {
        currentLoadJob?.cancel()
        prefetchJob?.cancel()
        progressPollingJob?.cancel()

        _isRemoteControlled.value = false
        _remoteOwnerName.value = null
        _remoteOutputInfo.value = null
        remoteQueueWindowStart = 0
        pendingWaveAdvance = false
        pendingContinuationAdvance = false
        continuationSource = QueueContinuationSource.None
        manuallyPinnedWaveCleanIds.clear()
        _errorMessage.value = null

        val restoredQueue = snapshot.queueWindow
            ?.takeIf { it.isNotEmpty() }
            ?.map { it.toYMTrack() }
            ?: listOfNotNull(snapshot.currentTrack?.toYMTrack())

        val targetIndex = if (snapshot.queueWindow != null && restoredQueue.isNotEmpty()) {
            (snapshot.currentQueueIndex - snapshot.queueWindowStart).coerceIn(0, restoredQueue.lastIndex)
        } else {
            0
        }

        val track = snapshot.currentTrack?.toYMTrack() ?: restoredQueue.getOrNull(targetIndex)
        _queue.value = restoredQueue
        _currentIndex.value = targetIndex
        _currentTrack.value = track
        _repeatMode.value = snapshot.repeatMode.toFlowRepeatMode()
        _isShuffleEnabled.value = snapshot.isShuffled

        val rotor = snapshot.rotorState
        if (rotor != null) {
            _isWaveMode.value = rotor.isWaveActive
            _activeWaveContext.value = rotor.context.toWaveContext()
            _activeWaveVibe.value = YMWaveVibePreset.fromRawValue(rotor.vibe)
        } else {
            _isWaveMode.value = false
        }

        queueVersion++
        suppressNextSkipTelemetry = true
        hasReportedStartForCurrentTrack = true
        retryCount = 0
        accumulatedPlayedSec = 0.0
        lastObservedTimeSec = exactPositionMs.coerceAtLeast(0L) / 1000.0
        if (shouldPlay) {
            lastPlayActionAtMs = System.currentTimeMillis()
        }

        val durSec = (snapshot.durationMs.takeIf { it > 0L } ?: (track?.durationMs?.toLong() ?: 0L)) / 1000.0
        progressTracker.update(lastObservedTimeSec, durSec)
        if (track != null) {
            sessionArtworkPreloader?.invoke(resolveTrackArtworkUri(track))
        }
        sessionLikeStateObserver?.invoke(isCurrentTrackLiked())

        if (track == null) {
            _isPlaying.value = false
            _isLoading.value = false
            return
        }

        val prepared = preparedHandoffMedia?.takeIf { preparedHandoffTrackId == track.cleanTrackId }
        preparedHandoffTrackId = null
        preparedHandoffMedia = null

        val resolved = prepared ?: runCatching {
            resolveTrackMediaItem(track, specificVariant = null, forceRefresh = false)
        }.getOrElse { err ->
            _isPlaying.value = false
            _isLoading.value = false
            _errorMessage.value = "Не удалось продолжить трек после передачи: ${err.message}"
            return
        }

        _isCurrentOffline.value = resolved.isOffline
        _currentStreamInfo.value = resolved.downloadInfo
        _availableStreamInfos.value = resolved.allInfos
        _audioFormatBadge.value = PlayerAudioFormatBadge(
            codec = resolved.downloadInfo?.displayCodec ?: "OFFLINE",
            bitrateKbps = resolved.downloadInfo?.bitrateInKbps ?: 0,
            isLossless = resolved.downloadInfo?.isLossless ?: false,
            isOffline = resolved.isOffline,
            isBitPerfectUsb = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive
        )

        if (shouldPlay) {
            ensureServiceStarted()
        }
        val started = orchestrator.loadAndFadeInForHandoff(
            mediaItem = resolved.mediaItem,
            seekPositionMs = exactPositionMs.coerceAtLeast(0L),
            autoPlay = shouldPlay,
            fadeInMs = fadeInMs
        )
        _isPlaying.value = shouldPlay && started
        _isLoading.value = false
        notifyLocalSessionStateChanged(switchToLocal = true)
        if (shouldPlay && started) {
            ensureProgressPolling()
        }
        if (_isWaveMode.value && (_queue.value.size - 1 - targetIndex) <= 2) {
            waveDelegate?.onQueueNeedsMoreTracks()
        } else {
            maybePrefetchContinuation()
        }
    }

    fun restoreQueuePausedFromSnapshot(
        snapshot: PlaybackStateSnapshot,
        exactPositionMs: Long
    ) {
        currentLoadJob?.cancel()
        prefetchJob?.cancel()
        progressPollingJob?.cancel()
        currentLoadJob = null
        prefetchJob = null
        progressPollingJob = null

        _isRemoteControlled.value = false
        _remoteOwnerName.value = null
        _remoteOutputInfo.value = null
        remoteQueueWindowStart = 0
        pendingWaveAdvance = false
        pendingContinuationAdvance = false
        continuationSource = QueueContinuationSource.None
        manuallyPinnedWaveCleanIds.clear()
        _errorMessage.value = null

        val restoredQueue = snapshot.queueWindow
            ?.takeIf { it.isNotEmpty() }
            ?.map { it.toYMTrack() }
            ?: listOfNotNull(snapshot.currentTrack?.toYMTrack())

        val targetIndex = if (snapshot.queueWindow != null && restoredQueue.isNotEmpty()) {
            (snapshot.currentQueueIndex - snapshot.queueWindowStart).coerceIn(0, restoredQueue.lastIndex)
        } else {
            0
        }

        val track = snapshot.currentTrack?.toYMTrack() ?: restoredQueue.getOrNull(targetIndex)
        _queue.value = restoredQueue
        _currentIndex.value = targetIndex
        _currentTrack.value = track
        _repeatMode.value = snapshot.repeatMode.toFlowRepeatMode()
        _isShuffleEnabled.value = snapshot.isShuffled

        val rotor = snapshot.rotorState
        if (rotor != null) {
            _isWaveMode.value = rotor.isWaveActive
            _activeWaveContext.value = rotor.context.toWaveContext()
            _activeWaveVibe.value = YMWaveVibePreset.fromRawValue(rotor.vibe)
        } else {
            _isWaveMode.value = false
        }

        queueVersion++
        suppressNextSkipTelemetry = true
        hasReportedStartForCurrentTrack = true
        retryCount = 0
        accumulatedPlayedSec = 0.0
        lastObservedTimeSec = exactPositionMs.coerceAtLeast(0L) / 1000.0
        val durSec = (snapshot.durationMs.takeIf { it > 0L } ?: (track?.durationMs?.toLong() ?: 0L)) / 1000.0
        progressTracker.update(lastObservedTimeSec, durSec)
        _isPlaying.value = false
        _isLoading.value = false
        orchestrator.stopAndClear()
        if (track != null) {
            sessionArtworkPreloader?.invoke(resolveTrackArtworkUri(track))
        }
        sessionLikeStateObserver?.invoke(isCurrentTrackLiked())
        notifyLocalSessionStateChanged(switchToLocal = true)
    }

    suspend fun fadeOutAndPauseForHandoff(durationMs: Long = 150L) {
        currentLoadJob?.cancel()
        prefetchJob?.cancel()
        progressPollingJob?.cancel()
        orchestrator.fadeOutAndPauseForHandoff(durationMs)
        _isPlaying.value = false
        _isLoading.value = false
    }

    fun discardPreparedHandoff() {
        preparedHandoffTrackId = null
        preparedHandoffMedia = null
        orchestrator.discardPreparedHandoff()
    }

    fun localPositionMs(): Long {
        if (isRemoteControlled) {
            return (progressTracker.progress.value.currentTimeSec * 1000.0).toLong().coerceAtLeast(0L)
        }
        return orchestrator.currentPositionMs().coerceAtLeast(0L)
    }

    fun localDurationMs(): Long {
        val fromOrch = if (!isRemoteControlled) orchestrator.durationMs() else 0L
        if (fromOrch > 0L) return fromOrch
        val fromTracker = (progressTracker.progress.value.durationSec * 1000.0).toLong()
        if (fromTracker > 0L) return fromTracker
        return (_currentTrack.value?.durationMs ?: 0).coerceAtLeast(0).toLong()
    }

    fun buildAudioOutputInfoDTO(): AudioOutputInfoDTO {
        if (isRemoteControlled) {
            return _remoteOutputInfo.value ?: AudioOutputInfoDTO.DEFAULT_BUILT_IN
        }
        val preferred = audioDeviceManager.resolvePreferredDeviceInfo()
        val devUi = preferred?.let { info ->
            audioDeviceManager.availableDevices.value.firstOrNull { it.id == info.id }
        } ?: audioDeviceManager.availableDevices.value.firstOrNull { it.isUsb }
        val bp = audioDeviceManager.bitPerfectStatus.value
        val badge = _audioFormatBadge.value
        val transport = AudioTransportKindDTO.fromAudioDeviceKind(devUi?.kind)
        val deviceName = devUi?.name ?: "Android Audio"
        val codecDisplay = badge?.let {
            if (it.bitrateKbps > 0) "${it.codec} ${it.bitrateKbps} kbps" else it.codec
        }
        return AudioOutputInfoDTO(
            deviceName = deviceName,
            transport = transport,
            codecDisplay = codecDisplay,
            sampleRateHz = bp.activeSampleRateHz,
            bitDepth = if (badge?.isLossless == true) 24 else 16,
            isBitPerfect = bp.isBitPerfectActive
        )
    }

    fun buildPlaybackSnapshot(
        ownerId: String,
        likedTrackIds: Set<String>,
        rotorState: RotorSyncDTO?,
        includeQueueWindow: Boolean,
        queueWindowBack: Int = FlowSyncConstants.QUEUE_WINDOW_BACK,
        queueWindowAhead: Int = FlowSyncConstants.QUEUE_WINDOW_AHEAD
    ): PlaybackStateSnapshot {
        val track = _currentTrack.value
        val trackDto = track?.let {
            SyncTrackDTO.fromTrack(
                track = it,
                hasLyrics = it.hasLyrics,
                isLiked = likedTrackIds.contains(it.cleanTrackId) || likedTrackIds.contains(it.id)
            )
        }
        val slice = FlowSyncQueueWindow.slice(
            queue = _queue.value,
            currentIndex = _currentIndex.value,
            back = queueWindowBack,
            ahead = queueWindowAhead,
            includeWindow = includeQueueWindow,
            likedTrackIds = likedTrackIds
        )
        val playing = if (isRemoteControlled) false else _isPlaying.value
        return PlaybackStateSnapshot(
            activeOwnerId = ownerId,
            isPlaying = playing,
            isBuffering = if (isRemoteControlled) false else _isLoading.value,
            positionMs = localPositionMs(),
            durationMs = localDurationMs(),
            playbackRate = if (playing) 1.0 else 0.0,
            volume = if (isRemoteControlled) _remoteVolume.value else orchestrator.getVolume(),
            isVolumeFixed = if (isRemoteControlled) _isRemoteVolumeFixed.value else audioDeviceManager.bitPerfectStatus.value.isFixedVolumeActive,
            repeatMode = FlowSyncRepeatMode.fromFlowRepeatMode(_repeatMode.value),
            isShuffled = _isShuffleEnabled.value,
            lastPlayActionAtMs = if (isRemoteControlled) null else lastPlayActionAtMs,
            audioOutputInfo = buildAudioOutputInfoDTO(),
            currentTrack = if (isRemoteControlled) null else trackDto,
            queueVersion = queueVersion,
            currentQueueIndex = slice.currentQueueIndex,
            totalQueueCount = slice.totalQueueCount,
            queueWindowStart = slice.queueWindowStart,
            queueWindow = slice.queueWindow,
            rotorState = rotorState
        )
    }

    override suspend fun onSessionSignOut() {
        stopAndClear()
    }

    private fun loadAndStartTrack(
        track: YMTrack,
        seekPositionMs: Long?,
        forceRefresh: Boolean,
        autoPlay: Boolean,
        specificVariant: YMDownloadInfo? = null,
        retryDelayMs: Long = 0L,
        presetOverride: YMAudioQualityPreset? = null,
        codecOverride: YMAudioCodecPreference? = null
    ) {
        currentLoadJob?.cancel()
        _isLoading.value = true
        if (autoPlay) {
            _isPlaying.value = true
        }
        _errorMessage.value = null
        sessionArtworkPreloader?.invoke(resolveTrackArtworkUri(track))
        notifyLocalSessionStateChanged()

        val canUsePreloaded = seekPositionMs == null &&
            !forceRefresh &&
            specificVariant == null &&
            presetOverride == null &&
            codecOverride == null &&
            nextPreloadedCleanId == track.cleanTrackId &&
            nextPreloadedItem != null

        if (canUsePreloaded) {
            if (autoPlay) {
                ensureServiceStarted(allowForegroundStart = true)
            }
            if (orchestrator.promotePreparedNext(track.cleanTrackId, autoPlay)) {
                _isCurrentOffline.value = nextPreloadedOffline
                _currentStreamInfo.value = nextPreloadedInfo
                _availableStreamInfos.value = nextPreloadedAllInfos
                _audioFormatBadge.value = PlayerAudioFormatBadge(
                    codec = nextPreloadedInfo?.displayCodec ?: "OFFLINE",
                    bitrateKbps = nextPreloadedInfo?.bitrateInKbps ?: 0,
                    isLossless = nextPreloadedInfo?.isLossless ?: false,
                    isOffline = nextPreloadedOffline,
                    isBitPerfectUsb = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive
                )
                audioDeviceManager.updateTrackSampleRate(44_100)
                clearPreloadMetadataOnly()
                _isLoading.value = false
                _isPlaying.value = autoPlay
                notifyLocalSessionStateChanged()
                if (!hasReportedStartForCurrentTrack && !isRemoteControlled) {
                    hasReportedStartForCurrentTrack = true
                    waveDelegate?.onTrackStarted(track)
                }
                ensureProgressPolling()
                remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
                if (!autoPlay) {
                    releaseTransitionWakeLock()
                }
                return
            }
        }

        val cachedPreload = if (canUsePreloaded) {
            ResolvedTrackMedia(
                mediaItem = nextPreloadedItem!!,
                downloadInfo = nextPreloadedInfo,
                allInfos = nextPreloadedAllInfos,
                isOffline = nextPreloadedOffline
            ).also { invalidatePreload() }
        } else {
            null
        }

        val requestTrackId = track.id
        acquireTransitionWakeLock()
        if (autoPlay) {
            ensureServiceStarted(allowForegroundStart = true)
        }
        currentLoadJob = scope.launch {
            try {
                if (retryDelayMs > 0L) {
                    delay(retryDelayMs)
                }
                val retryDelaysMs = longArrayOf(700L, 1_500L, 3_000L)
                var resolveAttempt = 0
                var resolvedOrNull: ResolvedTrackMedia? = null
                while (true) {
                    try {
                        resolvedOrNull = if (resolveAttempt == 0 && cachedPreload != null) {
                            cachedPreload
                        } else {
                            resolveTrackMediaItem(
                                track = track,
                                specificVariant = specificVariant,
                                forceRefresh = forceRefresh || resolveAttempt > 0,
                                presetOverride = presetOverride,
                                codecOverride = codecOverride
                            )
                        }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        val isRecoverable = t !is YMAPIException.Unauthorized && (
                            t is java.io.IOException ||
                                t.cause is java.io.IOException ||
                                (t is YMAPIException.HttpError && (t.statusCode == 429 || t.statusCode >= 500)) ||
                                (t is YMAPIException.DecodingError && resolveAttempt < 2)
                            )
                        if (isRecoverable &&
                            resolveAttempt < minOf(MAX_STREAM_RETRIES, retryDelaysMs.size) &&
                            _currentTrack.value?.id == requestTrackId
                        ) {
                            val waitMs = retryDelaysMs[resolveAttempt++]
                            delay(waitMs)
                            continue
                        }
                        throw t
                    }
                }
                val resolved = resolvedOrNull ?: return@launch
                if (_currentTrack.value?.id != requestTrackId) return@launch

                _isCurrentOffline.value = resolved.isOffline
                _currentStreamInfo.value = resolved.downloadInfo
                _availableStreamInfos.value = resolved.allInfos
                _audioFormatBadge.value = PlayerAudioFormatBadge(
                    codec = resolved.downloadInfo?.displayCodec ?: "OFFLINE",
                    bitrateKbps = resolved.downloadInfo?.bitrateInKbps ?: 0,
                    isLossless = resolved.downloadInfo?.isLossless ?: false,
                    isOffline = resolved.isOffline,
                    isBitPerfectUsb = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive
                )
                audioDeviceManager.updateTrackSampleRate(
                    if (resolved.downloadInfo?.isLossless == true) 44_100 else 44_100
                )

                if (autoPlay) {
                    ensureServiceStarted(allowForegroundStart = true)
                }
                orchestrator.loadAndPlay(resolved.mediaItem, seekPositionMs, autoPlay)
                _isLoading.value = false
                _isPlaying.value = autoPlay
                notifyLocalSessionStateChanged()
                if (!hasReportedStartForCurrentTrack && !isRemoteControlled) {
                    hasReportedStartForCurrentTrack = true
                    waveDelegate?.onTrackStarted(track)
                }
                ensureProgressPolling()
                remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
                if (!autoPlay) {
                    releaseTransitionWakeLock()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (_currentTrack.value?.id != requestTrackId) return@launch
                _isLoading.value = false
                _isPlaying.value = false
                releaseTransitionWakeLock()
                _errorMessage.value = when (t) {
                    is YMAPIException.Unauthorized -> "Сессия истекла. Войдите снова."
                    else -> "Не удалось воспроизвести трек: ${t.message ?: t::class.java.simpleName}"
                }
                notifyLocalSessionStateChanged()
                remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
            }
        }
    }

    private data class ResolvedTrackMedia(
        val mediaItem: MediaItem,
        val downloadInfo: YMDownloadInfo?,
        val allInfos: List<YMDownloadInfo>,
        val isOffline: Boolean
    )

    private suspend fun resolveTrackMediaItem(
        track: YMTrack,
        specificVariant: YMDownloadInfo?,
        forceRefresh: Boolean,
        presetOverride: YMAudioQualityPreset? = null,
        codecOverride: YMAudioCodecPreference? = null
    ): ResolvedTrackMedia {
        val cleanId = track.cleanTrackId
        val offline = if (specificVariant == null && presetOverride == null && codecOverride == null) {
            libraryDelegate?.resolveOfflineAudio(cleanId)
        } else {
            null
        }
        if (offline != null) {
            val offlineUri = OfflineEncryptedDataSource.buildUri(cleanId, offline.file)
            val info = YMDownloadInfo(
                codec = offline.codec,
                bitrateInKbps = offline.bitrateInKbps,
                downloadInfoUrl = offlineUri.toString(),
                direct = true,
                lossless = offline.isLossless
            )
            return ResolvedTrackMedia(
                mediaItem = buildMediaItem(track, offlineUri),
                downloadInfo = info,
                allInfos = emptyList(),
                isOffline = true
            )
        }

        val stream = networkClient.resolveAudioStream(
            trackId = track.id,
            preset = presetOverride ?: latestSettings.audioQualityPreset,
            codecPreference = codecOverride ?: latestSettings.audioCodecPreference,
            specificInfo = specificVariant,
            forceRefresh = forceRefresh
        )
        return ResolvedTrackMedia(
            mediaItem = buildMediaItem(track, Uri.parse(stream.url)),
            downloadInfo = stream.downloadInfo,
            allInfos = stream.allAvailableInfos,
            isOffline = false
        )
    }

    private fun resolveTrackArtworkUri(track: YMTrack): Uri? {
        val offlineCover = libraryDelegate?.resolveOfflineCover(track.cleanTrackId)
            ?.takeIf { it.exists() && it.length() > 0L }
        if (offlineCover != null) {
            return Uri.fromFile(offlineCover)
        }
        return track.coverUrl(YMCoverSize.ARTWORK)?.let { Uri.parse(it) }
    }

    private fun buildMediaItem(track: YMTrack, uri: Uri): MediaItem {
        val artworkUri = resolveTrackArtworkUri(track)
        val durationMs = (track.durationMs ?: 0).toLong()
        val meta = MediaMetadata.Builder()
            .setTitle(track.displayTitle)
            .setArtist(track.artistsString)
            .setAlbumTitle(track.primaryAlbumTitle)
            .apply {
                if (artworkUri != null) setArtworkUri(artworkUri)
                if (durationMs > 0L) setDurationMs(durationMs)
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(track.cleanTrackId)
            .setUri(uri)
            .setMediaMetadata(meta)
            .build()
    }

    private fun handleTrackNaturalEnd() {
        if (isRemoteControlled) return
        val finished = _currentTrack.value ?: return
        acquireTransitionWakeLock()
        val totalDur = progressTracker.progress.value.durationSec
        val played = maxOf(accumulatedPlayedSec, totalDur)
        waveDelegate?.onTrackFinished(finished, played)
        if (_isWaveMode.value) {
            waveDelegate?.onWaveTrackOutcome(finished, YMWaveTrackOutcome.Finished(played))
        }

        if (_repeatMode.value == FlowRepeatMode.ONE) {
            suppressNextSkipTelemetry = true
            playTrack(_currentIndex.value)
            return
        }

        val list = _queue.value
        val nextIdx = _currentIndex.value + 1
        when {
            nextIdx < list.size -> {
                suppressNextSkipTelemetry = true
                playTrack(nextIdx)
            }
            _isWaveMode.value -> {
                pendingWaveAdvance = true
                _isPlaying.value = false
                waveDelegate?.onQueueNeedsMoreTracks()
                remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
            }
            _repeatMode.value == FlowRepeatMode.ALL && list.isNotEmpty() -> {
                suppressNextSkipTelemetry = true
                playTrack(0)
            }
            continuationSource != QueueContinuationSource.None -> {
                pendingContinuationAdvance = true
                _isPlaying.value = false
                maybePrefetchContinuation()
                remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
            }
            else -> {
                _isPlaying.value = false
                releaseTransitionWakeLock()
                remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
            }
        }
    }

    private fun handlePlayerError(exception: PlaybackException) {
        val current = _currentTrack.value ?: return
        val invalidResponse = generateSequence<Throwable>(exception) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()
        val isHttpAuthOrExpired = invalidResponse != null &&
            invalidResponse.responseCode in setOf(401, 403, 404, 410, 416)

        if (!_isCurrentOffline.value && retryCount < MAX_STREAM_RETRIES) {
            retryCount++
            playedSinceRetrySec = 0.0
            val trackedMs = (progressTracker.progress.value.currentTimeSec * 1000.0).toLong()
            val resumeMs = maxOf(orchestrator.currentPositionMs(), trackedMs)
            val delayMs = if (isHttpAuthOrExpired) 150L else retryCount * 500L
            val currentCodec = _currentStreamInfo.value?.codec?.lowercase().orEmpty()
            val shouldFallbackToMp3 = retryCount >= 2 || currentCodec.contains("flac-mp4")
            loadAndStartTrack(
                track = current,
                seekPositionMs = resumeMs,
                forceRefresh = true,
                autoPlay = true,
                retryDelayMs = delayMs,
                presetOverride = if (shouldFallbackToMp3) YMAudioQualityPreset.HIGH_320 else null,
                codecOverride = if (shouldFallbackToMp3) YMAudioCodecPreference.MP3 else null
            )
            return
        }

        _isLoading.value = false
        _isPlaying.value = false
        releaseTransitionWakeLock()
        _errorMessage.value = "Ошибка потока: ${exception.message ?: exception.errorCodeName}"
        notifyLocalSessionStateChanged()
        remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
    }

    private fun ensureProgressPolling() {
        if (progressPollingJob?.isActive == true) return
        progressPollingJob = scope.launch {
            while (isActive) {
                val track = _currentTrack.value
                val playing = orchestrator.isPlaying() || orchestrator.isCrossfading
                if (track != null) {
                    val posSec = orchestrator.currentPositionMs() / 1000.0
                    val durSec = (orchestrator.durationMs() / 1000.0)
                        .takeIf { it > 0.0 }
                        ?: track.durationSeconds
                    val bufSec = orchestrator.bufferedPositionMs() / 1000.0
                    progressTracker.update(posSec, durSec, bufSec)

                    if (playing && posSec > lastObservedTimeSec) {
                        val delta = posSec - lastObservedTimeSec
                        if (delta in 0.0..2.0) {
                            accumulatedPlayedSec += delta
                            if (retryCount > 0) {
                                playedSinceRetrySec += delta
                                if (playedSinceRetrySec >= 15.0) {
                                    retryCount = 0
                                    playedSinceRetrySec = 0.0
                                }
                            }
                        }
                    }
                    lastObservedTimeSec = posSec

                    if (playing && durSec > 0.0) {
                        val remaining = (durSec - posSec).coerceAtLeast(0.0)
                        maybePrefetchOrCrossfadeNext(remaining, durSec)
                    }
                }
                delay(250L)
            }
        }
    }

    private fun maybePrefetchOrCrossfadeNext(remainingSec: Double, durationSec: Double) {
        if (_repeatMode.value == FlowRepeatMode.ONE) return
        val list = _queue.value
        val nextIdx = _currentIndex.value + 1
        val nextTrack = when {
            nextIdx < list.size -> list[nextIdx]
            _repeatMode.value == FlowRepeatMode.ALL && list.isNotEmpty() -> list[0]
            else -> null
        } ?: return

        val crossfadeSec = latestSettings.crossfadeDurationSec
        val bitPerfectActive = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive &&
            latestSettings.usbBitPerfectEnabled
        val crossfadeAllowed = crossfadeSec > 0.1 &&
            !bitPerfectActive &&
            durationSec >= crossfadeSec * 2.0

        val prefetchThreshold = maxOf(crossfadeSec + 4.0, 14.0)
        if (remainingSec <= prefetchThreshold && nextPreloadedCleanId != nextTrack.cleanTrackId && prefetchJob?.isActive != true) {
            prefetchJob = scope.launch {
                runCatching {
                    val resolved = resolveTrackMediaItem(nextTrack, specificVariant = null, forceRefresh = false)
                    sessionArtworkPreloader?.invoke(resolveTrackArtworkUri(nextTrack))
                    nextPreloadedItem = resolved.mediaItem
                    nextPreloadedCleanId = nextTrack.cleanTrackId
                    nextPreloadedInfo = resolved.downloadInfo
                    nextPreloadedAllInfos = resolved.allInfos
                    nextPreloadedOffline = resolved.isOffline
                    orchestrator.prepareNextItem(resolved.mediaItem)
                }
            }
        }

        if (crossfadeAllowed && !orchestrator.isCrossfading && remainingSec <= crossfadeSec && remainingSec >= 0.25) {
            val preloaded = nextPreloadedItem
            if (preloaded != null && nextPreloadedCleanId == nextTrack.cleanTrackId) {
                val prev = _currentTrack.value
                if (prev != null) {
                    waveDelegate?.onTrackFinished(prev, accumulatedPlayedSec)
                    if (_isWaveMode.value) {
                        waveDelegate?.onWaveTrackOutcome(prev, YMWaveTrackOutcome.Finished(accumulatedPlayedSec))
                    }
                }
                orchestrator.startEqualPowerCrossfade(preloaded, crossfadeSec)
            }
        }
    }

    private fun commitCrossfadeToNextTrack(incomingMediaId: String) {
        val list = _queue.value
        val nextIdx = when {
            _currentIndex.value + 1 < list.size -> _currentIndex.value + 1
            _repeatMode.value == FlowRepeatMode.ALL && list.isNotEmpty() -> 0
            else -> return
        }
        val incomingTrack = list[nextIdx]
        if (incomingTrack.cleanTrackId != incomingMediaId) return

        _currentIndex.value = nextIdx
        manuallyPinnedWaveCleanIds.remove(incomingTrack.cleanTrackId)
        _currentTrack.value = incomingTrack
        _isCurrentOffline.value = nextPreloadedOffline
        _currentStreamInfo.value = nextPreloadedInfo
        _availableStreamInfos.value = nextPreloadedAllInfos
        _audioFormatBadge.value = PlayerAudioFormatBadge(
            codec = nextPreloadedInfo?.displayCodec ?: "OFFLINE",
            bitrateKbps = nextPreloadedInfo?.bitrateInKbps ?: 0,
            isLossless = nextPreloadedInfo?.isLossless ?: false,
            isOffline = nextPreloadedOffline,
            isBitPerfectUsb = audioDeviceManager.bitPerfectStatus.value.isBitPerfectActive
        )

        invalidatePreload()
        retryCount = 0
        accumulatedPlayedSec = 0.0
        lastObservedTimeSec = 0.0
        sessionLikeStateObserver?.invoke(isCurrentTrackLiked())
        notifyLocalSessionStateChanged()
        waveDelegate?.onTrackStarted(incomingTrack)
        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)

        if (_isWaveMode.value && (list.size - nextIdx) <= 2) {
            waveDelegate?.onQueueNeedsMoreTracks()
        } else {
            maybePrefetchContinuation()
        }
    }

    private fun maybePrefetchContinuation() {
        if (isRemoteControlled) return
        val src = continuationSource
        if (src == QueueContinuationSource.None || isContinuationFetching) return
        val list = _queue.value
        if (list.size - _currentIndex.value > 5) return
        val delegate = libraryDelegate ?: return

        isContinuationFetching = true
        val excluding = list.map { it.cleanTrackId }.toSet()
        scope.launch {
            try {
                val (moreTracks, nextSrc) = delegate.fetchNextContinuationBatch(src, excluding)
                continuationSource = nextSrc ?: QueueContinuationSource.None
                if (moreTracks.isNotEmpty()) {
                    val existing = _queue.value.mapTo(HashSet()) { it.cleanTrackId }
                    val uniqueNew = moreTracks.filter { existing.add(it.cleanTrackId) }
                    if (uniqueNew.isNotEmpty()) {
                        _queue.value = _queue.value + uniqueNew
                        if (_isShuffleEnabled.value) {
                            unshuffledQueue = unshuffledQueue + uniqueNew
                        }
                        queueVersion++
                        remoteCommandDelegate?.onLocalPlaybackStateChanged(true)
                    }
                }
                val advance = pendingContinuationAdvance
                pendingContinuationAdvance = false
                if (advance && _currentIndex.value + 1 < _queue.value.size) {
                    playTrack(_currentIndex.value + 1)
                }
            } finally {
                isContinuationFetching = false
            }
        }
    }

    private fun clearPreloadMetadataOnly() {
        prefetchJob?.cancel()
        prefetchJob = null
        nextPreloadedItem = null
        nextPreloadedCleanId = null
        nextPreloadedInfo = null
        nextPreloadedAllInfos = emptyList()
        nextPreloadedOffline = false
    }

    private fun invalidatePreload() {
        clearPreloadMetadataOnly()
        orchestrator.clearPreloadedNext()
    }

    private fun acquireTransitionWakeLock() {
        runCatching {
            val wl = transitionWakeLock ?: run {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flow:playback_transition").apply {
                    setReferenceCounted(false)
                }.also { transitionWakeLock = it }
            }
            wl.acquire(35_000L)
        }
    }

    private fun releaseTransitionWakeLock() {
        runCatching {
            val wl = transitionWakeLock ?: return
            if (wl.isHeld) {
                wl.release()
            }
        }
    }

    fun setSessionPlatformToken(token: PlatformMediaSession.Token?) {
        _sessionPlatformToken.value = token
    }

    fun setPlaybackServiceActive(active: Boolean) {
        if (!active) {
            hasStartedService = false
            boundMediaController = null
            mediaControllerFuture = null
        }
    }

    fun markServiceCommandStarted() {
        hasStartedService = true
    }

    private fun ensureMediaControllerBound() {
        val existing = boundMediaController
        if (existing != null && existing.isConnected) return
        if (existing != null && !existing.isConnected) {
            boundMediaController = null
            mediaControllerFuture = null
        }
        if (mediaControllerFuture != null) return
        runCatching {
            val token = SessionToken(context, ComponentName(context, FlowPlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            mediaControllerFuture = future
            future.addListener({
                runCatching {
                    boundMediaController = future.get()
                }.onFailure {
                    mediaControllerFuture = null
                }
            }, ContextCompat.getMainExecutor(context))
        }
    }

    private fun ensureServiceStarted(allowForegroundStart: Boolean = true) {
        ensureMediaControllerBound()
        if (!allowForegroundStart || hasStartedService) return
        val intent = Intent(context, FlowPlaybackService::class.java).apply {
            action = FlowPlaybackService.ACTION_START_PLAYBACK
        }
        runCatching {
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                intent.putExtra(FlowPlaybackService.EXTRA_STARTED_IN_FOREGROUND, true)
                ContextCompat.startForegroundService(context, intent)
            }
            hasStartedService = true
        }
    }

    companion object {
        private const val MAX_STREAM_RETRIES = 4
    }
}
