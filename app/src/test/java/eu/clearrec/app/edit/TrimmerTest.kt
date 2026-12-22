package eu.clearrec.app.edit

import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.core.WavInfo
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.Recovery
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile

class TrimmerTest {
    /** Not an Exception, so nothing tidies up, as if the process had ended there. */
    private class ProcessDeath : Error()

    @get:Rule
    val folder = TemporaryFolder()

    private val dir by lazy { folder.newFolder("recordings") }
    private val notes by lazy { File(folder.root, "notes") }
    private val date = 1_700_000_000_000L
    private val range = TrimRange(2000, 5000)

    /** 10 s in which no two places are alike. */
    private val audio = ByteArray(882_000) { (it * 31 + it / 251).toByte() }
    private val original = wavHeader(AudioFormat(), audio.size.toLong()) + audio
    private val expectedAudio = audio.copyOfRange(176_400, 441_000)
    private val expected = wavHeader(AudioFormat(), 264_600) + expectedAudio

    private lateinit var store: TestStore
    private lateinit var active: ActiveRecordings
    private lateinit var trims: UnfinishedTrims
    private lateinit var recovery: Recovery
    private var playable = true
    private var forgotten = false
    private var sync: (FileDescriptor) -> Unit = { it.sync() }

    @Before
    fun setUp() = start(TestStore(dir))

    /** Like a new process: only files are left. */
    private fun start(store: TestStore = this.store) {
        this.store = store
        store.onStep = {}
        active = ActiveRecordings(File(folder.root, "active"))
        trims = UnfinishedTrims(notes, active) { store }
        recovery = Recovery(active, trims) { store }
        playable = true
        forgotten = false
    }

    private val access = object : TrimAccess {
        override suspend fun <T> exclusively(ref: RecordingRef, change: suspend (RecordingStore) -> T): T =
            recovery.withFinished(store, { _, uri -> uri == ref.uri.toString() }) { change(store) }

        override suspend fun forgetPosition(ref: RecordingRef) {
            forgotten = true
        }

        override suspend fun <T> withoutPlayback(ref: RecordingRef, block: suspend () -> T): T {
            playable = false
            return try { block() } finally { playable = true }
        }
    }

    private fun trimmer() = Trimmer(access, trims, { sync(it) }) { "trimmed" }

    private fun record(name: String = "a", content: ByteArray = original): RecordingEntry {
        File(dir, "$name.wav").apply { writeBytes(content) }.setLastModified(date)
        return entry(name)
    }

    private fun entry(name: String) = runBlocking { store.listRecordings(FolderPath.ROOT).single { it.ref.name == name } }
    private fun trim(source: RecordingEntry, mode: TrimMode, range: TrimRange = this.range) =
        runBlocking { trimmer().trim(source, range, mode) }

    private fun files() = dir.list()!!.toSet()
    private fun content(name: String) = File(dir, "$name.wav").readBytes()
    private fun openNotes() = notes.list().orEmpty().filter { !it.endsWith(".tmp") }

    private fun errorOf(block: () -> Unit): StorageError? = try {
        block()
        null
    } catch (e: StorageException) {
        e.error
    }

    private fun assertUntouched(what: String = "") {
        assertEquals(what, setOf("a.wav"), files())
        assertArrayEquals(what, original, content("a"))
        assertEquals(what, date, File(dir, "a.wav").lastModified())
        assertEquals(what, emptyList<String>(), openNotes())
    }

    private fun assertReplaced(what: String = "") {
        assertEquals(what, setOf("a.wav"), files())
        assertArrayEquals(what, expected, content("a"))
        assertEquals(what, date, File(dir, "a.wav").lastModified())
        assertEquals(what, emptyList<String>(), openNotes())
    }

    @Test
    fun aCopyHoldsExactlyTheChosenPart() {
        val copy = trim(record(), TrimMode.COPY)
        assertEquals("a (trimmed)", copy.name)
        assertEquals(3000L, entry(copy.name).durationMs)
        assertEquals(WavInfo(AudioFormat(), 44, 264_600), parseWavHeader(content(copy.name)))
        assertArrayEquals(expectedAudio, content(copy.name).drop(44).toByteArray())
        assertArrayEquals(original, content("a"))
        assertEquals(setOf("a.wav", "a (trimmed).wav"), files())
        assertEquals(emptyList<String>(), openNotes())
    }

    @Test
    fun copiesGetFreeNamesThatKeepTheirMark() {
        val source = record()
        trim(source, TrimMode.COPY)
        assertEquals("a (trimmed) (2)", trim(source, TrimMode.COPY).name)
        val long = trim(record("x".repeat(100)), TrimMode.COPY).name
        assertEquals("x".repeat(90) + " (trimmed)", long)
    }

    @Test
    fun replacingKeepsNameAndDateForAllKindsOfProviders() {
        val kinds = listOf(
            TestStore(dir), TestStore(dir, stableUris = true),
            TestStore(dir, stableUris = true) { it.replace(' ', '_').removePrefix(".") },
        )
        for (kind in kinds) {
            start(kind)
            assertEquals("a", trim(record(), TrimMode.REPLACE).name)
            assertReplaced()
        }
    }

    @Test
    fun aFailureBeforeTheDeletionLeavesTheOriginalAlone() {
        val steps = listOf("look", "read", "check", "create", "write", "verify", "delete")
        for (step in steps) for (error in listOf(StorageError.FAILED, StorageError.STORAGE_FULL, StorageError.NO_ACCESS)) {
            val source = record()
            var failed = false
            store.onStep = {
                if (it == step && !failed) {
                    failed = true
                    throw StorageException(error)
                }
            }
            assertEquals(step, error, errorOf { trim(source, TrimMode.REPLACE) })
            assertUntouched(step)
        }
    }

    @Test
    fun aFailureWhileWritingLeavesTheOriginalAlone() {
        for (mode in TrimMode.entries) {
            store.opensReadOnly = true
            assertEquals(StorageError.FAILED, errorOf { trim(record(), mode) })
            assertUntouched("write $mode")
            store.opensReadOnly = false

            sync = { throw IOException("Not synced") }
            assertEquals(StorageError.FAILED, errorOf { trim(record(), mode) })
            assertUntouched("sync $mode")
            sync = { it.sync() }

            // Ends in the middle.
            store.claimedSize = 2_000_000
            val claiming = record(content = wavHeader(AudioFormat(), 1_900_000) + audio)
            assertEquals(StorageError.FAILED, errorOf { trim(claiming, mode, TrimRange(2000, 20_000)) })
            assertEquals(setOf("a.wav"), files())
            store.claimedSize = null
        }
    }

    /** The storage claims to have written all, but has not. */
    @Test
    fun whatWasWrittenIsCheckedBeforeTheDeletion() {
        val damages = listOf<(RandomAccessFile) -> Unit>({ it.setLength(1000) }, { it.write(ByteArray(44)) })
        for (damage in damages) {
            sync = {
                val temporary = dir.listFiles()!!.single { file -> ".tmp" in file.name }
                RandomAccessFile(temporary, "rw").use(damage)
            }
            assertEquals(StorageError.FAILED, errorOf { trim(record(), TrimMode.REPLACE) })
            assertUntouched()
        }
    }

    /** The original must not be deleted without a note that says where the only copy is. */
    @Test
    fun withoutANoteNothingIsDeleted() {
        val source = record()
        notes.writeText("in the way")
        assertEquals(StorageError.FAILED, errorOf { trim(source, TrimMode.REPLACE) })
        assertEquals(setOf("a.wav"), files())
        notes.delete()

        store.onStep = { if (it == "date done") File(notes, notes.list()!!.single() + ".tmp").mkdir() }
        assertEquals(StorageError.FAILED, errorOf { trim(source, TrimMode.REPLACE) })
        assertUntouched()
    }

    @Test
    fun aDeletionThatFailsButHappenedCounts() {
        store.onStep = { if (it == "delete done") throw StorageException(StorageError.FAILED) }
        assertEquals("a", trim(record(), TrimMode.REPLACE).name)
        assertReplaced()
    }

    @Test
    fun aFailedNameIsTriedAgainAtOnceAndAfterARestart() {
        var failures = 1
        store.onStep = { if (it == "rename" && failures-- > 0) throw StorageException(StorageError.FAILED) }
        trim(record(), TrimMode.REPLACE)
        assertReplaced()

        store.onStep = { if (it == "rename") throw StorageException(StorageError.LOCATION_GONE) }
        assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
        val hidden = files().single()
        assertTrue(hidden, hidden.startsWith(".a "))
        runBlocking { recovery.run() }
        assertEquals(setOf(hidden), files())
        start()
        runBlocking { recovery.run() }
        assertReplaced()
    }

    /** Dies at every step in turn, then during every step of the recovery. */
    @Test
    fun whereverTheProcessEndsOneCompleteRecordingIsLeft() {
        val outcomes = mutableSetOf<Boolean>()
        sync = {
            store.onStep("sync")
            it.sync()
        }
        for (stable in listOf(false, true)) for (stale in listOf(false, true)) for (mode in TrimMode.entries) {
            var step = 0
            while (true) {
                var recoveryStep = 0
                var died = false
                while (true) {
                    start(TestStore(dir, stable).apply { staleListing = stale })
                    dir.listFiles()!!.forEach { it.delete() }
                    val source = record()
                    died = diesAt(step) { trimmer().trim(source, range, mode) }
                    assertTrue("$mode $step", dir.listFiles()!!.any { it.readBytes().let { b -> b.contentEquals(original) || b.contentEquals(expected) } })
                    start()
                    val diedAgain = diesAt(recoveryStep++) { recovery.run() }
                    start()
                    runBlocking { recovery.run() }

                    val what = "$mode, stale $stale, step $step, recovery step $recoveryStep"
                    assertEquals(what, emptyList<String>(), openNotes())
                    if (mode == TrimMode.REPLACE) {
                        val replaced = content("a").contentEquals(expected)
                        outcomes += replaced
                        if (replaced) assertReplaced(what) else assertUntouched(what)
                    } else {
                        assertArrayEquals(what, original, content("a"))
                        val others = files() - "a.wav"
                        assertTrue(what, others.isEmpty() || others == setOf("a (trimmed).wav"))
                        others.forEach { assertArrayEquals(what, expected, File(dir, it).readBytes()) }
                    }
                    if (!diedAgain) break
                }
                if (!died) break
                step++
            }
            assertTrue("$step steps", step >= 9)
        }
        assertEquals(setOf(true, false), outcomes)
    }

    /** False if it was through before. */
    private fun diesAt(number: Int, block: suspend () -> Unit): Boolean {
        var count = 0
        store.onStep = { if (count++ >= number) throw ProcessDeath() }
        return try {
            runBlocking { block() }
            false
        } catch (_: ProcessDeath) {
            true
        } finally {
            store.onStep = {}
        }
    }

    private fun dieBetweenDeletionAndName(source: RecordingEntry = record()) {
        store.onStep = { if (it == "delete done") throw ProcessDeath() }
        try {
            trim(source, TrimMode.REPLACE)
        } catch (_: ProcessDeath) {
        }
        assertFalse("a.wav" in files())
        start()
    }

    @Test
    fun aStaleListingCostsNoRecording() {
        for (stable in listOf(false, true)) {
            start(TestStore(dir, stable).apply { staleListing = true })
            var failures = 1
            store.onStep = { if (it == "rename" && failures-- > 0) throw StorageException(StorageError.FAILED) }
            assertEquals("a", trim(record(), TrimMode.REPLACE).name)
            assertReplaced("at once, $stable")

            start(TestStore(dir, stable).apply { staleListing = true })
            dieBetweenDeletionAndName()
            runBlocking { recovery.run() }
            assertReplaced("after a restart, $stable")
        }
    }

    /** Whatever the provider says afterwards: what was deleted is known. */
    @Test
    fun aNotedDeletionCountsMoreThanTheProvider() {
        store.staleListing = true
        store.staleLookUp = true
        store.onStep = { if (it == "rename") throw StorageException(StorageError.LOCATION_GONE) }
        assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
        start()
        runBlocking { recovery.run() }
        assertReplaced()
    }

    @Test
    fun aTemporaryFileThatIsNotListedIsNotForgotten() {
        for (stable in listOf(false, true)) {
            start(TestStore(dir, stable))
            dieBetweenDeletionAndName()
            store.hidesTemporary = true
            store.cannotLookUpTemporary = true
            runBlocking { recovery.run() }
            assertEquals(1, openNotes().size)
            // Its uri is enough.
            store.cannotLookUpTemporary = false
            runBlocking { recovery.run() }
            assertReplaced("$stable")
        }
    }

    @Test
    fun whereNothingCanBeRenamedNothingIsDeleted() {
        for (mode in TrimMode.entries) {
            val source = record()
            store.cannotRename = true
            assertEquals(StorageError.CANNOT_RENAME, errorOf { trim(source, mode) })
            assertUntouched("$mode")
        }
    }

    @Test
    fun aNameThatFailedButWasGivenCounts() {
        for (stable in listOf(false, true)) {
            start(TestStore(dir, stable))
            store.onStep = { if (it == "rename done") throw StorageException(StorageError.FAILED) }
            assertEquals("a", trim(record(), TrimMode.REPLACE).name)
            assertReplaced("$stable")
        }
    }

    @Test
    fun aDeletionOfUnknownResultIsReportedAsUnfinished() {
        var gone = false
        store.onStep = {
            if (it == "delete done") gone = true
            if (gone) throw StorageException(StorageError.LOCATION_GONE)
        }
        assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
        start()
        runBlocking { recovery.run() }
        assertReplaced()
    }

    /** The provider takes back what it promised. */
    @Test
    fun whatCanNeverBeRenamedIsCopiedByTheRecovery() {
        store.onStep = { if (it == "rename") throw StorageException(StorageError.FAILED) }
        assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
        start()
        store.onStep = { if (it == "rename") throw StorageException(StorageError.FAILED) }
        runBlocking { recovery.run() }
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, content("a"))
        assertEquals(emptyList<String>(), openNotes())
    }

    /** Read before the lock was free, it may say too little. */
    @Test
    fun theRecoveryUsesTheNoteAsItIsWithinTheLock() = runBlocking {
        val source = record()
        val note = trims.begin(store, source)
        File(dir, ".a ${note.id}.tmp.wav").apply { writeBytes(expected) }.setLastModified(date)
        trims.release(note)
        val run = active.locked(store.location) {
            async(Dispatchers.IO) { recovery.run() }.also {
                delay(500)
                trims.replaces(note, store.listFiles(FolderPath.ROOT).single { note.id in it.ref.name })
                File(dir, "a.wav").delete()
            }
        }
        run.await()
        assertReplaced()
    }

    /** The note cannot tell what the file is, but its name still can. */
    @Test
    fun aFileWithADamagedNoteIsNeitherHiddenNorDeleted() {
        dieBetweenDeletionAndName()
        File(notes, openNotes().single()).writeBytes(ByteArray(3))
        runBlocking { recovery.run() }
        assertEquals(1, files().size)
        changeFolder()
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, content("a"))
        assertEquals(emptyList<String>(), openNotes())
    }

    @Test
    fun thePositionIsOnlyForgottenWithTheOriginal() {
        val seen = record()
        sync = { File(dir, "a.wav").setLastModified(date + 5000) }
        assertEquals(StorageError.CHANGED, errorOf { trim(seen, TrimMode.REPLACE) })
        assertFalse(forgotten)
        sync = { it.sync() }
        trim(record(), TrimMode.COPY)
        assertFalse(forgotten)
        trim(record(), TrimMode.REPLACE)
        assertTrue(forgotten)
    }

    @Test
    fun anotherFileWithTheOldNameIsNotTakenForTheOriginal() {
        dieBetweenDeletionAndName()
        record(content = expected.copyOf(1000))
        runBlocking { recovery.run() }
        assertEquals(setOf("a.wav", "a (2).wav"), files())
        assertArrayEquals(expected, content("a (2)"))
        assertEquals(1000, content("a").size)
    }

    @Test
    fun otherHiddenFilesAreNeverTouched() {
        val others = listOf(".a.tmp.wav", ".a 0f8fad5b-d9cb-469f-a165-70867728950e.tmp.wav", ".nomedia")
        others.forEach { File(dir, it).writeText(it) }
        dieBetweenDeletionAndName()
        runBlocking { recovery.run() }
        assertEquals(others.toSet() + "a.wav", files())
        others.forEach { assertEquals(it, File(dir, it).readText()) }
        assertArrayEquals(expected, content("a"))
    }

    @Test
    fun whatCannotBeReachedNowIsKeptForLater() {
        dieBetweenDeletionAndName()
        store.onStep = { throw StorageException(StorageError.LOCATION_GONE) }
        runBlocking { recovery.run() }
        assertEquals(1, openNotes().size)
        // Nor may its folder get another name until then.
        assertEquals(StorageError.LOCATION_GONE, errorOf { changeFolder() })
        store.onStep = {}
        changeFolder()
        assertReplaced()
    }

    private fun changeFolder() = runBlocking { recovery.withFinished(store, { _, _ -> true }) { } }

    @Test
    fun aFileThatIsNoLongerTheSameIsLeftAlone() {
        for (mode in TrimMode.entries) {
            val seen = record()
            File(dir, "a.wav").setLastModified(date + 5000)
            assertEquals(StorageError.CHANGED, errorOf { trim(seen, mode) })
            assertEquals(setOf("a.wav"), files())
            File(dir, "a.wav").delete()
            assertEquals(StorageError.NOT_FOUND, errorOf { trim(seen, mode) })
            assertEquals(emptySet<String>(), files())
        }
        val seen = record()
        sync = { File(dir, "a.wav").setLastModified(date + 5000) }
        assertEquals(StorageError.CHANGED, errorOf { trim(seen, TrimMode.REPLACE) })
        assertArrayEquals(original, content("a"))
        assertEquals(setOf("a.wav"), files())
    }

    @Test
    fun cancellingLeavesTheOriginalAlone() = runBlocking {
        val source = record()
        val trimmer = trimmer()
        lateinit var cancel: () -> Unit
        sync = { cancel() }
        val job = async(Dispatchers.Default) { trimmer.trim(source, range, TrimMode.REPLACE) }
        cancel = { job.cancel(CancellationException()) }
        job.join()
        assertTrue(job.isCancelled)
        job.cancelAndJoin()
        assertUntouched()
        assertNull(trimmer.running.value)
    }

    /** A recording must be able to start while a long file is written, and folders must stay. */
    @Test
    fun theLocationIsNotLockedWhileWriting() {
        var free: Boolean? = null
        var folderChange: StorageError? = null
        var second: StorageError? = null
        lateinit var trimmer: Trimmer
        val source = record()
        sync = { file ->
            file.sync()
            if (free == null) runBlocking {
                free = withTimeoutOrNull(2000) { active.locked(store.location) { true } }
                // Would wait forever for the lock.
                if (free == true) folderChange = errorOf { changeFolder() }
                second = errorOf { runBlocking { trimmer.trim(source, range, TrimMode.COPY) } }
            }
        }
        trimmer = trimmer()
        runBlocking { trimmer.trim(source, range, TrimMode.REPLACE) }
        assertEquals(true, free)
        assertEquals(StorageError.IN_USE, folderChange)
        assertEquals(StorageError.FAILED, second)
        assertReplaced()
    }

    @Test
    fun nothingCanBePlayedWhileItIsReplaced() {
        val during = mutableListOf<Boolean>()
        store.onStep = { during += playable }
        trim(record(), TrimMode.REPLACE)
        assertFalse(during.any { it })
        assertTrue(playable)
        during.clear()
        trim(record(), TrimMode.COPY)
        assertTrue(during.all { it })
    }

    /** 24 bit stereo with a chunk before and one after the audio, and more declared than there is. */
    @Test
    fun otherFormatsAreCutOnWholeFramesWithoutTheirExtraChunks() {
        val format = AudioFormat(48_000, 2, 24)
        val part = audio.copyOf(6 * 48_000)
        val header = wavHeader(format, part.size.toLong())
        val list = "LIST".toByteArray() + byteArrayOf(4, 0, 0, 0) + "INFO".toByteArray()
        val source = record(content = header.copyOf(36) + list + header.copyOfRange(36, 44) + part + list)
        val copy = trim(source, TrimMode.COPY, TrimRange(100, 1000))
        assertArrayEquals(
            wavHeader(format, part.size - 28_800L) + part.copyOfRange(28_800, part.size), content(copy.name),
        )

        val cut = record("b", header + part.copyOf(144_000 + 4))
        assertArrayEquals(
            wavHeader(format, 144_000 - 28_800L) + part.copyOfRange(28_800, 144_000),
            content(trim(cut, TrimMode.COPY, TrimRange(100, 60_000)).name),
        )
    }

    @Test
    fun whatIsNoRecordingIsRefused() {
        assertEquals(StorageError.FAILED, errorOf { trim(record(content = ByteArray(5000)), TrimMode.REPLACE) })
        assertEquals(StorageError.FAILED, errorOf { trim(record(content = original.copyOf(44)), TrimMode.REPLACE) })
        assertEquals(setOf("a.wav"), files())
    }
}
