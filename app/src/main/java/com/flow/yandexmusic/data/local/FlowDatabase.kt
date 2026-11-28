package com.flow.yandexmusic.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "offline_tracks",
    indices = [
        Index(value = ["ownerUid"]),
        Index(value = ["downloadedAtEpochMs"])
    ]
)
data class OfflineTrackEntity(
    @PrimaryKey
    val id: String,
    val ownerUid: String,
    val trackJson: String,
    val audioFileName: String,
    val codec: String,
    val bitrateInKbps: Int,
    val isLossless: Boolean,
    val fileSizeBytes: Long,
    val coverHash: String?,
    val hasSyncedLyrics: Boolean,
    val hasPlainLyrics: Boolean,
    val downloadedAtEpochMs: Long
)

@Entity(
    tableName = "saved_wave_presets",
    indices = [
        Index(value = ["ownerUid", "createdAtEpochMs"])
    ]
)
data class SavedWavePresetEntity(
    @PrimaryKey
    val id: String,
    val ownerUid: String,
    val name: String,
    val iconRaw: String,
    val createdAtEpochMs: Long,
    val contextSeedsJson: String,
    val anchorTracksJson: String,
    val vibeIdsJson: String,
    val tuningJson: String
)

@Entity(
    tableName = "liked_tracks",
    primaryKeys = ["ownerUid", "cleanTrackId"],
    indices = [
        Index(value = ["ownerUid", "position"])
    ]
)
data class LikedTrackEntity(
    val ownerUid: String,
    val cleanTrackId: String,
    val position: Int,
    val albumId: String?,
    val timestamp: String?,
    val trackJson: String?
)

@Dao
interface OfflineTrackDao {
    @Query("SELECT * FROM offline_tracks WHERE ownerUid = :ownerUid ORDER BY downloadedAtEpochMs DESC")
    fun observeByOwner(ownerUid: String): Flow<List<OfflineTrackEntity>>

    @Query("SELECT * FROM offline_tracks WHERE ownerUid = :ownerUid ORDER BY downloadedAtEpochMs DESC")
    suspend fun getAllByOwner(ownerUid: String): List<OfflineTrackEntity>

    @Query("SELECT * FROM offline_tracks WHERE ownerUid = :ownerUid AND id = :cleanTrackId LIMIT 1")
    suspend fun getById(ownerUid: String, cleanTrackId: String): OfflineTrackEntity?

    @Query("SELECT * FROM offline_tracks ORDER BY downloadedAtEpochMs ASC")
    suspend fun getAllOrderedOldestFirst(): List<OfflineTrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OfflineTrackEntity)

    @Query("DELETE FROM offline_tracks WHERE ownerUid = :ownerUid AND id = :cleanTrackId")
    suspend fun deleteById(ownerUid: String, cleanTrackId: String)

    @Query("DELETE FROM offline_tracks WHERE ownerUid = :ownerUid")
    suspend fun deleteAllForOwner(ownerUid: String)

    @Query("SELECT COALESCE(SUM(fileSizeBytes), 0) FROM offline_tracks WHERE ownerUid = :ownerUid")
    suspend fun totalAudioBytesForOwner(ownerUid: String): Long

    @Query("SELECT COUNT(*) FROM offline_tracks WHERE coverHash = :coverHash")
    suspend fun countReferencesToCoverHash(coverHash: String): Int
}

@Dao
interface SavedWavePresetDao {
    @Query("SELECT * FROM saved_wave_presets WHERE ownerUid = :ownerUid ORDER BY createdAtEpochMs DESC")
    fun observeByOwner(ownerUid: String): Flow<List<SavedWavePresetEntity>>

    @Query("SELECT * FROM saved_wave_presets WHERE ownerUid = :ownerUid ORDER BY createdAtEpochMs DESC")
    suspend fun getAllByOwner(ownerUid: String): List<SavedWavePresetEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SavedWavePresetEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<SavedWavePresetEntity>)

    @Query("DELETE FROM saved_wave_presets WHERE ownerUid = :ownerUid AND id = :presetId")
    suspend fun deleteById(ownerUid: String, presetId: String)

    @Query("DELETE FROM saved_wave_presets WHERE ownerUid = :ownerUid")
    suspend fun deleteAllForOwner(ownerUid: String)
}

@Dao
interface LikedTrackDao {
    @Query("SELECT * FROM liked_tracks WHERE ownerUid = :ownerUid ORDER BY position ASC")
    suspend fun getAllByOwner(ownerUid: String): List<LikedTrackEntity>

    @Query("SELECT cleanTrackId FROM liked_tracks WHERE ownerUid = :ownerUid ORDER BY position ASC")
    suspend fun getLikedIdsByOwner(ownerUid: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<LikedTrackEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: LikedTrackEntity)

    @Query("UPDATE liked_tracks SET trackJson = :trackJson WHERE ownerUid = :ownerUid AND cleanTrackId = :cleanTrackId")
    suspend fun updateHydratedTrack(ownerUid: String, cleanTrackId: String, trackJson: String)

    @Query("DELETE FROM liked_tracks WHERE ownerUid = :ownerUid AND cleanTrackId = :cleanTrackId")
    suspend fun deleteOne(ownerUid: String, cleanTrackId: String)

    @Query("DELETE FROM liked_tracks WHERE ownerUid = :ownerUid")
    suspend fun deleteAllForOwner(ownerUid: String)
}

@Database(
    entities = [
        OfflineTrackEntity::class,
        SavedWavePresetEntity::class,
        LikedTrackEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class FlowDatabase : RoomDatabase() {
    abstract fun offlineTrackDao(): OfflineTrackDao
    abstract fun savedWavePresetDao(): SavedWavePresetDao
    abstract fun likedTrackDao(): LikedTrackDao
}
