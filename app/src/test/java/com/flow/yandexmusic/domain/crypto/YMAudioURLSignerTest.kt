package com.flow.yandexmusic.domain.crypto

import com.flow.yandexmusic.domain.model.YMAudioQualityPreset
import com.flow.yandexmusic.domain.model.YMStreamData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class YMAudioURLSignerTest {

    @Test
    fun `md5 stream signature matches reference vector`() {
        val host = "storage.music.yandex.net"
        val path = "/track-data/file.mp3"
        val ts = "1700000000"
        val s = "9f27c3da374"

        val expectedSign = "16b8913dbd0482b8ee3782a5be41c832"
        val computedSign = YMAudioURLSigner.computeSign(path = path, s = s)
        assertEquals(expectedSign, computedSign)

        val expectedUrl =
            "https://storage.music.yandex.net/get-mp3/16b8913dbd0482b8ee3782a5be41c832/1700000000/track-data/file.mp3"
        val actualUrl = YMAudioURLSigner.signStream(host = host, path = path, ts = ts, s = s)
        assertEquals(expectedUrl, actualUrl)
    }

    @Test
    fun `signStream works with YMStreamData`() {
        val streamData = YMStreamData(
            host = "storage.mds.yandex.net",
            path = "/get-mp3/audio123.mp3",
            ts = "1699999999",
            s = "salt_value_123"
        )
        val url = YMAudioURLSigner.signStream(streamData)
        assertNotNull(url)
        assertTrue(url!!.startsWith("https://storage.mds.yandex.net/get-mp3/"))
        assertTrue(url.endsWith("/1699999999/get-mp3/audio123.mp3"))
    }

    @Test
    fun `computeFileInfoSign uses desktop key, strips albumId and omits padding`() {
        val ts = "1700000000"
        val trackId = "987654"
        val compoundTrackId = "987654:321"

        val desktopSign1 = YMAudioURLSigner.computeFileInfoSign(
            ts = ts,
            trackId = trackId,
            quality = "lossless"
        )
        val desktopSign2 = YMAudioURLSigner.computeFileInfoSign(
            ts = ts,
            trackId = compoundTrackId,
            quality = "lossless"
        )
        assertEquals(desktopSign1, desktopSign2)
        assertEquals(43, desktopSign1.length)
        assertFalse(desktopSign1.contains("="))

        val androidSign = YMAudioURLSigner.computeFileInfoSign(
            ts = ts,
            trackId = trackId,
            quality = "lossless",
            secretKey = YMAudioURLSigner.FILE_INFO_SECRET_KEY
        )
        assertNotEquals(desktopSign1, androidSign)
        assertEquals(43, androidSign.length)

        val mp3Sign = YMAudioURLSigner.computeFileInfoSign(
            ts = ts,
            trackId = trackId,
            quality = "hq",
            codecs = "mp3"
        )
        assertEquals(43, mp3Sign.length)
        assertFalse(mp3Sign.contains("="))

        assertEquals("lossless", YMAudioQualityPreset.LOSSLESS.fileInfoQualityParam)
        assertEquals("lossless", YMAudioQualityPreset.AUTO.fileInfoQualityParam)
        assertEquals("hq", YMAudioQualityPreset.HIGH_320.fileInfoQualityParam)
        assertEquals("nq", YMAudioQualityPreset.MEDIUM_192.fileInfoQualityParam)
        assertEquals("nq", YMAudioQualityPreset.STANDARD_128.fileInfoQualityParam)
        assertEquals("lq", YMAudioQualityPreset.LOW_64.fileInfoQualityParam)
    }

    @Test
    fun `computeLyricsSign normalizes composite id and returns valid standard Base64`() {
        val s1 = YMAudioURLSigner.computeLyricsSign(trackId = "987654", timestamp = 1700000000L)
        val s2 = YMAudioURLSigner.computeLyricsSign(trackId = "987654:321", timestamp = 1700000000L)
        assertEquals(s1, s2)
        assertTrue(s1.isNotEmpty())
        val decoded = Base64.getDecoder().decode(s1)
        assertEquals(32, decoded.size)
    }
}
