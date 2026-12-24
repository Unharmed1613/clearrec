package eu.clearrec.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceDetectorTest {
    private val detector = SilenceDetector()

    /** Which of the next 100 pieces of 100 ms, counted from 1, is the first to report silence. */
    private fun firstSilent(level: Float = 0f) = (1..100).firstOrNull { detector.add(level, 100) }

    @Test
    fun reportsSilenceAfterTenSeconds() {
        assertEquals(100, firstSilent())
        assertTrue(detector.add(0f, 100))
    }

    @Test
    fun justBelowTheLevelIsSilence() {
        assertEquals(100, firstSilent(0.00099f))
    }

    @Test
    fun aSoundEndsItAtOnceAndItCountsAgain() {
        firstSilent()
        assertFalse(detector.add(SILENCE_LEVEL, 100))
        assertEquals(100, firstSilent())
    }

    @Test
    fun aSoundShortlyBeforeCountsToo() {
        repeat(99) { assertFalse(detector.add(0f, 100)) }
        assertFalse(detector.add(SILENCE_LEVEL, 100))
        assertEquals(100, firstSilent())
    }

    @Test
    fun countsAgainAfterAReset() {
        repeat(99) { detector.add(0f, 100) }
        detector.reset()
        assertEquals(100, firstSilent())
        detector.reset()
        assertEquals(100, firstSilent())
    }
}
