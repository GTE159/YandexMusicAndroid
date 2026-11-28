package com.flow.yandexmusic.data.repository

import androidx.compose.runtime.Stable
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMAIGenerationStatus
import com.flow.yandexmusic.domain.model.YMTrackCreditItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

enum class TrackAIPrefetchPriority {
    NORMAL,
    HIGH
}

fun interface TrackCreditsFetcher {
    suspend fun fetchCredits(cleanTrackId: String): List<YMTrackCreditItem>
}

@Singleton
class NetworkTrackCreditsFetcher @Inject constructor(
    private val networkClient: YMNetworkClient
) : TrackCreditsFetcher {
    override suspend fun fetchCredits(cleanTrackId: String): List<YMTrackCreditItem> =
        networkClient.fetchTrackCredits(cleanTrackId)
}

/**
 * Throttled AI disclosure coordinator (`/tracks/{id}/credits`):
 * - Per-track StateFlow isolation prevents sibling LazyColumn row recomposition
 * - LRU cache capped at maxCachedTracks (500), concurrency limit 4, LIFO normal queue capped at 48
 * - Transient HTTP errors use exponential-safe cooldowns (429->120s, 404->300s, other->20s)
 *   without poisoning the Unlabeled cache
 */
@Stable
@Singleton
class TrackAIMetadataStore internal constructor(
    private val fetcher: TrackCreditsFetcher,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxCachedTracks: Int = 500,
    private val maxConcurrentRequests: Int = 4,
    private val maxPendingNormalQueue: Int = 48,
    private val negativeCacheTtlMs: Long = 30L * 60L * 1000L,
    private val positiveCacheTtlMs: Long = 2L * 60L * 60L * 1000L,
    initialShowAIBadges: Boolean = true,
    settingsDataStore: SettingsDataStore? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {
    @Inject
    constructor(
        fetcher: TrackCreditsFetcher,
        settingsDataStore: SettingsDataStore
    ) : this(
        fetcher = fetcher,
        clockMs = { System.currentTimeMillis() },
        settingsDataStore = settingsDataStore
    )

    private data class CachedEntry(
        val status: YMAIGenerationStatus,
        val fetchedAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _isShowingAIBadges = MutableStateFlow(initialShowAIBadges)
    val isShowingAIBadges: StateFlow<Boolean> = _isShowingAIBadges.asStateFlow()

    private val maxTrackedStates = maxOf(maxCachedTracks * 2, 100)
    private val trackStates = LinkedHashMap<String, MutableStateFlow<YMAIGenerationStatus>>(64, 0.75f, true)
    private val resolvedCache = LinkedHashMap<String, CachedEntry>(64, 0.75f, true)
    private val errorRetryUntilMs = HashMap<String, Long>()

    private val highQueue = ArrayDeque<String>()
    private val normalQueue = ArrayDeque<String>()
    private val queuedPriorities = HashMap<String, TrackAIPrefetchPriority>()
    private val activeJobs = HashMap<String, Job>()
    private val awaiters = HashMap<String, MutableList<CompletableDeferred<YMAIGenerationStatus>>>()

    init {
        if (settingsDataStore != null) {
            scope.launch {
                settingsDataStore.settingsFlow.collect { s ->
                    val prev = _isShowingAIBadges.value
                    _isShowingAIBadges.value = s.showAiCreditsBadges
                    if (prev && !s.showAiCreditsBadges) {
                        cancelQueuedPrefetches()
                    }
                }
            }
        }
    }

    fun normalizeTrackId(trackId: String): String =
        OfflineTrackID.clean(trackId).trim()

    fun statusFlow(trackId: String): StateFlow<YMAIGenerationStatus> {
        val cleanId = normalizeTrackId(trackId)
        val existing = trackStates[cleanId]
        if (existing != null) {
            freshCachedStatus(cleanId)?.let { fresh ->
                if (existing.value != fresh) existing.value = fresh
            }
            return existing.asStateFlow()
        }
        val initial = freshCachedStatus(cleanId) ?: YMAIGenerationStatus.Unknown
        val created = MutableStateFlow(initial)
        if (cleanId.isNotEmpty()) {
            trackStates[cleanId] = created
            evictStatesIfNeeded()
        }
        return created.asStateFlow()
    }

    fun prefetch(trackId: String) {
        ensureLoaded(trackId, TrackAIPrefetchPriority.NORMAL)
    }

    fun cancelPrefetch(trackId: String) {
        val cleanId = normalizeTrackId(trackId)
        if (cleanId.isEmpty()) return
        if (queuedPriorities[cleanId] == TrackAIPrefetchPriority.NORMAL) {
            normalQueue.remove(cleanId)
            queuedPriorities.remove(cleanId)
        }
    }

    fun cancelQueuedPrefetches() {
        normalQueue.clear()
        val iterator = queuedPriorities.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value == TrackAIPrefetchPriority.NORMAL) {
                iterator.remove()
            }
        }
    }

    fun ensureLoaded(trackId: String, priority: TrackAIPrefetchPriority = TrackAIPrefetchPriority.HIGH) {
        if (!_isShowingAIBadges.value) return
        val cleanId = normalizeTrackId(trackId)
        if (cleanId.isEmpty()) return

        freshCachedStatus(cleanId)?.let { fresh ->
            publishStatus(cleanId, fresh)
            return
        }

        val retryAt = errorRetryUntilMs[cleanId]
        if (retryAt != null && clockMs() < retryAt && priority != TrackAIPrefetchPriority.HIGH) {
            return
        }
        if (activeJobs.containsKey(cleanId)) return

        enqueue(cleanId, priority)
        drainQueue()
    }

    suspend fun loadNow(trackId: String): YMAIGenerationStatus {
        val cleanId = normalizeTrackId(trackId)
        if (cleanId.isEmpty()) return YMAIGenerationStatus.Unknown
        freshCachedStatus(cleanId)?.let { fresh ->
            publishStatus(cleanId, fresh)
            return fresh
        }

        val deferred = CompletableDeferred<YMAIGenerationStatus>()
        awaiters.getOrPut(cleanId) { mutableListOf() }.add(deferred)
        enqueue(cleanId, TrackAIPrefetchPriority.HIGH)
        drainQueue()
        return deferred.await()
    }

    fun clearSessionCaches() {
        highQueue.clear()
        normalQueue.clear()
        queuedPriorities.clear()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        resolvedCache.clear()
        errorRetryUntilMs.clear()
        trackStates.values.forEach { it.value = YMAIGenerationStatus.Unknown }
        awaiters.values.flatten().forEach { it.complete(YMAIGenerationStatus.Unknown) }
        awaiters.clear()
    }

    private fun enqueue(cleanId: String, priority: TrackAIPrefetchPriority) {
        val existingPrio = queuedPriorities[cleanId]
        if (existingPrio != null) {
            if (priority == TrackAIPrefetchPriority.HIGH && existingPrio == TrackAIPrefetchPriority.NORMAL) {
                normalQueue.remove(cleanId)
                highQueue.addLast(cleanId)
                queuedPriorities[cleanId] = TrackAIPrefetchPriority.HIGH
            } else if (priority == TrackAIPrefetchPriority.NORMAL) {
                // Move to MRU tail for LIFO scroll priority
                normalQueue.remove(cleanId)
                normalQueue.addLast(cleanId)
            }
            return
        }

        queuedPriorities[cleanId] = priority
        if (priority == TrackAIPrefetchPriority.HIGH) {
            highQueue.addLast(cleanId)
        } else {
            normalQueue.addLast(cleanId)
            while (normalQueue.size > maxPendingNormalQueue) {
                val dropped = normalQueue.removeFirst() // Drop stalest offscreen row
                queuedPriorities.remove(dropped)
            }
        }
    }

    private fun drainQueue() {
        while (activeJobs.size < maxConcurrentRequests) {
            val nextId = when {
                highQueue.isNotEmpty() -> highQueue.removeFirst()
                normalQueue.isNotEmpty() -> normalQueue.removeLast() // LIFO for visible rows!
                else -> break
            }
            queuedPriorities.remove(nextId)
            startFetch(nextId)
        }
    }

    private fun startFetch(cleanId: String) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var resolved: YMAIGenerationStatus = YMAIGenerationStatus.Unknown
            try {
                val credits = fetcher.fetchCredits(cleanId)
                val parsed = YMAIGenerationStatus.parse(credits)
                resolved = parsed
                resolvedCache[cleanId] = CachedEntry(parsed, clockMs())
                errorRetryUntilMs.remove(cleanId)
                evictCacheIfNeeded()
                publishStatus(cleanId, parsed)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val cooldownMs = cooldownForError(t)
                errorRetryUntilMs[cleanId] = clockMs() + cooldownMs
                resolved = YMAIGenerationStatus.Unknown
                publishStatus(cleanId, YMAIGenerationStatus.Unknown)
            } finally {
                activeJobs.remove(cleanId)
                val waiters = awaiters.remove(cleanId)
                waiters?.forEach { it.complete(resolved) }
                drainQueue()
            }
        }
        activeJobs[cleanId] = job
        job.start()
    }

    private fun cooldownForError(t: Throwable): Long {
        if (t is YMAPIException.HttpError) {
            return when (t.statusCode) {
                429 -> 120_000L
                404 -> 300_000L
                else -> 20_000L
            }
        }
        return 20_000L
    }

    private fun freshCachedStatus(cleanId: String): YMAIGenerationStatus? {
        val entry = resolvedCache[cleanId] ?: return null
        val ttl = if (entry.status.isAIGenerated) positiveCacheTtlMs else negativeCacheTtlMs
        return if ((clockMs() - entry.fetchedAtMs) < ttl) {
            entry.status
        } else {
            resolvedCache.remove(cleanId)
            null
        }
    }

    private fun publishStatus(cleanId: String, status: YMAIGenerationStatus) {
        val flow = trackStates[cleanId] ?: MutableStateFlow(status).also {
            trackStates[cleanId] = it
            evictStatesIfNeeded()
        }
        flow.value = status
    }

    private fun evictCacheIfNeeded() {
        while (resolvedCache.size > maxCachedTracks) {
            val eldest = resolvedCache.keys.firstOrNull() ?: break
            resolvedCache.remove(eldest)
        }
    }

    private fun evictStatesIfNeeded() {
        while (trackStates.size > maxTrackedStates) {
            val eldest = trackStates.keys.firstOrNull() ?: break
            if (activeJobs.containsKey(eldest)) break
            trackStates.remove(eldest)
        }
    }
}
