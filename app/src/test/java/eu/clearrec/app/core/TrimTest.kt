package eu.clearrec.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrimTest {
    private val tenSeconds = WavInfo(AudioFormat(), 44, 882_000)

    @Test
    fun cutsAtByteOffsets() {
        assertEquals(
            44L + 176_400 until 44L + 441_000,
            trimByteRange(tenSeconds, TrimRange(2000, 5000)),
        )
    }

    @Test
    fun emptyRangeIsNull() {
        assertNull(trimByteRange(tenSeconds, TrimRange(5000, 5000)))
        assertNull(trimByteRange(tenSeconds, TrimRange(6000, 5000)))
        assertNull(trimByteRange(tenSeconds, TrimRange(20_000, 30_000)))
        assertNull(trimByteRange(tenSeconds.copy(dataBytes = 0), TrimRange(0, 1000)))
    }

    @Test
    fun clampsToTheData() {
        assertEquals(44L until 44L + 882_000, trimByteRange(tenSeconds, TrimRange(0, 99_999)))
        assertEquals(
            44L until 44L + 882_000,
            trimByteRange(tenSeconds, TrimRange(-5, Long.MAX_VALUE)),
        )
    }

    @Test
    fun endAtTheDurationKeepsTheLastPartialMillisecond() {
        val info = WavInfo(AudioFormat(), 80, 882_010)
        assertEquals(80L until 80L + 882_010, trimByteRange(info, TrimRange(0, 10_000)))
    }

    @Test
    fun alignsToWholeFrames() {
        val stereo = WavInfo(AudioFormat(44_100, 2, 16), 100, 4003)
        assertEquals(100L + 176 until 100L + 4000, trimByteRange(stereo, TrimRange(1, 1000)))
    }

    @Test
    fun theHandlesStopBeforeTheyMeet() {
        val range = TrimRange(2000, 5000)
        assertEquals(TrimRange(4500, 5000), range.withStart(9000))
        assertEquals(TrimRange(0, 5000), range.withStart(-1))
        assertEquals(TrimRange(2000, 2500), range.withEnd(100, 10_000))
        assertEquals(TrimRange(2000, 10_000), range.withEnd(99_000, 10_000))
    }

    @Test
    fun atTheVeryEdgesHalfASecondIsLeft() {
        assertEquals(TrimRange(1, 501), TrimRange(0, 501).withStart(300))
        assertEquals(TrimRange(0, 500), TrimRange(0, 501).withEnd(0, 501))
    }

    @Test
    fun whatIsNotLongerThanTheShortestSelectionIsNotTrimmed() {
        assertEquals(false, canTrim(0))
        assertEquals(false, canTrim(500))
        assertEquals(true, canTrim(501))
    }
}
