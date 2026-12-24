package eu.clearrec.app.storage

import android.net.TestUri
import eu.clearrec.app.edit.TestStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.time.Instant

class RecordingsBelowTest {
    /** One recording in each of the [folders], named like it. Listing those in [failing] fails. */
    private class Tree(
        private val folders: List<String>,
        private val failing: Map<String, StorageError> = emptyMap(),
    ) : RecordingStore by TestStore(File("unused")) {
        override suspend fun listFolders(folder: FolderPath) =
            folders.map(FolderPath::parse).filter { !it.isRoot && it.parent == folder }.map { it.name }

        override suspend fun listRecordings(folder: FolderPath): List<RecordingEntry> {
            failing[folder.toString()]?.let { throw StorageException(it) }
            val ref = RecordingRef(folder, "in $folder", TestUri(folder.toString()))
            return listOf(RecordingEntry(ref, 0, Instant.EPOCH, 0))
        }
    }

    private fun Tree.below(folder: String) =
        runBlocking { listRecordingsBelow(FolderPath.parse(folder)) }.map { it.ref.folder.toString() }

    @Test
    fun allLevelsBelowAreListedButNothingBeside() {
        val tree = Tree(listOf("a", "a/b", "a/b/c", "a/d", "e"))
        assertEquals(listOf("a", "a/b", "a/b/c", "a/d"), tree.below("a"))
        assertEquals(listOf("", "a", "a/b", "a/b/c", "a/d", "e"), tree.below(""))
    }

    @Test
    fun aFolderThatDisappearsMeanwhileIsSkipped() {
        val tree = Tree(listOf("a", "a/b", "a/b/c", "a/d"), mapOf("a/b" to StorageError.NOT_FOUND))
        assertEquals(listOf("a", "a/d"), tree.below("a"))
    }

    @Test
    fun anythingElseFails() {
        val lost = Tree(listOf("a", "a/b"), mapOf("a/b" to StorageError.NO_ACCESS))
        assertEquals(StorageError.NO_ACCESS, assertThrows(StorageException::class.java) { lost.below("a") }.error)
        // The folder itself.
        val gone = Tree(listOf("a", "a/b"), mapOf("a" to StorageError.NOT_FOUND))
        assertEquals(StorageError.NOT_FOUND, assertThrows(StorageException::class.java) { gone.below("a") }.error)
    }
}
