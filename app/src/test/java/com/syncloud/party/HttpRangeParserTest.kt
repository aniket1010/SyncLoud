package com.syncloud.party

import com.syncloud.party.net.HttpRangeParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpRangeParserTest {

    @Test
    fun parsesStandardRangesCorrectly() {
        val full = HttpRangeParser.parse(null, 1000)!!
        assertFalse(full.isPartial)
        assertEquals(0L, full.start)
        assertEquals(999L, full.end)

        val bounded = HttpRangeParser.parse("bytes=100-199", 1000)!!
        assertTrue(bounded.isPartial)
        assertEquals(100L, bounded.contentLength)

        val open = HttpRangeParser.parse("bytes=500-", 1000)!!
        assertEquals(500L, open.start)
        assertEquals(999L, open.end)

        val suffix = HttpRangeParser.parse("bytes=-250", 1000)!!
        assertEquals(750L, suffix.start)
        assertEquals(999L, suffix.end)

        val clamped = HttpRangeParser.parse("bytes=900-5000", 1000)!!
        assertEquals(999L, clamped.end)
    }

    @Test
    fun rejectsUnsatisfiableRanges() {
        assertNull(HttpRangeParser.parse("bytes=1000-1200", 1000))
        assertNull(HttpRangeParser.parse("bytes=500-200", 1000))
        assertNull(HttpRangeParser.parse("bytes=-0", 1000))
        assertNotNull(HttpRangeParser.parse("bytes=0-0", 1))
    }
}
