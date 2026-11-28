package com.flow.yandexmusic.data.rotor

import androidx.compose.runtime.Immutable
import com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveTrackOutcome

@Immutable
data class WaveDriftSuggestion(
    val title: String,
    val subtitle: String,
    val positiveCount: Int,
    val anchorTracks: List<SavedWaveAnchorTrack>
)

/**
 * Tracks real-time user taste interactions within an active wave session:
 * - Affinity scoring strictly clamped to [-12.0, +12.0]
 * - FIFO max 30 excluded track IDs (removed if subsequently liked)
 * - 3-pass max-2-per-artist top-5 diversified anchor selection
 * - Non-intrusive taste drift detection banner suggestion
 */
class WaveSessionTasteTracker {

    private data class ScoredTrackEntry(
        val anchor: SavedWaveAnchorTrack,
        var score: Double,
        var sequenceOrder: Long,
        var positiveTouchCount: Int
    )

    private val entries = LinkedHashMap<String, ScoredTrackEntry>()
    private val excludedOrder = ArrayList<String>()
    private val excludedSet = HashSet<String>()
    private var initialAnchorArtistKeys: Set<String> = emptySet()
    private var orderCounter: Long = 0L
    private var totalPositiveEvents: Int = 0
    private var totalNegativeEvents: Int = 0
    private var lastShownDriftScoreSignature: Int = -1
    private var driftDismissedAtEventCount: Int? = null

    fun reset(seedExcludedIds: List<String> = emptyList(), initialAnchors: List<SavedWaveAnchorTrack> = emptyList()) {
        entries.clear()
        excludedOrder.clear()
        excludedSet.clear()
        orderCounter = 0L
        totalPositiveEvents = 0
        totalNegativeEvents = 0
        lastShownDriftScoreSignature = -1
        driftDismissedAtEventCount = null
        initialAnchorArtistKeys = initialAnchors.mapNotNull(::artistGroupKey).toSet()
        for (raw in seedExcludedIds) {
            val clean = raw.substringBefore(':')
            if (clean.isNotEmpty()) {
                addExcluded(clean)
            }
        }
        for (anchor in initialAnchors) {
            val clean = anchor.id.substringBefore(':')
            if (clean.isNotEmpty() && !entries.containsKey(clean)) {
                entries[clean] = ScoredTrackEntry(
                    anchor = anchor,
                    score = 1.5,
                    sequenceOrder = ++orderCounter,
                    positiveTouchCount = 1
                )
            }
        }
    }

    fun recordOutcome(track: YMTrack, outcome: YMWaveTrackOutcome) {
        if (track.isPlaceholder || track.isSpacer) return
        val cleanId = track.cleanTrackId
        if (cleanId.isEmpty()) return

        val delta: Double = when (outcome) {
            YMWaveTrackOutcome.Started -> 0.0
            is YMWaveTrackOutcome.Finished -> if (outcome.playedSeconds >= 20.0) 1.5 else 0.5
            is YMWaveTrackOutcome.Skipped -> when {
                outcome.playedSeconds < 15.0 -> -2.5
                outcome.playedSeconds < 45.0 -> -1.0
                else -> 0.0
            }
            YMWaveTrackOutcome.Liked -> 3.0
            YMWaveTrackOutcome.MoreLikeThis -> 4.0
            YMWaveTrackOutcome.AddedToWaveAsLiked -> 4.0
            YMWaveTrackOutcome.LessLikeThis -> -5.0
        }

        val isPositive = delta > 0.0
        if (isPositive) {
            totalPositiveEvents++
            removeExcluded(cleanId)
        } else if (delta < 0.0) {
            totalNegativeEvents++
            val shouldExclude = outcome is YMWaveTrackOutcome.LessLikeThis ||
                (outcome is YMWaveTrackOutcome.Skipped && outcome.playedSeconds < 15.0)
            if (shouldExclude) {
                addExcluded(cleanId)
            }
        }

        if (delta == 0.0) return

        val existing = entries[cleanId]
        if (existing != null) {
            existing.score = (existing.score + delta).coerceIn(MIN_SCORE, MAX_SCORE)
            existing.sequenceOrder = ++orderCounter
            if (isPositive) existing.positiveTouchCount++
        } else {
            entries[cleanId] = ScoredTrackEntry(
                anchor = SavedWaveAnchorTrack.fromTrack(track),
                score = delta.coerceIn(MIN_SCORE, MAX_SCORE),
                sequenceOrder = ++orderCounter,
                positiveTouchCount = if (isPositive) 1 else 0
            )
        }
    }

    fun scoreForTrack(cleanTrackId: String): Double = entries[cleanTrackId]?.score ?: 0.0

    fun isExcluded(trackId: String): Boolean {
        val clean = trackId.substringBefore(':')
        return excludedSet.contains(clean)
    }

    fun excludedTrackIds(): List<String> = excludedOrder.toList()

    /**
     * 3-pass top-5 diversified anchor selection:
     * - Strictly positive score > 0
     * - Pass 1: At most 1 track per primary artist (highest score, tie-break newest)
     * - Pass 2: Allow up to 2 tracks per artist until 5 selected
     * - Pass 3: Fallback any remaining positive items up to 5 if needed
     */
    fun selectTopAnchors(limit: Int = 5): List<SavedWaveAnchorTrack> {
        val positive = entries.values
            .filter { it.score > 0.0 }
            .sortedWith(
                compareByDescending<ScoredTrackEntry> { it.score }
                    .thenByDescending { it.sequenceOrder }
            )
        if (positive.isEmpty()) return emptyList()

        val selected = ArrayList<SavedWaveAnchorTrack>(limit)
        val selectedIds = HashSet<String>()
        val artistCounts = HashMap<String, Int>()

        // Pass 1: strictly 1 track per artist
        for (entry in positive) {
            if (selected.size >= limit) break
            val key = artistGroupKey(entry.anchor)
            if (key != null && (artistCounts[key] ?: 0) >= 1) continue
            selected.add(entry.anchor)
            selectedIds.add(entry.anchor.id)
            if (key != null) artistCounts[key] = (artistCounts[key] ?: 0) + 1
        }

        // Pass 2: up to 2 tracks per artist
        for (entry in positive) {
            if (selected.size >= limit) break
            if (selectedIds.contains(entry.anchor.id)) continue
            val key = artistGroupKey(entry.anchor)
            if (key != null && (artistCounts[key] ?: 0) >= 2) continue
            selected.add(entry.anchor)
            selectedIds.add(entry.anchor.id)
            if (key != null) artistCounts[key] = (artistCounts[key] ?: 0) + 1
        }

        // Pass 3: fill remaining slots with any unused positive tracks
        for (entry in positive) {
            if (selected.size >= limit) break
            if (selectedIds.add(entry.anchor.id)) {
                selected.add(entry.anchor)
            }
        }

        return selected
    }

    fun evaluateDriftSuggestion(isSavedWavePresetActive: Boolean): WaveDriftSuggestion? {
        if (totalPositiveEvents < 3) return null
        val anchors = selectTopAnchors(limit = 5)
        if (anchors.size < 2) return null

        val currentArtistKeys = anchors.mapNotNull(::artistGroupKey).toSet()
        val hasSignificantShift = if (isSavedWavePresetActive && initialAnchorArtistKeys.isNotEmpty()) {
            val novelCount = currentArtistKeys.count { it !in initialAnchorArtistKeys }
            novelCount >= 2 && totalPositiveEvents >= 4
        } else {
            totalPositiveEvents >= 3 || (totalPositiveEvents >= 2 && totalNegativeEvents >= 2)
        }

        if (!hasSignificantShift) return null

        val dismissedAt = driftDismissedAtEventCount
        if (dismissedAt != null && totalPositiveEvents - dismissedAt < 4) {
            return null
        }

        val artistsSummary = anchors
            .map { it.artistName }
            .filter { it.isNotBlank() && it != "Unknown Artist" }
            .distinct()
            .take(3)
            .joinToString(", ")

        return WaveDriftSuggestion(
            title = if (isSavedWavePresetActive) "Волна обрела новый оттенок" else "Сложился яркий вкус волны",
            subtitle = if (artistsSummary.isNotEmpty()) {
                "По следам $artistsSummary — можно сохранить как отдельную волну"
            } else {
                "Можно сохранить текущее настроение в коллекцию"
            },
            positiveCount = totalPositiveEvents,
            anchorTracks = anchors
        )
    }

    fun dismissDriftSuggestion() {
        driftDismissedAtEventCount = totalPositiveEvents
    }

    private fun addExcluded(cleanId: String) {
        if (excludedSet.contains(cleanId)) {
            excludedOrder.remove(cleanId)
            excludedOrder.add(cleanId)
            return
        }
        excludedOrder.add(cleanId)
        excludedSet.add(cleanId)
        while (excludedOrder.size > MAX_EXCLUDED_TRACKS) {
            val oldest = excludedOrder.removeAt(0)
            excludedSet.remove(oldest)
        }
    }

    private fun removeExcluded(cleanId: String) {
        if (excludedSet.remove(cleanId)) {
            excludedOrder.remove(cleanId)
        }
    }

    private fun artistGroupKey(anchor: SavedWaveAnchorTrack): String? {
        val artistId = anchor.artistId?.trim()?.takeIf { it.isNotEmpty() }
        if (artistId != null) return "id:$artistId"
        val artistName = anchor.artistName.trim().lowercase()
        if (artistName.isEmpty() || artistName == "unknown artist") return null
        return "name:$artistName"
    }

    companion object {
        const val MIN_SCORE = -12.0
        const val MAX_SCORE = 12.0
        const val MAX_EXCLUDED_TRACKS = 30
    }
}
