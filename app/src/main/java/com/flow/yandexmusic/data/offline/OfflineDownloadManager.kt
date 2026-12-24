package com.flow.yandexmusic.data.offline

import androidx.compose.runtime.Stable
import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.audio.state.PlaybackLibraryDelegate
import com.flow.yandexmusic.audio.state.QueueContinuationSource
import com.flow.yandexmusic.audio.state.ResolvedOfflineAudio
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.data.repository.LikesRepository
import com.flow.yandexmusic.data.repository.SearchRepository
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.OfflineTrackRecord
import com.flow.yandexmusic.domain.model.TrackOfflinePhase
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates WorkManager-backed background offline track downloads, quota checks,
 * per-track phase StateFlows, and binds library/offline operations into PlaybackController.
 */
@Stable
@Singleton
class OfflineDownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val storageStore: OfflineStorageStore,
    private val authService: AuthService,
    private val settingsDataStore: SettingsDataStore,
    private val networkClient: YMNetworkClient,
    private val playbackController: PlaybackController,
    private val likesRepository: LikesRepository,
    private val searchRepository: SearchRepository,
    private val catalogRepository: CatalogRepository,
    private val json: Json = YMJson
) : PlaybackLibraryDelegate, SessionLifecycleListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phaseMap = ConcurrentHashMap<String, MutableStateFlow<TrackOfflinePhase>>()

    val downloadedRecords: StateFlow<List<OfflineTrackRecord>> = storageStore.records
    val totalStorageBytes: StateFlow<Long> = storageStore.totalStorageBytes

    private val _quotaWarning = MutableStateFlow<String?>(null)
    val quotaWarning: StateFlow<String?> = _quotaWarning.asStateFlow()

    init {
        networkClient.offlineLyricsLookup = storageStore
        playbackController.libraryDelegate = this
        scope.launch {
            storageStore.records.collect { list ->
                val downloadedIds = list.map { it.id }.toSet()
                for (id in downloadedIds) {
                    val flow = phaseMap[id]
                    if (flow != null && flow.value !is TrackOfflinePhase.Downloaded && !flow.value.isActive) {
                        flow.value = TrackOfflinePhase.Downloaded
                    }
                }
                phaseMap.forEach { (id, flow) ->
                    if (id !in downloadedIds && flow.value is TrackOfflinePhase.Downloaded) {
                        flow.value = TrackOfflinePhase.NotDownloaded
                    }
                }
            }
        }
    }

    fun phaseFlow(trackId: String): StateFlow<TrackOfflinePhase> {
        val cleanId = OfflineTrackID.clean(trackId)
        val existing = phaseMap[cleanId]
        if (existing != null) return existing.asStateFlow()
        val initial = if (storageStore.records.value.any { it.id == cleanId }) {
            TrackOfflinePhase.Downloaded
        } else {
            TrackOfflinePhase.NotDownloaded
        }
        return phaseMap.getOrPut(cleanId) { MutableStateFlow(initial) }.asStateFlow()
    }

    fun isDownloaded(trackId: String): Boolean {
        val cleanId = OfflineTrackID.clean(trackId)
        return storageStore.records.value.any { it.id == cleanId }
    }

    fun clearQuotaWarning() {
        _quotaWarning.value = null
    }

    fun enqueueTrack(track: YMTrack) {
        enqueueTracks(listOf(track))
    }

    fun enqueueTracks(tracks: List<YMTrack>) {
        if (!authService.hasOfflinePlusEntitlement) {
            playbackController.checkSubscriptionEligibility()
            return
        }
        val uid = currentUid() ?: return
        val wm = WorkManager.getInstance(context)

        scope.launch {
            val settings = settingsDataStore.current()
            val limit = settings.effectiveOfflineStorageLimitBytes(storageStore.availableDiskBytes())
            val currentUsage = storageStore.totalStorageBytes.value
            if (currentUsage >= limit) {
                _quotaWarning.value =
                    "Превышен лимит офлайн-кэша (${settings.formattedOfflineLimitLabel()}). Старые треки будут замещены автоматически."
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            for (track in tracks) {
                if (track.isPlaceholder || track.isSpacer) continue
                val clean = track.cleanTrackId
                if (isDownloaded(clean)) continue
                val currentPhase = phaseMap[clean]?.value
                if (currentPhase?.isActive == true) continue

                updatePhase(clean, TrackOfflinePhase.Queued)
                val trackJson = json.encodeToString(YMTrack.serializer(), track)
                val request = OneTimeWorkRequestBuilder<OfflineDownloadWorker>()
                    .setConstraints(constraints)
                    .addTag("${OfflineDownloadWorker.WORK_TAG_PREFIX}$clean")
                    .setInputData(
                        workDataOf(
                            OfflineDownloadWorker.KEY_OWNER_UID to uid,
                            OfflineDownloadWorker.KEY_TRACK_JSON to trackJson
                        )
                    )
                    .build()

                wm.enqueueUniqueWork(
                    "${OfflineDownloadWorker.WORK_TAG_PREFIX}$clean",
                    ExistingWorkPolicy.KEEP,
                    request
                )
            }
        }
    }

    fun cancelDownload(trackId: String) {
        val clean = OfflineTrackID.clean(trackId)
        WorkManager.getInstance(context)
            .cancelUniqueWork("${OfflineDownloadWorker.WORK_TAG_PREFIX}$clean")
        updatePhase(clean, TrackOfflinePhase.NotDownloaded)
    }

    fun deleteTrack(trackId: String) {
        val clean = OfflineTrackID.clean(trackId)
        val uid = currentUid() ?: return
        WorkManager.getInstance(context)
            .cancelUniqueWork("${OfflineDownloadWorker.WORK_TAG_PREFIX}$clean")
        scope.launch {
            storageStore.deleteTrack(uid, clean)
            updatePhase(clean, TrackOfflinePhase.NotDownloaded)
        }
    }

    fun deleteAllDownloads() {
        val uid = currentUid() ?: return
        WorkManager.getInstance(context).cancelAllWork()
        scope.launch {
            storageStore.deleteAllForOwner(uid)
            phaseMap.values.forEach { it.value = TrackOfflinePhase.NotDownloaded }
        }
    }

    internal fun updatePhase(cleanId: String, phase: TrackOfflinePhase) {
        val flow = phaseMap.getOrPut(cleanId) { MutableStateFlow(phase) }
        flow.value = phase
    }

    // MARK: - PlaybackLibraryDelegate

    override fun isLiked(trackId: String): Boolean = likesRepository.isLiked(trackId)

    override suspend fun toggleLike(track: YMTrack) {
        likesRepository.toggleLike(track)
    }

    override fun resolveOfflineCover(cleanTrackId: String): File? {
        return storageStore.resolveCoverFile(cleanTrackId)
    }

    override suspend fun resolveOfflineAudio(cleanTrackId: String): ResolvedOfflineAudio? {
        val uid = currentUid() ?: return null
        val rec = storageStore.resolvePlayableAudioFile(uid, cleanTrackId) ?: return null
        return ResolvedOfflineAudio(
            cleanTrackId = rec.id,
            file = storageStore.audioFileFor(rec.id),
            codec = rec.codec,
            bitrateInKbps = rec.bitrateInKbps,
            isLossless = rec.isLossless
        )
    }

    override suspend fun fetchNextContinuationBatch(
        source: QueueContinuationSource,
        excludingIds: Set<String>
    ): Pair<List<YMTrack>, QueueContinuationSource?> {
        return when (source) {
            QueueContinuationSource.None -> emptyList<YMTrack>() to null
            QueueContinuationSource.FavoritesSequential -> {
                val next = likesRepository.loadNextLikedTracksForPlayback(excludingIds, batchSize = 50)
                val nextSrc = if (next.isEmpty()) null else QueueContinuationSource.FavoritesSequential
                next to nextSrc
            }
            is QueueContinuationSource.FavoritesFromIndex -> {
                val (next, newOffset) = likesRepository.loadLikedTracksRangeForPlayback(
                    startIndex = source.nextOffset,
                    excludingIds = excludingIds,
                    batchSize = 50
                )
                val nextSrc = if (newOffset <= source.nextOffset && next.isEmpty()) {
                    null
                } else {
                    QueueContinuationSource.FavoritesFromIndex(newOffset)
                }
                next to nextSrc
            }
            QueueContinuationSource.FavoritesShuffled -> {
                val next = likesRepository.fetchMoreRandomLikedTracksForShuffle(excludingIds, limit = 50)
                val nextSrc = if (next.isEmpty()) null else QueueContinuationSource.FavoritesShuffled
                next to nextSrc
            }
            is QueueContinuationSource.Search -> {
                val next = runCatching { searchRepository.searchTracks(source.query, source.nextPage) }
                    .getOrDefault(emptyList())
                val nextSrc = if (next.isEmpty()) null else QueueContinuationSource.Search(source.query, source.nextPage + 1)
                next to nextSrc
            }
            is QueueContinuationSource.ArtistTracks -> {
                val next = runCatching { catalogRepository.fetchArtistTracks(source.artistId, source.nextPage, 20) }
                    .getOrDefault(emptyList())
                val nextSrc = if (next.isEmpty()) null else QueueContinuationSource.ArtistTracks(source.artistId, source.nextPage + 1)
                next to nextSrc
            }
        }
    }

    // MARK: - SessionLifecycleListener

    override suspend fun onSessionAuthenticated(uid: String) {
        storageStore.loadForOwner(uid)
    }

    override suspend fun onSessionSignOut() {
        WorkManager.getInstance(context).cancelAllWork()
        storageStore.clearInMemory()
        phaseMap.clear()
        _quotaWarning.value = null
    }

    private fun currentUid(): String? =
        authService.currentUser.value?.userId ?: authService.cachedEntitlement.value?.userId
}
