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
    private var positionsFail = false
    private val ended = mutableListOf<String>()
    private var sync: (FileDescriptor) -> Unit = { it.sync() }

    @Before
    fun setUp() = start(TestStore(dir))

    /** Like a new process: only files are left. */
    private fun start(store: TestStore = this.store) {
        this.store = store
        store.onStep = {}
        active = ActiveRecordings(File(folder.root, "active"))
        trims = UnfinishedTrims(notes, active, { note, replaced -> if (replaced) ended += note.name }, { store }) { store }
        recovery = Recovery(active, trims, endedBySystem = { false }) { store }
        playable = true
        forgotten = false
    }

    private val access = object : TrimAccess {
        override suspend fun <T> exclusively(ref: RecordingRef, change: suspend (RecordingStore) -> T): T =
            recovery.withFinished(store, { _, uri -> uri == ref.uri.toString() }) { change(store) }

        override suspend fun forgetPosition(ref: RecordingRef) {
            if (positionsFail) throw StorageException(StorageError.FAILED)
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
                    if (trims.undone.value.isNotEmpty()) {
                        assertEquals(what, setOf("a.wav"), files())
                        assertArrayEquals(what, original, content("a"))
                    }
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

    private fun dieAt(step: String, source: RecordingEntry, mode: TrimMode) {
        store.onStep = { if (it == step) throw ProcessDeath() }
        try {
            trim(source, mode)
        } catch (_: ProcessDeath) {
        }
        start()
    }

    private fun dieBetweenDeletionAndName(source: RecordingEntry = record()) {
        dieAt("delete done", source, TrimMode.REPLACE)
        assertFalse("a.wav" in files())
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
        // The name does not look free, and overwriting would be worse.
        assertEquals(setOf("a (2).wav"), files())
        assertArrayEquals(expected, content("a (2)"))
        assertEquals(emptyList<String>(), openNotes())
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
        changeFolder()
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, content("a"))
        assertEquals(emptyList<String>(), openNotes())
    }

    /** What it says is unknown, so nothing it may be about is touched. */
    @Test
    fun aNoteOfANewerVersionIsKept() {
        dieBetweenDeletionAndName()
        val note = File(notes, openNotes().single())
        val content = note.readBytes().also { it[0] = 3 }
        note.writeBytes(content)
        val before = files()
        runBlocking { recovery.run() }
        assertEquals(StorageError.FAILED, errorOf { changeFolder() })
        assertEquals(before, files())
        assertArrayEquals(content, note.readBytes())
        assertTrue(trims.needs("anywhere"))
    }

    @Test
    fun anInterruptedTrimThatDidNotHappenIsToldOnce() {
        for (mode in TrimMode.entries) {
            dieAt("write", record(), mode)
            assertEquals(emptyList<String>(), trims.undone.value)
            runBlocking { recovery.run() }
            assertUntouched("$mode")
            assertEquals("$mode", listOf("a"), trims.undone.value)
            trims.acknowledgeUndone()
            runBlocking { recovery.run() }
            assertEquals("$mode", emptyList<String>(), trims.undone.value)
        }
    }

    @Test
    fun aTrimUndoneByAFolderChangeIsTold() {
        dieAt("write", record(), TrimMode.REPLACE)
        changeFolder()
        assertEquals(listOf("a"), trims.undone.value)
    }

    @Test
    fun aTrimThatDidHappenIsNotToldAsUndone() {
        dieAt("rename done", record(), TrimMode.COPY)
        runBlocking { recovery.run() }
        assertEquals(setOf("a.wav", "a (trimmed).wav"), files())
        assertEquals(emptyList<String>(), trims.undone.value)
        File(dir, "a (trimmed).wav").delete()

        dieBetweenDeletionAndName()
        runBlocking { recovery.run() }
        assertReplaced()
        assertEquals(emptyList<String>(), trims.undone.value)
    }

    /** The recording was replaced by a copy, and only the temporary file is left. */
    @Test
    fun aLeftoverIsNotToldAsUndone() {
        refuseToRename()
        assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
        start()
        store.onStep = { if (it == "rename" || it == "delete") throw StorageException(StorageError.FAILED) }
        runBlocking { recovery.run() }
        assertEquals(2, files().size)
        start()
        runBlocking { recovery.run() }
        assertReplaced()
        assertEquals(emptyList<String>(), trims.undone.value)
    }

    /** No change of a folder reaches the root. */
    @Test
    fun theRecoveryShowsAFileWithADamagedNote() {
        dieBetweenDeletionAndName()
        File(notes, openNotes().single()).writeBytes(ByteArray(3))
        store.folders = listOf("x")
        store.unlistableFolder = "x"
        runBlocking { recovery.run() }
        assertEquals(setOf("a.wav"), files())
        assertArrayEquals(expected, content("a"))
        assertEquals(emptyList<String>(), openNotes())
    }

    @Test
    fun aDamagedNoteDoesNotStopOtherChanges() {
        val source = record()
        notes.mkdirs()
        File(notes, "0f8fad5b-d9cb-469f-a165-70867728950e").writeBytes(ByteArray(3))
        store.folders = listOf("x")
        store.unlistableFolder = "x"
        trim(source, TrimMode.REPLACE)
        assertArrayEquals(expected, content("a"))
    }

    /** With such uris a new file with the old name looks like the one that was deleted. */
    @Test
    fun anotherFileWithTheOldNameIsNeverOverwritten() {
        val other = expected.copyOf(1000)
        for (unlisted in listOf(null, "a.wav")) {
            start(TestStore(dir).apply { renameOverwrites = true })
            dir.listFiles()!!.forEach { it.delete() }
            dieBetweenDeletionAndName()
            record(content = other)
            store.unlisted = unlisted
            runBlocking { recovery.run() }
            assertEquals("$unlisted", setOf("a.wav", "a (2).wav"), files())
            assertArrayEquals(other, content("a"))
            assertArrayEquals(expected, content("a (2)"))
        }
    }

    /** It would hide the only copy for good, or delete it. */
    @Test
    fun aFolderIsNotChangedWhileTheOnlyCopyInItCannotBeFound() {
        dieBetweenDeletionAndName()
        store.hidesTemporary = true
        store.cannotLookUpTemporary = true
        var changed = false
        val error = errorOf { runBlocking { recovery.withFinished(store, { _, _ -> true }, FolderPath.ROOT) { changed = true } } }
        assertFalse(changed)
        assertEquals(StorageError.TRIM_BLOCKS, error)
        assertEquals(1, openNotes().size)
        // Another folder is not affected, nor is a single file.
        runBlocking { recovery.withFinished(store, { _, _ -> false }, FolderPath("x")) { changed = true } }
        assertTrue(changed)
        changed = false
        runBlocking { recovery.withFinished(store, { _, uri -> uri == "b" }) { changed = true } }
        assertTrue(changed)
    }

    /** What cannot be found stays lost, but nothing is deleted, and the folder is free again. */
    @Test
    fun givingUpRemovesOnlyTheNote() {
        dieBetweenDeletionAndName()
        val hidden = files()
        store.hidesTemporary = true
        store.cannotLookUpTemporary = true
        runBlocking { trims.giveUp(store.location, FolderPath("x")) }
        runBlocking { trims.giveUp("elsewhere", FolderPath.ROOT) }
        assertEquals(1, openNotes().size)
        runBlocking { trims.giveUp(store.location, FolderPath.ROOT) }
        assertEquals(emptyList<String>(), openNotes())
        changeFolder()
        assertEquals(hidden, files())
    }

    @Test
    fun whatIsBeingWorkedOnCannotBeGivenUp() {
        val note = trims.begin(store, record())
        trims.replaces(note, runBlocking { store.listFiles(FolderPath.ROOT).single() })
        assertEquals(StorageError.TRIM_BLOCKS, errorOf { runBlocking { trims.giveUp(store.location, FolderPath.ROOT) } })
        assertEquals(1, openNotes().size)
    }

    @Test
    fun aTrimEndedByAFolderChangeIsTold() {
        dieBetweenDeletionAndName()
        assertEquals(emptyList<String>(), ended)
        changeFolder()
        assertReplaced()
        assertEquals(listOf("a"), ended)
    }

    /** Where the folder that is changed is not the one with the damaged note. */
    @Test
    fun aDamagedNoteIsOnlyLookedForWhereSomethingChanges() {
        notes.mkdirs()
        File(notes, "0f8fad5b-d9cb-469f-a165-70867728950e").writeBytes(ByteArray(3))
        store.folders = listOf("x", "y")
        store.unlistableFolder = "x"
        var changed = false
        runBlocking { recovery.withFinished(store, { _, _ -> true }, FolderPath("y")) { changed = true } }
        assertTrue(changed)
    }

    @Test
    fun aCopyThatGotItsNameCountsEvenIfThatFailed() {
        for (stable in listOf(false, true)) {
            start(TestStore(dir, stable))
            dir.listFiles()!!.forEach { it.delete() }
            store.onStep = { if (it == "rename done") throw StorageException(StorageError.FAILED) }
            assertEquals("a (trimmed)", trim(record(), TrimMode.COPY).name)
            assertEquals(setOf("a.wav", "a (trimmed).wav"), files())
            assertArrayEquals(expected, content("a (trimmed)"))
            assertEquals(emptyList<String>(), openNotes())
        }
    }

    @Test
    fun aPositionThatCannotBeForgottenDoesNotHideTheSuccess() {
        positionsFail = true
        assertEquals("a", trim(record(), TrimMode.REPLACE).name)
        assertReplaced()
    }

    private fun refuseToRename() {
        store.onStep = { if (it == "rename") throw StorageException(StorageError.FAILED) }
    }

    /** Dies at every step of the recovery that has to copy; [cut] as if in the middle of writing. */
    @Test
    fun whereverTheProcessEndsNoIncompleteCopyIsLeft() {
        for (stable in listOf(false, true)) for (cut in listOf(false, true)) {
            var step = 0
            while (true) {
                start(TestStore(dir, stable))
                dir.listFiles()!!.forEach { it.delete() }
                refuseToRename()
                assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
                start()
                var count = 0
                var last = ""
                var checked = false
                store.onStep = {
                    last = it
                    if (it == "date") checked = true
                    if (count++ >= step) throw ProcessDeath()
                    if (it == "rename") throw StorageException(StorageError.FAILED)
                }
                val died = try {
                    runBlocking { recovery.run() }
                    false
                } catch (_: ProcessDeath) {
                    true
                }
                val what = "stable $stable, cut $cut, step $step $last"
                assertTrue(what, dir.listFiles()!!.any { it.readBytes().contentEquals(expected) })
                val hasBoth = files().any { ".tmp" in it } && "a.wav" in files()
                if (cut && hasBoth && !checked) RandomAccessFile(File(dir, "a.wav"), "rw").use { it.setLength(minOf(it.length(), 100_000)) }
                start()
                refuseToRename()
                runBlocking { recovery.run() }
                assertEquals(what, emptyList<String>(), openNotes())
                // Before its uri is noted, the new file is still empty, and nobody knows whose it is.
                val name = if (last == "create done") "a (2)" else "a"
                if (last == "create done") assertEquals(0, content("a").size)
                assertEquals(what, setOf("a.wav", "$name.wav"), files())
                assertArrayEquals(what, expected, content(name))
                if (!died) break
                step++
            }
            assertTrue("$step steps", step >= 9)
        }
    }

    /** The incomplete copy is gone, and a new recording has its name and uri. */
    @Test
    fun onlyTheOwnIncompleteCopyIsRemoved() {
        refuseToRename()
        assertEquals(StorageError.TRIM_UNFINISHED, errorOf { trim(record(), TrimMode.REPLACE) })
        start()
        store.onStep = {
            if (it == "write") throw ProcessDeath()
            if (it == "rename") throw StorageException(StorageError.FAILED)
        }
        try {
            runBlocking { recovery.run() }
        } catch (_: ProcessDeath) {
        }
        assertEquals(2, files().size)
        val other = wavHeader(AudioFormat(), 1000) + ByteArray(1000)
        record(content = other)
        start()
        refuseToRename()
        runBlocking { recovery.run() }
        assertEquals(setOf("a.wav", "a (2).wav"), files())
        assertArrayEquals(other, content("a"))
        assertArrayEquals(expected, content("a (2)"))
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

    private fun changeFolder() = runBlocking { recovery.withFinished(store, { _, _ -> true }, FolderPath.ROOT) { } }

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
