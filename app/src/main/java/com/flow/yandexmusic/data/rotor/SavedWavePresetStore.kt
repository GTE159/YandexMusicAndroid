package com.flow.yandexmusic.data.rotor

import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.local.SavedWavePresetDao
import com.flow.yandexmusic.data.local.SavedWavePresetEntity
import com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack
import com.flow.yandexmusic.domain.model.SavedWaveIcon
import com.flow.yandexmusic.domain.model.SavedWavePreset
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import com.flow.yandexmusic.sync.SavedWavePresetDTO
import com.flow.yandexmusic.sync.SavedWaveTombstoneDTO
import com.flow.yandexmusic.sync.SavedWavesSyncPayload
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room-backed store of Saved Waves strictly partitioned by authenticated ownerUid.
 * Presets remain immutable snapshots during playback until explicitly edited or deleted.
 */
@Singleton
class SavedWavePresetStore @Inject constructor(
    private val dao: SavedWavePresetDao,
    private val json: Json = YMJson
) : SessionLifecycleListener {

    @Serializable
    private data class PresetEnvelopeMeta(
        val accentHex: String = "#F2C12E",
        val baseContextTitle: String = "Моя волна",
        val baseFallbackStationId: String = "user:onyourwave",
        val vibeRaw: String = YMWaveVibePreset.DEFAULT_WAVE.rawValue,
        val excludedTrackIds: List<String> = emptyList(),
        val updatedAtEpochMs: Long = System.currentTimeMillis()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _presets = MutableStateFlow<List<SavedWavePreset>>(emptyList())
    val presets: StateFlow<List<SavedWavePreset>> = _presets.asStateFlow()

    @Volatile
    private var loadedOwnerUid: String? = null

    private val tombstonesByOwner = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()
    var onPresetsMutated: ((String) -> Unit)? = null

    suspend fun loadIfNeeded(ownerUid: String) {
        val cleanUid = ownerUid.trim()
        if (cleanUid.isEmpty()) return
        if (loadedOwnerUid == cleanUid && _presets.value.isNotEmpty()) return
        loadedOwnerUid = cleanUid
        val entities = dao.getAllByOwner(cleanUid)
        _presets.value = entities.mapNotNull(::toDomain)
    }

    suspend fun savePreset(preset: SavedWavePreset): Result<SavedWavePreset> {
        val ownerUid = preset.ownerUid.trim()
        if (ownerUid.isEmpty()) {
            return Result.failure(IllegalStateException("Missing ownerUid"))
        }
        val currentList = dao.getAllByOwner(ownerUid).mapNotNull(::toDomain)
        val exists = currentList.any { it.id == preset.id }
        if (!exists && currentList.size >= MAX_PRESETS) {
            return Result.failure(IllegalStateException("Достигнут лимит сохранённых волн ($MAX_PRESETS)"))
        }

        val normalized = preset.copy(
            name = preset.name.trim().ifEmpty { "Моя волна" },
            anchorTracks = preset.anchorTracks.take(5),
            updatedAtEpochMs = System.currentTimeMillis()
        )
        dao.upsert(toEntity(normalized))
        tombstonesByOwner[ownerUid]?.remove(normalized.id.uppercase())
        loadedOwnerUid = ownerUid
        _presets.value = dao.getAllByOwner(ownerUid).mapNotNull(::toDomain)
        onPresetsMutated?.invoke(ownerUid)
        return Result.success(normalized)
    }

    suspend fun renamePreset(ownerUid: String, presetId: String, newName: String): SavedWavePreset? {
        val existing = _presets.value.firstOrNull { it.id == presetId && it.ownerUid == ownerUid }
            ?: dao.getAllByOwner(ownerUid).mapNotNull(::toDomain).firstOrNull { it.id == presetId }
            ?: return null
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return existing
        val updated = existing.copy(name = trimmed, updatedAtEpochMs = System.currentTimeMillis())
        dao.upsert(toEntity(updated))
        _presets.value = dao.getAllByOwner(ownerUid).mapNotNull(::toDomain)
        onPresetsMutated?.invoke(ownerUid)
        return updated
    }

    suspend fun deletePreset(ownerUid: String, presetId: String) {
        dao.deleteById(ownerUid, presetId)
        tombstonesByOwner.getOrPut(ownerUid) { ConcurrentHashMap() }[presetId.uppercase()] =
            System.currentTimeMillis()
        _presets.value = dao.getAllByOwner(ownerUid).mapNotNull(::toDomain)
        onPresetsMutated?.invoke(ownerUid)
    }

    suspend fun exportSyncPayload(ownerUid: String): SavedWavesSyncPayload {
        val cleanUid = ownerUid.trim()
        if (cleanUid.isEmpty()) return SavedWavesSyncPayload(emptyList(), emptyList())
        loadIfNeeded(cleanUid)
        val current = dao.getAllByOwner(cleanUid).mapNotNull(::toDomain)
        val tombs = tombstonesByOwner[cleanUid]?.map { (id, ts) ->
            SavedWaveTombstoneDTO(id = id, deletedAtMs = ts)
        }.orEmpty()
        return SavedWavesSyncPayload(
            presets = current.map { SavedWavePresetDTO.fromDomain(it) },
            deletedPresets = tombs
        )
    }

    suspend fun mergeRemoteSync(payload: SavedWavesSyncPayload, ownerUid: String): Boolean {
        val cleanUid = ownerUid.trim()
        if (cleanUid.isEmpty()) return false
        loadIfNeeded(cleanUid)

        val currentList = dao.getAllByOwner(cleanUid).mapNotNull(::toDomain).toMutableList()
        val tombs = tombstonesByOwner.getOrPut(cleanUid) { ConcurrentHashMap() }
        var changed = false

        for (tomb in payload.deletedPresets) {
            val key = tomb.id.uppercase()
            val prev = tombs[key] ?: 0L
            if (tomb.deletedAtMs > prev) {
                tombs[key] = tomb.deletedAtMs
            }
            val existingIdx = currentList.indexOfFirst { it.id.equals(tomb.id, ignoreCase = true) }
            if (existingIdx >= 0 && tomb.deletedAtMs >= currentList[existingIdx].updatedAtEpochMs) {
                dao.deleteById(cleanUid, currentList[existingIdx].id)
                currentList.removeAt(existingIdx)
                changed = true
            }
        }

        for (dto in payload.presets) {
            if (dto.ownerUid != cleanUid) continue
            val key = dto.id.uppercase()
            val tombMs = tombs[key] ?: 0L
            if (tombMs >= dto.updatedAtMs) continue

            val domain = dto.toDomain()
            val existingIdx = currentList.indexOfFirst { it.id.equals(dto.id, ignoreCase = true) }
            if (existingIdx >= 0) {
                if (dto.updatedAtMs > currentList[existingIdx].updatedAtEpochMs) {
                    dao.upsert(toEntity(domain))
                    currentList[existingIdx] = domain
                    changed = true
                }
            } else if (currentList.size < MAX_PRESETS) {
                dao.upsert(toEntity(domain))
                currentList.add(domain)
                changed = true
            }
        }

        if (changed) {
            loadedOwnerUid = cleanUid
            _presets.value = dao.getAllByOwner(cleanUid).mapNotNull(::toDomain)
        }
        return changed
    }

    fun resetInMemory() {
        loadedOwnerUid = null
        _presets.value = emptyList()
    }

    override suspend fun onSessionAuthenticated(uid: String) {
        loadIfNeeded(uid)
    }

    override suspend fun onSessionSignOut() {
        resetInMemory()
    }

    private fun toEntity(preset: SavedWavePreset): SavedWavePresetEntity {
        val meta = PresetEnvelopeMeta(
            accentHex = preset.accentHex,
            baseContextTitle = preset.baseContextTitle,
            baseFallbackStationId = preset.baseFallbackStationId,
            vibeRaw = preset.vibe.rawValue,
            excludedTrackIds = preset.excludedTrackIds.take(30),
            updatedAtEpochMs = preset.updatedAtEpochMs
        )
        return SavedWavePresetEntity(
            id = preset.id,
            ownerUid = preset.ownerUid,
            name = preset.name,
            iconRaw = preset.icon.rawValue,
            createdAtEpochMs = preset.createdAtEpochMs,
            contextSeedsJson = json.encodeToString(
                ListSerializer(kotlinx.serialization.serializer()),
                preset.baseContextSeeds
            ),
            anchorTracksJson = json.encodeToString(
                ListSerializer(SavedWaveAnchorTrack.serializer()),
                preset.anchorTracks
            ),
            vibeIdsJson = preset.vibe.rawValue,
            tuningJson = json.encodeToString(PresetEnvelopeMeta.serializer(), meta)
        )
    }

    private fun toDomain(entity: SavedWavePresetEntity): SavedWavePreset? {
        return runCatching {
            val seeds: List<String> = json.decodeFromString(entity.contextSeedsJson)
            val anchors: List<SavedWaveAnchorTrack> = json.decodeFromString(entity.anchorTracksJson)
            val meta = json.decodeFromString(PresetEnvelopeMeta.serializer(), entity.tuningJson)
            SavedWavePreset(
                id = entity.id,
                ownerUid = entity.ownerUid,
                name = entity.name,
                icon = SavedWaveIcon.fromRawValue(entity.iconRaw),
                accentHex = meta.accentHex,
                baseContextSeeds = seeds,
                baseContextTitle = meta.baseContextTitle,
                baseFallbackStationId = meta.baseFallbackStationId,
                vibe = YMWaveVibePreset.fromRawValue(meta.vibeRaw),
                anchorTracks = anchors,
                excludedTrackIds = meta.excludedTrackIds,
                createdAtEpochMs = entity.createdAtEpochMs,
                updatedAtEpochMs = meta.updatedAtEpochMs
            )
        }.getOrNull()
    }

    companion object {
        const val MAX_PRESETS = 24
    }
}
