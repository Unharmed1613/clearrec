package eu.clearrec.app.play

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PositionRulesTest {
    @Test
    fun aRecordingGoesOnWhereItWasLeft() {
        assertEquals(5_000, resumePosition(5_000, 60_000))
        assertEquals(58_999, resumePosition(58_999, 60_000))
        assertEquals(0, resumePosition(-1, 60_000))
    }

    @Test
    fun inTheLastSecondItStartsAnew() {
        assertEquals(0, resumePosition(59_000, 60_000))
        assertEquals(0, resumePosition(60_000, 60_000))
        assertEquals("shorter than before", 0, resumePosition(90_000, 60_000))
        assertEquals("shorter than a second", 0, resumePosition(300, 800))
    }

    @Test
    fun withoutADurationThePositionIsKept() {
        for (unknown in listOf(0L, -1L, Long.MIN_VALUE + 1)) assertEquals(5_000, resumePosition(5_000, unknown))
    }

    @Test
    fun theSavedPositionFollowsTheSameRule() {
        assertEquals(5_000L, positionToSave(5_000, 60_000, ended = false))
        assertEquals(0L, positionToSave(59_500, 60_000, ended = false))
        assertEquals(0L, positionToSave(60_000, 60_000, ended = true))
        assertEquals(0L, positionToSave(0, 0, ended = true))
    }

    /** Otherwise a recording that never got to play would lose its position. */
    @Test
    fun nothingIsSavedWithoutADuration() {
        assertNull(positionToSave(5_000, 0, ended = false))
        assertNull(positionToSave(5_000, Long.MIN_VALUE + 1, ended = false))
    }

    @Test
    fun seekingStaysWithinTheRecording() {
        assertEquals(0, clampPosition(-10_000, 60_000))
        assertEquals(30_000, clampPosition(30_000, 60_000))
        assertEquals(60_000, clampPosition(70_000, 60_000))
        assertEquals(70_000, clampPosition(70_000, 0))
        assertEquals(0, clampPosition(-1, Long.MIN_VALUE + 1))
    }

    @Test
    fun errorsAreSortedForTheUser() {
        assertEquals(PlaybackProblem.MISSING, problem(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(PlaybackProblem.UNREADABLE, problem(PlaybackException.ERROR_CODE_IO_NO_PERMISSION))
        assertEquals(PlaybackProblem.UNREADABLE, problem(PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertEquals(PlaybackProblem.UNPLAYABLE, problem(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertEquals(PlaybackProblem.UNPLAYABLE, problem(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
    }
}
