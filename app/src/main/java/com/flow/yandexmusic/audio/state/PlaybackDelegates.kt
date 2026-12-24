package com.flow.yandexmusic.audio.state

import com.flow.yandexmusic.domain.model.SavedWavePreset
import com.flow.yandexmusic.domain.model.YMSearchResponse
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveTrackOutcome
import com.flow.yandexmusic.sync.CommandPayload
import java.io.File

sealed interface QueueContinuationSource {
    data object None : QueueContinuationSource
    data object FavoritesSequential : QueueContinuationSource
    data class FavoritesFromIndex(val nextOffset: Int) : QueueContinuationSource
    data object FavoritesShuffled : QueueContinuationSource
    data class Search(val query: String, val nextPage: Int) : QueueContinuationSource
    data class ArtistTracks(val artistId: String, val nextPage: Int) : QueueContinuationSource
}

data class ResolvedOfflineAudio(
    val cleanTrackId: String,
    val file: File,
    val codec: String,
    val bitrateInKbps: Int,
    val isLossless: Boolean
)

/**
 * Clean abstraction hooking Stage 4 Rotor wave controller into Stage 3 playback engine.
 */
interface PlaybackWaveDelegate {
    fun onQueueNeedsMoreTracks()
    fun onWaveTrackOutcome(track: YMTrack, outcome: YMWaveTrackOutcome)
    fun onTrackStarted(track: YMTrack)
    fun onTrackFinished(track: YMTrack, playedSeconds: Double)
    fun onTrackSkipped(track: YMTrack, playedSeconds: Double)
}

/**
 * Clean abstraction hooking Stage 5 library & offline storage into Stage 3 playback engine.
 */
interface PlaybackLibraryDelegate {
    fun isLiked(trackId: String): Boolean
    suspend fun toggleLike(track: YMTrack)
    suspend fun resolveOfflineAudio(cleanTrackId: String): ResolvedOfflineAudio?
    fun resolveOfflineCover(cleanTrackId: String): File? = null
    suspend fun fetchNextContinuationBatch(
        source: QueueContinuationSource,
        excludingIds: Set<String>
    ): Pair<List<YMTrack>, QueueContinuationSource?>
}

/**
 * Connects [PlaybackController] to FlowSyncCoordinator without introducing circular Hilt dependencies.
 */
interface PlaybackRemoteDelegate {
    fun onRemoteCommand(command: CommandPayload)
    fun onRemoteSeek(positionMs: Long)
    fun onRemoteToggleLike(track: YMTrack)
    fun onLocalPlaybackStateChanged(includeQueueWindow: Boolean)
}
