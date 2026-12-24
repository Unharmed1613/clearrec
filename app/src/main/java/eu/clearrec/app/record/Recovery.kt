package eu.clearrec.app.record

import android.net.Uri
import android.os.Process
import android.util.Log
import eu.clearrec.app.edit.TrimNote
import eu.clearrec.app.edit.UnfinishedTrims
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.UnfinishedRecordings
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
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.UTFDataFormatException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "Recovery"

/** Everything needed to find the file of a recording again after a restart. */
data class ActiveRecording(val location: String, val folder: String, val name: String, val uri: String)

/** The process that makes a recording, and since when. */
data class RecordingProcess(val pid: Int, val startedAt: Instant)

/**
 * Notes in [dir], one file each, which recordings are not finished. More than one is possible:
 * an interrupted one may wait for its SD card while the next is being made.
 */
class ActiveRecordings(private val dir: File, private val pid: Int = Process.myPid()) {
    /**
     * [recording] is null if the note cannot be read: for good if [damaged], else for now.
     * [process] is null if that is not known, or if the recording ended before its process did.
     */
    class Note internal constructor(
        internal val file: File,
        val recording: ActiveRecording?,
        val process: RecordingProcess? = null,
        val damaged: Boolean = false,
    )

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
        val note = Note(File(dir, UUID.randomUUID().toString()), recording, RecordingProcess(pid, Instant.now()))
        live[note.file] = recording
        return note
    }

    /** From here on the recording is found after a restart. Atomic. */
    fun save(note: Note) = save(note, note.process)

    private fun save(note: Note, process: RecordingProcess?) {
        val recording = requireNotNull(note.recording)
        saveNote(note.file) {
            writeUTF(recording.location)
            writeUTF(recording.folder)
            writeUTF(recording.name)
            writeUTF(recording.uri)
            writeProcess(process)
        }
    }

    /** The recording is complete or gone. */
    fun remove(note: Note) {
        note.file.delete()
        live.remove(note.file)
    }

    /** The access to [location] must not be given up. A note that cannot be read now may be about any. */
    fun needs(location: String): Boolean =
        all().any { if (it.recording == null) !it.damaged else it.recording.location == location }

    /** False if it was dealt with since it was listed. */
    fun isOpen(note: Note): Boolean = note.file.exists()

    /**
     * No longer being recorded, but not complete either: left to the recovery. The process has
     * nothing to do with it any more, whatever ends it later. Never throws.
     */
    fun release(note: Note) {
        try {
            // Not brought back if it is gone.
            if (note.file.exists()) save(note, process = null)
        } catch (e: Exception) {
            // The old one is as good for the rescue.
            Log.w(TAG, "End of the recording not noted", e)
            File(note.file.path + NOTE_TEMPORARY).delete()
        }
        live.remove(note.file)
    }

    fun isLive(uri: String): Boolean = live().any { it.uri == uri }

    /** Being recorded right now. */
    fun live(): Collection<ActiveRecording> = live.values

    /** Without those being recorded right now. */
    fun interrupted(): List<Note> = all().filterNot { live.containsKey(it.file) }

    private fun all(): List<Note> = dir.listFiles().orEmpty()
        .filter { !it.name.endsWith(NOTE_TEMPORARY) }
        .map(::read)

    private fun read(file: File): Note = try {
        readNote(file) { version ->
            val recording = ActiveRecording(readUTF(), readUTF(), readUTF(), readUTF())
            Note(file, recording, if (version >= 2) readProcess() else null)
        }
    } catch (_: EOFException) {
        Note(file, null, damaged = true)
    } catch (_: UTFDataFormatException) {
        Note(file, null, damaged = true)
    } catch (_: IOException) {
        Note(file, null)
    }

    private fun DataOutputStream.writeProcess(process: RecordingProcess?) {
        writeInt(process?.pid ?: NO_PROCESS)
        writeLong(process?.startedAt?.toEpochMilli() ?: 0)
    }

    /** The rescue can do without it. */
    private fun DataInputStream.readProcess(): RecordingProcess? = try {
        RecordingProcess(readInt(), Instant.ofEpochMilli(readLong())).takeIf { it.pid != NO_PROCESS }
    } catch (_: EOFException) {
        null
    }

    private companion object {
        const val NO_PROCESS = 0
    }
}

/** Ends the names of notes that are just being written; they do not count. */
internal const val NOTE_TEMPORARY = ".tmp"

/**
 * The first byte of every note. To be raised when the fields of any kind of note change.
 * Version 2 adds the process to those about recordings.
 */
private const val NOTE_VERSION = 2

/**
 * Throws [EOFException] or [UTFDataFormatException] if the note is damaged. One of a newer version
 * is not: it only cannot be read by this one, so it has to stay. [read] gets the version.
 */
internal fun <T> readNote(file: File, read: DataInputStream.(version: Int) -> T): T =
    DataInputStream(FileInputStream(file)).use {
        val version = it.readUnsignedByte()
        if (version == 0) throw UTFDataFormatException("Not a note")
        if (version > NOTE_VERSION) throw IOException("Note of version $version")
        read(it, version)
    }

/** Writes or replaces [file]. Afterwards it lasts, also after a power failure. Atomic. */
internal fun saveNote(file: File, write: DataOutputStream.() -> Unit) {
    val dir = file.absoluteFile.parentFile!!.toPath()
    Files.createDirectories(dir)
    val temporary = File(file.path + NOTE_TEMPORARY)
    FileOutputStream(temporary).use { stream ->
        DataOutputStream(stream).apply { writeByte(NOTE_VERSION) }.apply(write).flush()
        stream.fd.sync()
    }
    Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    try {
        FileChannel.open(dir, READ).use { it.force(true) }
    } catch (e: IOException) {
        // Only makes the new name last sooner; not every system can do it.
        Log.w(TAG, "Folder of the notes not synced", e)
    }
}

/** [bySystem]: it was Android that ended the recording. */
data class Rescued(val ref: RecordingRef, val bySystem: Boolean)

/**
 * Turns interrupted recordings into normal ones and ends interrupted [trims]. [storeAt] gives the
 * store of a location. [onRepaired] is called without its lock when a recording there no longer
 * waits for the recovery. [endedBySystem] tells whether Android ended the process while it recorded.
 */
class Recovery(
    private val active: ActiveRecordings,
    private val trims: UnfinishedTrims? = null,
    private val onRepaired: suspend (location: String) -> Unit = {},
    private val endedBySystem: (RecordingProcess) -> Boolean = { false },
    private val storeAt: (location: String) -> RecordingStore,
) : UnfinishedRecordings {
    private val running = Mutex()
    private val _rescued = MutableStateFlow<List<Rescued>>(emptyList())

    /** For the notice to the user, until acknowledged. */
    val rescued: StateFlow<List<Rescued>> = _rescued.asStateFlow()

    fun acknowledgeRescued() {
        _rescued.value = emptyList()
    }

    /** Never throws. What cannot be reached now is kept for the next call. */
    suspend fun run() = running.withLock {
        withContext(Dispatchers.IO) {
            for (note in active.interrupted()) {
                val recording = note.recording
                if (recording == null) {
                    Log.w(TAG, if (note.damaged) "Damaged note dropped" else "Note not readable now")
                    if (note.damaged) active.remove(note)
                    continue
                }
                try {
                    val store = storeAt(recording.location)
                    val ref = active.locked(recording.location) { recover(note, recording, store) }
                    if (ref != null) _rescued.update { it + Rescued(ref, isBySystem(note.process)) }
                    onRepaired(recording.location)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Interrupted recording not repaired, tried again later", e)
                }
            }
            trims?.settleAll()
        }
    }

    /** Only for the notice, so nothing may fail because of it. */
    private fun isBySystem(process: RecordingProcess?): Boolean = try {
        process != null && endedBySystem(process)
    } catch (e: Exception) {
        Log.w(TAG, "Not known what ended the recording", e)
        false
    }

    /** Repairs without a notice: the user has just found the recording, and its ref may change. */
    override suspend fun <T> withFinished(
        store: RecordingStore,
        affects: (folder: FolderPath, uri: String) -> Boolean,
        below: FolderPath?,
        change: suspend () -> T,
    ): T {
        val ended = mutableListOf<Pair<TrimNote, Boolean>>()
        try {
            return locked(store, affects, below, { note, replaced -> ended += note to replaced }, change)
        } finally {
            trims?.tellEnded(ended)
        }
    }

    private suspend fun <T> locked(
        store: RecordingStore,
        affects: (folder: FolderPath, uri: String) -> Boolean,
        below: FolderPath?,
        onTrimEnded: (TrimNote, Boolean) -> Unit,
        change: suspend () -> T,
    ): T = active.locked(store.location) {
        fun ActiveRecording.isAffected() = location == store.location && affects(FolderPath.parse(folder), uri)

        withContext(Dispatchers.IO) {
            // First these: a recording that ends without being completed leaves a note.
            if (active.live().any { it.isAffected() }) throw StorageException(StorageError.IN_USE)
            val notes = active.interrupted()
            // It may be about what is to be changed. One that is gone by now was just completed.
            if (notes.any { it.recording == null && !it.damaged && active.isOpen(it) }) {
                throw StorageException(StorageError.FAILED)
            }
            for (note in notes) {
                note.recording?.takeIf { it.isAffected() }?.let { recover(note, it, store) }
            }
            // A temporary file may be the only copy, so its folder must not be renamed.
            if (below != null) trims?.settle(store, below, onTrimEnded)
        }
        change()
    }

    /** Only within the lock of the location. Returns the recording if it was rescued. */
    private suspend fun recover(
        note: ActiveRecordings.Note,
        recording: ActiveRecording,
        store: RecordingStore,
    ): RecordingRef? {
        if (!active.isOpen(note)) return null
        // Otherwise the interrupted file is gone and a new recording took its name.
        val ref = if (active.isLive(recording.uri)) null else findInterrupted(store, recording)
        val rescued = ref?.takeIf { repair(store, it) }
        active.remove(note)
        return rescued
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
