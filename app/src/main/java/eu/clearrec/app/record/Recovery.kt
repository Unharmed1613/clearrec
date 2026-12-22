package eu.clearrec.app.record

import android.net.Uri
import android.util.Log
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "Recovery"

/** Everything needed to find the file of a recording again after a restart. */
data class ActiveRecording(val location: String, val folder: String, val name: String, val uri: String)

/**
 * Notes in [dir], one file each, which recordings are not finished. More than one is possible:
 * an interrupted one may wait for its SD card while the next is being made.
 */
class ActiveRecordings(private val dir: File) {
    class Note internal constructor(internal val file: File, val recording: ActiveRecording?)

    /** Being recorded by this process right now. */
    private val live = ConcurrentHashMap<File, ActiveRecording>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Keeps creating and registering a recording apart from repairing others there. Separate
     * for each location, so that a slow provider does not delay recordings elsewhere.
     */
    suspend fun <T> locked(location: String, block: suspend () -> T): T =
        locks.computeIfAbsent(location) { Mutex() }.withLock { block() }

    /** Protects the file from being repaired, until [remove] or [release]. */
    fun register(recording: ActiveRecording): Note {
        // The file is new, so whatever an older note of the same name meant is gone.
        for (old in all()) if (old.recording?.uri == recording.uri) remove(old)
        val note = Note(File(dir, UUID.randomUUID().toString()), recording)
        live[note.file] = recording
        return note
    }

    /** From here on the recording is found after a restart. Atomic. */
    fun save(note: Note) {
        val recording = requireNotNull(note.recording)
        Files.createDirectories(dir.toPath())
        val temporary = File(dir, note.file.name + TEMPORARY)
        FileOutputStream(temporary).use { file ->
            DataOutputStream(file).apply {
                writeUTF(recording.location)
                writeUTF(recording.folder)
                writeUTF(recording.name)
                writeUTF(recording.uri)
                flush()
            }
            file.fd.sync()
        }
        Files.move(temporary.toPath(), note.file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        try {
            FileChannel.open(dir.toPath(), READ).use { it.force(true) }
        } catch (_: IOException) {
            // Only makes the new name last sooner; not every system can do it.
        }
    }

    /** The recording is complete or gone. */
    fun remove(note: Note) {
        note.file.delete()
        live.remove(note.file)
    }

    /** No longer being recorded, but not complete either: left to the recovery. */
    fun release(note: Note) {
        live.remove(note.file)
    }

    fun isLive(uri: String): Boolean = live.values.any { it.uri == uri }

    /** Without those being recorded right now. [Note.recording] is null if it cannot be read. */
    fun interrupted(): List<Note> = all().filterNot { live.containsKey(it.file) }

    private fun all(): List<Note> = dir.listFiles().orEmpty()
        .filter { !it.name.endsWith(TEMPORARY) }
        .map { Note(it, read(it)) }

    private fun read(file: File): ActiveRecording? = try {
        DataInputStream(FileInputStream(file)).use {
            ActiveRecording(it.readUTF(), it.readUTF(), it.readUTF(), it.readUTF())
        }
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val TEMPORARY = ".tmp"
    }
}

/** Turns interrupted recordings into normal ones. [storeAt] gives the store of a location. */
class Recovery(private val active: ActiveRecordings, private val storeAt: (location: String) -> RecordingStore) {
    private val running = Mutex()
    private val _rescued = MutableStateFlow<List<RecordingRef>>(emptyList())

    /** For the notice to the user, until acknowledged. */
    val rescued: StateFlow<List<RecordingRef>> = _rescued.asStateFlow()

    fun acknowledgeRescued() {
        _rescued.value = emptyList()
    }

    /** Never throws. What cannot be reached now is kept for the next call. */
    suspend fun run() = running.withLock {
        withContext(Dispatchers.IO) {
            for (note in active.interrupted()) {
                val recording = note.recording
                if (recording == null) {
                    Log.w(TAG, "Unreadable note dropped")
                    active.remove(note)
                    continue
                }
                try {
                    active.locked(recording.location) { recover(note, recording) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Interrupted recording not repaired, tried again at the next start", e)
                }
            }
        }
    }

    private suspend fun recover(note: ActiveRecordings.Note, recording: ActiveRecording) {
        // Otherwise the interrupted file is gone and a new recording took its name.
        if (!active.isLive(recording.uri)) {
            val store = storeAt(recording.location)
            val ref = findInterrupted(store, recording)
            if (ref != null && repair(store, ref)) _rescued.update { it + ref }
        }
        active.remove(note)
    }

    companion object {
        /** Null if the file is certainly gone. Throws [StorageException] if that is unknown. */
        suspend fun findInterrupted(store: RecordingStore, marker: ActiveRecording): RecordingRef? {
            val ref = RecordingRef(FolderPath.parse(marker.folder), marker.name, Uri.parse(marker.uri))
            return try {
                store.openRead(ref).close()
                ref
            } catch (e: StorageException) {
                if (e.error != StorageError.NOT_FOUND) throw e
                null
            }
        }

        /** True if the recording was rescued, false if it was complete or had no audio. */
        suspend fun repair(store: RecordingStore, ref: RecordingRef): Boolean {
            val result = store.openWrite(ref).use {
                repairWav(FileInputStream(it.fileDescriptor).channel, FileOutputStream(it.fileDescriptor).channel)
            }
            if (result == Repair.EMPTY) store.delete(ref)
            return result == Repair.REPAIRED
        }
    }
}
