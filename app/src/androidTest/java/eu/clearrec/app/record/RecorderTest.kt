package eu.clearrec.app.record

import android.Manifest.permission.RECORD_AUDIO
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.data.Settings
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.StoreProvider
import eu.clearrec.app.storage.automation
import eu.clearrec.app.storage.bytes
import eu.clearrec.app.storage.clearTestRoot
import eu.clearrec.app.storage.context
import eu.clearrec.app.storage.grantedTree
import eu.clearrec.app.storage.names
import eu.clearrec.app.storage.testRoot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.time.LocalDateTime

/** Recorder and Recovery with real files, but without the real microphone. */
class RecorderTest {
    private class FakeMicrophone(private val available: Boolean = true, private val onRead: (Int) -> Unit = {}) :
        Microphone {
        private var reads = 0
        override val silenced = false
        override fun start() = available
        override fun read(samples: ShortArray): Int {
            onRead(++reads)
            samples.fill(16384)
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
        recorder = Recorder(folder, { store }, active, microphone, now = { time }, onState = { states += it })
        prepare()
        return runBlocking { recorder.run() }
    }

    private fun stopAt(number: Int) = FakeMicrophone { if (it == number) recorder.stop() }

    private fun afterRestart() = ActiveRecordings(notes)
    private fun recoveryAfterRestart(store: RecordingStore = this.store) = Recovery(afterRestart()) { store }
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
        assertEquals(listOf(ref), recovery.rescued.value)
        assertEquals(3 * 8820L, store.dataBytes(ref))
    }

    @Test
    fun anInterruptedRecordingIsRepairedOnce() = runBlocking {
        val ref = leaveInterrupted(store, unfinished(1001))
        val recovery = recoveryAfterRestart()
        recovery.run()
        assertEquals(1000L, store.dataBytes(ref))
        assertEquals(listOf(ref), recovery.rescued.value)
        recovery.acknowledgeRescued()
        assertEquals(0, noteCount())
        recoveryAfterRestart().run { run(); assertEquals(emptyList<Any>(), rescued.value) }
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
        val recovery = Recovery(active) { store }
        val end = record(FakeMicrophone {
            if (it == 1) runBlocking { recovery.run() }
            if (it == 2) recorder.stop()
        })
        assertEquals(listOf(old), recovery.rescued.value)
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
        Recovery(afterRestart(), stores::at).run()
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
}
