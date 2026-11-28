package com.flow.yandexmusic.data.offline

import android.content.Context
import android.os.StatFs
import com.flow.yandexmusic.data.local.OfflineTrackDao
import com.flow.yandexmusic.data.local.OfflineTrackEntity
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.data.network.OfflineLyricsLookup
import com.flow.yandexmusic.domain.crypto.OfflineCrypto
import com.flow.yandexmusic.domain.model.OfflineLyricsEnvelope
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.OfflineTrackRecord
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encrypted filesystem & Room index store for offline music, deduplicated cover art,
 * and sealed LRC/plain lyrics. Strictly scoped per authenticated ownerUid.
 */
@Singleton
class OfflineStorageStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: OfflineTrackDao,
    private val secureVault: SecureVault,
    private val json: Json = YMJson
) : OfflineLyricsLookup {

    private val rootDir = File(context.filesDir, "offline_cache")
    val audioDir = File(rootDir, "audio").apply { mkdirs() }
    val coversDir = File(rootDir, "covers").apply { mkdirs() }
    val lyricsDir = File(rootDir, "lyrics").apply { mkdirs() }
    val tmpDir = File(rootDir, "tmp").apply { mkdirs() }

    private val _records = MutableStateFlow<List<OfflineTrackRecord>>(emptyList())
    val records: StateFlow<List<OfflineTrackRecord>> = _records.asStateFlow()

    private val _totalStorageBytes = MutableStateFlow(0L)
    val totalStorageBytes: StateFlow<Long> = _totalStorageBytes.asStateFlow()

    @Volatile
    private var loadedOwnerUid: String? = null

    @Volatile
    private var coverFileIndex: Map<String, File> = emptyMap()

    suspend fun loadForOwner(ownerUid: String) = withContext(Dispatchers.IO) {
        val cleanUid = ownerUid.trim()
        if (cleanUid.isEmpty()) return@withContext
        loadedOwnerUid = cleanUid
        val rows = dao.getAllByOwner(cleanUid)
        val validRecords = ArrayList<OfflineTrackRecord>(rows.size)
        for (entity in rows) {
            val record = toRecord(entity) ?: continue
            val audioFile = File(audioDir, record.audioFileName)
            if (audioFile.exists() && audioFile.length() > OfflineCrypto.HEADER_SIZE) {
                validRecords.add(record)
            } else {
                dao.deleteById(cleanUid, entity.id)
            }
        }
        _records.value = validRecords
        _totalStorageBytes.value = validRecords.sumOf { it.fileSizeBytes }
        pruneOrphans()
        rebuildCoverIndex(validRecords)
    }

    fun clearInMemory() {
        loadedOwnerUid = null
        coverFileIndex = emptyMap()
        _records.value = emptyList()
        _totalStorageBytes.value = 0L
    }

    fun availableDiskBytes(): Long? = runCatching {
        val stat = StatFs(context.filesDir.absolutePath)
        stat.availableBytes
    }.getOrNull()

    fun audioFileFor(cleanTrackId: String): File =
        File(audioDir, "${OfflineTrackID.clean(cleanTrackId)}.ymo")

    fun coverFileForHash(coverHash: String): File =
        File(coversDir, "$coverHash.img")

    fun resolveCoverFile(cleanTrackId: String): File? =
        coverFileIndex[OfflineTrackID.clean(cleanTrackId)]

    suspend fun resolvePlayableAudioFile(ownerUid: String, cleanTrackId: String): OfflineTrackRecord? =
        withContext(Dispatchers.IO) {
            val clean = OfflineTrackID.clean(cleanTrackId)
            val entity = dao.getById(ownerUid, clean) ?: return@withContext null
            val record = toRecord(entity) ?: return@withContext null
            val file = File(audioDir, record.audioFileName)
            if (!file.exists() || file.length() <= OfflineCrypto.HEADER_SIZE) {
                dao.deleteById(ownerUid, clean)
                reloadOwnerIfMatching(ownerUid)
                return@withContext null
            }
            record
        }

    suspend fun saveRecord(record: OfflineTrackRecord) = withContext(Dispatchers.IO) {
        val serializedTrack = json.encodeToString(YMTrack.serializer(), record.track)
        dao.upsert(
            OfflineTrackEntity(
                id = record.id,
                ownerUid = record.ownerUid,
                trackJson = serializedTrack,
                audioFileName = record.audioFileName,
                codec = record.codec,
                bitrateInKbps = record.bitrateInKbps,
                isLossless = record.isLossless,
                fileSizeBytes = record.fileSizeBytes,
                coverHash = record.coverHash,
                hasSyncedLyrics = record.hasSyncedLyrics,
                hasPlainLyrics = record.hasPlainLyrics,
                downloadedAtEpochMs = record.downloadedAtEpochMs
            )
        )
        reloadOwnerIfMatching(record.ownerUid)
    }

    suspend fun saveCoverIfMissing(coverUrl: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) return@withContext null
        val hash = sha256Hex(coverUrl)
        val file = coverFileForHash(hash)
        if (!file.exists() || file.length() == 0L) {
            file.writeBytes(bytes)
        }
        hash
    }

    suspend fun saveLyrics(cleanTrackId: String, envelope: OfflineLyricsEnvelope) = withContext(Dispatchers.IO) {
        if (envelope.lrc.isNullOrBlank() && envelope.plain.isNullOrBlank()) return@withContext
        val clean = OfflineTrackID.clean(cleanTrackId)
        val rawJson = json.encodeToString(OfflineLyricsEnvelope.serializer(), envelope).toByteArray(Charsets.UTF_8)
        val aad = "lyrics|$clean".toByteArray(Charsets.UTF_8)
        val sealed = OfflineCrypto.sealSmallData(rawJson, secureVault.getOrCreateOfflineMetaKey(), aad)
        File(lyricsDir, "$clean.lyc").writeBytes(sealed)
    }

    override suspend fun loadLyrics(cleanTrackId: String): OfflineLyricsEnvelope? = withContext(Dispatchers.IO) {
        val clean = OfflineTrackID.clean(cleanTrackId)
        val file = File(lyricsDir, "$clean.lyc")
        if (!file.exists()) return@withContext null
        return@withContext runCatching {
            val aad = "lyrics|$clean".toByteArray(Charsets.UTF_8)
            val raw = OfflineCrypto.openSmallData(file.readBytes(), secureVault.getOrCreateOfflineMetaKey(), aad)
            json.decodeFromString(OfflineLyricsEnvelope.serializer(), raw.toString(Charsets.UTF_8))
        }.getOrNull()
    }

    suspend fun deleteTrack(ownerUid: String, cleanTrackId: String) = withContext(Dispatchers.IO) {
        val clean = OfflineTrackID.clean(cleanTrackId)
        val existing = dao.getById(ownerUid, clean)
        dao.deleteById(ownerUid, clean)

        val audioFile = File(audioDir, existing?.audioFileName ?: "$clean.ymo")
        runCatching { audioFile.delete() }
        runCatching { File(lyricsDir, "$clean.lyc").delete() }

        val coverHash = existing?.coverHash
        if (!coverHash.isNullOrBlank() && dao.countReferencesToCoverHash(coverHash) == 0) {
            runCatching { coverFileForHash(coverHash).delete() }
        }
        reloadOwnerIfMatching(ownerUid)
    }

    suspend fun deleteAllForOwner(ownerUid: String) = withContext(Dispatchers.IO) {
        val items = dao.getAllByOwner(ownerUid)
        dao.deleteAllForOwner(ownerUid)
        for (item in items) {
            runCatching { File(audioDir, item.audioFileName).delete() }
            runCatching { File(lyricsDir, "${item.id}.lyc").delete() }
            item.coverHash?.let { hash ->
                if (dao.countReferencesToCoverHash(hash) == 0) {
                    runCatching { coverFileForHash(hash).delete() }
                }
            }
        }
        reloadOwnerIfMatching(ownerUid)
    }

    suspend fun evictOldestUntilUnderQuota(ownerUid: String, limitBytes: Long) = withContext(Dispatchers.IO) {
        var total = dao.totalAudioBytesForOwner(ownerUid)
        if (total <= limitBytes) return@withContext
        val oldestFirst = dao.getAllOrderedOldestFirst().filter { it.ownerUid == ownerUid }
        for (candidate in oldestFirst) {
            if (total <= limitBytes) break
            deleteTrack(ownerUid, candidate.id)
            total -= candidate.fileSizeBytes
        }
    }

    private suspend fun reloadOwnerIfMatching(ownerUid: String) {
        if (loadedOwnerUid != ownerUid) return
        val rows = dao.getAllByOwner(ownerUid)
        val list = rows.mapNotNull(::toRecord)
        _records.value = list
        _totalStorageBytes.value = list.sumOf { it.fileSizeBytes }
        rebuildCoverIndex(list)
    }

    private fun rebuildCoverIndex(records: List<OfflineTrackRecord>) {
        if (records.isEmpty()) {
            coverFileIndex = emptyMap()
            return
        }
        val next = HashMap<String, File>(records.size)
        for (record in records) {
            val hash = record.coverHash ?: continue
            val file = coverFileForHash(hash)
            if (file.exists() && file.length() > 0L) {
                next[record.id] = file
            }
        }
        coverFileIndex = next
    }

    private suspend fun pruneOrphans() {
        val allEntities = dao.getAllOrderedOldestFirst()
        val validAudioNames = allEntities.map { it.audioFileName }.toSet()
        val validCleanIds = allEntities.map { it.id }.toSet()
        val validCoverNames = allEntities.mapNotNull { it.coverHash?.let { h -> "$h.img" } }.toSet()

        audioDir.listFiles()?.forEach { file ->
            if (file.name !in validAudioNames) runCatching { file.delete() }
        }
        lyricsDir.listFiles()?.forEach { file ->
            val clean = file.name.removeSuffix(".lyc")
            if (clean !in validCleanIds) runCatching { file.delete() }
        }
        coversDir.listFiles()?.forEach { file ->
            if (file.name !in validCoverNames) runCatching { file.delete() }
        }
        tmpDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun toRecord(entity: OfflineTrackEntity): OfflineTrackRecord? {
        return runCatching {
            val track = json.decodeFromString(YMTrack.serializer(), entity.trackJson)
            OfflineTrackRecord(
                id = entity.id,
                ownerUid = entity.ownerUid,
                track = track,
                audioFileName = entity.audioFileName,
                codec = entity.codec,
                bitrateInKbps = entity.bitrateInKbps,
                isLossless = entity.isLossless,
                fileSizeBytes = entity.fileSizeBytes,
                coverHash = entity.coverHash,
                hasSyncedLyrics = entity.hasSyncedLyrics,
                hasPlainLyrics = entity.hasPlainLyrics,
                downloadedAtEpochMs = entity.downloadedAtEpochMs
            )
        }.getOrNull()
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }
}
