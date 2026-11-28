package com.flow.yandexmusic.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectDownloadInfoTest {

    @Test
    fun `selectDownloadInfo respects quality preset, codec preference and fallback`() {
        val flacStream = YMDownloadInfo(
            codec = "flac",
            bitrateInKbps = 1411,
            downloadInfoUrl = "https://example.com/flac",
            lossless = true
        )
        val mp3_320 = YMDownloadInfo(
            codec = "mp3",
            bitrateInKbps = 320,
            downloadInfoUrl = "https://example.com/320"
        )
        val aac_192 = YMDownloadInfo(
            codec = "aac",
            bitrateInKbps = 192,
            downloadInfoUrl = "https://example.com/aac192"
        )
        val mp3_192 = YMDownloadInfo(
            codec = "mp3",
            bitrateInKbps = 192,
            downloadInfoUrl = "https://example.com/mp3192"
        )
        val mp3_128 = YMDownloadInfo(
            codec = "mp3",
            bitrateInKbps = 128,
            downloadInfoUrl = "https://example.com/128"
        )
        val aac_64 = YMDownloadInfo(
            codec = "aac",
            bitrateInKbps = 64,
            downloadInfoUrl = "https://example.com/64"
        )
        val preview320 = YMDownloadInfo(
            codec = "mp3",
            bitrateInKbps = 320,
            preview = true,
            downloadInfoUrl = "https://example.com/preview"
        )

        val allStreams = listOf(aac_64, mp3_128, aac_192, mp3_192, mp3_320, preview320, flacStream)

        val auto = allStreams.selectDownloadInfo(YMAudioQualityPreset.AUTO)
        assertEquals("flac", auto?.codec)
        assertEquals(1411, auto?.bitrateInKbps)

        val lossless = allStreams.selectDownloadInfo(YMAudioQualityPreset.LOSSLESS)
        assertEquals("flac", lossless?.codec)

        val high = allStreams.selectDownloadInfo(YMAudioQualityPreset.HIGH_320)
        assertEquals(320, high?.bitrateInKbps)
        assertFalse(high?.preview == true)

        val mediumMp3 = allStreams.selectDownloadInfo(YMAudioQualityPreset.MEDIUM_192, YMAudioCodecPreference.MP3)
        assertEquals(192, mediumMp3?.bitrateInKbps)
        assertEquals("mp3", mediumMp3?.codec)

        val mediumAac = allStreams.selectDownloadInfo(YMAudioQualityPreset.MEDIUM_192, YMAudioCodecPreference.AAC)
        assertEquals(192, mediumAac?.bitrateInKbps)
        assertEquals("aac", mediumAac?.codec)

        assertEquals(128, allStreams.selectDownloadInfo(YMAudioQualityPreset.STANDARD_128)?.bitrateInKbps)
        assertEquals(64, allStreams.selectDownloadInfo(YMAudioQualityPreset.LOW_64)?.bitrateInKbps)

        val poolWithout320 = listOf(aac_64, mp3_128, mp3_192)
        assertEquals(192, poolWithout320.selectDownloadInfo(YMAudioQualityPreset.HIGH_320)?.bitrateInKbps)
        assertEquals(192, poolWithout320.selectDownloadInfo(YMAudioQualityPreset.LOSSLESS)?.bitrateInKbps)
    }

    @Test
    fun `he-aac preference and direct cdn detection work accurately`() {
        val streams = listOf(
            YMDownloadInfo(codec = "mp3", bitrateInKbps = 192, downloadInfoUrl = "https://example.com/1"),
            YMDownloadInfo(codec = "aac-mp4", bitrateInKbps = 192, downloadInfoUrl = "https://example.com/3"),
            YMDownloadInfo(codec = "he-aac", bitrateInKbps = 64, downloadInfoUrl = "https://example.com/4")
        )
        val selected = streams.selectDownloadInfo(YMAudioQualityPreset.LOW_64, YMAudioCodecPreference.HE_AAC)
        assertNotNull(selected)
        assertEquals("he-aac", selected?.codec)
        assertEquals(64, selected?.bitrateInKbps)

        val storageInfo = YMDownloadInfo(
            codec = "mp3",
            bitrateInKbps = 192,
            downloadInfoUrl = "https://api.music.yandex.net/get-mp3/U2FsdGVkX1?sign=abc",
            direct = false,
            lossless = false
        )
        assertFalse(storageInfo.isLossless)
        assertFalse(storageInfo.isDirectCdnStream)

        val flacDirect = YMDownloadInfo(
            codec = "flac",
            bitrateInKbps = 900,
            downloadInfoUrl = "https://storage.yandex.net/get-file/flac123.flac",
            direct = true,
            lossless = true
        )
        assertTrue(flacDirect.isLossless)
        assertTrue(flacDirect.isDirectCdnStream)
    }
}
