package com.flow.yandexmusic.data.repository

import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.local.LikedTrackDao
import com.flow.yandexmusic.data.local.LikedTrackEntity
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.rotor.WaveSessionController
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMLikedTrackItem
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveTrackOutcome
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class FavoritesPlaybackSlice(
    val tracks: List<YMTrack>,
    val startIndex: Int,
    val nextOffset: Int
)

/**
 * Manages "Мне нравится" tracks with O(1) liked lookup, Room persistence scoped by ownerUid,
 * placeholder virtualization, scroll-driven 50-batch hydration, and optimistic toggle-like.
 * Respects `preloadAllFavoritesInBackground = false` strictly by default.
 */
@Singleton
class LikesRepository @Inject constructor(
    private val networkClient: YMNetworkClient,
    private val likedTrackDao: LikedTrackDao,
    private val settingsDataStore: SettingsDataStore,
    private val authService: AuthService,
    private val playbackController: PlaybackController,
    private val waveSessionController: WaveSessionController,
    private val json: Json = YMJson
) : SessionLifecycleListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateMutex = Mutex()

    private val _likedTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val likedTrackIds: StateFlow<Set<String>> = _likedTrackIds.asStateFlow()

    private val _likedTracks = MutableStateFlow<List<YMTrack>>(emptyList())
    val likedTracks: StateFlow<List<YMTrack>> = _likedTracks.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _hasMoreLikes = MutableStateFlow(false)
    val hasMoreLikes: StateFlow<Boolean> = _hasMoreLikes.asStateFlow()

    private var allLikedItems: MutableList<YMLikedTrackItem> = mutableListOf()
    private val unresolvableCleanIds = HashSet<String>()
    private val inFlightBatches = HashSet<Int>()
    private var nextCursor: Int = 0
    private var hasLoadedInitialBatch: Boolean = false
    private var syncGeneration: Long = 0L
    private var activeOwnerUid: String? = null
    private var backgroundPreloadJob: Job? = null
    private var pendingHydrateStartIndex: Int? = null
    private val optimisticRemoteLikes = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    fun isLiked(trackId: String): Boolean {
        val clean = OfflineTrackID.clean(trackId)
        val set = _likedTrackIds.value
        return set.contains(clean) || set.contains(trackId)
    }

    fun setOptimisticRemoteLikeState(track: YMTrack, isLiked: Boolean) {
        val cleanId = track.cleanTrackId
        if (cleanId.isBlank()) return
        optimisticRemoteLikes[cleanId] = isLiked to System.currentTimeMillis()
        applyLikeIdsDelta(track = track, cleanId = cleanId, isLiked = isLiked)
    }

    fun reconcileRemoteLikeState(track: YMTrack, isLiked: Boolean) {
        val cleanId = track.cleanTrackId
        if (cleanId.isBlank()) return
        val optimistic = optimisticRemoteLikes[cleanId]
        if (optimistic != null) {
            val (optLiked, optTs) = optimistic
            val ageMs = System.currentTimeMillis() - optTs
            if (ageMs < REMOTE_LIKE_OPTIMISTIC_GRACE_MS && optLiked != isLiked) {
                return
            }
            optimisticRemoteLikes.remove(cleanId)
        }
        applyLikeIdsDelta(track = track, cleanId = cleanId, isLiked = isLiked)
    }

    private fun applyLikeIdsDelta(track: YMTrack, cleanId: String, isLiked: Boolean) {
        val curIds = _likedTrackIds.value
        val currentlyLiked = curIds.contains(cleanId) || curIds.contains(track.id)
        if (currentlyLiked == isLiked) return
        _likedTrackIds.value = if (isLiked) {
            curIds + cleanId + track.id
        } else {
            curIds.filterNot { OfflineTrackID.clean(it) == cleanId }.toSet()
        }
        playbackController.notifyLikeStateChanged(cleanId)
    }

    suspend fun syncLikes(uid: String? = null, initialLimit: Int = 50): List<YMTrack> {
        val targetUid = uid
            ?: authService.currentUser.value?.userId
            ?: authService.cachedEntitlement.value?.userId
            ?: return emptyList()

        val gen = ++syncGeneration
        activeOwnerUid = targetUid
        _isSyncing.value = true

        // Warm fast cached IDs/tracks from Room immediately if in-memory is empty
        if (_likedTracks.value.isEmpty()) {
            val cachedRows = likedTrackDao.getAllByOwner(targetUid)
            if (cachedRows.isNotEmpty() && syncGeneration == gen) {
                val cachedIds = HashSet<String>(cachedRows.size * 2)
                val cachedTracks = ArrayList<YMTrack>(cachedRows.size)
                for (row in cachedRows) {
                    cachedIds.add(row.cleanTrackId)
                    val decoded = row.trackJson?.let { raw ->
                        runCatching { json.decodeFromString(YMTrack.serializer(), raw) }.getOrNull()
                    }
                    if (decoded != null) {
                        cachedIds.add(decoded.id)
                        cachedTracks.add(decoded)
                    } else {
                        val ident = if (!row.albumId.isNullOrEmpty()) "${row.cleanTrackId}:${row.albumId}" else row.cleanTrackId
                        cachedTracks.add(YMTrack.placeholder(ident))
                    }
                }
                _likedTrackIds.value = cachedIds
                _likedTracks.value = cachedTracks
            }
        }

        return try {
            val response = networkClient.fetchLikedTracks(targetUid)
            if (syncGeneration != gen) return _likedTracks.value

            val items = response.allLikedItems
            stateMutex.withLock {
                allLikedItems = items.toMutableList()
                unresolvableCleanIds.clear()
                inFlightBatches.clear()
                nextCursor = 0
            }

            val idSet = HashSet<String>(items.size * 2)
            for (item in items) {
                idSet.add(OfflineTrackID.clean(item.id))
                idSet.add(item.id)
                idSet.add(item.trackIdentifier)
            }
            _likedTrackIds.value = idSet

            if (items.isEmpty()) {
                _likedTracks.value = emptyList()
                _hasMoreLikes.value = false
                hasLoadedInitialBatch = true
                likedTrackDao.deleteAllForOwner(targetUid)
                return emptyList()
            }

            val batchCount = minOf(initialLimit, items.size)
            val firstSlice = items.take(batchCount)
            val cleanIds = firstSlice.map { OfflineTrackID.clean(it.id) }
            val hydrated = networkClient.fetchTracks(cleanIds)
            if (syncGeneration != gen) return _likedTracks.value

            val hydratedMap = hydrated.associateBy { it.cleanTrackId }
            val assembled = ArrayList<YMTrack>(items.size)
            val roomEntities = ArrayList<LikedTrackEntity>(items.size)

            for ((idx, item) in items.withIndex()) {
                val clean = OfflineTrackID.clean(item.id)
                val resolved = if (idx < batchCount) hydratedMap[clean] else null
                val trackObj = when {
                    idx < batchCount && resolved != null -> resolved
                    idx < batchCount -> {
                        unresolvableCleanIds.add(clean)
                        YMTrack(id = item.id, title = "Недоступный трек", available = false)
                    }
                    else -> YMTrack.placeholder(item.trackIdentifier)
                }
                assembled.add(trackObj)
                roomEntities.add(
                    LikedTrackEntity(
                        ownerUid = targetUid,
                        cleanTrackId = clean,
                        position = idx,
                        albumId = item.albumId,
                        timestamp = null,
                        trackJson = resolved?.let { json.encodeToString(YMTrack.serializer(), it) }
                    )
                )
            }

            _likedTracks.value = assembled
            nextCursor = batchCount
            hasLoadedInitialBatch = true
            recomputeHasMore()

            scope.launch(Dispatchers.IO) {
                likedTrackDao.deleteAllForOwner(targetUid)
                likedTrackDao.upsertAll(roomEntities)
            }

            if (settingsDataStore.current().preloadAllFavoritesInBackground) {
                startBackgroundPreload(gen, targetUid)
            }
            assembled
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            _likedTracks.value
        } finally {
            if (syncGeneration == gen) {
                _isSyncing.value = false
            }
        }
    }

    suspend fun loadMoreLikedTracks(batchSize: Int = 50, preferredStartIndex: Int = 0) {
        if (_isLoadingMore.value) {
            pendingHydrateStartIndex = preferredStartIndex
            return
        }
        val itemsSnapshot = stateMutex.withLock { allLikedItems.toList() }
        if (itemsSnapshot.isEmpty()) return

        var requestedStart: Int? = preferredStartIndex
        while (requestedStart != null) {
            val startTarget = requestedStart
            requestedStart = null
            val gen = syncGeneration
            val currentList = _likedTracks.value
            if (currentList.isEmpty()) return

            val clampedStart = startTarget.coerceIn(0, currentList.lastIndex)
            val indicesToHydrate = ArrayList<Int>(batchSize)
            val idsToFetch = ArrayList<String>(batchSize)

            fun collectRange(range: IntProgression) {
                for (i in range) {
                    if (indicesToHydrate.size >= batchSize) break
                    val t = currentList[i]
                    if (t.isPlaceholder && !t.isSpacer) {
                        val clean = t.cleanTrackId
                        if (!unresolvableCleanIds.contains(clean) && !inFlightBatches.contains(i)) {
                            indicesToHydrate.add(i)
                            idsToFetch.add(t.id)
                        }
                    }
                }
            }

            collectRange(clampedStart..currentList.lastIndex)
            if (indicesToHydrate.size < batchSize && clampedStart > 0) {
                collectRange(0 until clampedStart)
            }

            if (idsToFetch.isEmpty()) {
                _hasMoreLikes.value = false
                return
            }

            _isLoadingMore.value = true
            inFlightBatches.addAll(indicesToHydrate)
            try {
                val fetched = networkClient.fetchTracks(idsToFetch.map { OfflineTrackID.clean(it) })
                if (syncGeneration != gen) return

                val byClean = fetched.associateBy { it.cleanTrackId }
                val updatedList = _likedTracks.value.toMutableList()
                val owner = activeOwnerUid

                for (idx in indicesToHydrate) {
                    if (idx !in updatedList.indices) continue
                    val placeholder = updatedList[idx]
                    val clean = placeholder.cleanTrackId
                    val resolved = byClean[clean]
                    if (resolved != null) {
                        updatedList[idx] = resolved
                        if (owner != null) {
                            val serialized = json.encodeToString(YMTrack.serializer(), resolved)
                            scope.launch(Dispatchers.IO) {
                                likedTrackDao.updateHydratedTrack(owner, clean, serialized)
                            }
                        }
                    } else {
                        unresolvableCleanIds.add(clean)
                        updatedList[idx] = YMTrack(id = placeholder.id, title = "Недоступный трек", available = false)
                    }
                }

                _likedTracks.value = updatedList
                nextCursor = maxOf(nextCursor, (indicesToHydrate.maxOrNull() ?: 0) + 1)
                recomputeHasMore()
            } catch (_: Throwable) {
            } finally {
                inFlightBatches.removeAll(indicesToHydrate.toSet())
                _isLoadingMore.value = false
            }

            val pending = pendingHydrateStartIndex
            pendingHydrateStartIndex = null
            if (pending != null && syncGeneration == gen) {
                requestedStart = pending
            }
        }
    }

    suspend fun prepareFavoritesPlaybackSlice(
        trackId: String,
        backCount: Int = 15,
        aheadCount: Int = 50
    ): FavoritesPlaybackSlice? {
        val cleanTarget = OfflineTrackID.clean(trackId)
        val snapshot = _likedTracks.value
        val anchorIdx = snapshot.indexOfFirst { it.cleanTrackId == cleanTarget }.let {
            if (it >= 0) it else 0
        }
        if (snapshot.isEmpty()) {
            val single = fetchTrackImmediately(trackId) ?: return null
            return FavoritesPlaybackSlice(tracks = listOf(single), startIndex = 0, nextOffset = 1)
        }

        val sliceStart = (anchorIdx - backCount).coerceAtLeast(0)
        val sliceEnd = (anchorIdx + aheadCount).coerceAtMost(snapshot.size)
        hydrateSliceIndices(sliceStart until sliceEnd)

        val refreshed = _likedTracks.value
        val playable = ArrayList<YMTrack>(sliceEnd - sliceStart)
        var targetRelativeIdx = -1
        for (i in sliceStart until minOf(sliceEnd, refreshed.size)) {
            val item = refreshed[i]
            if (!item.isPlaceholder && !item.isSpacer && item.available != false) {
                if (item.cleanTrackId == cleanTarget && targetRelativeIdx == -1) {
                    targetRelativeIdx = playable.size
                }
                playable.add(item)
            }
        }

        if (targetRelativeIdx == -1) {
            val immediate = fetchTrackImmediately(trackId) ?: return null
            playable.add(0, immediate)
            targetRelativeIdx = 0
        }
        return FavoritesPlaybackSlice(
            tracks = playable,
            startIndex = targetRelativeIdx,
            nextOffset = sliceEnd
        )
    }

    suspend fun loadLikedTracksRangeForPlayback(
        startIndex: Int,
        excludingIds: Set<String>,
        batchSize: Int = 50
    ): Pair<List<YMTrack>, Int> {
        val current = _likedTracks.value
        if (current.isEmpty() || startIndex >= current.size) {
            return emptyList<YMTrack>() to current.size
        }
        val clampedStart = startIndex.coerceAtLeast(0)
        val sliceEnd = (clampedStart + batchSize).coerceAtMost(current.size)
        hydrateSliceIndices(clampedStart until sliceEnd)

        val refreshed = _likedTracks.value
        val result = ArrayList<YMTrack>(sliceEnd - clampedStart)
        for (i in clampedStart until minOf(sliceEnd, refreshed.size)) {
            val t = refreshed[i]
            if (!t.isPlaceholder && !t.isSpacer && t.available != false &&
                !excludingIds.contains(t.id) && !excludingIds.contains(t.cleanTrackId)
            ) {
                result.add(t)
            }
        }
        return result to sliceEnd
    }

    private suspend fun hydrateSliceIndices(range: IntRange) {
        val snapshot = _likedTracks.value
        val missingIndices = ArrayList<Int>()
        val missingIds = ArrayList<String>()
        for (i in range) {
            if (i !in snapshot.indices) continue
            val t = snapshot[i]
            if (t.isPlaceholder && !t.isSpacer && !unresolvableCleanIds.contains(t.cleanTrackId)) {
                missingIndices.add(i)
                missingIds.add(t.cleanTrackId)
            }
        }
        if (missingIds.isEmpty()) return

        val gen = syncGeneration
        val fetched = ArrayList<YMTrack>(missingIds.size)
        for (chunk in missingIds.chunked(50)) {
            runCatching { networkClient.fetchTracks(chunk) }.getOrNull()?.let { fetched.addAll(it) }
        }
        if (syncGeneration != gen) return

        val byClean = fetched.associateBy { it.cleanTrackId }
        val updated = _likedTracks.value.toMutableList()
        val owner = activeOwnerUid
        for (idx in missingIndices) {
            if (idx !in updated.indices) continue
            val placeholder = updated[idx]
            val clean = placeholder.cleanTrackId
            val resolved = byClean[clean]
            if (resolved != null) {
                updated[idx] = resolved
                if (owner != null) {
                    val serialized = json.encodeToString(YMTrack.serializer(), resolved)
                    scope.launch(Dispatchers.IO) {
                        likedTrackDao.updateHydratedTrack(owner, clean, serialized)
                    }
                }
            } else {
                unresolvableCleanIds.add(clean)
                updated[idx] = YMTrack(id = placeholder.id, title = "Недоступный трек", available = false)
            }
        }
        _likedTracks.value = updated
        recomputeHasMore()
    }

    suspend fun fetchTrackImmediately(trackId: String): YMTrack? {
        val clean = OfflineTrackID.clean(trackId)
        _likedTracks.value.firstOrNull { !it.isPlaceholder && it.cleanTrackId == clean }?.let { return it }
        val fetched = runCatching { networkClient.fetchTracks(listOf(clean)) }.getOrDefault(emptyList())
        val resolved = fetched.firstOrNull() ?: return null

        val currentList = _likedTracks.value.toMutableList()
        var modified = false
        for (i in currentList.indices) {
            if (currentList[i].isPlaceholder && currentList[i].cleanTrackId == clean) {
                currentList[i] = resolved
                modified = true
            }
        }
        if (modified) {
            _likedTracks.value = currentList
        }
        return resolved
    }

    suspend fun fetchRandomLikedTracksForShuffle(limit: Int = 50): List<YMTrack> {
        return fetchMoreRandomLikedTracksForShuffle(excludingIds = emptySet(), limit = limit)
    }

    suspend fun fetchMoreRandomLikedTracksForShuffle(
        excludingIds: Set<String>,
        limit: Int = 50
    ): List<YMTrack> {
        if (allLikedItems.isEmpty()) {
            syncLikes()
        }

        val loadedMap = _likedTracks.value
            .filter { !it.isPlaceholder && !it.isSpacer }
            .associateBy { it.cleanTrackId }

        val remaining = allLikedItems.filter { item ->
            val clean = OfflineTrackID.clean(item.id)
            !excludingIds.contains(item.id) &&
                !excludingIds.contains(item.trackIdentifier) &&
                !excludingIds.contains(clean) &&
                !unresolvableCleanIds.contains(clean)
        }
        if (remaining.isEmpty()) return emptyList()

        val sampled = remaining.shuffled().take(limit)
        val result = ArrayList<YMTrack>(sampled.size)
        val missingCleanIds = ArrayList<String>()

        for (item in sampled) {
            val clean = OfflineTrackID.clean(item.id)
            val existing = loadedMap[clean]
            if (existing != null) {
                result.add(existing)
            } else {
                missingCleanIds.add(clean)
            }
        }

        if (missingCleanIds.isNotEmpty()) {
            runCatching { networkClient.fetchTracks(missingCleanIds) }
                .getOrNull()
                ?.let(result::addAll)
        }
        return result.shuffled()
    }

    suspend fun loadNextLikedTracksForPlayback(
        excludingIds: Set<String>,
        batchSize: Int = 50
    ): List<YMTrack> {
        fun collectReady(): List<YMTrack> =
            _likedTracks.value.filter { t ->
                !t.isPlaceholder &&
                    !t.isSpacer &&
                    t.available != false &&
                    !excludingIds.contains(t.id) &&
                    !excludingIds.contains(t.cleanTrackId)
            }

        val ready = collectReady()
        if (ready.isNotEmpty()) return ready

        if (!_hasMoreLikes.value) return emptyList()
        loadMoreLikedTracks(batchSize = batchSize)
        return collectReady()
    }

    suspend fun resolveTracks(tracks: List<YMTrack>): List<YMTrack> {
        val loadedByClean = _likedTracks.value
            .filter { !it.isPlaceholder && !it.isSpacer }
            .associateBy { it.cleanTrackId }
            .toMutableMap()

        val missingIds = tracks
            .filter { it.isPlaceholder && !it.isSpacer && !unresolvableCleanIds.contains(it.cleanTrackId) }
            .map { it.cleanTrackId }
            .filter { !loadedByClean.containsKey(it) }

        for (chunk in missingIds.chunked(50)) {
            runCatching { networkClient.fetchTracks(chunk) }.getOrNull()?.forEach { t ->
                loadedByClean[t.cleanTrackId] = t
            }
        }

        return tracks.mapNotNull { t ->
            when {
                t.isSpacer -> null
                !t.isPlaceholder -> if (t.available != false) t else null
                else -> loadedByClean[t.cleanTrackId]?.takeIf { it.available != false }
            }
        }
    }

    suspend fun toggleLike(track: YMTrack) {
        if (track.isPlaceholder || track.isSpacer) return
        val cleanId = track.cleanTrackId
        val albumId = track.primaryAlbumId
        val wasLiked = isLiked(cleanId)

        val prevIds = _likedTrackIds.value
        val prevTracks = _likedTracks.value
        val prevItems = stateMutex.withLock { allLikedItems.toList() }

        if (wasLiked) {
            _likedTrackIds.value = prevIds.filterNot {
                OfflineTrackID.clean(it) == cleanId
            }.toSet()
            stateMutex.withLock {
                allLikedItems.removeAll { OfflineTrackID.clean(it.id) == cleanId }
            }
            _likedTracks.value = prevTracks.filterNot { it.cleanTrackId == cleanId }
        } else {
            _likedTrackIds.value = prevIds + cleanId + track.id
            stateMutex.withLock {
                if (allLikedItems.none { OfflineTrackID.clean(it.id) == cleanId }) {
                    allLikedItems.add(0, YMLikedTrackItem(id = cleanId, albumId = albumId))
                }
            }
            if (prevTracks.none { it.cleanTrackId == cleanId }) {
                _likedTracks.value = listOf(track) + prevTracks
            }
        }
        recomputeHasMore()
        playbackController.notifyLikeStateChanged(cleanId)

        val uid = authService.currentUser.value?.userId
            ?: authService.cachedEntitlement.value?.userId
        if (uid.isNullOrBlank()) return

        try {
            if (wasLiked) {
                removeLikeApi(uid, cleanId, albumId)
            } else {
                addLikeApi(uid, cleanId, albumId)
                if (playbackController.isWaveMode.value) {
                    waveSessionController.onWaveTrackOutcome(track, YMWaveTrackOutcome.Liked)
                }
            }
        } catch (t: Throwable) {
            _likedTrackIds.value = prevIds
            _likedTracks.value = prevTracks
            stateMutex.withLock {
                allLikedItems.clear()
                allLikedItems.addAll(prevItems)
            }
            recomputeHasMore()
            playbackController.notifyLikeStateChanged(cleanId)
        }
    }

    fun compressMemory() {
        backgroundPreloadJob?.cancel()
        backgroundPreloadJob = null
        val cur = _likedTracks.value
        if (cur.size <= 100) return
        val compacted = cur.mapIndexed { idx, track ->
            if (idx < 100 || track.isPlaceholder || track.isSpacer) track else YMTrack.placeholder(track.id)
        }
        _likedTracks.value = compacted
        recomputeHasMore()
    }

    fun resetAll() {
        syncGeneration++
        backgroundPreloadJob?.cancel()
        backgroundPreloadJob = null
        allLikedItems.clear()
        unresolvableCleanIds.clear()
        inFlightBatches.clear()
        nextCursor = 0
        hasLoadedInitialBatch = false
        activeOwnerUid = null
        _likedTrackIds.value = emptySet()
        _likedTracks.value = emptyList()
        _hasMoreLikes.value = false
        _isSyncing.value = false
        _isLoadingMore.value = false
    }

    override suspend fun onSessionAuthenticated(uid: String) {
        syncLikes(uid = uid)
    }

    override suspend fun onSessionSignOut() {
        resetAll()
    }

    private suspend fun addLikeApi(uid: String, cleanId: String, albumId: String?) {
        try {
            networkClient.addLikes(uid, listOf("track-ids" to cleanId))
            return
        } catch (e: YMAPIException.Unauthorized) {
            throw e
        } catch (_: Throwable) {
        }
        if (!albumId.isNullOrBlank()) {
            try {
                networkClient.addLikes(uid, listOf("track-ids" to "$cleanId:$albumId"))
                return
            } catch (e: YMAPIException.Unauthorized) {
                throw e
            } catch (_: Throwable) {
            }
            networkClient.addLikes(uid, listOf("track-ids" to cleanId, "track-ids" to "$cleanId:$albumId"))
        } else {
            throw IllegalStateException("Failed to add like")
        }
    }

    private suspend fun removeLikeApi(uid: String, cleanId: String, albumId: String?) {
        try {
            networkClient.removeLikes(uid, listOf("track-ids" to cleanId))
            return
        } catch (e: YMAPIException.Unauthorized) {
            throw e
        } catch (_: Throwable) {
        }
        if (!albumId.isNullOrBlank()) {
            networkClient.removeLikes(uid, listOf("track-ids" to "$cleanId:$albumId"))
        } else {
            throw IllegalStateException("Failed to remove like")
        }
    }

    private fun startBackgroundPreload(gen: Long, uid: String) {
        backgroundPreloadJob?.cancel()
        backgroundPreloadJob = scope.launch {
            while (syncGeneration == gen && _hasMoreLikes.value && activeOwnerUid == uid) {
                loadMoreLikedTracks(batchSize = 50)
                delay(350L)
            }
        }
    }

    private fun recomputeHasMore() {
        _hasMoreLikes.value = _likedTracks.value.any { it.isPlaceholder && !unresolvableCleanIds.contains(it.cleanTrackId) }
    }

    companion object {
        private const val REMOTE_LIKE_OPTIMISTIC_GRACE_MS = 3_000L
    }
}
