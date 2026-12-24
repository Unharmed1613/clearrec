package eu.clearrec.app.record

import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.app.ApplicationExitInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.Settings
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingRepository
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.StoreProvider
import eu.clearrec.app.storage.assertFails
import eu.clearrec.app.storage.automation
import eu.clearrec.app.storage.bytes
import eu.clearrec.app.storage.clearTestRoot
import eu.clearrec.app.storage.context
import eu.clearrec.app.storage.grantedTree
import eu.clearrec.app.storage.names
import eu.clearrec.app.storage.openMainActivity
import eu.clearrec.app.storage.testRoot
import eu.clearrec.app.ui.elapsedMs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicBoolean

/** Recorder and Recovery with real files, but without the real microphone. */
class RecorderTest {
    private class FakeMicrophone(
        private val available: Boolean = true,
        private val sample: Short = 16384,
        private val onRead: (Int) -> Unit = {},
    ) : Microphone {
        private var reads = 0
        override val silenced = false
        override fun start() = available
        override fun read(samples: ShortArray): Int {
            onRead(++reads)
            samples.fill(sample)
            return samples.size
        }

        override fun readAvailable(samples: ShortArray) = 0
        override fun stop() = Unit
        override fun close() = Unit
    }

    /** Hands out files whose writes [onWrite] may fail with a real error of the system. */
    private class TroubledStore(private val store: RecordingStore, private val onWrite: (offset: Long) -> Unit) :
        RecordingStore by store {
        private val thread = HandlerThread("proxy").apply { start() }

        override suspend fun openWrite(ref: RecordingRef): ParcelFileDescriptor {
            val file = store.openWrite(ref)
            val output = FileOutputStream(file.fileDescriptor).channel
            val callback = object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = output.size()
                override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                    this@TroubledStore.onWrite(offset)
                    return output.write(ByteBuffer.wrap(data, 0, size), offset)
                }

                override fun onRelease() {
                    file.close()
                    thread.quitSafely()
                }
            }
            return context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_WRITE, callback, Handler(thread.looper))
        }
    }

    private class UnreachableStore(store: RecordingStore) : RecordingStore by store {
        override suspend fun openRead(ref: RecordingRef) = throw StorageException(StorageError.LOCATION_GONE)
        override suspend fun openWrite(ref: RecordingRef) = throw StorageException(StorageError.LOCATION_GONE)
    }

    private val notes = File(context.cacheDir, "notes-test")
    private val active = ActiveRecordings(notes)
    private val store = FileStore(testRoot, Uri::fromFile)
    private val name = "2026-12-20 14-32"
    private val time = LocalDateTime.of(2026, 12, 20, 14, 32)
    private lateinit var recorder: Recorder
    private val states = mutableListOf<RecorderState>()

    @Before
    @After
    fun clean() {
        clearTestRoot()
        notes.deleteRecursively()
    }

    private fun record(
        microphone: Microphone,
        store: RecordingStore = this.store,
        folder: FolderPath = FolderPath.ROOT,
        prepare: () -> Unit = {},
    ): RecorderState {
        recorder = Recorder(folder, { store }, active, microphone, now = { time }, inCall = { false }, onState = { states += it })
        prepare()
        return runBlocking { recorder.run() }
    }

    private fun stopAt(number: Int) = FakeMicrophone { if (it == number) recorder.stop() }

    private fun afterRestart() = ActiveRecordings(notes)
    private fun recoveryAfterRestart(store: RecordingStore = this.store) = Recovery(afterRestart(), endedBySystem = { false }) { store }
    private fun noteCount() = afterRestart().interrupted().size

    /** As if the app had crashed. */
    private suspend fun leaveInterrupted(store: RecordingStore, bytes: ByteArray, name: String = this.name): RecordingRef {
        val ref = store.createRecording(FolderPath.ROOT, name)
        store.openWrite(ref).use { FileOutputStream(it.fileDescriptor).write(bytes) }
        val left = afterRestart()
        left.save(left.register(ActiveRecording(store.location, "", ref.name, ref.uri.toString())))
        return ref
    }

    private fun unfinished(audioBytes: Int) = wavHeader(AudioFormat(), 0) + ByteArray(audioBytes) { 7 }

    private suspend fun RecordingStore.dataBytes(ref: RecordingRef) = parseWavHeader(bytes(ref))!!.dataBytes

    @Test
    fun aRecordingIsFinishedAndItsNoteRemoved() = runBlocking {
        val end = record(stopAt(3))
        val ref = (end as RecorderState.Finished).ref
        assertEquals(name, ref.name)
        assertEquals(3 * 8820L, store.dataBytes(ref))
        assertEquals(RecorderState.Recording(ref, 300, 0.5f), states.last())
        assertEquals(0, noteCount())
    }

    @Test
    fun tellsWhenNoSoundArrives() {
        record(FakeMicrophone(sample = 0) { if (it == 100) recorder.stop() })
        assertEquals(listOf(10_000L), states.filter { it is RecorderState.Recording && it.quiet }.map { it.elapsedMs() })
    }

    @Test
    fun withoutAudioNothingRemains() = runBlocking {
        assertEquals(RecorderState.Idle, record(FakeMicrophone()) { recorder.stop() })
        assertEquals(RecorderState.Failed(FailReason.MIC_BUSY), record(FakeMicrophone(available = false)))
        assertEquals(emptySet<String>(), store.names())
        assertEquals(0, noteCount())
    }

    @Test
    fun aMissingFolderDoesNotPreventRecording() {
        val end = record(stopAt(1), folder = FolderPath("gone"))
        assertEquals(FolderPath.ROOT, (end as RecorderState.Finished).ref.folder)
    }

    @Test
    fun aFullStorageKeepsWhatWasWritten() = runBlocking {
        val full = TroubledStore(store) { if (it > 100_000) throw ErrnoException("write", OsConstants.ENOSPC) }
        assertEquals(RecorderState.Failed(FailReason.STORAGE_FULL), record(FakeMicrophone(), full))
        val entry = store.listRecordings(FolderPath.ROOT).single()
        assertTrue("${entry.sizeBytes}", entry.sizeBytes > 88_000)
        assertEquals((entry.sizeBytes - 44) / 2 * 2, store.dataBytes(entry.ref))
        assertEquals(0, noteCount())
    }

    @Test
    fun aFileThatCannotBeCompletedIsLeftToTheRecovery() = runBlocking {
        var gone = false
        val removed = TroubledStore(store) { if (gone) throw ErrnoException("write", OsConstants.EIO) }
        val end = record(FakeMicrophone { if (it == 4) gone = true }, removed)
        assertEquals(RecorderState.Failed(FailReason.STORAGE_GONE), end)
        val ref = store.listRecordings(FolderPath.ROOT).single().ref
        assertEquals(0L, store.dataBytes(ref))
        val recovery = recoveryAfterRestart()
        recovery.run()
        assertEquals(listOf(Rescued(ref, bySystem = false)), recovery.rescued.value)
        assertEquals(3 * 8820L, store.dataBytes(ref))
    }

    @Test
    fun anInterruptedRecordingIsRepairedOnce() = runBlocking {
        val ref = leaveInterrupted(store, unfinished(1001))
        val recovery = recoveryAfterRestart()
        recovery.run()
        assertEquals(1000L, store.dataBytes(ref))
        assertEquals(listOf(Rescued(ref, bySystem = false)), recovery.rescued.value)
        recovery.acknowledgeRescued()
        assertEquals(0, noteCount())
        recoveryAfterRestart().run { run(); assertEquals(emptyList<Any>(), rescued.value) }
    }

    /** Each is judged by its own start. */
    @Test
    fun theRecoveryTellsWhichRecordingsTheSystemEnded() = runBlocking {
        val one = leaveInterrupted(store, unfinished(1000), "one")
        val process = afterRestart().interrupted().single().process
        assertEquals(Process.myPid(), process?.pid)
        delay(5)
        val two = leaveInterrupted(store, unfinished(1000), "two")
        val recovery = Recovery(afterRestart(), endedBySystem = { it == process }) { store }
        recovery.run()
        assertEquals(setOf(Rescued(one, bySystem = true), Rescued(two, bySystem = false)), recovery.rescued.value.toSet())
    }

    /** As when the card is removed, and Android later ends the idle app. */
    @Test
    fun whatFailedBeforeIsNotBlamedOnTheSystem() = runBlocking {
        var gone = false
        val removed = TroubledStore(store) { if (gone) throw ErrnoException("write", OsConstants.EIO) }
        record(FakeMicrophone { if (it == 4) gone = true }, removed)
        val failed = store.listRecordings(FolderPath.ROOT).single().ref
        val ended = leaveInterrupted(store, unfinished(1000), "ended")
        val recovery = Recovery(afterRestart(), endedBySystem = ::endedLaterByLowMemory) { store }
        recovery.run()
        assertEquals(setOf(Rescued(failed, bySystem = false), Rescued(ended, bySystem = true)), recovery.rescued.value.toSet())
        assertEquals(3 * 8820L, store.dataBytes(failed))
    }

    @SuppressLint("InlinedApi")
    private fun endedLaterByLowMemory(process: RecordingProcess): Boolean {
        val exit = ProcessExit(Process.myPid(), ApplicationExitInfo.REASON_LOW_MEMORY, 0, Instant.now().plusSeconds(60))
        return wasEndedBySystem(listOf(exit), process, updatedAt = Instant.EPOCH)
    }

    @Test
    fun aRecordingInterruptedUnderVersion1IsRescuedWithoutAReason() = runBlocking {
        val ref = store.createRecording(FolderPath.ROOT, name)
        store.openWrite(ref).use { FileOutputStream(it.fileDescriptor).write(unfinished(1000)) }
        notes.mkdirs()
        DataOutputStream(FileOutputStream(File(notes, "a"))).use { out ->
            out.writeByte(1)
            for (text in listOf(store.location, "", ref.name, ref.uri.toString())) out.writeUTF(text)
        }
        val recovery = Recovery(afterRestart(), endedBySystem = { true }) { store }
        recovery.run()
        assertEquals(listOf(Rescued(ref, bySystem = false)), recovery.rescued.value)
        assertEquals(1000L, store.dataBytes(ref))
        assertEquals(0, noteCount())
    }

    @Test
    fun notKnowingWhatEndedItDoesNotPreventTheRescue() = runBlocking {
        val ref = leaveInterrupted(store, unfinished(1000))
        var repaired = 0
        val recovery = Recovery(afterRestart(), onRepaired = { repaired++ }, endedBySystem = { error("test") }) { store }
        recovery.run()
        assertEquals(listOf(Rescued(ref, bySystem = false)), recovery.rescued.value)
        assertEquals(1, repaired)
    }

    @Test
    fun theExitsOfTheAppCanBeRead() {
        // The test run itself has ended the app before, at the latest when it was started.
        val exits = processExits(context)
        assertTrue("$exits", if (Build.VERSION.SDK_INT >= 30) exits.isNotEmpty() else exits.isEmpty())
    }

    @Test
    fun withoutANoteNothingHappens() = runBlocking {
        val ref = store.createRecording(FolderPath.ROOT, name)
        val recovery = recoveryAfterRestart()
        recovery.run()
        assertEquals(emptyList<Any>(), recovery.rescued.value)
        assertEquals(0, store.bytes(ref).size)
    }

    @Test
    fun anUnreachableLocationIsTriedAgain() = runBlocking {
        val ref = leaveInterrupted(store, unfinished(1000))
        recoveryAfterRestart(UnreachableStore(store)).run()
        assertEquals(1, noteCount())
        recoveryAfterRestart().run()
        assertEquals(1000L, store.dataBytes(ref))
        assertEquals(0, noteCount())
    }

    @Test
    fun aMissingFileAndAnEmptyOneAreForgotten() = runBlocking {
        store.delete(leaveInterrupted(store, unfinished(1000), "gone"))
        leaveInterrupted(store, unfinished(1), "empty")
        assertEquals(2, noteCount())
        val recovery = recoveryAfterRestart()
        recovery.run()
        assertEquals(emptySet<String>(), store.names())
        assertEquals(emptyList<Any>(), recovery.rescued.value)
        assertEquals(0, noteCount())
    }

    /** Repairing would delete it, as it has no audio at that moment. */
    @Test
    fun theRecoveryOnlyTouchesTheOldRecording() = runBlocking {
        val old = leaveInterrupted(store, unfinished(1000), "old")
        val recovery = Recovery(active, endedBySystem = { false }) { store }
        val end = record(FakeMicrophone {
            if (it == 1) runBlocking { recovery.run() }
            if (it == 2) recorder.stop()
        })
        assertEquals(listOf(Rescued(old, bySystem = false)), recovery.rescued.value)
        assertEquals(1000L, store.dataBytes(old))
        assertEquals(2 * 8820L, store.dataBytes((end as RecorderState.Finished).ref))
        assertEquals(0, noteCount())
    }

    @Test
    fun aChosenFolderIsFoundAgainByItsLocation() = runBlocking {
        testRoot.mkdirs()
        val stores = StoreProvider(context, Settings(context))
        val chosen = stores.at(grantedTree().toString())
        val ref = leaveInterrupted(chosen, unfinished(1000))
        Recovery(afterRestart(), endedBySystem = { false }, storeAt = stores::at).run()
        assertEquals(1000L, chosen.dataBytes(ref))
        assertEquals(0, noteCount())
    }

    @Test
    fun theDefaultLocationIsFoundAgain() = runBlocking {
        val default = FileStore.default(context)
        assertEquals(default.location, StoreProvider(context, Settings(context)).at(default.location).location)
    }

    @Test
    fun theRealMicrophoneDeliversAudioAndBuffersAtLeastTwoSeconds() {
        automation
            .grantRuntimePermission(context.packageName, RECORD_AUDIO)
        val samples = ShortArray(4410)
        SystemMicrophone(AudioFormat()).use { microphone ->
            assertTrue(microphone.start())
            assertEquals(samples.size, microphone.read(samples))
            // The storage hangs.
            Thread.sleep(2000)
            var waiting = 0
            while (true) {
                val count = microphone.readAvailable(samples)
                waiting += count
                if (count < samples.size) break
            }
            assertTrue("$waiting", waiting > 1.8 * 44_100)
            microphone.stop()
        }
    }

    @Test
    fun aRecordingThatIsDeletedMeanwhileIsNotFinished() {
        val end = record(FakeMicrophone {
            if (it == 3) assertTrue(File(testRoot, "$name.wav").delete())
            if (it == 5) recorder.stop()
        })
        assertEquals(RecorderState.Failed(FailReason.STORAGE_GONE), end)
        assertEquals(500L, (states.last() as RecorderState.Recording).elapsedMs)
        assertEquals(0, noteCount())
        assertTrue(active.live().isEmpty())
    }

    /** Not every storage reports an error for the open file. */
    @Test
    fun aRecordingThatIsGoneWithoutAnErrorIsNotFinished() {
        val deletedAtTheEnd = object : RecordingStore by store {
            override suspend fun openRead(ref: RecordingRef): ParcelFileDescriptor {
                store.delete(ref)
                return store.openRead(ref)
            }
        }
        assertEquals(RecorderState.Failed(FailReason.STORAGE_GONE), record(stopAt(3), deletedAtTheEnd))
        assertEquals(0, noteCount())
    }

    /** The file may be there after all, and it may hold audio. */
    @Test
    fun aFileThatOnlySeemsToBeGoneIsNotDeleted() = runBlocking {
        var broken = false
        val removed = TroubledStore(store) { if (broken) throw ErrnoException("write", OsConstants.EIO) }
        val hidden = object : RecordingStore by removed {
            override suspend fun openRead(ref: RecordingRef) = throw StorageException(StorageError.NOT_FOUND)
        }
        val end = record(FakeMicrophone { if (it == 4) broken = true }, hidden)
        assertEquals(RecorderState.Failed(FailReason.STORAGE_GONE), end)
        assertTrue(store.listRecordings(FolderPath.ROOT).single().sizeBytes >= 44 + 3 * 8820)
        assertEquals(0, noteCount())
    }

    @Test
    fun onlyAMissingFileCountsAsDeleted() {
        val opened = mutableListOf<ParcelFileDescriptor>()
        val watched = object : RecordingStore by store {
            override suspend fun openRead(ref: RecordingRef) = store.openRead(ref).also { opened += it }
        }
        assertTrue(record(stopAt(1), watched) is RecorderState.Finished)
        assertFalse(opened.single().fileDescriptor.valid())

        val unreadable = object : RecordingStore by store {
            override suspend fun openRead(ref: RecordingRef) = throw StorageException(StorageError.LOCATION_GONE)
        }
        // Kept, but it can be neither listed nor named now.
        assertEquals(RecorderState.Failed(FailReason.LOCATION_UNREACHABLE), record(stopAt(1), unreadable))
        assertEquals(2, runBlocking { store.listRecordings(FolderPath.ROOT) }.count { it.durationMs == 100L })
    }

    /** As if the memory card was taken out: what is missing is repaired once it is back. */
    @Test
    fun anUnreachableLocationIsToldAndTheRecordingRepairedLater() = runBlocking {
        var gone = false
        val removed = object : RecordingStore by TroubledStore(store, { if (gone) throw ErrnoException("write", OsConstants.EIO) }) {
            override suspend fun openRead(ref: RecordingRef) = throw StorageException(StorageError.LOCATION_GONE)
        }
        val end = record(FakeMicrophone { if (it == 4) gone = true }, removed)
        assertEquals(RecorderState.Failed(FailReason.LOCATION_UNREACHABLE), end)
        assertEquals(1, noteCount())
        recoveryAfterRestart().run()
        assertEquals(3 * 8820L, store.dataBytes(store.listRecordings(FolderPath.ROOT).single().ref))
    }

    /** The recording has its file, but is not registered yet when the folder is to be changed. */
    @Test
    fun aStartingRecordingProtectsItsFolder() = runBlocking {
        val folder = store.createFolder(FolderPath.ROOT, "f")
        val created = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val audio = CompletableDeferred<Unit>()
        val slow = object : RecordingStore by store {
            override suspend fun createRecording(folder: FolderPath, name: String): RecordingRef =
                store.createRecording(folder, name).also {
                    created.complete(Unit)
                    go.await()
                }
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).build()
        try {
            val repository = RecordingRepository(db, Recovery(active, endedBySystem = { false }) { store }) { store }
            recorder = Recorder(folder, { slow }, active, FakeMicrophone { Thread.sleep(20) }, inCall = { false }, onState = { audio.complete(Unit) })
            val recording = async(Dispatchers.IO) { recorder.run() }
            created.await()
            val renaming = async { runCatching { repository.renameFolder(folder, "g") } }
            delay(500)
            assertTrue(renaming.isActive)
            go.complete(Unit)
            assertEquals(StorageError.IN_USE, (renaming.await().exceptionOrNull() as StorageException).error)
            assertFails(StorageError.IN_USE) { repository.deleteFolder(folder) }
            audio.await()
            recorder.stop()
            val ref = (recording.await() as RecorderState.Finished).ref
            assertEquals(folder, ref.folder)
            assertTrue(store.dataBytes(ref) > 0)
            assertEquals(FolderPath("g"), repository.renameFolder(folder, "g"))
        } finally {
            // Otherwise a failure would wait for them forever.
            go.complete(Unit)
            recorder.stop()
            db.close()
        }
    }

    @Test
    fun onlyDamagedNotesAreDropped() = runBlocking {
        File(notes, "unreadable").mkdirs()
        File(notes, "damaged").writeBytes(ByteArray(3))
        recoveryAfterRestart().run()
        assertEquals(listOf("unreadable"), notes.list()!!.toList())
    }

    /** Resume and Pause so close together that the recorder never leaves the pause. */
    @Test
    fun theDeviceMaySleepDuringAPauseOnly() = runBlocking {
        val lock = RecordingWakeLock(context)
        val held = mutableListOf<Boolean>()
        val paused = CompletableDeferred<Unit>()
        lock.acquire()
        recorder = Recorder(FolderPath.ROOT, { store }, active, FakeMicrophone { Thread.sleep(20) }, inCall = { false }, onState = {
            lock.follow(it)
            held += lock.isHeld
            if (it is RecorderState.Paused) paused.complete(Unit) else if (!paused.isCompleted) recorder.pause()
        })
        val recording = async(Dispatchers.IO) { recorder.run() }
        paused.await()
        assertEquals(listOf(true, false), held.toList())
        repeat(20) {
            recorder.resume()
            recorder.pause()
            delay(100)
            assertFalse(lock.isHeld)
        }
        recorder.resume()
        delay(300)
        assertTrue(lock.isHeld)
        recorder.stop()
        recording.await()
        lock.release()
    }

    @Test
    fun aCallPausesUntilResumed() = runBlocking {
        val lock = RecordingWakeLock(context)
        val inCall = AtomicBoolean()
        val state = MutableStateFlow<RecorderState>(RecorderState.Idle)
        val microphone = FakeMicrophone { Thread.sleep(20) }
        lock.acquire()
        recorder = Recorder(FolderPath.ROOT, { store }, active, microphone, inCall = inCall::get, onState = {
            lock.follow(it)
            state.value = it
        })
        val recording = async(Dispatchers.IO) { recorder.run() }
        try {
            withTimeout(5000) { state.first { it is RecorderState.Recording } }
            assertTrue(lock.isHeld)
            inCall.set(true)
            val paused = withTimeout(5000) { state.first { it is RecorderState.Paused } } as RecorderState.Paused
            assertTrue(paused.byCall)
            assertFalse(lock.isHeld)
            val file = File(testRoot, "${paused.ref.name}.wav")
            val size = file.length()
            assertEquals(44 + AudioFormat().msToBytes(paused.elapsedMs), size)
            delay(300)
            assertEquals(size, file.length())
            recorder.resume()
            // The call goes on, but is not a reason to pause any more.
            withTimeout(5000) { state.first { it is RecorderState.Recording && it.elapsedMs > paused.elapsedMs + 2500 } }
            assertTrue(lock.isHeld)
            assertTrue("${file.length()}", file.length() > size)
        } finally {
            recorder.stop()
            recording.await()
            lock.release()
        }
        assertTrue(recording.await() is RecorderState.Finished)
    }

    /** With the app's own objects and the default location, as nothing else is wired up. */
    @Test
    fun theRecoveryAlsoRunsWhenTheAppComesToTheForeground() = runBlocking {
        val app = context.applicationContext as ClearRecApp
        val default = FileStore.default(context)
        val ref = default.createRecording(FolderPath.ROOT, "clearrec-test")
        try {
            default.openWrite(ref).use { FileOutputStream(it.fileDescriptor).write(unfinished(1000)) }
            // Not through the app's own instance, which has been running for a while.
            ActiveRecordings(File(context.filesDir, "active-recording")).run {
                save(register(ActiveRecording(default.location, "", ref.name, ref.uri.toString())))
            }
            delay(500)
            assertEquals(0L, default.dataBytes(ref))
            val activity = openMainActivity()
            withTimeout(10_000) { app.recovery.rescued.first { all -> all.any { it.ref == ref } } }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.finish() }
            assertEquals(1000L, default.dataBytes(ref))
            assertEquals(0, app.activeRecordings.interrupted().size)
        } finally {
            default.delete(ref)
            app.recovery.acknowledgeRescued()
        }
    }
}
