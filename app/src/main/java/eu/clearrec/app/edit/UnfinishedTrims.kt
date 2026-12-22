package eu.clearrec.app.edit

import android.util.Log
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.NOTE_TEMPORARY
import eu.clearrec.app.record.saveNote
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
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
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "UnfinishedTrims"

/**
 * What is needed to end a trim after a restart. The temporary file has [id] in its name; the
 * others describe the original. [replaces]: the temporary file is complete and is to take the
 * place of the original, which may be deleted already.
 */
data class TrimNote(
    val id: String,
    val location: String,
    val folder: String,
    val name: String,
    val uri: String,
    val sizeBytes: Long,
    val modified: Long,
    val replaces: Boolean = false,
)

/**
 * Notes in [dir], one file each, from before a temporary file is created until it has its final
 * name or is deleted. [recordings] has the lock of each location.
 */
class UnfinishedTrims(
    private val dir: File,
    private val recordings: ActiveRecordings,
    private val storeAt: (location: String) -> RecordingStore,
) {
    /** Ids of those this process is still working on. */
    private val live = ConcurrentHashMap.newKeySet<String>()
    private val _settled = MutableStateFlow(0)

    /** Goes up when files may have changed because a trim was ended after a restart. */
    val settled: StateFlow<Int> = _settled.asStateFlow()

    /** Only then may the temporary file be created. Not left to the recovery until [release]. */
    fun begin(store: RecordingStore, original: RecordingEntry): TrimNote {
        val ref = original.ref
        val note = TrimNote(
            UUID.randomUUID().toString(), store.location, ref.folder.toString(), ref.name, ref.uri.toString(),
            original.sizeBytes, original.modified.toEpochMilli(),
        )
        live += note.id
        try {
            save(note)
        } catch (e: IOException) {
            live -= note.id
            throw e
        }
        return note
    }

    /** To be called when the temporary file is complete, before the original is deleted. */
    fun replaces(note: TrimNote): TrimNote = note.copy(replaces = true).also(::save)

    /** The temporary file has its final name or is gone. */
    fun remove(note: TrimNote) {
        File(dir, note.id).delete()
        live -= note.id
    }

    /** If there still is a note, it is left to the recovery. */
    fun release(note: TrimNote) {
        live -= note.id
    }

    /** Never throws. What cannot be reached now is kept for the next call. */
    suspend fun settleAll() = withContext(Dispatchers.IO) {
        for (note in interrupted()) {
            try {
                recordings.locked(note.location) { settle(note, storeAt(note.location)) }
                _settled.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Interrupted trim not ended, tried again later", e)
            }
        }
    }

    /**
     * For changes within the lock of the location: [affects] gets the folder and the id of each
     * temporary file. Throws if one of them cannot be dealt with now.
     */
    internal suspend fun settle(store: RecordingStore, affects: (folder: FolderPath, id: String) -> Boolean) {
        for (note in all()) {
            if (note.location != store.location || !affects(FolderPath.parse(note.folder), note.id)) continue
            if (note.id in live) throw StorageException(StorageError.IN_USE)
            settle(note, store)
        }
    }

    /** For the trim itself, when something went wrong. */
    internal suspend fun settleNow(note: TrimNote, store: RecordingStore): RecordingRef? =
        recordings.locked(note.location) { settle(note, store) }

    /**
     * Only within the lock of the location. If the original is certainly gone, the complete
     * temporary file takes its place and is returned. Otherwise the original stays and the
     * temporary file is deleted.
     */
    internal suspend fun settle(note: TrimNote, store: RecordingStore): RecordingRef? {
        if (!File(dir, note.id).exists()) return null
        val folder = FolderPath.parse(note.folder)
        val temporary = store.findById(folder, note.id).map { it.ref }
        var replacement: RecordingRef? = null
        if (temporary.isNotEmpty() && note.replaces && !store.hasOriginal(note, folder)) {
            // More than one should not exist, but none of them may stay hidden.
            replacement = temporary.map { store.rename(it, note.name) }.first()
        } else {
            temporary.forEach { store.delete(it) }
        }
        remove(note)
        return replacement
    }

    /** Another file may have got its name, and with it its uri. */
    private suspend fun RecordingStore.hasOriginal(note: TrimNote, folder: FolderPath) = listRecordings(folder).any {
        it.ref.uri.toString() == note.uri && it.sizeBytes == note.sizeBytes &&
            it.modified.toEpochMilli() == note.modified
    }

    internal fun interrupted(): List<TrimNote> = all().filterNot { it.id in live }

    private fun all(): List<TrimNote> =
        dir.listFiles().orEmpty().filter { !it.name.endsWith(NOTE_TEMPORARY) }.mapNotNull(::read)

    private fun save(note: TrimNote) = saveNote(File(dir, note.id)) {
        writeUTF(note.location)
        writeUTF(note.folder)
        writeUTF(note.name)
        writeUTF(note.uri)
        writeLong(note.sizeBytes)
        writeLong(note.modified)
        writeBoolean(note.replaces)
    }

    /** Kept even if it is damaged: it may stand for the only copy. */
    private fun read(file: File): TrimNote? = try {
        DataInputStream(FileInputStream(file)).use {
            TrimNote(
                file.name, it.readUTF(), it.readUTF(), it.readUTF(), it.readUTF(),
                it.readLong(), it.readLong(), it.readBoolean(),
            )
        }
    } catch (e: IOException) {
        // Gone means that it was just dealt with.
        if (file.exists()) Log.w(TAG, "Note not readable", e)
        null
    }
}
