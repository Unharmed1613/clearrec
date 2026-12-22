package eu.clearrec.app.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test
    fun durations() {
        assertEquals("0:00", formatDuration(999))
        assertEquals("0:05", formatDuration(5_000))
        assertEquals("12:34", formatDuration(754_999))
        assertEquals("1:02:03", formatDuration(3_723_000))
        assertEquals("12:00:00", formatDuration(43_200_000))
    }

    @Test
    fun barsShowTheHighestPeakRelativeToTheLoudest() {
        val peaks = floatArrayOf(0.1f, 0.5f, 0f, 0.25f)
        assertArrayEquals(floatArrayOf(1f, 0.5f), bars(peaks, 2), 0.001f)
    }

    @Test
    fun moreBarsThanPeaksLeaveNoGaps() {
        assertArrayEquals(floatArrayOf(1f, 1f, 0.5f, 0.5f), bars(floatArrayOf(0.8f, 0.4f), 4), 0.001f)
    }

    @Test
    fun silenceStaysFlat() {
        assertArrayEquals(floatArrayOf(0.01f, 0f), bars(floatArrayOf(0.001f, 0f), 2), 0.001f)
    }
}
