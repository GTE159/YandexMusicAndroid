package com.flow.yandexmusic.data.rotor

import com.flow.yandexmusic.domain.model.YMArtist
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveTrackOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveSessionTasteTrackerTest {

    private fun track(id: String, artistId: String, artistName: String): YMTrack =
        YMTrack(
            id = id,
            title = "Track $id",
            artists = listOf(YMArtist(id = artistId, name = artistName))
        )

    @Test
    fun scoringClampingAndExclusions_followExactThresholds() {
        val tracker = WaveSessionTasteTracker()
        val t1 = track("101", "a1", "Artist One")
        val t2 = track("102", "a2", "Artist Two")
        val t3 = track("103", "a3", "Artist Three")

        // Repeated likes saturate cleanly at +12.0
        repeat(6) {
            tracker.recordOutcome(t1, YMWaveTrackOutcome.Liked)
        }
        assertEquals(12.0, tracker.scoreForTrack("101"), 1e-6)
        assertFalse(tracker.isExcluded("101"))

        // Quick skip (<15s) gives -2.5 and excludes
        tracker.recordOutcome(t2, YMWaveTrackOutcome.Skipped(8.0))
        assertEquals(-2.5, tracker.scoreForTrack("102"), 1e-6)
        assertTrue(tracker.isExcluded("102"))

        // Subsequent like removes from exclusion
        tracker.recordOutcome(t2, YMWaveTrackOutcome.Liked)
        assertEquals(0.5, tracker.scoreForTrack("102"), 1e-6)
        assertFalse(tracker.isExcluded("102"))

        // Long skip (>=45s) has zero penalty and does not exclude
        tracker.recordOutcome(t3, YMWaveTrackOutcome.Skipped(60.0))
        assertEquals(0.0, tracker.scoreForTrack("103"), 1e-6)
        assertFalse(tracker.isExcluded("103"))

        // LessLikeThis floors at -12.0 and excludes
        repeat(4) {
            tracker.recordOutcome(t3, YMWaveTrackOutcome.LessLikeThis)
        }
        assertEquals(-12.0, tracker.scoreForTrack("103"), 1e-6)
        assertTrue(tracker.isExcluded("103"))
    }

    @Test
    fun excludedList_enforcesFifoCapOf30() {
        val tracker = WaveSessionTasteTracker()
        for (i in 1..40) {
            tracker.recordOutcome(track("$i", "a$i", "Artist $i"), YMWaveTrackOutcome.LessLikeThis)
        }
        val excluded = tracker.excludedTrackIds()
        assertEquals(30, excluded.size)
        assertFalse(excluded.contains("1"))
        assertFalse(excluded.contains("10"))
        assertTrue(excluded.contains("11"))
        assertTrue(excluded.contains("40"))
    }

    @Test
    fun selectTopAnchors_usesThreePassArtistDiversification() {
        val tracker = WaveSessionTasteTracker()
        // Artist A dominates raw scores with 3 tracks
        val a1 = track("1", "artA", "Artist A")
        val a2 = track("2", "artA", "Artist A")
        val a3 = track("3", "artA", "Artist A")
        val b1 = track("4", "artB", "Artist B")
        val c1 = track("5", "artC", "Artist C")
        val d1 = track("6", "artD", "Artist D")

        repeat(3) { tracker.recordOutcome(a1, YMWaveTrackOutcome.MoreLikeThis) } // +12
        repeat(2) { tracker.recordOutcome(a2, YMWaveTrackOutcome.MoreLikeThis) } // +8
        repeat(2) { tracker.recordOutcome(a3, YMWaveTrackOutcome.MoreLikeThis) } // +8
        tracker.recordOutcome(b1, YMWaveTrackOutcome.Liked) // +3
        tracker.recordOutcome(c1, YMWaveTrackOutcome.Liked) // +3
        tracker.recordOutcome(d1, YMWaveTrackOutcome.Finished(120.0)) // +1.5

        val anchors = tracker.selectTopAnchors(limit = 5)
        assertEquals(5, anchors.size)
        val countArtistA = anchors.count { it.artistId == "artA" }
        // Pass 1 picks 1 per artist (a1, b1, c1, d1), Pass 2 adds at most 1 more from artA -> max 2 for artA!
        assertEquals(2, countArtistA)
        assertTrue(anchors.any { it.id == "4" })
        assertTrue(anchors.any { it.id == "5" })
        assertTrue(anchors.any { it.id == "6" })
    }

    @Test
    fun evaluateDriftSuggestion_triggersAfterPositiveEventsAndRespectsDismissal() {
        val tracker = WaveSessionTasteTracker()
        tracker.recordOutcome(track("1", "a1", "Art 1"), YMWaveTrackOutcome.Liked)
        tracker.recordOutcome(track("2", "a2", "Art 2"), YMWaveTrackOutcome.Liked)
        assertNull(tracker.evaluateDriftSuggestion(isSavedWavePresetActive = false))

        tracker.recordOutcome(track("3", "a3", "Art 3"), YMWaveTrackOutcome.MoreLikeThis)
        val suggestion = tracker.evaluateDriftSuggestion(isSavedWavePresetActive = false)
        assertNotNull(suggestion)
        assertEquals(3, suggestion?.positiveCount)

        tracker.dismissDriftSuggestion()
        assertNull(tracker.evaluateDriftSuggestion(isSavedWavePresetActive = false))
    }
}
