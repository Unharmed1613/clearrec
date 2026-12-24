package eu.clearrec.app.record

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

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
    fun theNoteTellsWhichProcessRecordedAndSinceWhen() {
        val before = Instant.now().toEpochMilli()
        ActiveRecordings(dir, pid = 7).begin(first)
        val after = Instant.now().toEpochMilli()
        // Not the date of the file.
        dir.listFiles()!!.single().setLastModified(0)
        val process = ActiveRecordings(dir, pid = 8).interrupted().single().process!!
        assertEquals(7, process.pid)
        assertTrue(process.startedAt.toEpochMilli() in before..after)
    }

    /** So that a later end of the process is not taken for the end of the recording. */
    @Test
    fun aReleasedRecordingNoLongerBelongsToItsProcess() {
        val active = ActiveRecordings(dir, pid = 7)
        active.release(active.begin(first))
        for (notes in listOf(active, ActiveRecordings(dir))) {
            val note = notes.interrupted().single()
            assertEquals(first, note.recording)
            assertNull(note.process)
        }
    }

    @Test
    fun ifTheReleaseCannotBeNotedTheNoteStaysAsItWas() {
        val active = ActiveRecordings(dir, pid = 7)
        val note = active.begin(first)
        val file = dir.listFiles()!!.single()
        val content = file.readBytes()
        // A folder in place of the temporary file: it cannot be written.
        File(file.path + NOTE_TEMPORARY).mkdirs()
        active.release(note)
        assertArrayEquals(content, file.readBytes())
        assertFalse(active.isLive(first.uri))
        assertEquals(listOf(first), active.interrupted().map { it.recording })
        assertEquals(listOf(first), afterRestart())
    }

    @Test
    fun aNoteCutOffInTheProcessStillLeadsToTheRecording() {
        ActiveRecordings(dir, pid = 7).begin(first)
        val file = dir.listFiles()!!.single()
        file.writeBytes(file.readBytes().dropLast(3).toByteArray())
        val note = ActiveRecordings(dir).interrupted().single()
        assertEquals(first, note.recording)
        assertNull(note.process)
    }

    /** It was never saved, or a new file of the same name has replaced it. */
    @Test
    fun releasingDoesNotBringBackANote() {
        val active = ActiveRecordings(dir, pid = 7)
        val note = active.begin(first)
        dir.listFiles()!!.single().delete()
        active.release(note)
        assertEquals(emptyList<Any>(), afterRestart())
    }

    @Test
    fun aNoteOfVersion1IsReadWithoutAProcess() {
        dir.mkdirs()
        DataOutputStream(FileOutputStream(File(dir, "a"))).use { out ->
            out.writeByte(1)
            for (text in listOf(first.location, first.folder, first.name, first.uri)) out.writeUTF(text)
        }
        val note = ActiveRecordings(dir).interrupted().single()
        assertEquals(first, note.recording)
        assertNull(note.process)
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
        // Cut off, and with bytes that are no text.
        for (content in listOf(byteArrayOf(), byteArrayOf(1, 0, 9, 65), byteArrayOf(1, 0, 1, -1), ByteArray(9))) {
            File(dir, "b").writeBytes(content)
            val note = ActiveRecordings(dir).interrupted().single()
            assertNull(note.recording)
            assertTrue(note.damaged)
        }
    }

    /** It stands for a recording that a later version of the app can still repair. */
    @Test
    fun aNoteOfANewerVersionIsNotDamaged() {
        ActiveRecordings(dir).begin(first)
        val file = dir.listFiles()!!.single()
        file.writeBytes(file.readBytes().also { it[0] = 3 })
        val note = ActiveRecordings(dir).interrupted().single()
        assertNull(note.recording)
        assertFalse(note.damaged)
        assertTrue(ActiveRecordings(dir).needs("/anywhere"))
    }

    @Test
    fun aNoteThatCannotBeReadNowIsNotDamaged() {
        // Opening a folder as a file fails, but not because of its content.
        File(dir, "a").mkdirs()
        val note = ActiveRecordings(dir).interrupted().single()
        assertNull(note.recording)
        assertFalse(note.damaged)
    }
}
