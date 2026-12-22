package eu.clearrec.app.storage

import android.net.Uri
import androidx.room.Room
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.data.TrashMeta
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
        assertEquals(0, db.trash().inLocation(store.location).size)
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
        assertEquals(1, db.trash().inLocation(store.location).size)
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
        assertEquals(listOf(trashed.uri.toString()), db.trash().inLocation(store.location).map(TrashMeta::key))
    }

    /** The uri only names a place; what lies there may be another file by now. */
    @Test
    fun aLaterFileDoesNotInheritTheAgeOfAVanishedOne() = runBlocking {
        val vanished = repository.moveToTrash(store.record(store.createFolder(root, "f"), "a"))
        shell("rm ${testRoot.path}/.trash/a.wav")
        now += Duration.ofDays(31)
        val later = store.moveToTrash(store.record(root, "a"))
        assertEquals(vanished.uri, later.uri)
        repository.purgeExpiredTrash()
        val entry = repository.listTrash().single()
        assertEquals(later, entry.entry.ref)
        assertEquals(root, entry.originalFolder)
        assertEquals(now.toEpochMilli(), entry.trashedAt.toEpochMilli())
    }

    @Test
    fun entriesOfVanishedFilesAreDropped() = runBlocking {
        repository.moveToTrash(store.record(root, "a"))
        val missing = repository.moveToTrash(store.record(root, "b"))
        shell("rm ${testRoot.path}/.trash/a.wav ${testRoot.path}/.trash/b.wav")
        assertFails(StorageError.NOT_FOUND) { repository.delete(missing) }
        assertNull(db.trash().get(missing.uri.toString()))
        assertEquals(1, db.trash().inLocation(store.location).size)
        assertEquals(0, repository.listTrash().size)
        assertEquals(0, db.trash().inLocation(store.location).size)
    }

    @Test
    fun entriesSurviveAFailedListing() = runBlocking {
        val trashed = repository.moveToTrash(store.record(root, "a"))
        val working = store
        store = object : RecordingStore by working {
            override suspend fun listTrash() = throw StorageException(StorageError.FAILED)
        }
        assertFails(StorageError.FAILED) { repository.purgeExpiredTrash() }
        store = working
        assertEquals(listOf(trashed.uri.toString()), db.trash().inLocation(store.location).map(TrashMeta::key))
    }

    @Test
    fun folderRenameLeavesTheTrashOfOtherLocationsAlone() = runBlocking {
        val first = store
        repository.moveToTrash(store.record(store.createFolder(root, "f"), "a"))
        store = FileStore(File(testRoot, "other"), Uri::fromFile)
        repository.renameFolder(store.createFolder(root, "f"), "g")
        store = first
        assertEquals(FolderPath("f"), repository.listTrash().single().originalFolder)
    }

    @Test
    fun aRecordingBeingRestoredIsNotPurged() = runBlocking {
        val trashed = repository.moveToTrash(store.record(root, "a"))
        now += Duration.ofDays(31)
        val working = store
        val restoring = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        store = object : RecordingStore by working {
            override suspend fun restoreFromTrash(trashRef: RecordingRef, target: FolderPath): RecordingRef {
                restoring.complete(Unit)
                go.await()
                return working.restoreFromTrash(trashRef, target)
            }
        }
        val restore = async { repository.restore(trashed) }
        restoring.await()
        val purge = async { repository.purgeExpiredTrash() }
        delay(500)
        go.complete(Unit)
        val restored = restore.await()
        purge.await()
        assertEquals(restored, working.listRecordings(root).single().ref)
    }

    @Test
    fun aBrokenDatabaseHidesNoFileChangeAndDoesNotStopTheStart() = runBlocking {
        val name = "broken-test.db"
        val path = context.getDatabasePath(name)
        assertTrue(path.mkdirs())
        val broken = Room.databaseBuilder(context, AppDb::class.java, name).build()
        try {
            val repository = RecordingRepository(broken, { now }) { store }
            val folder = store.createFolder(root, "f")
            val moved = repository.move(store.record(root, "a"), folder)
            assertEquals(moved, store.listRecordings(folder).single().ref)
            val renamed = repository.rename(moved, "b")
            val trashed = repository.moveToTrash(renamed)
            assertEquals(trashed, store.listTrash().single().ref)
            assertFails(StorageError.FAILED) { repository.listTrash() }
            purgeAtStart { repository }
            assertEquals(1, store.listTrash().size)
            assertEquals("b", repository.restore(trashed).name)
            assertEquals(FolderPath("g"), repository.renameFolder(folder, "g"))
        } finally {
            broken.close()
            path.deleteRecursively()
        }
        purgeAtStart { throw IllegalStateException("cannot even be opened") }
    }

    /** The same folder, reached in another way, as the default location and through the picker. */
    private fun otherWayToTheSameFolder(): RecordingStore {
        val files = FileStore(testRoot) { Uri.Builder().scheme("content").authority("other").path(it.path).build() }
        return object : RecordingStore by files {
            override val location = "other"
        }
    }

    @Test
    fun trashedAgainThroughAnotherLocationStartsAnew() = runBlocking {
        val direct = store
        val folder = store.createFolder(root, "f")
        val first = repository.moveToTrash(store.record(folder, "a"))
        now += Duration.ofDays(39)
        store = otherWayToTheSameFolder()
        val restored = repository.restore(repository.listTrash().single().entry.ref)
        repository.moveToTrash(restored)

        now += Duration.ofDays(1)
        store = direct
        repository = RecordingRepository(db, { now }) { store } // As after a restart.
        repository.purgeExpiredTrash()
        val entry = repository.listTrash().single()
        assertEquals(first, entry.entry.ref)
        assertEquals(now.toEpochMilli(), entry.trashedAt.toEpochMilli())
        assertEquals(folder, entry.originalFolder)

        now += Duration.ofDays(30)
        repository.purgeExpiredTrash()
        assertEquals(0, store.listTrash().size)
    }

    @Test
    fun aLocationThatCouldNotBeNotedCountsAsChanged() = runBlocking {
        val direct = store
        repository.moveToTrash(store.record(root, "a"))
        now += Duration.ofDays(39)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail BEFORE INSERT ON LastLocation BEGIN SELECT RAISE(ABORT, 'no'); END")
        store = otherWayToTheSameFolder()
        val restored = repository.restore(store.listTrash().single().ref)
        repository.moveToTrash(restored)
        assertFails(StorageError.FAILED) { repository.purgeExpiredTrash() }
        sql.execSQL("DROP TRIGGER fail")

        store = direct
        repository.purgeExpiredTrash()
        assertEquals(now.toEpochMilli(), repository.listTrash().single().trashedAt.toEpochMilli())
    }

    @Test
    fun theOriginSurvivesWhenTheTrashCannotBeListed() = runBlocking {
        val folder = store.createFolder(root, "f")
        val ref = store.record(folder, "a")
        val working = store
        store = object : RecordingStore by working {
            override suspend fun listTrash() = throw StorageException(StorageError.FAILED)
        }
        repository.moveToTrash(ref)
        store = working
        now += Duration.ofDays(31)
        repository.purgeExpiredTrash()
        val entry = repository.listTrash().single()
        assertEquals(folder, entry.originalFolder)
        assertEquals(now.toEpochMilli(), entry.trashedAt.toEpochMilli())
        assertEquals(ref, repository.restore(entry.entry.ref))
    }
}
