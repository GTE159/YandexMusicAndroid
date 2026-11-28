package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlin.math.min

object OfflineTrackID {
    fun clean(trackId: String): String {
        val colonIdx = trackId.indexOf(':')
        if (colonIdx <= 0) return trackId
        return trackId.substring(0, colonIdx)
    }
}

@Immutable
@Serializable
data class OfflineTrackRecord(
    val id: String,
    val ownerUid: String,
    val track: YMTrack,
    val audioFileName: String,
    val codec: String,
    val bitrateInKbps: Int,
    val isLossless: BoolLike = false,
    val fileSizeBytes: Long,
    val coverHash: String? = null,
    val hasSyncedLyrics: Boolean = false,
    val hasPlainLyrics: Boolean = false,
    val downloadedAtEpochMs: Long = System.currentTimeMillis()
)

typealias BoolLike = Boolean

@Immutable
@Serializable
data class OfflineLyricsEnvelope(
    val lrc: String? = null,
    val plain: String? = null
)

@Immutable
@Serializable
data class OfflineEntitlementSnapshot(
    val userId: String,
    val displayName: String,
    val hasActiveSubscription: Boolean,
    val verifiedAtEpochMs: Long,
    val validUntilEpochMs: Long
) {
    fun isValidAt(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        hasActiveSubscription && nowEpochMs < validUntilEpochMs

    companion object {
        private const val FOURTEEN_DAYS_MS = 14L * 86_400L * 1000L

        fun fromStatus(
            status: YMAccountStatus,
            userId: String,
            verifiedAtEpochMs: Long = System.currentTimeMillis()
        ): OfflineEntitlementSnapshot {
            val capMs = verifiedAtEpochMs + FOURTEEN_DAYS_MS
            val permissionsUntilMs = status.permissions?.until
                ?.let { YMAccountStatus.parseIsoInstant(it)?.toEpochMilli() }
            val resolvedUntilMs = min(permissionsUntilMs ?: capMs, capMs)
            return OfflineEntitlementSnapshot(
                userId = userId,
                displayName = status.displayName,
                hasActiveSubscription = status.hasActiveSubscription,
                verifiedAtEpochMs = verifiedAtEpochMs,
                validUntilEpochMs = resolvedUntilMs
            )
        }
    }
}

@Immutable
sealed interface TrackOfflinePhase {
    data object NotDownloaded : TrackOfflinePhase
    data object Queued : TrackOfflinePhase
    data class Downloading(val progress: Double) : TrackOfflinePhase
    data object Encrypting : TrackOfflinePhase
    data object Downloaded : TrackOfflinePhase
    data class Failed(val reason: String) : TrackOfflinePhase

    val isActive: Boolean
        get() = this is Queued || this is Downloading || this is Encrypting

    val isDownloaded: Boolean
        get() = this is Downloaded
}
