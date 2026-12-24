package eu.clearrec.app.edit

import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import androidx.room.Room
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.play.PositionSaver
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.Recovery
import eu.clearrec.app.storage.Doc
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingRepository
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.SafStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.assertFails
import eu.clearrec.app.storage.automation
import eu.clearrec.app.storage.bytes
import eu.clearrec.app.storage.clearTestRoot
import eu.clearrec.app.storage.context
import eu.clearrec.app.storage.grantedTree
import eu.clearrec.app.storage.names
import eu.clearrec.app.storage.record
import eu.clearrec.app.storage.shell
import eu.clearrec.app.storage.testRoot
import eu.clearrec.app.waveform.WaveformCache
import eu.clearrec.app.waveform.WaveformKey
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/** Trimming with the real storage. What can go wrong between the steps: TrimmerTest on the JVM. */
abstract class TrimTest {
    private class ProcessDeath : Error()

    protected val root = FolderPath.ROOT
    protected val range = TrimRange(200, 700)
    private val notes = File(context.cacheDir, "trim-test")
    private val active = ActiveRecordings(File(notes, "active"))
    private lateinit var db: AppDb
    protected lateinit var store: RecordingStore
    private val trims = unfinishedTrims()
    private lateinit var positions: PositionSaver
    protected lateinit var repository: RecordingRepository
    protected lateinit var trimmer: Trimmer

    /** Whether the storage lets the app set the date of a file. */
    protected open val keepsDate = true

    abstract fun openStore(): RecordingStore

    private fun unfinishedTrims() = UnfinishedTrims(File(notes, "trims"), active) { store }

    @Before
    fun setUp() {
        clearTestRoot()
        notes.deleteRecursively()
        store = openStore()
        db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).build()
        positions = PositionSaver(db.meta())
        repository = RecordingRepository(db, Recovery(active, trims, endedBySystem = { false }) { store }, positions = positions) { store }
        trimmer = Trimmer(repository, trims) { "trimmed" }
    }

    @After
    fun tearDown() {
        db.close()
        clearTestRoot()
        notes.deleteRecursively()
    }

    /** Only what is in files is left. */
    protected suspend fun restart() = Recovery(ActiveRecordings(File(notes, "active")), unfinishedTrims(), endedBySystem = { false }) { store }.run()

    protected suspend fun entry(name: String): RecordingEntry = store.listRecordings(root).single { it.ref.name == name }

    /** Also the hidden ones. */
    protected fun files() = shell("ls -A ${testRoot.path}").lines().filter { it.isNotEmpty() }.toSet()

    private suspend fun position(ref: RecordingRef) = db.meta().get(ref.uri.toString())

    protected suspend fun old(name: String): RecordingEntry {
        store.record(root, name)
        // Not with its name, which a shell command could not take. Files made through SAF are not the app's.
        shell("find ${testRoot.path} -name *.wav -exec touch -d @1700000000 {} +")
        return entry(name).also { assertEquals(1_700_000_000_000, it.modified.toEpochMilli()) }
    }

    protected suspend fun part(source: RecordingEntry): ByteArray {
        val from = AudioFormat().msToBytes(range.startMs).toInt()
        val to = AudioFormat().msToBytes(range.endMs).toInt()
        return wavHeader(AudioFormat(), (to - from).toLong()) + store.bytes(source.ref).copyOfRange(44 + from, 44 + to)
    }

    @Test
    fun aCopyIsANewRecordingBesideTheOriginal() = runBlocking {
        val source = old("Größe 🎤")
        db.meta().put(RecordingMeta(source.ref.uri.toString(), 42))
        val content = store.bytes(source.ref)
        val copy = trimmer.trim(source, range, TrimMode.COPY)
        assertEquals("Größe 🎤 (trimmed)", copy.name)
        assertArrayEquals(part(source), store.bytes(copy))
        assertEquals(copy, entry(copy.name).ref)
        assertEquals(500L, entry(copy.name).durationMs)
        assertArrayEquals(content, store.bytes(source.ref))
        assertEquals(42L, position(source.ref)?.playbackPositionMs)
        assertEquals("Größe 🎤 (trimmed) (2)", trimmer.trim(source, range, TrimMode.COPY).name)
        assertEquals(3, files().size)
    }

    @Test
    fun replacingKeepsNameFolderAndDateButNotThePosition() = runBlocking {
        val source = old("a")
        db.meta().put(RecordingMeta(source.ref.uri.toString(), 42))
        val expected = part(source)
        val replaced = trimmer.trim(source, range, TrimMode.REPLACE)
        assertEquals("a", replaced.name)
        val now = entry("a")
        assertEquals(replaced, now.ref)
        assertEquals(500L, now.durationMs)
        assertEquals(keepsDate, source.modified == now.modified)
        assertArrayEquals(expected, store.bytes(replaced))
        assertEquals(setOf("a.wav"), files())
        assertNull(position(replaced))
        assertNull(position(source.ref))
        assertNotNull(positions.open(replaced))
        // It is a recording like any other.
        assertEquals("b", repository.rename(replaced, "b").name)
    }

    @Test
    fun theOldWaveformIsNotShownAgain() = runBlocking {
        val cache = WaveformCache(File(notes, "waveforms"))
        suspend fun waveform(entry: RecordingEntry) =
            cache.get(WaveformKey(entry.ref.uri.toString(), entry.sizeBytes, entry.modified.toEpochMilli())) {
                ParcelFileDescriptor.AutoCloseInputStream(store.openRead(entry.ref))
            }!!
        store.createRecording(root, "a").let { ref ->
            store.openWrite(ref).use {
                // Silent, then loud.
                val audio = ByteArray(88_200) { i -> if (i < 44_100) 0 else 0x40 }
                ParcelFileDescriptor.AutoCloseOutputStream(it).write(wavHeader(AudioFormat(), 88_200) + audio)
            }
        }
        val source = entry("a")
        assertEquals(0f, waveform(source).first())
        trimmer.trim(source, TrimRange(500, 1000), TrimMode.REPLACE)
        assertTrue(waveform(entry("a")).all { it > 0.4f })
    }

    @Test
    fun afterTheEndOfTheProcessTheReplacementGetsItsName() = runBlocking {
        val files = store
        val source = old("a")
        val expected = part(source)
        store = object : RecordingStore by files {
            override suspend fun takePlace(ref: RecordingRef, newName: String, deletedUri: String) = throw ProcessDeath()
        }
        assertTrue(runCatching { trimmer.trim(source, range, TrimMode.REPLACE) }.exceptionOrNull() is ProcessDeath)
        store = files
        assertTrue(files().single().startsWith(".a "))
        assertEquals(emptySet<String>(), store.names())

        restart()
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, store.bytes(entry("a").ref))
        assertEquals(keepsDate, source.modified == entry("a").modified)
        assertEquals(0, File(notes, "trims").list()!!.size)
    }

    @Test
    fun anEarlierEndOfTheProcessLeavesOnlyTheOriginal() = runBlocking {
        val files = store
        val source = old("a")
        val content = store.bytes(source.ref)
        store = object : RecordingStore by files {
            override suspend fun delete(ref: RecordingRef) = throw ProcessDeath()
        }
        assertTrue(runCatching { trimmer.trim(source, range, TrimMode.REPLACE) }.exceptionOrNull() is ProcessDeath)
        store = files
        File(testRoot, ".mine.tmp.wav").writeText("Not from clearrec")
        assertEquals(3, files().size)

        restart()
        assertEquals(setOf("a.wav", ".mine.tmp.wav"), files())
        assertArrayEquals(content, store.bytes(source.ref))
    }

    /** Nearly the largest file, beyond what fits into an Int. Sparse, so it hardly takes any space. */
    @Test
    fun aPartFromTheEndOfAHugeFile() = runBlocking {
        val data = 3_999_999_900L
        val end = ByteArray(500_000) { (it * 7 + it / 256).toByte() }
        val ref = store.createRecording(root, "huge")
        store.openWrite(ref).use {
            val channel = FileOutputStream(it.fileDescriptor).channel
            channel.write(ByteBuffer.wrap(wavHeader(AudioFormat(), data)))
            channel.write(ByteBuffer.wrap(end), 44 + data - end.size)
        }
        val source = entry("huge")
        assertEquals(ref, source.ref)
        val copy = trimmer.trim(source, TrimRange(source.durationMs - 10_000, source.durationMs), TrimMode.COPY)
        val bytes = store.bytes(copy)
        assertEquals(10.0, (bytes.size - 44) / 88_200.0, 0.01)
        assertArrayEquals(end, bytes.copyOfRange(bytes.size - end.size, bytes.size))
        assertTrue(bytes.copyOfRange(44, bytes.size - end.size).all { it == 0.toByte() })
    }
}

class FileStoreTrimTest : TrimTest() {
    override fun openStore() = FileStore(testRoot, Uri::fromFile)

    /** As after a reinstallation: the file can be read, but not deleted. */
    @Test
    fun whatMayNotBeDeletedCanOnlyBeCopied() = runBlocking {
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.READ_MEDIA_AUDIO)
        store.delete(store.record(FolderPath.ROOT, "mine").also { shell("cp ${testRoot.path}/mine.wav ${testRoot.path}/old.wav") })
        val old = entry("old")
        val content = store.bytes(old.ref)
        assertFails(StorageError.NO_ACCESS) { trimmer.trim(old, TrimRange(0, 500), TrimMode.REPLACE) }
        assertEquals(setOf("old.wav"), files())
        assertArrayEquals(content, store.bytes(old.ref))
        assertEquals("old (trimmed)", trimmer.trim(old, TrimRange(0, 500), TrimMode.COPY).name)
    }
}

class SafStoreTrimTest : TrimTest() {
    override val keepsDate = false

    override fun openStore(): RecordingStore {
        assertFalse(testRoot.exists())
        assertTrue(testRoot.mkdirs())
        return SafStore(context.contentResolver, grantedTree())
    }

    private fun saf(tree: Uri = grantedTree()) = object : SafStore(context.contentResolver, tree) {
        override fun children(folder: Doc) = super.children(folder).also { now -> now.filterTo(seen) { it.name == "a.wav" } }
            .filter { !(hidesTemporary && ".tmp" in it.name) }
            .let { now -> if (stale) now + seen.filter { old -> now.none { it.uri == old.uri } }.distinctBy { it.uri } else now }

        override fun flags(cursor: Cursor) =
            super.flags(cursor).let { if (cannotRename) it and Document.FLAG_SUPPORTS_RENAME.inv() else it }

        override fun rename(node: Doc, folder: Doc, fileName: String): Doc? =
            if (refusesRename) {
                throw UnsupportedOperationException()
            } else {
                if (renameOverwrites) shell("rm -f ${testRoot.path}/$fileName")
                super.rename(node, folder, fileName)
            }

        override fun open(node: Doc, writable: Boolean): ParcelFileDescriptor =
            if (hidesTemporary && ".tmp" in node.name) throw FileNotFoundException() else super.open(node, writable)
    }

    private val seen = mutableSetOf<Doc>()
    private var stale = false
    private var cannotRename = false
    private var refusesRename = false
    private var renameOverwrites = false
    private var hidesTemporary = false

    /** The original is deleted, but the trimmed recording is still hidden. */
    private suspend fun leaveUnfinished(source: RecordingEntry) {
        store = saf()
        refusesRename = true
        assertFails(StorageError.TRIM_UNFINISHED) { trimmer.trim(source, range, TrimMode.REPLACE) }
        refusesRename = false
    }

    /** Its uri is the same as that of the original. */
    @Test
    fun aNewRecordingWithTheOldNameIsNotOverwritten() = runBlocking {
        val source = old("a")
        val expected = part(source)
        leaveUnfinished(source)
        val other = store.record(root, "a", 300)
        assertEquals(source.ref, other)
        val content = store.bytes(other)
        renameOverwrites = true
        restart()
        assertEquals(setOf("a.wav", "a (2).wav"), files())
        assertArrayEquals(content, store.bytes(other))
        assertArrayEquals(expected, store.bytes(entry("a (2)").ref))
    }

    /** Then [change] must not go ahead: the folder looks empty, and the copy would be lost with it. */
    private fun assertStays(change: suspend (FolderPath) -> Any) = runBlocking {
        val folder = store.createFolder(root, "f")
        store.record(folder, "a")
        leaveUnfinished(store.listRecordings(folder).single())
        hidesTemporary = true
        val result = try {
            "changed: ${change(folder)}"
        } catch (e: StorageException) {
            e.error.name
        }
        assertEquals("TRIM_BLOCKS", result)
        hidesTemporary = false
        restart()
        assertEquals(500L, store.listRecordings(folder).single().durationMs)
    }

    @Test
    fun aFolderIsNotRenamedWhileTheOnlyCopyInItCannotBeFound() = assertStays { repository.renameFolder(it, "g") }

    @Test
    fun aFolderIsNotDeletedWhileTheOnlyCopyInItCannotBeFound() = assertStays { repository.deleteFolder(it) }

    /** The provider still lists the original after it was deleted. */
    @Test
    fun aStaleListingCostsNoRecording() = runBlocking {
        val source = old("a")
        val expected = part(source)
        store = saf()
        stale = true
        entry("a")
        assertEquals("a", trimmer.trim(source, range, TrimMode.REPLACE).name)
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, store.bytes(entry("a").ref))
    }

    @Test
    fun whereNothingCanBeRenamedNothingIsDeleted() = runBlocking {
        val source = old("a")
        val content = store.bytes(source.ref)
        store = saf()
        cannotRename = true
        assertFails(StorageError.CANNOT_RENAME) { trimmer.trim(source, range, TrimMode.REPLACE) }
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(content, store.bytes(source.ref))
    }

    @Test
    fun whatIsRefusedItsNameIsCopiedByTheRecovery() = runBlocking {
        val source = old("a")
        val expected = part(source)
        store = saf()
        refusesRename = true
        assertFails(StorageError.TRIM_UNFINISHED) { trimmer.trim(source, range, TrimMode.REPLACE) }
        assertTrue(files().single().startsWith(".a "))
        restart()
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, store.bytes(entry("a").ref))
    }
}

class FreeSpaceTest {
    @Test
    fun aPipeSaysNothingAboutFreeSpace() {
        val (from, to) = ParcelFileDescriptor.createPipe()
        assertFalse(to.hasNoRoomFor(1_000_000))
        from.close()
        to.close()
        val file = File(context.cacheDir, "space")
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE).use {
            assertFalse(it.hasNoRoomFor(1_000_000))
            assertTrue(it.hasNoRoomFor(Long.MAX_VALUE))
        }
        file.delete()
    }
}
