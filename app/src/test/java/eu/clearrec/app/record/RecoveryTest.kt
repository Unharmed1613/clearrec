package eu.clearrec.app.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The notes about unfinished recordings. Repairing: [WavFileTest], with stores: RecorderTest on the device. */
class RecoveryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dir by lazy { File(folder.root, "active-recording") }
    private val first = ActiveRecording("/storage/ä", "Ordner/mit\nZeile", "2026-12-20 14-32", "content://x/1")
    private val second = first.copy(uri = "content://x/2")

    private fun ActiveRecordings.begin(recording: ActiveRecording) = register(recording).also(::save)
    private fun afterRestart() = ActiveRecordings(dir).interrupted().map { it.recording }

    @Test
    fun withoutNotesThereIsNothingToDo() = assertEquals(emptyList<Any>(), afterRestart())

    @Test
    fun isFoundAfterARestartOnly() {
        val active = ActiveRecordings(dir)
        active.begin(first)
        assertEquals(emptyList<Any>(), active.interrupted())
        assertTrue(active.isLive(first.uri))
        assertEquals(listOf(first), afterRestart())
    }

    @Test
    fun aNewRecordingKeepsTheOldNote() {
        ActiveRecordings(dir).begin(first)
        val active = ActiveRecordings(dir)
        val note = active.begin(second)
        assertEquals(listOf(first), active.interrupted().map { it.recording })
        assertEquals(setOf(first, second), afterRestart().toSet())
        active.remove(note)
        assertEquals(listOf(first), afterRestart())
    }

    @Test
    fun aReleasedRecordingIsLeftToTheRecovery() {
        val active = ActiveRecordings(dir)
        active.release(active.begin(first))
        assertFalse(active.isLive(first.uri))
        assertEquals(listOf(first), active.interrupted().map { it.recording })
    }

    @Test
    fun aNewFileOfTheSameNameReplacesTheOldNote() {
        ActiveRecordings(dir).begin(first)
        val active = ActiveRecordings(dir)
        active.remove(active.begin(first))
        assertEquals(emptyList<Any>(), afterRestart())
    }

    @Test
    fun unfinishedAndDamagedNotesDoNotCount() {
        dir.mkdirs()
        File(dir, "a.tmp").writeText("x")
        assertEquals(emptyList<Any>(), afterRestart())
        File(dir, "b").writeText("x")
        assertNull(afterRestart().single())
    }
}
