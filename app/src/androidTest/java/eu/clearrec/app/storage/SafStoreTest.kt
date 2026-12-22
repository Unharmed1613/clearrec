package eu.clearrec.app.storage

import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch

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
    private var answersNull = false

    override fun safStore(tree: Uri) = object : SafStore(context.contentResolver, tree) {
        override fun moveDocument(source: Uri, from: Uri, to: Uri): Uri? =
            if (answersNull) null else throw UnsupportedOperationException()

        override fun copy(input: InputStream, output: OutputStream): Long {
            if (!interrupted) return super.copy(input, output)
            output.write(ByteArray(1000).also { input.read(it) })
            throw IOException("Interrupted")
        }
    }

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

    @Test
    fun aHangingProviderDoesNotDelayOtherLocations() = runBlocking {
        val hanging = CountDownLatch(1)
        val go = CountDownLatch(1)
        val tree = grantedTree()
        val slow = object : SafStore(context.contentResolver, tree) {
            override fun name(cursor: Cursor): String? {
                // Asked while the new file's name is checked, under the lock.
                val name = super.name(cursor)
                if (name == "slow.wav") {
                    hanging.countDown()
                    go.await()
                }
                return name
            }
        }
        val waiting = async(Dispatchers.IO) { slow.createRecording(FolderPath.ROOT, "slow") }
        hanging.await()
        val sameLocation = async(Dispatchers.IO) { safStore(tree).createRecording(FolderPath.ROOT, "b") }
        try {
            val elsewhere = async(Dispatchers.IO) {
                FileStore(testRoot, Uri::fromFile).createRecording(FolderPath.ROOT, "c")
            }
            // Creating cannot be cancelled, so a timeout around it would hang as well.
            withTimeout(5_000) { while (!elsewhere.isCompleted) delay(50) }
            assertFalse(sameLocation.isCompleted)
        } finally {
            go.countDown()
        }
        assertEquals("slow", waiting.await().name)
        assertEquals("b", sameLocation.await().name)
    }

    /** The name is taken in the target, so the store renames before it tries to move. */
    @Test
    fun failedMoveTakesTheNewNameBack() = runBlocking {
        val folder = store.createFolder(FolderPath.ROOT, "f")
        store.record(folder, "a", ms = 100)
        val ref = store.record(FolderPath.ROOT, "a", ms = 200)
        for (answer in listOf(false, true)) {
            answersNull = answer
            interrupted = true
            assertFails(StorageError.FAILED) { store.move(ref, folder) }
            assertEquals(ref, store.listRecordings(FolderPath.ROOT).single().ref)
        }
        interrupted = false
        val moved = store.move(ref, folder)
        assertEquals("a (2)", moved.name)
        assertEquals(200L, store.listRecordings(folder).single { it.ref == moved }.durationMs)
        assertEquals(emptySet<String>(), store.names())
    }
}

/** A provider that first answers with an incomplete listing. */
class SafStoreLoadingTest : SafStoreTest() {
    private var incompleteAnswers = 0
    private var error: String? = null

    override fun safStore(tree: Uri) = object : SafStore(context.contentResolver, tree) {
        override fun extras(cursor: Cursor) = Bundle().apply {
            putBoolean(DocumentsContract.EXTRA_LOADING, incompleteAnswers-- > 0)
            putString(DocumentsContract.EXTRA_ERROR, error)
        }
    }

    @Test
    fun anIncompleteListingDoesNotCountAsEmpty() = runBlocking {
        val folder = store.createFolder(FolderPath.ROOT, "f")
        store.moveToTrash(store.record(FolderPath.ROOT, "a"))
        incompleteAnswers = 1000
        assertFails(StorageError.FAILED) { store.deleteFolder(folder) }
        assertFails(StorageError.FAILED) { store.listTrash() }
        incompleteAnswers = 0
        error = "Offline"
        assertFails(StorageError.FAILED) { store.deleteFolder(folder) }
        assertFails(StorageError.FAILED) { store.listTrash() }
        error = null
        incompleteAnswers = 2
        assertEquals(1, store.listTrash().size)
        assertEquals(listOf("f"), store.listFolders(FolderPath.ROOT))
        assertTrue(store.deleteFolder(folder))
    }
}

/** A provider that gives one folder no name. */
class SafStoreUnnamedTest : SafStoreTest() {
    override fun safStore(tree: Uri) = object : SafStore(context.contentResolver, tree) {
        override fun name(cursor: Cursor) = super.name(cursor).takeIf { it != "unnamed" }
    }

    @Test
    fun unnamedContentIsNotListedButKeepsItsFolder() = runBlocking {
        val folder = store.createFolder(FolderPath.ROOT, "f")
        assertTrue(File(testRoot, "f/unnamed").mkdir())
        assertEquals(emptyList<String>(), store.listFolders(folder))
        assertFalse(store.deleteFolder(folder))
        assertTrue(File(testRoot, "f/unnamed").isDirectory)
    }
}

/** A provider that fails to rename, which Android up to version 9 only tells by null. */
class SafStoreRenameTest : SafStoreTest() {
    private var fails = false
    private var attempts = 0

    override fun safStore(tree: Uri) = object : SafStore(context.contentResolver, tree) {
        override fun name(cursor: Cursor) = super.name(cursor).takeIf { it != "unlisted.wav" }

        override fun renameDocument(document: Uri, name: String): Uri? {
            attempts++
            return if (fails) null else super.renameDocument(document, name)
        }
    }

    @Test
    fun aFailedRenameIsNoTakenName() = runBlocking {
        val ref = store.record(FolderPath.ROOT, "a")
        fails = true
        attempts = 0
        assertFails(StorageError.FAILED) { store.rename(ref, "b") }
        assertEquals(1, attempts)
        assertEquals(setOf("a"), store.names())
    }

    @Test
    fun aFileThatCannotGetItsNameIsNotCreatedAgainAndAgain() = runBlocking {
        // The provider gives the new file a number, because the name is taken.
        shell("touch ${testRoot.path}/unlisted.wav")
        fails = true
        assertFails(StorageError.FAILED) { store.createRecording(FolderPath.ROOT, "unlisted") }
        assertEquals(1, attempts)
        assertEquals("unlisted.wav", shell("ls -A ${testRoot.path}").trim())
    }

    @Test
    fun whatIsRestoredIsBackEvenWithoutItsName() = runBlocking {
        store.moveToTrash(store.record(FolderPath.ROOT, "a"))
        val second = store.moveToTrash(store.record(FolderPath.ROOT, "a"))
        fails = true
        assertEquals("a (2)", store.restoreFromTrash(second, FolderPath.ROOT, "a").name)
        assertEquals(setOf("a (2)"), store.names())
    }
}
