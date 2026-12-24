package eu.clearrec.app.record

import android.annotation.SuppressLint
import android.app.ApplicationExitInfo.REASON_ANR
import android.app.ApplicationExitInfo.REASON_CRASH
import android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE
import android.app.ApplicationExitInfo.REASON_FREEZER
import android.app.ApplicationExitInfo.REASON_LOW_MEMORY
import android.app.ApplicationExitInfo.REASON_OTHER
import android.app.ApplicationExitInfo.REASON_SIGNALED
import android.app.ApplicationExitInfo.REASON_USER_REQUESTED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

@SuppressLint("InlinedApi")
class ExitReasonsTest {
    private fun at(time: String) = Instant.parse("2026-12-20T$time:00Z")
    private fun exit(reason: Int, time: String = "10:30", status: Int = 0, pid: Int = 7) =
        ProcessExit(pid, reason, status, at(time))

    /** The recording begins at 10:00, in process 7. */
    private fun bySystem(vararg exits: ProcessExit, updated: String = "09:00") =
        wasEndedBySystem(exits.toList(), RecordingProcess(7, at("10:00")), at(updated))

    @Test
    fun theSystemEndsAppsToSaveMemoryAndBattery() {
        for (reason in listOf(REASON_LOW_MEMORY, REASON_EXCESSIVE_RESOURCE_USAGE, REASON_FREEZER, REASON_OTHER)) {
            assertTrue("$reason", bySystem(exit(reason)))
        }
        assertTrue(bySystem(exit(REASON_SIGNALED, status = 9)))
    }

    @Test
    fun theUserAndErrorsOfTheAppAreNotTheSystem() {
        for (reason in listOf(REASON_USER_REQUESTED, REASON_CRASH, REASON_ANR)) {
            assertFalse("$reason", bySystem(exit(reason)))
        }
        assertFalse(bySystem(exit(REASON_SIGNALED, status = 11)))
    }

    /** As after an empty battery or a restart. */
    @Test
    fun withoutAnExitSinceTheStartNothingIsKnown() {
        assertFalse(bySystem())
        assertFalse(bySystem(exit(REASON_LOW_MEMORY, "09:59")))
    }

    @Test
    fun theFirstExitSinceTheStartCounts() {
        val before = exit(REASON_LOW_MEMORY, "09:59")
        val crash = exit(REASON_CRASH, "10:30")
        val memory = exit(REASON_LOW_MEMORY, "11:00")
        assertFalse(bySystem(before, crash, memory))
        assertFalse(bySystem(memory, crash, before))
        val laterCrash = exit(REASON_CRASH, "11:30")
        assertEquals(listOf(true, true), listOf(bySystem(memory, laterCrash), bySystem(laterCrash, memory)))
    }

    /** The note may have waited for its SD card, and Android forgets the oldest exits. */
    @Test
    fun theExitOfAnotherProcessDoesNotCount() {
        assertFalse(bySystem(exit(REASON_LOW_MEMORY, pid = 8)))
        assertTrue(bySystem(exit(REASON_CRASH, "10:10", pid = 8), exit(REASON_LOW_MEMORY)))
    }

    @Test
    fun anUpdateSinceTheStartMayHaveEndedIt() {
        assertFalse(bySystem(exit(REASON_OTHER), updated = "10:30"))
    }
}
