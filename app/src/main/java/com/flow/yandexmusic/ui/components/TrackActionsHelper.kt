package com.flow.yandexmusic.ui.components

import androidx.compose.runtime.Stable
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.repository.LikesRepository
import com.flow.yandexmusic.data.repository.TrackAIMetadataStore
import com.flow.yandexmusic.data.rotor.WaveSessionController
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Shared immutable facade connecting TrackRow actions consistently across all catalog,
 * favorites, playlist, search, and chart screens.
 */
@Stable
class TrackRowCoordinator(
    val playbackController: PlaybackController,
    val waveSessionController: WaveSessionController,
    val likesRepository: LikesRepository,
    val aiMetadataStore: TrackAIMetadataStore,
    val offlineManager: OfflineDownloadManager,
    private val scope: CoroutineScope,
    private val onRequestPlaylistPicker: (List<YMTrack>) -> Unit,
    val onNavigateArtist: (String) -> Unit,
    val onNavigateAlbum: (String) -> Unit
) {
    fun toggleLike(track: YMTrack) {
        if (playbackController.isRemoteControlled) {
            playbackController.remoteCommandDelegate?.onRemoteToggleLike(track)
            return
        }
        scope.launch {
            likesRepository.toggleLike(track)
            playbackController.remoteCommandDelegate?.onLocalPlaybackStateChanged(false)
        }
    }

    fun playNext(track: YMTrack) {
        playbackController.insertNext(track)
    }

    fun addToQueue(track: YMTrack) {
        playbackController.appendToQueue(listOf(track))
    }

    fun startWaveFromTrack(track: YMTrack) {
        waveSessionController.startWave(context = YMWaveContext.forTrack(track))
    }

    fun addToActiveWave(tracks: List<YMTrack>) {
        waveSessionController.incorporateTracksIntoActiveWave(tracks)
    }

    fun openPlaylistPicker(tracks: List<YMTrack>) {
        onRequestPlaylistPicker(tracks)
    }
}
