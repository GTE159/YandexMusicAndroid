package com.flow.yandexmusic.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class YMSyncedLyricsTest {

    @Test
    fun `parses BOM, offset, inline tags, collapsing dots, and strips trailing dots`() {
        val rawLrc = """
            ${'\uFEFF'}[ti:Sample Song]
            [ar:Artist]
            [offset:500]
            [00:05.00]
            [00:06.00]
            [00:10.00]First <00:11.00>line[00:12.00]
            [00:15.00]Second line with trailing tag[00:16.00]
            [00:20.00]
            [00:25.00]
        """.trimIndent()

        val lyrics = YMSyncedLyrics.parse(rawLrc)
        assertFalse(lyrics.isEmpty)
        assertEquals(3, lyrics.lines.size)

        assertEquals("•••", lyrics.lines[0].text)
        assertEquals(4.5, lyrics.lines[0].time, 0.001)

        assertEquals("First line", lyrics.lines[1].text)
        assertEquals(9.5, lyrics.lines[1].time, 0.001)

        assertEquals("Second line with trailing tag", lyrics.lines[2].text)
        assertEquals(14.5, lyrics.lines[2].time, 0.001)

        assertNull(lyrics.activeLineIndex(Double.NaN))
        assertNull(lyrics.activeLineIndex(Double.POSITIVE_INFINITY))
        assertNull(lyrics.activeLineIndex(Double.NEGATIVE_INFINITY))
        assertNull(lyrics.activeLineIndex(2.0))
        assertEquals(0, lyrics.activeLineIndex(4.5))
        assertEquals(1, lyrics.activeLineIndex(10.0))
        assertEquals(2, lyrics.activeLineIndex(99.0))
    }

    @Test
    fun `parses multi-timestamp lines and sorts chronologically`() {
        val lrc = """
            [00:24.500][00:12.30] Refrain line
            [00:02.00] Verse one
        """.trimIndent()

        val lyrics = YMSyncedLyrics.parse(lrc)
        assertEquals(3, lyrics.lines.size)
        assertEquals(2.0, lyrics.lines[0].time, 0.001)
        assertEquals("Verse one", lyrics.lines[0].text)
        assertEquals(12.30, lyrics.lines[1].time, 0.001)
        assertEquals("Refrain line", lyrics.lines[1].text)
        assertEquals(24.50, lyrics.lines[2].time, 0.001)
        assertEquals("Refrain line", lyrics.lines[2].text)
    }
}
