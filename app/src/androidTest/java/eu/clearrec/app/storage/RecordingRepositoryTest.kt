package eu.clearrec.app.storage

import android.net.Uri
import androidx.room.Room
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.data.TrashMeta
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.Duration
import java.time.Instant

class RecordingRepositoryTest {
    private val root = FolderPath.ROOT
    private var now: Instant = Instant.now()
    private lateinit var db: AppDb
    private lateinit var store: RecordingStore
    private lateinit var repository: RecordingRepository

    @Before
    fun setUp() {
        clearTestRoot()
        db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).build()
        store = FileStore(testRoot, Uri::fromFile)
        repository = RecordingRepository(db, { now }) { store }
    }

    @After
    fun tearDown() {
        db.close()
        clearTestRoot()
    }

    private suspend fun record(folder: FolderPath, name: String, position: Long) = store.record(folder, name, ms = 100)
        .also { db.meta().put(RecordingMeta(it.uri.toString(), position)) }

    private suspend fun position(ref: RecordingRef) = db.meta().get(ref.uri.toString())?.playbackPositionMs

    @Test
    fun positionFollowsRenameMoveTrashAndRestore() = runBlocking {
        val folder = store.createFolder(root, "f")
        val first = record(root, "a", 42)
        val renamed = repository.rename(first, "b")
        assertNull(position(first))
        assertEquals(42L, position(renamed))
        val moved = repository.move(renamed, folder)
        assertEquals(42L, position(moved))
        val trashed = repository.moveToTrash(moved)
        assertEquals(42L, position(trashed))
        assertEquals(TrashEntry(store.listTrash().single(), folder, Instant.ofEpochMilli(now.toEpochMilli())),
            repository.listTrash().single())
        assertEquals(moved, repository.restore(trashed))
        assertEquals(42L, position(moved))
        assertEquals(0, db.trash().all().size)
        repository.delete(moved)
        assertNull(position(moved))
    }

    @Test
    fun aNewNameDoesNotInheritAnOldPosition() = runBlocking {
        val gone = record(root, "a", 42)
        shell("rm ${testRoot.path}/a.wav")
        val renamed = repository.rename(store.record(root, "b"), "a")
        assertEquals(gone.uri, renamed.uri)
        assertNull(position(renamed))
    }

    @Test
    fun folderRenameCarriesPositionsAndTrashOrigins() = runBlocking {
        val outer = store.createFolder(root, "a")
        val inner = store.createFolder(outer, "b")
        record(inner, "x", 7)
        val trashed = repository.moveToTrash(record(inner, "y", 8))
        val renamed = repository.renameFolder(outer, "c")
        assertEquals(7L, position(store.listRecordings(renamed + "b").single().ref))
        val restored = repository.restore(trashed)
        assertEquals(renamed + "b", restored.folder)
        assertEquals(8L, position(restored))
    }

    @Test
    fun restoreCreatesTheMissingFolderAgain() = runBlocking {
        val outer = store.createFolder(root, "a")
        val inner = store.createFolder(outer, "b")
        val trashed = repository.moveToTrash(store.record(inner, "x"))
        assertTrue(store.deleteFolder(inner))
        assertEquals(FolderPath("a", "b"), repository.restore(trashed).folder)
        assertEquals(setOf("x"), store.names(FolderPath("a", "b")))
    }

    @Test
    fun purgeDeletesOnlyExpiredRecordings() = runBlocking {
        val old = repository.moveToTrash(record(root, "old", 1))
        now += Duration.ofDays(29)
        repository.moveToTrash(store.record(root, "young"))
        repository.purgeExpiredTrash()
        assertEquals(2, store.listTrash().size)
        now += Duration.ofDays(1)
        repository.purgeExpiredTrash()
        assertEquals(listOf("young"), store.listTrash().map { it.ref.name })
        assertNull(position(old))
        assertEquals(1, db.trash().all().size)
    }

    @Test
    fun withoutEntryTheThirtyDaysStartNowAndTheRootIsTheTarget() = runBlocking {
        val folder = store.createFolder(root, "f")
        val ref = store.moveToTrash(store.record(folder, "old"))
        shell("touch -d @${now.minus(Duration.ofDays(400)).epochSecond} ${testRoot.path}/.trash/old.wav")
        assertTrue(store.listTrash().single().modified < now - Duration.ofDays(399))

        repository.purgeExpiredTrash()
        val firstSeen = now
        now += Duration.ofDays(29)
        repository.purgeExpiredTrash()
        val entry = repository.listTrash().single()
        assertEquals(firstSeen.toEpochMilli(), entry.trashedAt.toEpochMilli())
        assertEquals(root, entry.originalFolder)

        assertEquals(root, repository.restore(ref).folder)
        val again = store.moveToTrash(store.listRecordings(root).single().ref)
        repository.purgeExpiredTrash()
        now += Duration.ofDays(30)
        repository.purgeExpiredTrash()
        assertEquals(emptyList<RecordingEntry>(), store.listTrash())
        assertNull(db.trash().get(again.uri.toString()))
    }

    @Test
    fun trashOfAnotherLocationKeepsItsEntry() = runBlocking {
        val trashed = repository.moveToTrash(store.record(root, "a"))
        val other = File(testRoot, "other")
        val first = store
        store = FileStore(other, Uri::fromFile)
        repository.delete(repository.moveToTrash(store.record(root, "a")))
        store = first
        assertEquals(listOf(trashed.uri.toString()), db.trash().all().map(TrashMeta::key))
    }
}
