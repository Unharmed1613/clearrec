package eu.clearrec.app.edit

import android.util.Log
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.NOTE_TEMPORARY
import eu.clearrec.app.record.saveNote
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.StoredFile
import eu.clearrec.app.storage.syncFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.UTFDataFormatException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "UnfinishedTrims"

private const val COPY_BYTES = 256 * 1024

/**
 * What is needed to end a trim after a restart. The temporary file has [id] in its name. [uri],
 * [sizeBytes] and [modified] describe the original.
 *
 * [replaces]: the temporary file is complete and is to take the place of the original, which may
 * be deleted already; the values that start with "temporary" describe it from then on. [deleted]:
 * the original certainly is, so the temporary file is the only copy.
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
    val temporaryUri: String = "",
    val temporaryBytes: Long = 0,
    val temporaryModified: Long = 0,
    val deleted: Boolean = false,
)

/** What is on the storage once a trim has ended. */
internal sealed interface TrimOutcome {
    /** The original is still there and the temporary file gone. */
    data object Original : TrimOutcome

    /** The original is gone, and [ref] has taken its place. */
    data class Replaced(val ref: RecordingRef) : TrimOutcome

    /** Neither the original nor what replaces it can be found. The note is kept. */
    data object Unknown : TrimOutcome
}

/**
 * Notes in [dir], one file each, from before a temporary file is created until it has its final
 * name or is deleted. [recordings] has the lock of each location. [onEnded] is called without
 * that lock when [settleAll] has ended a trim.
 */
class UnfinishedTrims(
    private val dir: File,
    private val recordings: ActiveRecordings,
    private val onEnded: suspend (note: TrimNote, replaced: Boolean) -> Unit = { _, _ -> },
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

    /** To be called when [temporary] is complete, before the original is deleted. */
    fun replaces(note: TrimNote, temporary: StoredFile): TrimNote = note.copy(
        replaces = true, temporaryUri = temporary.ref.uri.toString(),
        temporaryBytes = temporary.sizeBytes, temporaryModified = temporary.modified.toEpochMilli(),
    ).also(::save)

    /** The temporary file has its final name or is gone. */
    fun remove(note: TrimNote) {
        file(note.id).delete()
        live -= note.id
    }

    /** If there still is a note, it is left to the recovery. */
    fun release(note: TrimNote) {
        live -= note.id
    }

    /** A recording in [location] may exist only as a temporary file there. */
    fun isPending(location: String): Boolean = readable().any { it.replaces && it.location == location }

    /** The access to [location] must not be given up. A note that cannot be read may be about any. */
    fun needs(location: String): Boolean = ids().any { id ->
        try {
            read(id)?.location == location
        } catch (_: IOException) {
            true
        }
    }

    /** Never throws. What cannot be reached now is kept for the next call. */
    suspend fun settleAll() = withContext(Dispatchers.IO) {
        for (found in readable()) {
            if (found.id in live) continue
            try {
                val store = storeAt(found.location)
                // Another call may have been faster, or a trim just failed.
                val (note, outcome) = recordings.locked(found.location) {
                    val now = read(found.id)?.takeIf { it.id !in live } ?: return@locked null
                    now to tryToSettle(now, store)
                } ?: continue
                val ended = if (outcome == null) copyInstead(note, store) else outcome
                if (ended == TrimOutcome.Unknown) {
                    Log.w(TAG, "Neither the original nor its replacement found, tried again later")
                    continue
                }
                _settled.update { it + 1 }
                onEnded(note, ended is TrimOutcome.Replaced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Interrupted trim not ended, tried again later", e)
            }
        }
    }

    /** Null if the temporary file is the only copy, but the provider refuses to rename it. */
    private suspend fun tryToSettle(note: TrimNote, store: RecordingStore): TrimOutcome? = try {
        settle(note, store)
    } catch (e: StorageException) {
        val refused = e.error in listOf(StorageError.FAILED, StorageError.NO_ACCESS, StorageError.CANNOT_RENAME)
        if (!refused || read(note.id)?.deleted != true) throw e
        Log.w(TAG, "Temporary file not renamed, copied instead", e)
        // Until the copy is there, its folder has to stay.
        live += note.id
        null
    }

    /** Without the lock of the location, because it may take long and a recording must not wait. */
    private suspend fun copyInstead(note: TrimNote, store: RecordingStore): TrimOutcome = try {
        val temporary = temporary(note, store).firstOrNull() ?: throw StorageException(StorageError.NOT_FOUND)
        val copy = store.createRecording(temporary.folder, note.name)
        try {
            copy(store, temporary, copy, note.temporaryBytes)
        } catch (e: Exception) {
            withContext(NonCancellable) { store.delete(copy) }
            throw e
        }
        store.setModified(copy, Instant.ofEpochMilli(note.temporaryModified))
        // Now the temporary file is only a leftover, also after a restart.
        val leftover = note.copy(replaces = false, deleted = false)
        save(leftover)
        try {
            recordings.locked(note.location) { settle(leftover, store) }
        } catch (e: StorageException) {
            Log.w(TAG, "Copied temporary file not deleted, tried again later", e)
        }
        TrimOutcome.Replaced(copy)
    } finally {
        live -= note.id
    }

    private suspend fun copy(store: RecordingStore, from: RecordingRef, to: RecordingRef, size: Long) {
        store.openRead(from).use { source ->
            store.openWrite(to).use { target ->
                FileInputStream(source.fileDescriptor).copyTo(FileOutputStream(target.fileDescriptor), COPY_BYTES)
                syncFile(target.fileDescriptor)
            }
        }
        val written = store.lookUp(to.folder, to.uri.toString())
        if (written?.sizeBytes != size || header(store, to) != header(store, from)) {
            throw IOException("Copy has ${written?.sizeBytes} of $size bytes")
        }
    }

    private suspend fun header(store: RecordingStore, ref: RecordingRef) = store.openRead(ref).use {
        parseWavHeader(FileInputStream(it.fileDescriptor).readStart())
    }

    /**
     * For changes within the lock of the location: [affects] gets the folder and the id of each
     * temporary file. Throws if one of them cannot be dealt with now.
     */
    internal suspend fun settle(store: RecordingStore, affects: (folder: FolderPath, id: String) -> Boolean) {
        for (id in ids()) {
            val note = try {
                read(id) ?: continue
            } catch (e: IOException) {
                uncover(id, isDamaged = e is EOFException || e is UTFDataFormatException, store, affects)
                continue
            }
            if (note.location != store.location || !affects(FolderPath.parse(note.folder), id)) continue
            if (id in live) throw StorageException(StorageError.IN_USE)
            // If it is unknown, no temporary file is in the folder, so there is nothing to protect.
            settle(note, store)
        }
    }

    /**
     * Without its note, a temporary file may be the only copy or a leftover. So it is not deleted,
     * but shown under the name it still tells, before its folder is changed.
     */
    private suspend fun uncover(
        id: String, isDamaged: Boolean, store: RecordingStore, affects: (folder: FolderPath, id: String) -> Boolean,
    ) {
        for (folder in store.folders().filter { affects(it, id) }) {
            for (file in store.listFiles(folder).filter { it.ref.name.contains(id, ignoreCase = true) }) {
                // The note may well be readable next time.
                if (!isDamaged) throw StorageException(StorageError.FAILED)
                val name = file.ref.name.replace(id, "", ignoreCase = true).removeSuffix(".tmp")
                store.rename(file.ref, sanitizeName(name) ?: id)
                file(id).delete()
            }
        }
    }

    private suspend fun RecordingStore.folders(from: FolderPath = FolderPath.ROOT): List<FolderPath> =
        listOf(from) + listFolders(from).flatMap { folders(from + it) }

    /** For the trim itself, when something went wrong. */
    internal suspend fun settleNow(note: TrimNote, store: RecordingStore): TrimOutcome =
        recordings.locked(note.location) { settle(note, store) }

    /**
     * Only within the lock of the location. The temporary file is deleted only if it was never to
     * replace the original or that could really be opened. If the original is gone, the temporary
     * file takes its place. When in doubt, it throws or returns [TrimOutcome.Unknown], and both
     * files and the note stay.
     */
    internal suspend fun settle(note: TrimNote, store: RecordingStore): TrimOutcome {
        if (!file(note.id).exists()) return TrimOutcome.Original
        val temporary = temporary(note, store)
        if (!note.replaces || !note.deleted && hasOriginal(note, store)) {
            temporary.forEach { store.delete(it) }
            remove(note)
            return TrimOutcome.Original
        }
        if (!note.deleted) {
            try {
                save(note.copy(deleted = true))
            } catch (e: IOException) {
                Log.w(TAG, "Deletion not noted", e)
            }
        }
        // More than one should not exist, but none of them may stay hidden.
        val ref = temporary.map { store.takePlace(it, note.name, note.uri) }.firstOrNull()
            ?: replacement(note, store)
            ?: return TrimOutcome.Unknown
        remove(note)
        return TrimOutcome.Replaced(ref)
    }

    /** Found by its uri if it is not listed. */
    private suspend fun temporary(note: TrimNote, store: RecordingStore): List<RecordingRef> {
        fun StoredFile.isTemporary() = ref.name.contains(note.id, ignoreCase = true)
        val folder = FolderPath.parse(note.folder)
        return files(folder, store).filter { it.isTemporary() }
            .ifEmpty { listOfNotNull(lookUpTemporary(note, store)?.takeIf { it.isTemporary() }) }
            .map { it.ref }
    }

    private suspend fun lookUpTemporary(note: TrimNote, store: RecordingStore): StoredFile? =
        if (note.temporaryUri.isEmpty()) null else store.lookUp(FolderPath.parse(note.folder), note.temporaryUri)

    /** Nothing if the folder is gone. */
    private suspend fun files(folder: FolderPath, store: RecordingStore): List<StoredFile> = try {
        store.listFiles(folder)
    } catch (e: StorageException) {
        if (e.error != StorageError.NOT_FOUND) throw e
        emptyList()
    }

    /** Another file may have got its name, and with it its uri. */
    private suspend fun hasOriginal(note: TrimNote, store: RecordingStore): Boolean =
        store.lookUp(FolderPath.parse(note.folder), note.uri)
            ?.let { it.sizeBytes == note.sizeBytes && it.modified.toEpochMilli() == note.modified } == true

    /** The former temporary file, if it got its name before something went wrong. */
    private suspend fun replacement(note: TrimNote, store: RecordingStore): RecordingRef? {
        // With some providers it keeps its uri.
        lookUpTemporary(note, store)?.takeIf { it.sizeBytes == note.temporaryBytes }?.let { return it.ref }
        val names = Regex(Regex.escape(note.name) + """( \(\d+\))?""")
        val folder = FolderPath.parse(note.folder)
        return files(folder, store).firstOrNull {
            it.ref.name.matches(names) && it.sizeBytes == note.temporaryBytes &&
                it.modified.toEpochMilli() == note.temporaryModified &&
                store.lookUp(folder, it.ref.uri.toString())?.sizeBytes == note.temporaryBytes
        }?.ref
    }

    private fun file(id: String) = File(dir, id)

    private fun ids(): List<String> = dir.list().orEmpty().filter { !it.endsWith(NOTE_TEMPORARY) }

    private fun readable(): List<TrimNote> = ids().mapNotNull {
        try {
            read(it)
        } catch (e: IOException) {
            // Kept: it may stand for the only copy, see uncover.
            Log.w(TAG, "Note not readable", e)
            null
        }
    }

    internal fun save(note: TrimNote) = saveNote(file(note.id)) {
        writeUTF(note.location)
        writeUTF(note.folder)
        writeUTF(note.name)
        writeUTF(note.uri)
        writeLong(note.sizeBytes)
        writeLong(note.modified)
        writeBoolean(note.replaces)
        writeUTF(note.temporaryUri)
        writeLong(note.temporaryBytes)
        writeLong(note.temporaryModified)
        writeBoolean(note.deleted)
    }

    /** Null if it was dealt with. */
    private fun read(id: String): TrimNote? = try {
        DataInputStream(FileInputStream(file(id))).use {
            TrimNote(
                id, it.readUTF(), it.readUTF(), it.readUTF(), it.readUTF(), it.readLong(), it.readLong(),
                it.readBoolean(), it.readUTF(), it.readLong(), it.readLong(), it.readBoolean(),
            )
        }
    } catch (e: IOException) {
        if (file(id).exists()) throw e
        null
    }
}
