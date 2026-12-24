package eu.clearrec.app.storage

import android.net.Uri
import androidx.room.Room
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.data.TrashMeta
import eu.clearrec.app.play.PositionSaver
import eu.clearrec.app.record.ActiveRecording
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.Recovery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import java.time.Instant

class RecordingRepositoryTest {
    private val root = FolderPath.ROOT
    private var now: Instant = Instant.now()
    private lateinit var db: AppDb
    private lateinit var store: RecordingStore
    private lateinit var repository: RecordingRepository
    private val notes = File(context.cacheDir, "notes-test")
    private val active = ActiveRecordings(notes)
    private val unfinished = Recovery(active, endedBySystem = { false }) { store }

    @Before
    fun setUp() {
        clearTestRoot()
        notes.deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).build()
        store = FileStore(testRoot, Uri::fromFile)
        repository = RecordingRepository(db, unfinished, { now }) { store }
    }

    @After
    fun tearDown() {
        db.close()
        clearTestRoot()
        notes.deleteRecursively()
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
        assertEquals(TrashEntry(store.listTrash().single(), folder, "b", Instant.ofEpochMilli(now.toEpochMilli())),
            repository.listTrash().single())
        assertEquals(moved, repository.restore(trashed))
        assertEquals(42L, position(moved))
        assertEquals(0, db.trash().inLocation(store.location).size)
        repository.delete(moved)
        assertNull(position(moved))
    }

    @Test
    fun recordingsSeenInAnotherLocationAreNotChanged() = runBlocking {
        val folder = store.createFolder(root, "f")
        val ref = store.record(root, "a")
        assertFails(StorageError.LOCATION_GONE) { repository.move(ref, folder, "elsewhere") }
        assertFails(StorageError.LOCATION_GONE) { repository.moveToTrash(ref, "elsewhere") }
        assertFalse(File(testRoot, ".trash").exists())
        val moved = repository.move(ref, folder, store.location)
        val trashed = repository.moveToTrash(moved, store.location)
        assertFails(StorageError.LOCATION_GONE) { repository.restore(trashed, "elsewhere") }
        assertEquals(moved, repository.restore(trashed, store.location))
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
    fun restoreRemembersTheOriginalName() = runBlocking {
        val folder = store.createFolder(root, "f")
        repository.moveToTrash(store.record(root, "a"))
        val second = repository.moveToTrash(record(folder, "a", 9))
        assertEquals("a (2)", second.name)
        val restored = repository.restore(second)
        assertEquals("a" to folder, restored.name to restored.folder)
        assertEquals(9L, position(restored))
    }

    @Test
    fun aFolderIsOnlyChangedWhereItWasSeen() = runBlocking {
        val folder = store.createFolder(root, "f")
        assertFails(StorageError.LOCATION_GONE) { repository.renameFolder(folder, "g", "/elsewhere") }
        assertFails(StorageError.LOCATION_GONE) { repository.deleteFolder(folder, "/elsewhere") }
        assertFails(StorageError.LOCATION_GONE) { repository.createFolder(root, "h", "/elsewhere") }
        assertEquals(listOf("f"), store.listFolders(root))
        assertEquals(FolderPath("g"), repository.renameFolder(folder, "g", store.location))
        assertTrue(repository.deleteFolder(FolderPath("g"), store.location))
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
            override suspend fun restoreFromTrash(trashRef: RecordingRef, target: FolderPath, name: String): RecordingRef {
                restoring.complete(Unit)
                go.await()
                return working.restoreFromTrash(trashRef, target, name)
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
            val repository = RecordingRepository(broken, unfinished, { now }) { store }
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
        repository = RecordingRepository(db, unfinished, { now }) { store } // As after a restart.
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

    /** 100 ms of audio behind a placeholder header. */
    private suspend fun unfinished(folder: FolderPath, name: String): Pair<RecordingRef, ActiveRecordings.Note> {
        val ref = store.createRecording(folder, name)
        store.openWrite(ref).use {
            FileOutputStream(it.fileDescriptor).write(wavHeader(AudioFormat(), 0) + ByteArray(8820) { 7 })
        }
        val note = active.register(ActiveRecording(store.location, folder.toString(), name, ref.uri.toString()))
        active.save(note)
        return ref to note
    }

    private suspend fun interrupted(folder: FolderPath, name: String) =
        unfinished(folder, name).also { active.release(it.second) }.first

    /** Every change to [ref], which is in a/b, or to a folder around it. */
    private fun changes(ref: RecordingRef): List<suspend () -> Any?> = listOf(
        { repository.rename(ref, "new") },
        { repository.move(ref, root) },
        { repository.moveToTrash(ref) },
        { repository.delete(ref) },
        { repository.exclusively(ref) {} },
        { repository.renameFolder(FolderPath("a", "b"), "new") },
        { repository.renameFolder(FolderPath("a"), "new") },
        { repository.deleteFolder(FolderPath("a", "b")) },
    )

    private suspend fun duration(folder: FolderPath, name: String) =
        store.listRecordings(folder).single { it.ref.name == name }.durationMs

    @Test
    fun aRunningRecordingAndItsFoldersAreNotChanged() = runBlocking {
        val inner = store.createFolder(store.createFolder(root, "a"), "b")
        val (ref, note) = unfinished(inner, "x")
        for (change in changes(ref)) assertFails(StorageError.IN_USE) { change() }
        assertEquals(ref, store.listRecordings(inner).single().ref)
        assertEquals(0L, duration(inner, "x"))
        assertEquals(0, store.listTrash().size)

        // Everything else can be.
        repository.rename(store.record(inner, "y"), "z")
        assertEquals(FolderPath("a", "d"), repository.renameFolder(store.createFolder(FolderPath("a"), "c"), "d"))
        assertTrue(repository.deleteFolder(FolderPath("a", "d")))
        assertEquals(FolderPath("ac"), repository.renameFolder(store.createFolder(root, "ab"), "ac"))

        active.remove(note)
        assertEquals("new", repository.rename(ref, "new").name)
    }

    @Test
    fun anInterruptedRecordingIsRepairedBeforeAChange() = runBlocking {
        val inner = store.createFolder(store.createFolder(root, "a"), "b")
        assertEquals("b1", repository.rename(interrupted(inner, "a1"), "b1").name)
        assertEquals(100L, duration(inner, "b1"))
        repository.move(interrupted(inner, "a2"), root)
        assertEquals(100L, duration(root, "a2"))
        repository.moveToTrash(interrupted(inner, "a3"))
        assertEquals(100L, store.listTrash().single().durationMs)
        repository.delete(interrupted(inner, "a4"))
        repository.exclusively(interrupted(inner, "a5")) {}
        assertEquals(100L, duration(inner, "a5"))
        interrupted(inner, "a6")
        assertEquals(false, repository.deleteFolder(inner))
        assertEquals(100L, duration(inner, "a6"))
        interrupted(inner, "a7")
        repository.renameFolder(FolderPath("a"), "c")
        assertEquals(setOf("b1", "a5", "a6", "a7"), store.names(FolderPath("c", "b")))
        assertEquals(100L, duration(FolderPath("c", "b"), "a7"))
        assertEquals(0, active.interrupted().size)
    }

    @Test
    fun withoutARepairThereIsNoChange() = runBlocking {
        val inner = store.createFolder(store.createFolder(root, "a"), "b")
        val ref = interrupted(inner, "x")
        val files = store
        store = object : RecordingStore by files {
            override suspend fun openWrite(ref: RecordingRef) = throw StorageException(StorageError.NO_ACCESS)
        }
        for (change in changes(ref)) assertFails(StorageError.NO_ACCESS) { change() }
        assertEquals(ref, store.listRecordings(inner).single().ref)
        assertEquals(1, active.interrupted().size)
        store = files
        repository.rename(ref, "new")
        assertEquals(100L, duration(inner, "new"))
    }

    /** It may be about this very recording. */
    @Test
    fun aNoteThatCannotBeReadNowPreventsChanges() = runBlocking {
        val inner = store.createFolder(store.createFolder(root, "a"), "b")
        val ref = store.record(inner, "x")
        val unreadable = File(notes, "unreadable").apply { mkdirs() }
        for (change in changes(ref)) assertFails(StorageError.FAILED) { change() }
        assertEquals(ref, store.listRecordings(inner).single().ref)
        assertTrue(unreadable.exists())
        unreadable.delete()
        assertEquals("new", repository.rename(ref, "new").name)
    }

    /** The saver holds its lock while it asks a provider that may be slow. */
    @Test
    fun aRecordingCanStartWhileADeletionWaitsForThePositions() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Boolean>()
        val positions = PositionSaver(db.meta()) {
            asked.complete(Unit)
            answer.await()
        }
        val repository = RecordingRepository(db, unfinished, { now }, positions) { store }
        val (id, _) = positions.open(store.record(root, "playing"))!!
        val ref = store.record(root, "a")
        positions.save(id, 1)
        asked.await()
        val deleting = async { repository.delete(ref) }
        withTimeout(5000) { while ("a" in store.names()) delay(20) }
        delay(300)
        val free = withTimeoutOrNull(3000) { active.locked(store.location) { true } }
        val waiting = deleting.isActive
        answer.complete(true)
        deleting.await()
        assertEquals(true, free)
        assertTrue(waiting)
    }

    @Test
    fun noRecordingStartsDuringAFolderChangeButDuringALongMove() = runBlocking {
        val go = CompletableDeferred<Unit>()
        val files = store
        store = object : RecordingStore by files {
            override suspend fun renameFolder(folder: FolderPath, newName: String): FolderPath {
                go.await()
                return files.renameFolder(folder, newName)
            }

            override suspend fun move(ref: RecordingRef, target: FolderPath): RecordingRef {
                go.await()
                return files.move(ref, target)
            }
        }
        val folder = files.createFolder(root, "f")
        val moving = async { repository.move(store.record(root, "a"), folder) }
        delay(500)
        val free = withTimeoutOrNull(5000) { active.locked(store.location) { moving.isActive } }
        go.complete(Unit)
        assertEquals(true, free)
        moving.await()

        val hold = CompletableDeferred<Unit>()
        store = object : RecordingStore by files {
            override suspend fun renameFolder(folder: FolderPath, newName: String): FolderPath {
                hold.await()
                return files.renameFolder(folder, newName)
            }
        }
        val renaming = async { repository.renameFolder(folder, "g") }
        delay(500)
        val starting = async { active.locked(store.location) { files.listFolders(root) } }
        delay(500)
        val waits = starting.isActive
        hold.complete(Unit) // Before asserting, or a failure would wait for it forever.
        assertTrue(waits)
        renaming.await()
        assertEquals(listOf("g"), starting.await())
    }

    /** All locks at once, from both sides. */
    @Test
    fun recoveryAndChangesDoNotBlockEachOther() = runBlocking {
        val folder = store.createFolder(root, "f")
        withTimeout(60_000) {
            repeat(10) { round ->
                val refs = (1..4).map { interrupted(folder, "$round-$it") }
                val jobs = listOf(
                    async { unfinished.run() },
                    async { repository.rename(refs[0], "r$round") },
                    async { repository.delete(refs[1]) },
                    async { unfinished.run() },
                    async { repository.move(refs[2], root) },
                    async { repository.deleteFolder(folder) },
                )
                jobs.forEach { it.await() }
            }
        }
        val all = store.listRecordings(folder) + store.listRecordings(root)
        assertEquals(30, all.size)
        assertTrue(all.all { it.durationMs == 100L })
        assertEquals(0, active.interrupted().size)
    }
}
