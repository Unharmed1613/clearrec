package eu.clearrec.app.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTest {
    private val samples = shortArrayOf(0, 16384, -8192, 4096, 100, -200, -32768, 32767)

    @Test
    fun frameMath() {
        val format = AudioFormat()
        assertEquals(2, format.bytesPerFrame)
        assertEquals(88_200, format.bytesPerSecond)
        assertEquals(1000L, format.bytesToMs(88_200))
        assertEquals(132_300L, format.msToBytes(1_500))
        assertEquals(88L, format.msToBytes(1))
    }

    @Test
    fun levelIsThePeak() {
        assertEquals(1f, level(shortArrayOf(0, 16384, -32768), 3), 0f)
        assertEquals(0.5f, level(shortArrayOf(0, 16384, -32768), 2), 0f)
        assertEquals(0f, level(shortArrayOf(), 0), 0f)
    }

    @Test
    fun peaksTakeTheMaximumPerBucket() {
        assertArrayEquals(
            floatArrayOf(0.5f, 0.25f, 200 / 32768f, 1f),
            peaks(samples, 8, 4),
            0f,
        )
    }

    @Test
    fun peaksInPiecesEqualPeaksAtOnce() {
        val all = ShortArray(1000) { (it * 37 % 30011 - 15000).toShort() }
        val accumulator = PeakAccumulator(1000, 7)
        accumulator.add(all.copyOfRange(0, 333), 333)
        accumulator.add(all.copyOfRange(333, 334), 1)
        // A read buffer is usually larger than what was read into it.
        accumulator.add(all.copyOfRange(334, 1000).copyOf(900), 666)
        assertArrayEquals(peaks(all, 1000, 7), accumulator.result(), 0f)
    }

    @Test
    fun fewerFramesThanAnnouncedLeaveTheRestSilent() {
        val accumulator = PeakAccumulator(8, 4)
        accumulator.add(samples, 4)
        assertArrayEquals(floatArrayOf(0.5f, 0.25f, 0f, 0f), accumulator.result(), 0f)
    }

    @Test
    fun moreFramesThanAnnouncedGoIntoTheLastBucket() {
        val accumulator = PeakAccumulator(4, 2)
        accumulator.add(samples, 8)
        assertArrayEquals(floatArrayOf(0.5f, 1f), accumulator.result(), 0f)
    }

    @Test
    fun fewerFramesThanBucketsLeaveNoGaps() {
        assertArrayEquals(
            floatArrayOf(0f, 0f, 0.5f, 0.5f),
            peaks(samples, 2, 4),
            0f,
        )
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), peaks(samples, 0, 3), 0f)
        val unannounced = PeakAccumulator(0, 3)
        unannounced.add(samples, 2)
        assertEquals(3, unannounced.result().size)
    }
}
