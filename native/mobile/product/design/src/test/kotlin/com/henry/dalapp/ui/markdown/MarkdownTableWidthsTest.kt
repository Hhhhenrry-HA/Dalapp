package com.henry.dalapp.ui.markdown

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableWidthsTest {
    @Test fun shortColumnStaysCompactWhileProseColumnsShareTheViewport() {
        val widths = markdownTableColumnWidths(intArrayOf(230, 42, 400), viewport = 320, readable = 84)
        assertEquals(42, widths[1])
        assertTrue(widths[0] >= 84 && widths[2] >= 84)
        assertEquals(320, widths.sum())
    }

    @Test fun tableWiderThanViewportKeepsReadableColumnsForScrolling() {
        val widths = markdownTableColumnWidths(intArrayOf(36, 195, 52, 430), viewport = 180, readable = 84)
        assertArrayEquals(intArrayOf(36, 84, 52, 84), widths)
        assertTrue(widths.sum() > 180)
    }

    @Test fun ignoresUnusedSpaceWhenAllColumnsAlreadyFit() {
        val preferred = intArrayOf(62, 37, 104)
        assertArrayEquals(preferred, markdownTableColumnWidths(preferred, viewport = 320, readable = 84))
    }
}
