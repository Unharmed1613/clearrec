package eu.clearrec.app.storage

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Against Android's own documents provider, with a real grant. */
open class SafStoreTest : RecordingStoreContract() {
    protected open fun safStore(tree: Uri) = SafStore(context.contentResolver, tree)

    final override fun openStore(): RecordingStore {
        assertTrue(testRoot.mkdirs())
        return safStore(grantedTree())
    }

    @Test
    fun missingLocationIsReported() = runBlocking {
        val ref = store.record(FolderPath.ROOT, "a")
        clearTestRoot()
        assertFails(StorageError.LOCATION_GONE) { store.listRecordings(FolderPath.ROOT) }
        assertFails(StorageError.LOCATION_GONE) { store.createRecording(FolderPath.ROOT, "b") }
        assertFails(StorageError.LOCATION_GONE) { store.delete(ref) }
    }

    @Test
    fun trashIsHiddenFromMediaApps() = runBlocking {
        store.moveToTrash(store.record(FolderPath.ROOT, "a"))
        assertTrue(shell("ls -A ${testRoot.path}/.trash").contains(".nomedia"))
    }
}

/** A provider that cannot move, so the store has to copy. */
class SafStoreCopyTest : SafStoreTest() {
    private var interrupted = false

    override fun safStore(tree: Uri) = object : SafStore(context.contentResolver, tree) {
        override fun moveDocument(source: Uri, from: Uri, to: Uri): Uri? = throw UnsupportedOperationException()

        override fun copy(input: InputStream, output: OutputStream): Long {
            if (!interrupted) return super.copy(input, output)
            output.write(input.readNBytesCompat(1000))
            throw IOException("Interrupted")
        }
    }

    private fun InputStream.readNBytesCompat(count: Int) = ByteArray(count).also { read(it) }

    @Test
    fun failedCopyKeepsTheSourceAndLeavesNothingBehind() = runBlocking {
        val folder = store.createFolder(FolderPath.ROOT, "f")
        val ref = store.record(FolderPath.ROOT, "a")
        val content = store.bytes(ref)
        interrupted = true
        assertFails(StorageError.FAILED) { store.move(ref, folder) }
        assertEquals(emptySet<String>(), store.names(folder))
        assertArrayEquals(content, store.bytes(ref))
    }
}
