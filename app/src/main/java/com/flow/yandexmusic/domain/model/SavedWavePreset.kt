package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.util.UUID

@Immutable
@Serializable
data class SavedWaveAnchorTrack(
    val id: String,
    val albumId: String? = null,
    val title: String,
    val artistId: String? = null,
    val artistName: String,
    val coverUri: String? = null
) {
    val rotorTrackId: String
        get() = if (!albumId.isNullOrEmpty()) "$id:$albumId" else id

    companion object {
        fun fromTrack(track: YMTrack): SavedWaveAnchorTrack {
            return SavedWaveAnchorTrack(
                id = track.cleanTrackId,
                albumId = track.primaryAlbumId,
                title = track.displayTitle,
                artistId = track.artists.firstOrNull()?.id,
                artistName = track.artistsString,
                coverUri = track.effectiveCoverUri
            )
        }
    }
}

@Serializable
enum class SavedWaveIcon(val rawValue: String) {
    BRIEFCASE("briefcase.fill"),
    HEADPHONES("headphones"),
    MOON("moon.stars.fill"),
    BOLT("bolt.fill"),
    FLAME("flame.fill"),
    LEAF("leaf.fill"),
    CAR("car.fill"),
    GAME_CONTROLLER("gamecontroller.fill"),
    SPARKLES("sparkles"),
    HEART("heart.fill"),
    CUP("cup.and.saucer.fill"),
    WAVEFORM("waveform.path.ecg");

    companion object {
        fun fromRawValue(raw: String?): SavedWaveIcon =
            entries.firstOrNull { it.rawValue == raw } ?: WAVEFORM
    }
}

@Immutable
@Serializable
data class SavedWavePreset(
    val id: String = UUID.randomUUID().toString(),
    val ownerUid: String,
    val name: String,
    val icon: SavedWaveIcon = SavedWaveIcon.WAVEFORM,
    val accentHex: String = "#F2C12E",
    val baseContextSeeds: List<String>,
    val baseContextTitle: String,
    val baseFallbackStationId: String,
    val vibe: YMWaveVibePreset = YMWaveVibePreset.DEFAULT_WAVE,
    val anchorTracks: List<SavedWaveAnchorTrack>,
    val excludedTrackIds: List<String> = emptyList(),
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val updatedAtEpochMs: Long = System.currentTimeMillis()
) {
    val styleSummary: String
        get() {
            val parts = ArrayList<String>()
            if (vibe != YMWaveVibePreset.DEFAULT_WAVE) {
                parts.add(vibe.title)
            } else if (baseContextTitle.isNotEmpty() && baseContextTitle != "Моя волна") {
                parts.add(baseContextTitle)
            }
            val uniqueArtists = ArrayList<String>()
            for (anchor in anchorTracks) {
                val cleanName = anchor.artistName.trim()
                if (cleanName.isNotEmpty() && cleanName != "Unknown Artist" && cleanName !in uniqueArtists) {
                    uniqueArtists.add(cleanName)
                    if (uniqueArtists.size >= 2) break
                }
            }
            if (uniqueArtists.isNotEmpty()) {
                parts.add(uniqueArtists.joinToString(", "))
            }
            return if (parts.isEmpty()) "Персональный снимок волны" else parts.joinToString(" · ")
        }

    val primaryCoverUri: String?
        get() = anchorTracks.firstOrNull { it.coverUri != null }?.coverUri
}

sealed interface YMWaveTrackOutcome {
    data object Started : YMWaveTrackOutcome
    data class Finished(val playedSeconds: Double) : YMWaveTrackOutcome
    data class Skipped(val playedSeconds: Double) : YMWaveTrackOutcome
    data object Liked : YMWaveTrackOutcome
    data object MoreLikeThis : YMWaveTrackOutcome
    data object AddedToWaveAsLiked : YMWaveTrackOutcome
    data object LessLikeThis : YMWaveTrackOutcome
}
