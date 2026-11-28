package com.flow.yandexmusic.data.rotor

import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMPersonalWaveStation
import com.flow.yandexmusic.domain.model.YMRotorAPIMode
import com.flow.yandexmusic.domain.model.YMRotorDashboardResponse
import com.flow.yandexmusic.domain.model.YMRotorDashboardStationItem
import com.flow.yandexmusic.domain.model.YMRotorDiagnostics
import com.flow.yandexmusic.domain.model.YMRotorEventType
import com.flow.yandexmusic.domain.model.YMRotorFeedbackEvent
import com.flow.yandexmusic.domain.model.YMRotorFeedbackPayload
import com.flow.yandexmusic.domain.model.YMRotorSessionEvent
import com.flow.yandexmusic.domain.model.YMRotorSessionFeedbackRequest
import com.flow.yandexmusic.domain.model.YMRotorSessionNewRequest
import com.flow.yandexmusic.domain.model.YMRotorSessionNextTracksRequest
import com.flow.yandexmusic.domain.model.YMRotorStationFeedbackRequest
import com.flow.yandexmusic.domain.model.YMRotorStationTracksResult
import com.flow.yandexmusic.domain.model.YMRotorTrackInsight
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import com.flow.yandexmusic.sync.FlowSyncConstants
import com.flow.yandexmusic.sync.RotorProtocolModeDTO
import com.flow.yandexmusic.sync.RotorSyncDTO
import com.flow.yandexmusic.sync.WaveContextDTO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class RotorFetchBatchResult(
    val tracks: List<YMTrack>,
    val usedV2Session: Boolean,
    val sessionId: String?,
    val batchId: String?
)

/**
 * Coordinates Yandex Music Rotor recommendations (v2 Sessions + 4-level fallback to classic v1),
 * station discovery dashboard cache, deduplication, excluded track filtering, insights, and telemetry.
 */
@Singleton
class RotorService @Inject constructor(
    private val networkClient: YMNetworkClient,
    private val diagnosticsStore: RotorDiagnosticsSink,
    private val apiModeProvider: RotorApiModeProvider,
    private val json: Json = YMJson
) {
    private val sessionMutex = Mutex()
    private val dashboardMutex = Mutex()

    private var activeSessionId: String? = null
    private var activeBatchId: String? = null
    private var activeStationId: String = "user:onyourwave"
    private var activeFrom: String = DEFAULT_FROM
    private var activeUsingV2: Boolean = false
    private var activeSeeds: List<String> = listOf("user:onyourwave")
    private var activeDynamicTrackSeeds = ArrayDeque<String>()

    private val playedDedupQueue = ArrayDeque<String>()
    private val playedDedupSet = HashSet<String>()
    private val insightsByCleanId = ConcurrentHashMap<String, YMRotorTrackInsight>()

    private var cachedDashboardStations: List<YMPersonalWaveStation> = emptyList()
    private var dashboardFetchedAtMs: Long = 0L

    fun insightForTrack(trackId: String): YMRotorTrackInsight? {
        return insightsByCleanId[OfflineTrackID.clean(trackId)]
    }

    suspend fun getDashboardStations(forceRefresh: Boolean = false): List<YMPersonalWaveStation> =
        dashboardMutex.withLock {
            val now = System.currentTimeMillis()
            if (!forceRefresh &&
                cachedDashboardStations.isNotEmpty() &&
                (now - dashboardFetchedAtMs) < DASHBOARD_CACHE_TTL_MS
            ) {
                return@withLock cachedDashboardStations
            }

            val fetched = try {
                val resp: YMRotorDashboardResponse = networkClient.request(endpoint = "/rotor/stations/dashboard")
                resp.stations.mapNotNull { it.toPersonalWaveStation() }
            } catch (e: YMAPIException.Unauthorized) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }

            val merged = LinkedHashMap<String, YMPersonalWaveStation>()
            for (station in fetched) {
                merged.putIfAbsent(station.id, station)
            }
            if (merged.size < 3) {
                for (fallback in EMERGENCY_STATIONS) {
                    merged.putIfAbsent(fallback.id, fallback)
                }
            }

            val sorted = merged.values
                .sortedWith(compareBy<YMPersonalWaveStation> { categoryRank(it.type) }.thenBy { it.title })
                .take(14)

            cachedDashboardStations = sorted
            dashboardFetchedAtMs = now
            sorted
        }

    suspend fun getAllStations(): List<YMPersonalWaveStation> {
        return try {
            val items: List<YMRotorDashboardStationItem> = networkClient.request(
                endpoint = "/rotor/stations/list",
                queryParams = listOf("language" to "ru")
            )
            val mapped = items.mapNotNull { it.toPersonalWaveStation() }
            if (mapped.isNotEmpty()) mapped else EMERGENCY_STATIONS
        } catch (e: YMAPIException.Unauthorized) {
            throw e
        } catch (_: Throwable) {
            EMERGENCY_STATIONS
        }
    }

    suspend fun startNewWaveSession(
        context: YMWaveContext,
        vibe: YMWaveVibePreset,
        queueTrackIds: List<String> = emptyList(),
        excludedTrackIds: Set<String> = emptySet(),
        extraTrackSeeds: List<String> = emptyList()
    ): RotorFetchBatchResult = sessionMutex.withLock {
        resetSessionInternal(keepDashboard = true)
        activeStationId = context.fallbackStationId.ifBlank { "user:onyourwave" }
        activeFrom = context.idForFrom?.takeIf { it.isNotBlank() } ?: DEFAULT_FROM
        extraTrackSeeds.take(3).forEach { pushDynamicTrackSeed(it) }
        val seeds = computeEffectiveSeeds(context, vibe)
        activeSeeds = seeds

        return@withLock executeFourLevelStart(
            context = context,
            vibe = vibe,
            seeds = seeds,
            queueIds = queueTrackIds,
            excludedTrackIds = excludedTrackIds
        )
    }

    suspend fun fetchNextWaveTracks(
        context: YMWaveContext,
        vibe: YMWaveVibePreset,
        queueTrackIds: List<String> = emptyList(),
        excludedTrackIds: Set<String> = emptySet()
    ): RotorFetchBatchResult = sessionMutex.withLock {
        val mode = apiModeProvider.currentRotorApiMode()
        val cleanQueue = queueTrackIds.takeLast(12).map { OfflineTrackID.clean(it) }

        if (activeUsingV2 && !activeSessionId.isNullOrBlank() && mode != YMRotorAPIMode.V1_FALLBACK) {
            val sid = activeSessionId!!
            try {
                val payload = json.encodeToString(
                    YMRotorSessionNextTracksRequest.serializer(),
                    YMRotorSessionNextTracksRequest(queue = cleanQueue, batchId = activeBatchId)
                ).toByteArray(Charsets.UTF_8)

                val result: YMRotorStationTracksResult = networkClient.request(
                    endpoint = "/rotor/session/${YMNetworkClient.escapePath(sid)}/tracks",
                    method = "POST",
                    body = payload,
                    noCache = true
                )

                if (result.unknownSession == true || result.terminated == true) {
                    return@withLock recreateWaveOnExpiredSession(
                        context = context,
                        vibe = vibe,
                        queueIds = cleanQueue,
                        excludedTrackIds = excludedTrackIds,
                        reason = "Сессия Rotor истекла (terminated/unknownSession)"
                    )
                }

                activeBatchId = result.batchId ?: activeBatchId
                val tracks = extractPlayableTracks(
                    result = result,
                    excludedTrackIds = excludedTrackIds,
                    level = 1,
                    protocol = "Rotor Session v2",
                    isFallback = false,
                    fallbackReason = null
                )
                if (tracks.isNotEmpty()) {
                    return@withLock RotorFetchBatchResult(tracks, true, activeSessionId, activeBatchId)
                }
            } catch (e: YMAPIException.Unauthorized) {
                throw e
            } catch (t: Throwable) {
                return@withLock recreateWaveOnExpiredSession(
                    context = context,
                    vibe = vibe,
                    queueIds = cleanQueue,
                    excludedTrackIds = excludedTrackIds,
                    reason = "Ошибка /rotor/session/tracks: ${t.message ?: t::class.java.simpleName}"
                )
            }
        }

        val seeds = computeEffectiveSeeds(context, vibe)
        activeSeeds = seeds
        return@withLock executeFourLevelStart(
            context = context,
            vibe = vibe,
            seeds = seeds,
            queueIds = cleanQueue,
            excludedTrackIds = excludedTrackIds
        )
    }

    suspend fun incorporateManualLikedTracks(tracks: List<YMTrack>) = sessionMutex.withLock {
        for (track in tracks) {
            pushDynamicTrackSeed("track:${track.cleanTrackId}")
        }
    }

    suspend fun addPositiveTrackSeed(track: YMTrack) = sessionMutex.withLock {
        pushDynamicTrackSeed("track:${track.cleanTrackId}")
    }

    suspend fun sendFeedback(
        type: YMRotorEventType,
        track: YMTrack? = null,
        playedSeconds: Double? = null
    ) {
        val (usingV2, sid, stationId, batchId, from) = sessionMutex.withLock {
            FeedbackSnapshot(activeUsingV2, activeSessionId, activeStationId, activeBatchId, activeFrom)
        }

        val isoTs = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
        val trackIdent = track?.rotorTrackIdentifier
        val safePlayed = playedSeconds?.takeIf { it.isFinite() && it > 0.0 }

        runCatching {
            if (usingV2 && !sid.isNullOrBlank()) {
                val req = YMRotorSessionFeedbackRequest(
                    event = YMRotorSessionEvent(
                        type = type,
                        timestamp = isoTs,
                        trackId = trackIdent,
                        totalPlayedSeconds = safePlayed
                    ),
                    batchId = batchId,
                    from = from
                )
                networkClient.performRawRequest(
                    endpoint = "/rotor/session/${YMNetworkClient.escapePath(sid)}/feedback",
                    method = "POST",
                    body = json.encodeToString(YMRotorSessionFeedbackRequest.serializer(), req)
                        .toByteArray(Charsets.UTF_8),
                    noCache = true
                )
            } else {
                val query = buildList {
                    if (!batchId.isNullOrBlank()) add("batch-id" to batchId)
                }
                // Try direct station feedback schema first
                val v1Req = YMRotorStationFeedbackRequest(
                    type = type,
                    timestamp = isoTs,
                    trackId = trackIdent,
                    totalPlayedSeconds = safePlayed,
                    from = from
                )
                try {
                    networkClient.performRawRequest(
                        endpoint = "/rotor/station/${YMNetworkClient.escapePath(stationId)}/feedback",
                        method = "POST",
                        queryParams = query,
                        body = json.encodeToString(YMRotorStationFeedbackRequest.serializer(), v1Req)
                            .toByteArray(Charsets.UTF_8),
                        noCache = true
                    )
                } catch (_: Throwable) {
                    val altPayload = YMRotorFeedbackPayload(
                        event = YMRotorFeedbackEvent(
                            type = type,
                            timestamp = isoTs,
                            trackId = trackIdent,
                            totalPlayedSeconds = safePlayed,
                            from = from
                        )
                    )
                    networkClient.performRawRequest(
                        endpoint = "/rotor/station/${YMNetworkClient.escapePath(stationId)}/feedback",
                        method = "POST",
                        queryParams = query,
                        body = json.encodeToString(YMRotorFeedbackPayload.serializer(), altPayload)
                            .toByteArray(Charsets.UTF_8),
                        noCache = true
                    )
                }
            }
        }
    }

    suspend fun resetSession() {
        sessionMutex.withLock {
            resetSessionInternal(keepDashboard = false)
            insightsByCleanId.clear()
            diagnosticsStore.reset()
        }
    }

    suspend fun exportSyncDTO(
        isWaveActive: Boolean,
        context: YMWaveContext,
        vibe: YMWaveVibePreset,
        activeSavedWaveId: String?,
        excludedTrackIds: List<String>
    ): RotorSyncDTO = sessionMutex.withLock {
        RotorSyncDTO.create(
            isWaveActive = isWaveActive,
            protocolMode = RotorProtocolModeDTO.fromYMRotorAPIMode(apiModeProvider.currentRotorApiMode()),
            sessionId = activeSessionId,
            batchId = activeBatchId,
            context = WaveContextDTO.fromWaveContext(context),
            vibe = vibe.rawValue,
            activeSavedWaveId = activeSavedWaveId,
            excludedTrackIds = excludedTrackIds.takeLast(FlowSyncConstants.MAX_EXCLUDED_TRACK_IDS),
            recentSeenTrackIds = playedDedupQueue.toList().takeLast(FlowSyncConstants.MAX_RECENT_SEEN_TRACK_IDS)
        )
    }

    suspend fun applySyncDTO(dto: RotorSyncDTO) = sessionMutex.withLock {
        activeSessionId = dto.sessionId
        activeBatchId = dto.batchId
        activeStationId = dto.context.fallbackStationId.ifBlank { "user:onyourwave" }
        activeFrom = dto.context.idForFrom?.takeIf { it.isNotBlank() } ?: DEFAULT_FROM
        activeSeeds = dto.context.seeds.ifEmpty { listOf("user:onyourwave") }
        activeUsingV2 = !dto.sessionId.isNullOrBlank()
        for (raw in dto.recentSeenTrackIds) {
            val clean = OfflineTrackID.clean(raw)
            if (clean.isNotEmpty()) {
                recordDedupId(clean)
            }
        }
    }

    private fun resetSessionInternal(keepDashboard: Boolean) {
        activeSessionId = null
        activeBatchId = null
        activeUsingV2 = false
        activeDynamicTrackSeeds.clear()
        playedDedupQueue.clear()
        playedDedupSet.clear()
        if (!keepDashboard) {
            cachedDashboardStations = emptyList()
            dashboardFetchedAtMs = 0L
        }
    }

    private suspend fun recreateWaveOnExpiredSession(
        context: YMWaveContext,
        vibe: YMWaveVibePreset,
        queueIds: List<String>,
        excludedTrackIds: Set<String>,
        reason: String
    ): RotorFetchBatchResult {
        activeSessionId = null
        activeBatchId = null
        val seeds = computeEffectiveSeeds(context, vibe)
        activeSeeds = seeds
        return executeFourLevelStart(
            context = context,
            vibe = vibe,
            seeds = seeds,
            queueIds = queueIds,
            excludedTrackIds = excludedTrackIds,
            initialFallbackReason = reason
        )
    }

    private suspend fun executeFourLevelStart(
        context: YMWaveContext,
        vibe: YMWaveVibePreset,
        seeds: List<String>,
        queueIds: List<String>,
        excludedTrackIds: Set<String>,
        initialFallbackReason: String? = null
    ): RotorFetchBatchResult {
        val mode = apiModeProvider.currentRotorApiMode()
        var lastError: String? = initialFallbackReason

        // Level 1 & Level 2: Session v2
        if (mode != YMRotorAPIMode.V1_FALLBACK) {
            // Level 1: Full v2 session with all seeds + waveModel
            try {
                val req = YMRotorSessionNewRequest(
                    seeds = seeds,
                    includeTracksInResponse = true,
                    includeWaveModel = true,
                    interactive = true,
                    queue = queueIds.takeLast(10).ifEmpty { null }
                )
                val res: YMRotorStationTracksResult = networkClient.request(
                    endpoint = "/rotor/session/new",
                    method = "POST",
                    body = json.encodeToString(YMRotorSessionNewRequest.serializer(), req)
                        .toByteArray(Charsets.UTF_8),
                    noCache = true
                )
                val sid = res.radioSessionId
                val tracks = extractPlayableTracks(
                    result = res,
                    excludedTrackIds = excludedTrackIds,
                    level = 1,
                    protocol = "Rotor Session v2",
                    isFallback = false,
                    fallbackReason = null
                )
                if (!sid.isNullOrBlank() && tracks.isNotEmpty()) {
                    activeSessionId = sid
                    activeBatchId = res.batchId
                    activeUsingV2 = true
                    return RotorFetchBatchResult(tracks, true, sid, activeBatchId)
                }
            } catch (e: YMAPIException.Unauthorized) {
                throw e
            } catch (t: Throwable) {
                lastError = "Level 1 (v2 full): ${t.message ?: t::class.java.simpleName}"
            }

            // Level 2: Simplified v2 session (primary seed only, includeWaveModel = false)
            try {
                val simplifiedSeed = seeds.firstOrNull()?.let { listOf(it) } ?: listOf("user:onyourwave")
                val req = YMRotorSessionNewRequest(
                    seeds = simplifiedSeed,
                    includeTracksInResponse = true,
                    includeWaveModel = false,
                    interactive = true
                )
                val res: YMRotorStationTracksResult = networkClient.request(
                    endpoint = "/rotor/session/new",
                    method = "POST",
                    body = json.encodeToString(YMRotorSessionNewRequest.serializer(), req)
                        .toByteArray(Charsets.UTF_8),
                    noCache = true
                )
                val sid = res.radioSessionId
                val tracks = extractPlayableTracks(
                    result = res,
                    excludedTrackIds = excludedTrackIds,
                    level = 2,
                    protocol = "Rotor Session v2 (упрощённая)",
                    isFallback = true,
                    fallbackReason = lastError
                )
                if (!sid.isNullOrBlank() && tracks.isNotEmpty()) {
                    activeSessionId = sid
                    activeBatchId = res.batchId
                    activeUsingV2 = true
                    return RotorFetchBatchResult(tracks, true, sid, activeBatchId)
                }
            } catch (e: YMAPIException.Unauthorized) {
                throw e
            } catch (t: Throwable) {
                lastError = "Level 2 (v2 simplified): ${t.message ?: t::class.java.simpleName}"
            }
        }

        // In strict V2_ONLY mode, do not degrade to v1 unless station explicit fallback fails?
        // Actually honor V2_ONLY by rethrowing/returning empty if V2_ONLY selected.
        if (mode == YMRotorAPIMode.V2_ONLY) {
            diagnosticsStore.recordUpdate(
                YMRotorDiagnostics(
                    activeProtocol = "Rotor Session v2 (недоступна)",
                    isFallbackActive = true,
                    activeLevel = 2,
                    activeSeeds = seeds,
                    lastFallbackReason = lastError,
                    lastUpdatedEpochMs = System.currentTimeMillis()
                )
            )
            throw YMAPIException.ServerError("rotor_v2_failed", lastError ?: "Rotor v2 failed")
        }

        // Level 3: Classic Rotor Radio v1 (/rotor/station/{stationId}/tracks)
        val stationId = context.fallbackStationId.ifBlank { "user:onyourwave" }
        try {
            val v1Result = fetchStationV1Tracks(
                stationId = stationId,
                vibe = vibe,
                queueIds = queueIds,
                excludedTrackIds = excludedTrackIds,
                level = 3,
                protocol = "Rotor Radio v1 ($stationId)",
                isFallback = mode != YMRotorAPIMode.V1_FALLBACK,
                fallbackReason = lastError
            )
            if (v1Result.tracks.isNotEmpty()) {
                return v1Result
            }
        } catch (e: YMAPIException.Unauthorized) {
            throw e
        } catch (t: Throwable) {
            lastError = "Level 3 (v1 $stationId): ${t.message ?: t::class.java.simpleName}"
        }

        // Level 4: Base user:onyourwave v1 rescue
        if (stationId != "user:onyourwave") {
            return fetchStationV1Tracks(
                stationId = "user:onyourwave",
                vibe = vibe,
                queueIds = queueIds,
                excludedTrackIds = excludedTrackIds,
                level = 4,
                protocol = "Базовая волна (user:onyourwave)",
                isFallback = true,
                fallbackReason = lastError
            )
        }

        return RotorFetchBatchResult(emptyList(), false, null, null)
    }

    private suspend fun fetchStationV1Tracks(
        stationId: String,
        vibe: YMWaveVibePreset,
        queueIds: List<String>,
        excludedTrackIds: Set<String>,
        level: Int,
        protocol: String,
        isFallback: Boolean,
        fallbackReason: String?
    ): RotorFetchBatchResult {
        val escapedStation = YMNetworkClient.escapePath(stationId)
        vibe.v1SettingsPayload?.let { s3 ->
            @Serializable
            data class Settings3Payload(val moodEnergy: String, val diversity: String, val language: String)
            runCatching {
                networkClient.performRawRequest(
                    endpoint = "/rotor/station/$escapedStation/settings3",
                    method = "POST",
                    body = json.encodeToString(
                        Settings3Payload.serializer(),
                        Settings3Payload(s3.moodEnergy, s3.diversity, s3.language)
                    ).toByteArray(Charsets.UTF_8),
                    noCache = true
                )
            }
        }

        val queryParams = buildList {
            add("settings2" to "true")
            if (queueIds.isNotEmpty()) {
                add("queue" to queueIds.takeLast(5).joinToString(","))
            }
            vibe.v1QueryParams.forEach { (k, v) -> add(k to v) }
        }

        val res: YMRotorStationTracksResult = networkClient.request(
            endpoint = "/rotor/station/$escapedStation/tracks",
            queryParams = queryParams,
            noCache = true
        )

        activeSessionId = null
        activeBatchId = res.batchId
        activeUsingV2 = false
        activeStationId = stationId

        val tracks = extractPlayableTracks(
            result = res,
            excludedTrackIds = excludedTrackIds,
            level = level,
            protocol = protocol,
            isFallback = isFallback,
            fallbackReason = fallbackReason
        )
        return RotorFetchBatchResult(tracks, false, null, activeBatchId)
    }

    private fun extractPlayableTracks(
        result: YMRotorStationTracksResult,
        excludedTrackIds: Set<String>,
        level: Int,
        protocol: String,
        isFallback: Boolean,
        fallbackReason: String?
    ): List<YMTrack> {
        val rawTracks = ArrayList<YMTrack>(result.sequence.size)
        for (item in result.sequence) {
            val track = item.track ?: continue
            if (track.available == false) continue
            val cleanId = track.cleanTrackId
            if (item.trackParameters != null || !item.description.isNullOrBlank() || !item.waveText.isNullOrBlank()) {
                insightsByCleanId[cleanId] = YMRotorTrackInsight(
                    trackParameters = item.trackParameters,
                    description = item.description,
                    waveText = item.waveText
                )
            }
            rawTracks.add(track)
        }

        var filteredDupCount = 0
        val accepted = ArrayList<YMTrack>(rawTracks.size)
        val unexcludedBackup = ArrayList<YMTrack>(rawTracks.size)

        for (track in rawTracks) {
            val cleanId = track.cleanTrackId
            if (excludedTrackIds.contains(cleanId)) {
                filteredDupCount++
                continue
            }
            unexcludedBackup.add(track)
            if (playedDedupSet.contains(cleanId)) {
                filteredDupCount++
                continue
            }
            recordDedupId(cleanId)
            accepted.add(track)
        }

        val finalTracks = accepted.ifEmpty { unexcludedBackup }
        diagnosticsStore.recordUpdate(
            YMRotorDiagnostics(
                activeProtocol = protocol,
                isFallbackActive = isFallback,
                activeLevel = level,
                sessionId = result.radioSessionId ?: activeSessionId,
                batchId = result.batchId ?: activeBatchId,
                activeSeeds = activeSeeds,
                fetchedTracksCount = finalTracks.size,
                filteredDuplicatesCount = filteredDupCount,
                lastFallbackReason = fallbackReason,
                lastUpdatedEpochMs = System.currentTimeMillis()
            )
        )
        return finalTracks
    }

    private fun computeEffectiveSeeds(
        context: YMWaveContext,
        vibe: YMWaveVibePreset
    ): List<String> {
        val combined = LinkedHashSet<String>()
        for (s in context.seeds) {
            if (s.isNotBlank()) combined.add(s)
        }
        vibe.seedParameter?.let { mod ->
            combined.add(mod)
        }
        for (trackSeed in activeDynamicTrackSeeds) {
            if (combined.size >= 5) break
            combined.add(trackSeed)
        }
        if (combined.isEmpty()) {
            combined.add("user:onyourwave")
        }
        return combined.take(5)
    }

    private fun pushDynamicTrackSeed(seed: String) {
        val normalized = if (seed.startsWith("track:")) seed else "track:${OfflineTrackID.clean(seed)}"
        activeDynamicTrackSeeds.remove(normalized)
        activeDynamicTrackSeeds.addFirst(normalized)
        while (activeDynamicTrackSeeds.size > 5) {
            activeDynamicTrackSeeds.removeLast()
        }
    }

    private fun recordDedupId(cleanId: String) {
        if (!playedDedupSet.add(cleanId)) return
        playedDedupQueue.addLast(cleanId)
        while (playedDedupQueue.size > MAX_DEDUP_IDS) {
            val oldest = playedDedupQueue.removeFirst()
            playedDedupSet.remove(oldest)
        }
    }

    private fun categoryRank(type: String): Int = when (type.lowercase()) {
        "mood" -> 0
        "activity" -> 1
        "genre" -> 2
        "epoch" -> 3
        "artist" -> 4
        else -> 5
    }

    private data class FeedbackSnapshot(
        val usingV2: Boolean,
        val sid: String?,
        val stationId: String,
        val batchId: String?,
        val from: String
    )

    companion object {
        private const val DEFAULT_FROM = "mobile-home-rup_main-user-onyourwave-default"
        private const val DASHBOARD_CACHE_TTL_MS = 15L * 60L * 1000L
        private const val MAX_DEDUP_IDS = 500

        val EMERGENCY_STATIONS = listOf(
            YMPersonalWaveStation("genre", "ruspop", "Русская поп-музыка", "Актуальные русскоязычные хиты", accentHex = "#E91E63"),
            YMPersonalWaveStation("genre", "rock", "Рок", "Гитарный драйв и классика рока", accentHex = "#F44336"),
            YMPersonalWaveStation("genre", "electronics", "Электроника", "Синтезаторы, хаус и техно", accentHex = "#00BCD4"),
            YMPersonalWaveStation("genre", "hiphop", "Хип-хоп", "Биты и рэп со всего мира", accentHex = "#FF9800"),
            YMPersonalWaveStation("mood", "energetic", "Бодрое", "Заряд энергии на весь день", accentHex = "#FFC107"),
            YMPersonalWaveStation("mood", "calm", "Спокойное", "Расслабленный фоновый поток", accentHex = "#4CAF50")
        )
    }
}
