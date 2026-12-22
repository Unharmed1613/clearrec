package eu.clearrec.app.storage

import android.net.Uri
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.wavHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/** What every store has to do. [testRoot] is its storage location. */
abstract class RecordingStoreContract {
    private val root = FolderPath.ROOT
    protected lateinit var store: RecordingStore

    abstract fun openStore(): RecordingStore

    @Before
    fun setUp() {
        clearTestRoot()
        store = openStore()
    }

    @After
    fun tearDown() = clearTestRoot()

    @Test
    fun createdRecordingIsListedWithItsDuration() = runBlocking {
        val ref = store.record(root, "Größe 🎤", ms = 1500)
        val entry = store.listRecordings(root).single()
        assertEquals(ref, entry.ref)
        assertEquals("Größe 🎤", entry.ref.name)
        assertEquals(1500, entry.durationMs)
        assertEquals(44 + 132_300L, entry.sizeBytes)
        assertTrue(entry.modified.toEpochMilli() > System.currentTimeMillis() - 60_000)
        assertEquals(entry.sizeBytes, store.bytes(ref).size.toLong())
    }

    @Test
    fun durationIsReadAgainWhenTheRecordingIsFinished() = runBlocking {
        val ref = store.createRecording(root, "a")
        assertEquals(0L, store.listRecordings(root).single().durationMs)
        store.openWrite(ref).use {
            FileOutputStream(it.fileDescriptor).write(
                wavHeader(AudioFormat(), 88_200) + ByteArray(88_200),
            )
        }
        assertEquals(1000L, store.listRecordings(root).single().durationMs)
    }

    @Test
    fun movesIntoFolder() = runBlocking {
        val folder = store.createFolder(root, "Arbeit")
        val ref = store.record(root, "a")
        val content = store.bytes(ref)
        val moved = store.move(ref, folder)
        assertEquals(listOf("Arbeit"), store.listFolders(root))
        assertEquals(emptySet<String>(), store.names())
        assertEquals(moved, store.listRecordings(folder).single().ref)
        assertArrayEquals(content, store.bytes(moved))
    }

    @Test
    fun takenNamesAreNumberedAndNothingIsOverwritten() = runBlocking {
        val folder = store.createFolder(root, "f")
        val a = store.record(root, "a", ms = 100)
        assertEquals("A (2)", store.record(root, "A", ms = 200).name)
        val b = store.record(root, "b", ms = 300)
        assertEquals("a (3)", store.rename(b, "a").name)
        store.record(folder, "a", ms = 400)
        val moved = store.move(a, folder)
        // Which number depends on the store, see moveFindsANameThatIsFreeOnBothSides.
        assertTrue(moved.name, moved.name.matches(Regex("""a \(\d\)""")))
        assertEquals("f (2)", store.createFolder(root, "f").name)
        val other = store.createFolder(root, "g")
        assertEquals("F (3)", store.renameFolder(other, "F").name)

        fun lengths(entries: List<RecordingEntry>) = entries.associate { it.ref.name to it.durationMs }
        assertEquals(mapOf("A (2)" to 200L, "a (3)" to 300L), lengths(store.listRecordings(root)))
        assertEquals(mapOf("a" to 400L, moved.name to 100L), lengths(store.listRecordings(folder)))
    }

    @Test
    fun moveFindsANameThatIsFreeOnBothSides() = runBlocking {
        val folder = store.createFolder(root, "f")
        val a = store.record(root, "a", ms = 100)
        store.record(root, "a (2)", ms = 200)
        store.record(folder, "a", ms = 300)
        val moved = store.move(a, folder)
        assertEquals(100L, store.listRecordings(folder).single { it.ref == moved }.durationMs)
        assertEquals(setOf("a (2)"), store.names())
        assertEquals(2, store.names(folder).size)
    }

    @Test
    fun onlyTheCaseCanChange() = runBlocking {
        val ref = store.record(root, "memo")
        assertEquals("Memo", store.rename(ref, "Memo").name)
        assertEquals(setOf("Memo"), store.names())
        val folder = store.createFolder(root, "arbeit")
        store.record(folder, "x")
        assertEquals(FolderPath("Arbeit"), store.renameFolder(folder, "Arbeit"))
        assertEquals(listOf("Arbeit"), store.listFolders(root))
        assertEquals(setOf("x"), store.names(FolderPath("Arbeit")))
    }

    @Test
    fun trashAndBack() = runBlocking {
        val folder = store.createFolder(root, "f")
        val ref = store.record(folder, "a")
        val trashed = store.moveToTrash(ref)
        assertEquals(emptySet<String>(), store.names(folder))
        assertEquals(trashed, store.listTrash().single().ref)
        assertEquals(1000L, store.listTrash().single().durationMs)
        assertTrue(File(testRoot, ".trash").isDirectory)
        assertEquals(listOf("f"), store.listFolders(root))
        assertEquals(ref, store.restoreFromTrash(trashed, folder, "a"))
        assertEquals(setOf("a"), store.names(folder))
        assertEquals(0, store.listTrash().size)
    }

    @Test
    fun restoringGivesTheOriginalNameBackIfItIsFree() = runBlocking {
        val folder = store.createFolder(root, "f")
        val first = store.moveToTrash(store.record(root, "a", ms = 100))
        val second = store.moveToTrash(store.record(folder, "a", ms = 200))
        assertEquals("a (2)", second.name)
        // "a" is free in the folder, but not in the trash.
        val restored = store.restoreFromTrash(second, folder, "a")
        assertEquals("a", restored.name)
        assertEquals(restored to 200L, store.listRecordings(folder).single().let { it.ref to it.durationMs })
        assertEquals(first, store.listTrash().single().ref)

        val again = store.moveToTrash(restored)
        store.record(folder, "A")
        assertEquals("a (2)", store.restoreFromTrash(again, folder, "a").name)
        assertEquals(setOf("A", "a (2)"), store.names(folder))
    }

    @Test
    fun trashKeepsRecordingsOfTheSameName() = runBlocking {
        store.moveToTrash(store.record(root, "a", ms = 100))
        store.moveToTrash(store.record(root, "a", ms = 200))
        assertEquals(setOf(100L, 200L), store.listTrash().map { it.durationMs }.toSet())
    }

    @Test
    fun emptyTrashNeedsNoFolder() = runBlocking {
        assertEquals(0, store.listTrash().size)
        assertFalse(File(testRoot, ".trash").exists())
    }

    @Test
    fun onlyVisibleWavFilesAreListed() = runBlocking {
        store.record(root, "a")
        store.record(root, ".a.tmp")
        testRoot.mkdirs()
        File(testRoot, "song.mp3").writeBytes(ByteArray(500))
        File(testRoot, "broken.WAV").writeBytes(ByteArray(500))
        assertEquals(
            mapOf("a" to 1000L, "broken" to 0L),
            store.listRecordings(root).associate { it.ref.name to it.durationMs },
        )
    }

    @Test
    fun hiddenRecordingCanReplaceADeletedOne() = runBlocking {
        val original = store.record(root, "a", ms = 100)
        val replacement = store.record(root, ".a.tmp", ms = 200)
        store.delete(original)
        assertEquals("a", store.rename(replacement, "a").name)
        assertEquals(200L, store.listRecordings(root).single().durationMs)
    }

    @Test
    fun externallyDeletedFilesDisappear() = runBlocking {
        val ref = store.record(root, "a")
        store.record(root, "b")
        shell("rm ${testRoot.path}/a.wav")
        assertEquals(setOf("b"), store.names())
        assertFails(StorageError.NOT_FOUND) { store.openRead(ref) }
        assertFails(StorageError.NOT_FOUND) { store.rename(ref, "c") }
        assertFails(StorageError.NOT_FOUND) { store.delete(ref) }
        assertFails(StorageError.NOT_FOUND) { store.listRecordings(FolderPath("missing")) }
    }

    @Test
    fun onlyEmptyFoldersAreDeleted() = runBlocking {
        val folder = store.createFolder(root, "f")
        val ref = store.record(folder, "a")
        assertFalse(store.deleteFolder(folder))
        store.delete(ref)
        File(testRoot, "f/song.mp3").writeBytes(ByteArray(10))
        assertFalse(store.deleteFolder(folder))
        assertTrue(File(testRoot, "f/song.mp3").delete())
        assertTrue(store.deleteFolder(folder))
        assertEquals(emptyList<String>(), store.listFolders(root))
    }

    @Test
    fun renamedFolderKeepsItsContent() = runBlocking {
        val outer = store.createFolder(root, "a")
        val inner = store.createFolder(outer, "b")
        store.record(inner, "x")
        assertEquals(FolderPath("c 🎤"), store.renameFolder(outer, "c 🎤"))
        assertEquals(setOf("x"), store.names(FolderPath("c 🎤", "b")))
    }

    @Test
    fun namesThatLeadElsewhereAreRejected() = runBlocking {
        val ref = store.record(root, "a")
        for (name in listOf("../b", "x/y", "..", ".", " ")) {
            assertFails(StorageError.FAILED) { store.createRecording(root, name) }
            assertFails(StorageError.FAILED) { store.rename(ref, name) }
            assertFails(StorageError.FAILED) { store.createFolder(root, name) }
        }
        assertEquals(setOf("a"), store.names())
        assertEquals(emptyList<String>(), store.listFolders(root))
    }

    @Test
    fun upperCaseExtensionDoesNotCollideWithItself() = runBlocking {
        val folder = store.createFolder(root, "f")
        File(testRoot, "a.WAV").writeBytes(ByteArray(500))
        assertEquals("a", store.move(store.listRecordings(root).single().ref, folder).name)
        assertEquals(setOf("a"), store.names(folder))
    }

    @Test
    fun referencesOfAnotherLocationAreNotFound() = runBlocking {
        store.record(root, "a")
        val foreign = RecordingRef(root, "a", Uri.parse("content://elsewhere/recordings/a.wav"))
        assertFails(StorageError.NOT_FOUND) { store.delete(foreign) }
        assertFails(StorageError.NOT_FOUND) { store.openRead(foreign) }
        assertEquals(setOf("a"), store.names())
    }

    @Test
    fun creatingAndRenamingAtTheSameTimeLosesNothing() = runBlocking {
        repeat(20) { round ->
            val ref = store.record(root, "old $round", ms = 100)
            val renamed = async(Dispatchers.IO) { store.rename(ref, "new $round") }
            val created = async(Dispatchers.IO) { store.createRecording(root, "new $round") }
            assertNotEquals(created.await().name, renamed.await().name)
        }
        assertEquals(40, store.names().size)
        assertEquals(20, store.listRecordings(root).count { it.durationMs == 100L })
    }
}
