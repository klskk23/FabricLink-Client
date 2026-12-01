package com.fancywan.fabriclink.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test fun formats() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("1.50 KB", formatBytes(1536))
        assertEquals("12.0 MB", formatBytes(12L * 1024 * 1024))
        assertEquals("120 KB/s", formatRate(120L * 1024))
        assertEquals("05:07", formatDuration(307))
        assertEquals("1:05:07", formatDuration(3907))
        assertEquals(1024L, niceMax(10))
        assertEquals(2000L, niceMax(1500))
        assertEquals(50_000L, niceMax(43_210))
        assertEquals("up", rejectedDirective("profile contains a forbidden directive: line 3: up (runs a program)"))
    }
}
