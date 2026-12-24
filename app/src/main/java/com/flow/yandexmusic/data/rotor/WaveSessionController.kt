package com.flow.yandexmusic.data.rotor

import android.content.Context
import android.os.PowerManager
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.audio.state.PlaybackWaveDelegate
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack
import com.flow.yandexmusic.domain.model.SavedWaveIcon
import com.flow.yandexmusic.domain.model.SavedWavePreset
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMPersonalWaveStation
import com.flow.yandexmusic.domain.model.YMRotorEventType
import com.flow.yandexmusic.domain.model.YMRotorTrackInsight
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveTrackOutcome
import com.flow.yandexmusic.domain.model.YMWaveTuningSignal
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import com.flow.yandexmusic.sync.CommandPayload
import com.flow.yandexmusic.sync.RotorSyncDTO
import com.flow.yandexmusic.sync.WaveContextDTO
import com.flow.yandexmusic.sync.WaveTuningSignalDTO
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
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates interactive "Моя волна" playback, Saved Waves snapshots, taste drift detection,
 * live queue injection, and Rotor telemetry.
 */
@Singleton
class WaveSessionController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val rotorService: RotorService,
    private val savedWavePresetStore: SavedWavePresetStore,
    private val diagnosticsStore: RotorDiagnosticsStore,
    private val playbackController: PlaybackController,
    private val authService: AuthService
) : PlaybackWaveDelegate, SessionLifecycleListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasteTracker = WaveSessionTasteTracker()

    private val _dashboardStations = MutableStateFlow<List<YMPersonalWaveStation>>(emptyList())
    val dashboardStations: StateFlow<List<YMPersonalWaveStation>> = _dashboardStations.asStateFlow()

    private val _allStations = MutableStateFlow<List<YMPersonalWaveStation>>(emptyList())
    val allStations: StateFlow<List<YMPersonalWaveStation>> = _allStations.asStateFlow()

    private val _isLoadingStations = MutableStateFlow(false)
    val isLoadingStations: StateFlow<Boolean> = _isLoadingStations.asStateFlow()

    private val _isFetchingTracks = MutableStateFlow(false)
    val isFetchingTracks: StateFlow<Boolean> = _isFetchingTracks.asStateFlow()

    private val _waveError = MutableStateFlow<String?>(null)
    val waveError: StateFlow<String?> = _waveError.asStateFlow()

    private val _activeSavedWavePreset = MutableStateFlow<SavedWavePreset?>(null)
    val activeSavedWavePreset: StateFlow<SavedWavePreset?> = _activeSavedWavePreset.asStateFlow()

    private val _driftSuggestion = MutableStateFlow<WaveDriftSuggestion?>(null)
    val driftSuggestion: StateFlow<WaveDriftSuggestion?> = _driftSuggestion.asStateFlow()

    val savedPresets: StateFlow<List<SavedWavePreset>> = savedWavePresetStore.presets
    val diagnostics = diagnosticsStore.diagnostics

    private var waveJob: Job? = null
    private var fetchMoreJob: Job? = null
    private var waveGeneration: Long = 0L

    init {
        playbackController.waveDelegate = this
    }

    fun insightForTrack(trackId: String): YMRotorTrackInsight? =
        rotorService.insightForTrack(trackId)

    fun loadDashboard(forceRefresh: Boolean = false) {
        scope.launch {
            _isLoadingStations.value = true
            try {
                _dashboardStations.value = rotorService.getDashboardStations(forceRefresh)
            } catch (_: YMAPIException.Unauthorized) {
                // AuthService handles 401 session invalidation cleanly elsewhere
            } catch (_: Throwable) {
                if (_dashboardStations.value.isEmpty()) {
                    _dashboardStations.value = RotorService.EMERGENCY_STATIONS
                }
            } finally {
                _isLoadingStations.value = false
            }
        }
    }

    fun loadAllStations() {
        scope.launch {
            _allStations.value = rotorService.getAllStations()
        }
    }

    fun startWave(
        context: YMWaveContext = YMWaveContext.MyWaveDefault,
        vibe: YMWaveVibePreset = YMWaveVibePreset.DEFAULT_WAVE,
        savedPreset: SavedWavePreset? = null
    ) {
        if (playbackController.isRemoteControlled) {
            playbackController.remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.startWave(
                    context = WaveContextDTO.fromWaveContext(context),
                    vibe = vibe.rawValue,
                    savedWaveId = savedPreset?.id
                )
            )
            return
        }
        if (!playbackController.checkSubscriptionEligibility()) return

        waveJob?.cancel()
        fetchMoreJob?.cancel()
        val gen = ++waveGeneration

        _waveError.value = null
        _isFetchingTracks.value = true
        _driftSuggestion.value = null
        _activeSavedWavePreset.value = savedPreset

        tasteTracker.reset(
            seedExcludedIds = savedPreset?.excludedTrackIds ?: emptyList(),
            initialAnchors = savedPreset?.anchorTracks ?: emptyList()
        )

        val extraSeeds = savedPreset?.anchorTracks?.map { "track:${it.id.substringBefore(':')}" } ?: emptyList()
        val excludedSet = tasteTracker.excludedTrackIds().toSet()

        waveJob = scope.launch {
            try {
                val res = rotorService.startNewWaveSession(
                    context = context,
                    vibe = vibe,
                    excludedTrackIds = excludedSet,
                    extraTrackSeeds = extraSeeds
                )
                if (waveGeneration != gen) return@launch

                if (res.tracks.isEmpty()) {
                    _waveError.value = "Волна не вернула доступных треков"
                    return@launch
                }

                playbackController.playQueue(
                    tracks = res.tracks,
                    startIndex = 0,
                    waveMode = true,
                    waveContext = context,
                    waveVibe = vibe,
                    enableShuffle = false
                )

                scope.launch(Dispatchers.IO) {
                    rotorService.sendFeedback(YMRotorEventType.RADIO_STARTED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (waveGeneration == gen) {
                    _waveError.value = "Не удалось запустить волну: ${t.message ?: t::class.java.simpleName}"
                }
            } finally {
                if (waveGeneration == gen) {
                    _isFetchingTracks.value = false
                    playbackController.clearPendingWaveAdvance()
                }
            }
        }
    }

    fun startSavedWave(preset: SavedWavePreset) {
        startWave(
            context = YMWaveContext.forSavedWave(preset),
            vibe = preset.vibe,
            savedPreset = preset
        )
    }

    fun applyVibe(vibe: YMWaveVibePreset) {
        if (playbackController.isRemoteControlled) {
            playbackController.remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.changeWaveVibe(vibe.rawValue)
            )
            return
        }
        val currentContext = playbackController.activeWaveContext.value
        val activePreset = _activeSavedWavePreset.value
        startWave(
            context = currentContext,
            vibe = vibe,
            savedPreset = activePreset
        )
    }

    fun sendTuningSignal(signal: YMWaveTuningSignal) {
        if (playbackController.isRemoteControlled) {
            playbackController.remoteCommandDelegate?.onRemoteCommand(
                CommandPayload.waveTuning(WaveTuningSignalDTO.fromYMWaveTuningSignal(signal))
            )
            return
        }
        val currentTrack = playbackController.currentTrack.value
        when (signal) {
            YMWaveTuningSignal.MORE_LIKE_THIS -> {
                if (currentTrack != null) {
                    tasteTracker.recordOutcome(currentTrack, YMWaveTrackOutcome.MoreLikeThis)
                    refreshDriftBanner()
                    scope.launch {
                        rotorService.addPositiveTrackSeed(currentTrack)
                        rotorService.sendFeedback(YMRotorEventType.LIKE, track = currentTrack)
                    }
                }
            }

            YMWaveTuningSignal.LESS_LIKE_THIS -> {
                if (currentTrack != null) {
                    tasteTracker.recordOutcome(currentTrack, YMWaveTrackOutcome.LessLikeThis)
                    refreshDriftBanner()
                    scope.launch {
                        rotorService.sendFeedback(YMRotorEventType.DISLIKE, track = currentTrack)
                    }
                    if (playbackController.isWaveMode.value) {
                        playbackController.next()
                    }
                }
            }

            YMWaveTuningSignal.MORE_DIVERSITY -> {
                applyVibe(YMWaveVibePreset.UNFAMILIAR)
            }
        }
    }

    fun incorporateTracksIntoActiveWave(rawTracks: List<YMTrack>): List<YMTrack> {
        if (!playbackController.isWaveMode.value || rawTracks.isEmpty()) return emptyList()
        val accepted = playbackController.injectTracksIntoActiveWave(rawTracks)
        if (accepted.isNotEmpty()) {
            accepted.forEach { t ->
                tasteTracker.recordOutcome(t, YMWaveTrackOutcome.AddedToWaveAsLiked)
            }
            refreshDriftBanner()
            scope.launch {
                rotorService.incorporateManualLikedTracks(accepted)
                accepted.firstOrNull()?.let { first ->
                    rotorService.sendFeedback(YMRotorEventType.LIKE, track = first)
                }
            }
        }
        return accepted
    }

    fun currentSuggestedAnchors(): List<SavedWaveAnchorTrack> {
        val fromTracker = tasteTracker.selectTopAnchors(limit = 5)
        if (fromTracker.isNotEmpty()) return fromTracker
        val fallbackTrack = playbackController.currentTrack.value
        return if (fallbackTrack != null && !fallbackTrack.isPlaceholder && !fallbackTrack.isSpacer) {
            listOf(SavedWaveAnchorTrack.fromTrack(fallbackTrack))
        } else {
            emptyList()
        }
    }

    suspend fun saveCurrentWaveAsPreset(
        name: String,
        icon: SavedWaveIcon,
        anchorsOverride: List<SavedWaveAnchorTrack>? = null
    ): Result<SavedWavePreset> {
        val uid = authService.currentUser.value?.userId
            ?: authService.cachedEntitlement.value?.userId
            ?: return Result.failure(IllegalStateException("Пользователь не авторизован"))

        val context = playbackController.activeWaveContext.value
        val vibe = playbackController.activeWaveVibe.value
        val anchors = (anchorsOverride ?: currentSuggestedAnchors()).take(5)
        val preset = SavedWavePreset(
            ownerUid = uid,
            name = name,
            icon = icon,
            baseContextSeeds = context.seeds,
            baseContextTitle = context.title,
            baseFallbackStationId = context.fallbackStationId,
            vibe = vibe,
            anchorTracks = anchors,
            excludedTrackIds = tasteTracker.excludedTrackIds()
        )
        return savedWavePresetStore.savePreset(preset).also { res ->
            if (res.isSuccess) {
                _driftSuggestion.value = null
            }
        }
    }

    suspend fun deleteSavedPreset(presetId: String) {
        val uid = authService.currentUser.value?.userId
            ?: authService.cachedEntitlement.value?.userId
            ?: return
        savedWavePresetStore.deletePreset(uid, presetId)
        if (_activeSavedWavePreset.value?.id == presetId) {
            _activeSavedWavePreset.value = null
        }
    }

    fun dismissDriftBanner() {
        tasteTracker.dismissDriftSuggestion()
        _driftSuggestion.value = null
    }

    fun cancelPendingWaveWork() {
        waveGeneration++
        waveJob?.cancel()
        waveJob = null
        fetchMoreJob?.cancel()
        fetchMoreJob = null
        _isFetchingTracks.value = false
    }

    suspend fun exportSyncDTO(): RotorSyncDTO {
        return rotorService.exportSyncDTO(
            isWaveActive = playbackController.isWaveMode.value,
            context = playbackController.activeWaveContext.value,
            vibe = playbackController.activeWaveVibe.value,
            activeSavedWaveId = _activeSavedWavePreset.value?.id,
            excludedTrackIds = tasteTracker.excludedTrackIds()
        )
    }

    suspend fun applySyncDTO(dto: RotorSyncDTO) {
        rotorService.applySyncDTO(dto)
        if (dto.excludedTrackIds.isNotEmpty()) {
            tasteTracker.reset(seedExcludedIds = dto.excludedTrackIds)
        }
        val savedId = dto.activeSavedWaveId
        _activeSavedWavePreset.value = if (savedId != null) {
            savedPresets.value.firstOrNull { it.id == savedId }
        } else {
            null
        }
    }

    // MARK: - PlaybackWaveDelegate

    override fun onQueueNeedsMoreTracks() {
        if (playbackController.isRemoteControlled) return
        if (!playbackController.isWaveMode.value) return
        if (fetchMoreJob?.isActive == true) return

        val gen = waveGeneration
        val waveContext = playbackController.activeWaveContext.value
        val vibe = playbackController.activeWaveVibe.value
        val queueIds = playbackController.queue.value.map { it.cleanTrackId }
        val excludedSet = tasteTracker.excludedTrackIds().toSet()

        _isFetchingTracks.value = true
        fetchMoreJob = scope.launch {
            val wakeLock = runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flow:wave_fetch")?.apply {
                    setReferenceCounted(false)
                    acquire(15_000L)
                }
            }.getOrNull()
            try {
                val retryDelaysMs = longArrayOf(1_500L, 3_000L)
                var attempt = 0
                while (true) {
                    try {
                        val res = rotorService.fetchNextWaveTracks(
                            context = waveContext,
                            vibe = vibe,
                            queueTrackIds = queueIds,
                            excludedTrackIds = excludedSet
                        )
                        if (waveGeneration != gen) return@launch
                        if (res.tracks.isNotEmpty()) {
                            val existing = playbackController.queue.value.map { it.cleanTrackId }.toSet()
                            val fresh = res.tracks.filter { !existing.contains(it.cleanTrackId) }
                            playbackController.appendToQueue(fresh.ifEmpty { res.tracks })
                        }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        val isRecoverable = t !is YMAPIException.Unauthorized && (
                            t is java.io.IOException ||
                                t.cause is java.io.IOException ||
                                (t is YMAPIException.HttpError && (t.statusCode == 429 || t.statusCode >= 500))
                            )
                        if (isRecoverable &&
                            playbackController.isPendingWaveAdvance &&
                            attempt < retryDelaysMs.size &&
                            waveGeneration == gen
                        ) {
                            delay(retryDelaysMs[attempt++])
                            continue
                        }
                        if (waveGeneration == gen) {
                            _waveError.value = "Не удалось догрузить волну: ${t.message ?: t::class.java.simpleName}"
                        }
                        break
                    }
                }
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                }
                if (waveGeneration == gen) {
                    _isFetchingTracks.value = false
                    playbackController.clearPendingWaveAdvance()
                }
            }
        }
    }

    override fun onWaveTrackOutcome(track: YMTrack, outcome: YMWaveTrackOutcome) {
        if (playbackController.isRemoteControlled) return
        tasteTracker.recordOutcome(track, outcome)
        refreshDriftBanner()
    }

    override fun onTrackStarted(track: YMTrack) {
        if (playbackController.isRemoteControlled || !playbackController.isWaveMode.value) return
        scope.launch(Dispatchers.IO) {
            rotorService.sendFeedback(YMRotorEventType.TRACK_STARTED, track = track)
        }
    }

    override fun onTrackFinished(track: YMTrack, playedSeconds: Double) {
        if (playbackController.isRemoteControlled || !playbackController.isWaveMode.value) return
        scope.launch(Dispatchers.IO) {
            rotorService.sendFeedback(
                YMRotorEventType.TRACK_FINISHED,
                track = track,
                playedSeconds = playedSeconds
            )
        }
    }

    override fun onTrackSkipped(track: YMTrack, playedSeconds: Double) {
        if (playbackController.isRemoteControlled || !playbackController.isWaveMode.value) return
        scope.launch(Dispatchers.IO) {
            rotorService.sendFeedback(
                YMRotorEventType.SKIP,
                track = track,
                playedSeconds = playedSeconds
            )
        }
    }

    // MARK: - SessionLifecycleListener

    override suspend fun onSessionAuthenticated(uid: String) {
        loadDashboard(forceRefresh = false)
    }

    override suspend fun onSessionSignOut() {
        waveGeneration++
        waveJob?.cancel()
        fetchMoreJob?.cancel()
        tasteTracker.reset()
        _activeSavedWavePreset.value = null
        _driftSuggestion.value = null
        _dashboardStations.value = emptyList()
        _allStations.value = emptyList()
        _waveError.value = null
        rotorService.resetSession()
    }

    private fun refreshDriftBanner() {
        if (!playbackController.isWaveMode.value) return
        _driftSuggestion.value = tasteTracker.evaluateDriftSuggestion(
            isSavedWavePresetActive = _activeSavedWavePreset.value != null
        )
    }
}
