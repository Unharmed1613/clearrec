package eu.clearrec.app.record

import android.net.TestUri
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import org.junit.Assert.assertEquals
import org.junit.Test

class SoundProblemTest {
    private val ref = RecordingRef(FolderPath.ROOT, "a", TestUri("content://x/1"))

    private fun recording(silenced: Boolean, quiet: Boolean) = RecorderState.Recording(ref, 1000, 0f, silenced, quiet)

    @Test
    fun theKnownReasonGoesFirst() {
        assertEquals(SoundProblem.SILENCED, recording(silenced = true, quiet = true).soundProblem())
        assertEquals(SoundProblem.QUIET, recording(silenced = false, quiet = true).soundProblem())
    }

    @Test
    fun withSoundOrWhilePausedNothingIsWrong() {
        assertEquals(null, recording(silenced = false, quiet = false).soundProblem())
        assertEquals(null, RecorderState.Paused(ref, 1000).soundProblem())
    }
}
