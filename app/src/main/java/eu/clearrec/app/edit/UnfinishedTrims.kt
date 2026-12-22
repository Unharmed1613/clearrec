package eu.clearrec.app.edit

import android.util.Log
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.NOTE_TEMPORARY
import eu.clearrec.app.record.readNote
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
import java.nio.ByteBuffer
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
 * the original certainly is, so the temporary file is the only copy. [copyUri]: where that is
 * being copied to because it cannot be renamed; empty if it is not.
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
    val copyUri: String = "",
) {
    internal fun describing(temporary: StoredFile) = copy(
        temporaryUri = temporary.ref.uri.toString(),
        temporaryBytes = temporary.sizeBytes, temporaryModified = temporary.modified.toEpochMilli(),
    )
}

/** What is on the storage once a trim has ended. */
internal sealed interface TrimOutcome {
    /**
     * The original is still there and the temporary file gone. [undone]: that was all there was of
     * the trim. If not, a copy may have got its name before, or the file was only a leftover.
     */
    data class Original(val undone: Boolean) : TrimOutcome

    /** The original is gone, and [ref] has taken its place; or [ref] is the copy that was wanted. */
    data class Replaced(val ref: RecordingRef) : TrimOutcome

    /** Neither the original nor what replaces it can be found. The note is kept. */
    data object Unknown : TrimOutcome
}

/**
 * Notes in [dir], one file each, from before a temporary file is created until it has its final
 * name or is deleted. [recordings] has the lock of each location. [onEnded] is called without
 * that lock when a trim was ended after a restart.
 */
class UnfinishedTrims(
    private val dir: File,
    private val recordings: ActiveRecordings,
    private val onEnded: suspend (note: TrimNote, replaced: Boolean) -> Unit = { _, _ -> },
    private val currentStore: suspend () -> RecordingStore? = { null },
    private val storeAt: (location: String) -> RecordingStore,
) {
    /** Ids of those this process is still working on. */
    private val live = ConcurrentHashMap.newKeySet<String>()
    private val _settled = MutableStateFlow(0)

    /** Goes up when files may have changed because a trim was ended after a restart. */
    val settled: StateFlow<Int> = _settled.asStateFlow()

    private val _undone = MutableStateFlow<List<String>>(emptyList())

    /** Names of recordings that were not trimmed after all, for the notice to the user, until acknowledged. */
    val undone: StateFlow<List<String>> = _undone.asStateFlow()

    fun acknowledgeUndone() {
        _undone.value = emptyList()
    }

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
    fun replaces(note: TrimNote, temporary: StoredFile): TrimNote =
        note.describing(temporary).copy(replaces = true).also(::save)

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

    /**
     * Forgets the trims in [folder] of [location] and below that may exist only as a temporary
     * file. Deletes no other file, but if that one is hidden, nobody will show it any more.
     * Throws and forgets nothing if one of them is being worked on.
     */
    suspend fun giveUp(location: String, folder: FolderPath) = withContext(Dispatchers.IO) {
        recordings.locked(location) {
            val notes = readable().filter { it.replaces && it.location == location }
                .filter { FolderPath.parse(it.folder).isIn(folder) }
            if (notes.any { it.id in live }) throw StorageException(StorageError.TRIM_BLOCKS)
            notes.forEach(::remove)
        }
    }

    /** Never throws. What cannot be reached now is kept for the next call. */
    suspend fun settleAll() = withContext(Dispatchers.IO) {
        for (found in readable()) {
            if (found.id in live) continue
            try {
                val store = storeAt(found.location)
                if (found.copyUri.isNotEmpty()) removeIncompleteCopy(found, store)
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
                tellIfUndone(note, ended)
                onEnded(note, ended is TrimOutcome.Replaced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Interrupted trim not ended, tried again later", e)
            }
        }
        for (id in ids().filter { it !in live && isDamaged(it) }) uncoverAnywhere(id)
    }

    private fun tellIfUndone(note: TrimNote, outcome: TrimOutcome) {
        if (outcome is TrimOutcome.Original && outcome.undone) _undone.update { it + note.name }
    }

    /** To be called for what [settle] returned, but without the lock. Never throws. */
    internal suspend fun tellEnded(trims: List<Pair<TrimNote, Boolean>>) {
        for ((note, replaced) in trims) {
            try {
                onEnded(note, replaced)
            } catch (e: Exception) {
                Log.w(TAG, "Not tidied up after a trim", e)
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
            // Without it, nobody could tell after a restart that the copy is incomplete.
            save(note.copy(deleted = true, copyUri = copy.uri.toString()))
            copy(store, temporary, copy, note.temporaryBytes)
        } catch (e: Exception) {
            withContext(NonCancellable) { store.delete(copy) }
            throw e
        }
        store.setModified(copy, Instant.ofEpochMilli(note.temporaryModified))
        // Now the temporary file is only a leftover, also after a restart.
        val leftover = note.copy(replaces = false, deleted = false, copyUri = "")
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

    /**
     * The process ended while it was written. Another file may have got its uri since, so it is
     * only removed if nothing is in it that is not in the temporary file, too.
     */
    private suspend fun removeIncompleteCopy(note: TrimNote, store: RecordingStore) {
        val temporary = temporary(note, store).firstOrNull() ?: return
        val copy = store.lookUp(temporary.folder, note.copyUri)
        val isOwn = copy != null && isStartOf(store, copy.ref, temporary)
        recordings.locked(note.location) {
            // Folders may have changed, and a new recording is empty at first.
            if (read(note.id) != note) return@locked
            if (isOwn && !recordings.isLive(note.copyUri) && store.lookUp(temporary.folder, note.copyUri) == copy) {
                store.delete(copy.ref)
            }
            save(note.copy(copyUri = ""))
        }
    }

    private suspend fun isStartOf(store: RecordingStore, part: RecordingRef, whole: RecordingRef): Boolean =
        store.openRead(part).use { a ->
            store.openRead(whole).use { b ->
                val first = FileInputStream(a.fileDescriptor)
                val second = DataInputStream(FileInputStream(b.fileDescriptor))
                val expected = ByteArray(COPY_BYTES)
                val actual = ByteArray(COPY_BYTES)
                try {
                    generateSequence { first.read(actual).takeIf { it >= 0 } }.all { count ->
                        second.readFully(expected, 0, count)
                        ByteBuffer.wrap(actual, 0, count) == ByteBuffer.wrap(expected, 0, count)
                    }
                } catch (_: EOFException) {
                    false // It is longer than the whole.
                }
            }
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
     * For a change of the folder [below] with all its content, within the lock of the location.
     * Throws if a temporary file in there cannot be dealt with now. Calls [onSettled] for each
     * trim that was ended, and whether the original was replaced.
     */
    internal suspend fun settle(store: RecordingStore, below: FolderPath, onSettled: (TrimNote, Boolean) -> Unit) {
        for (id in ids()) {
            val note = try {
                read(id) ?: continue
            } catch (e: IOException) {
                val isDamaged = e.meansDamaged()
                for (file in store.folders(below).flatMap { find(id, it, store) }) {
                    // The note may well be readable next time.
                    if (!isDamaged) throw StorageException(StorageError.FAILED)
                    uncover(id, file, store)
                }
                continue
            }
            if (note.location != store.location || !FolderPath.parse(note.folder).isIn(below)) continue
            if (id in live) throw StorageException(StorageError.IN_USE)
            val outcome = settleOrBlock(note, store)
            tellIfUndone(note, outcome)
            onSettled(note, outcome is TrimOutcome.Replaced)
        }
    }

    /** The folder may look empty although the only copy is in it. */
    private suspend fun settleOrBlock(note: TrimNote, store: RecordingStore): TrimOutcome {
        if (!note.replaces) return settle(note, store)
        val outcome = try {
            // The recovery has to look at an incomplete copy first, which takes too long here.
            if (note.copyUri.isEmpty()) settle(note, store) else TrimOutcome.Unknown
        } catch (e: StorageException) {
            if (e.error == StorageError.LOCATION_GONE) throw e
            throw StorageException(StorageError.TRIM_BLOCKS, e)
        }
        if (outcome == TrimOutcome.Unknown) throw StorageException(StorageError.TRIM_BLOCKS)
        return outcome
    }

    private fun IOException.meansDamaged() = this is EOFException || this is UTFDataFormatException

    private fun isDamaged(id: String): Boolean = try {
        read(id)
        false
    } catch (e: IOException) {
        e.meansDamaged()
    }

    /** In the present location, as the note does not tell its own. Searched without the lock. */
    private suspend fun uncoverAnywhere(id: String) {
        try {
            val store = currentStore() ?: return
            val found = store.folders(FolderPath.ROOT, skipsFailures = true).flatMap { folder ->
                try {
                    find(id, folder, store)
                } catch (e: StorageException) {
                    Log.w(TAG, "Folder not searched", e)
                    emptyList()
                }
            }
            if (found.isEmpty()) return
            recordings.locked(store.location) { found.forEach { uncover(id, it, store) } }
            _settled.update { it + 1 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "File with a damaged note stays hidden, tried again later", e)
        }
    }

    private suspend fun find(id: String, folder: FolderPath, store: RecordingStore): List<RecordingRef> =
        store.listFiles(folder).map { it.ref }.filter { it.name.contains(id, ignoreCase = true) }

    /**
     * Without its note, a temporary file may be the only copy or a leftover. So it is not deleted,
     * but shown under the name it still tells.
     */
    private suspend fun uncover(id: String, file: RecordingRef, store: RecordingStore) {
        val name = file.name.replace(id, "", ignoreCase = true).removeSuffix(".tmp")
        store.rename(file, sanitizeName(name) ?: id)
        file(id).delete()
    }

    private suspend fun RecordingStore.folders(from: FolderPath, skipsFailures: Boolean = false): List<FolderPath> {
        val inside = try {
            listFolders(from)
        } catch (e: StorageException) {
            if (!skipsFailures) throw e
            Log.w(TAG, "Folder not searched", e)
            emptyList()
        }
        return listOf(from) + inside.flatMap { folders(from + it, skipsFailures) }
    }

    /** For the trim itself, when something went wrong; [copyName] if a copy was to get that name. */
    internal suspend fun settleNow(note: TrimNote, store: RecordingStore, copyName: String? = null): TrimOutcome =
        recordings.locked(note.location) {
            val copy = if (copyName == null || lookUpTemporary(note, store)?.isTemporary(note) == true) {
                null
            } else {
                named(note, copyName, store)
            }
            if (copy == null) settle(note, store) else TrimOutcome.Replaced(copy).also { remove(note) }
        }

    /**
     * Only within the lock of the location. The temporary file is deleted only if it was never to
     * replace the original or that could really be opened. If the original is gone, the temporary
     * file takes its place. When in doubt, it throws or returns [TrimOutcome.Unknown], and both
     * files and the note stay.
     */
    internal suspend fun settle(note: TrimNote, store: RecordingStore): TrimOutcome {
        if (!file(note.id).exists()) return TrimOutcome.Original(undone = false)
        val temporary = temporary(note, store)
        if (!note.replaces || !note.deleted && hasOriginal(note, store)) {
            temporary.forEach { store.delete(it) }
            remove(note)
            val isLeftover = !note.replaces && note.temporaryUri.isNotEmpty()
            return TrimOutcome.Original(undone = note.replaces || temporary.isNotEmpty() && !isLeftover)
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
            ?: named(note, note.name, store)
            ?: return TrimOutcome.Unknown
        remove(note)
        return TrimOutcome.Replaced(ref)
    }

    /** Found by its uri if it is not listed. */
    private suspend fun temporary(note: TrimNote, store: RecordingStore): List<RecordingRef> {
        val folder = FolderPath.parse(note.folder)
        return files(folder, store).filter { it.isTemporary(note) }
            .ifEmpty { listOfNotNull(lookUpTemporary(note, store)?.takeIf { it.isTemporary(note) }) }
            .map { it.ref }
    }

    private fun StoredFile.isTemporary(note: TrimNote) = ref.name.contains(note.id, ignoreCase = true)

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

    /** The former temporary file, if it got [name] before something went wrong. */
    private suspend fun named(note: TrimNote, name: String, store: RecordingStore): RecordingRef? {
        // With some providers it keeps its uri.
        lookUpTemporary(note, store)?.takeIf { it.sizeBytes == note.temporaryBytes }?.let { return it.ref }
        val names = Regex(Regex.escape(name) + """( \(\d+\))?""")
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
        writeUTF(note.copyUri)
    }

    /** Null if it was dealt with. */
    private fun read(id: String): TrimNote? = try {
        readNote(file(id)) {
            TrimNote(
                id, readUTF(), readUTF(), readUTF(), readUTF(), readLong(), readLong(),
                readBoolean(), readUTF(), readLong(), readLong(), readBoolean(),
                readUTF(),
            )
        }
    } catch (e: IOException) {
        if (file(id).exists()) throw e
        null
    }
}
