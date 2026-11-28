package com.flow.yandexmusic.data.rotor

import com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack
import com.flow.yandexmusic.domain.model.SavedWavePreset
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedWaveContextTest {

    @Test
    fun forSavedWave_prioritizesAnchorTracksAndNonTrackModifiersUpTo5() {
        val preset = SavedWavePreset(
            ownerUid = "12345",
            name = "Ночной дрифт",
            baseContextSeeds = listOf("user:onyourwave", "genre:electronics", "track:999"),
            baseContextTitle = "Электроника",
            baseFallbackStationId = "genre:electronics",
            vibe = YMWaveVibePreset.ENERGETIC,
            anchorTracks = listOf(
                SavedWaveAnchorTrack("10", "100", "T1", "a1", "Daft Punk"),
                SavedWaveAnchorTrack("20", "200", "T2", "a2", "Kavinsky"),
                SavedWaveAnchorTrack("30:300", null, "T3", "a3", "Gesaffelstein"),
                SavedWaveAnchorTrack("40", null, "T4", "a4", "Justice")
            )
        )

        val ctx = YMWaveContext.forSavedWave(preset)
        assertEquals("Ночной дрифт", ctx.title)
        assertEquals(5, ctx.seeds.size)
        assertEquals(listOf("track:10", "track:20", "track:30", "track:40", "genre:electronics"), ctx.seeds)
        assertFalse(ctx.seeds.contains("user:onyourwave"))
        assertEquals("track:10", ctx.fallbackStationId)
        assertTrue(preset.styleSummary.contains("Энергичное"))
        assertTrue(preset.styleSummary.contains("Daft Punk"))
    }

    @Test
    fun forSavedWave_withNoAnchorsFallsBackToBaseSeedsOrMyWave() {
        val emptyPreset = SavedWavePreset(
            ownerUid = "1",
            name = "Чистая волна",
            baseContextSeeds = emptyList(),
            baseContextTitle = "Моя волна",
            baseFallbackStationId = "user:onyourwave",
            anchorTracks = emptyList()
        )
        val ctx = YMWaveContext.forSavedWave(emptyPreset)
        assertEquals(listOf("user:onyourwave"), ctx.seeds)
        assertEquals("user:onyourwave", ctx.fallbackStationId)
        assertEquals("Персональный снимок волны", emptyPreset.styleSummary)
    }
}
