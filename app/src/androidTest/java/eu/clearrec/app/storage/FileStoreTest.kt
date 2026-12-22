package eu.clearrec.app.storage

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class FileStoreTest : RecordingStoreContract() {
    override fun openStore() = FileStore(testRoot, Uri::fromFile)

    @Test
    fun missingDefaultLocationIsEmpty() = runBlocking {
        assertEquals(emptySet<String>(), store.names())
        assertEquals(emptyList<String>(), store.listFolders(FolderPath.ROOT))
    }

    /** Files of an earlier installation belong to nobody the app knows. */
    @Test
    fun filesOfAnotherOwnerAreReportedAndNeverTouched() = runBlocking {
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.READ_MEDIA_AUDIO)
        val folder = store.createFolder(FolderPath.ROOT, "f")
        val mine = store.record(FolderPath.ROOT, "mine", ms = 100)
        shell("cp ${testRoot.path}/mine.wav ${testRoot.path}/old.wav")

        val old = store.listRecordings(FolderPath.ROOT).single { it.ref.name == "old" }
        assertEquals(100L, old.durationMs)
        assertFails(StorageError.NO_ACCESS) { store.rename(old.ref, "new") }
        assertFails(StorageError.NO_ACCESS) { store.move(old.ref, folder) }
        assertFails(StorageError.NO_ACCESS) { store.moveToTrash(old.ref) }
        assertFails(StorageError.NO_ACCESS) { store.delete(old.ref) }
        assertFails(StorageError.NO_ACCESS) { store.openWrite(old.ref) }
        assertEquals("old (2)", store.rename(mine, "old").name)
        assertEquals(setOf("old", "old (2)"), store.names())
    }

    /** Even with the permission, the trash of an earlier installation cannot be listed. */
    @Test
    fun invisibleFilesKeepTheirNameAndFolder() = runBlocking {
        val first = store.moveToTrash(store.record(FolderPath.ROOT, "a", ms = 100))
        val trash = "${testRoot.path}/.trash"
        shell("cp $trash/a.wav $trash/b.wav")
        assertEquals(listOf(first), store.listTrash().map { it.ref })
        assertEquals("b (2)", store.moveToTrash(store.record(FolderPath.ROOT, "b", ms = 200)).name)
        assertEquals("8864", shell("stat -c %s $trash/b.wav").trim())

        val folder = store.createFolder(FolderPath.ROOT, ".hidden")
        shell("cp $trash/a.wav ${testRoot.path}/.hidden/a.wav")
        assertFalse(store.deleteFolder(folder))
    }

    @Test
    fun defaultStoreSharesThroughTheFileProvider() = runBlocking {
        val store = FileStore.default(context)
        val ref = store.record(FolderPath.ROOT, "clearrec test 🎤", ms = 100)
        try {
            assertEquals("content", ref.uri.scheme)
            val read = context.contentResolver.openInputStream(ref.uri)!!.use { it.readBytes() }
            assertTrue(store.bytes(ref).contentEquals(read))
            assertTrue(store.listRecordings(FolderPath.ROOT).any { it.ref == ref })
        } finally {
            store.delete(ref)
        }
    }

    @Test
    fun cancellationDoesNotHideANewRecording() = runBlocking {
        val reached = CountDownLatch(1)
        val go = CountDownLatch(1)
        val slow = FileStore(testRoot) {
            reached.countDown()
            go.await()
            Uri.fromFile(it)
        }
        var ref: RecordingRef? = null
        val job = launch(Dispatchers.Default) { ref = slow.createRecording(FolderPath.ROOT, "a") }
        reached.await()
        job.cancel()
        go.countDown()
        job.join()
        assertEquals("a", ref?.name)
    }
}
