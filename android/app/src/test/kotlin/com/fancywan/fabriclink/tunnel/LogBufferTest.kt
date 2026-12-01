package com.fancywan.fabriclink.tunnel

import org.junit.Assert.assertEquals
import org.junit.Test

class LogBufferTest {
    @Test fun boundedAndNumbered() {
        val b = LogBuffer(3) { 7 }
        val sunk = mutableListOf<String>()
        b.sink = { sunk += it.line }
        repeat(5) { b.add("l${it + 1}") }
        assertEquals(5L, b.lastSeq.value)
        assertEquals(listOf(3L, 4L, 5L), b.tail(10).map { it.seq })
        assertEquals(listOf("l4", "l5"), b.after(3).map { it.line })
        assertEquals(listOf("l3"), b.after(0, limit = 1).map { it.line })
        assertEquals(7L, b.tail(1)[0].time)
        assertEquals(5, sunk.size)
    }
}
