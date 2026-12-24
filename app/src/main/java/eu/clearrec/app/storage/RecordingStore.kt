package eu.clearrec.app.storage

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import eu.clearrec.app.core.uniqueName
import eu.clearrec.app.core.wavDurationMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** [name] is the file name without extension. */
data class RecordingRef(val folder: FolderPath, val name: String, val uri: Uri)

/** [durationMs] is 0 if the header cannot be read. */
data class RecordingEntry(
    val ref: RecordingRef,
    val sizeBytes: Long,
    val modified: Instant,
    val durationMs: Long,
)

enum class StorageError {
    /**
     * The app may not change or read this file: it comes from an earlier installation or
     * another app, or the storage permission is missing. Choosing the folder in the
     * system's picker gives access.
     */
    NO_ACCESS,

    /** This file or folder no longer exists. */
    NOT_FOUND,

    /** The whole storage location is unreachable. */
    LOCATION_GONE,

    /** It is being recorded right now, or for a folder: something in it is. */
    IN_USE,

    /** It is no longer what the user saw when deciding. */
    CHANGED,

    /** The original is deleted, or may be, but the trimmed recording does not have its name yet. */
    TRIM_UNFINISHED,

    /** The folder may hold the only copy of a trimmed recording, which cannot be finished now. */
    TRIM_BLOCKS,

    /** The provider of the folder cannot rename files. */
    CANNOT_RENAME,
    STORAGE_FULL,
    FAILED,
}

class StorageException(val error: StorageError, cause: Throwable? = null) :
    IOException("Storage: $error", cause)

/** A file as it is, also a hidden one. */
data class StoredFile(val ref: RecordingRef, val sizeBytes: Long, val modified: Instant)

/**
 * The names of the [listed] files that are really taken, once the one with [deletedUri] was deleted.
 * It may still be listed, but another file may also have got its name and uri. [lookUp] tells.
 */
internal inline fun takenNames(listed: List<RecordingRef>, deletedUri: String, lookUp: () -> StoredFile?): Set<String> {
    val others = listed.filter { it.uri.toString() != deletedUri }.mapTo(mutableSetOf()) { it.name }
    return try {
        // It need not be listed yet.
        lookUp()?.let { others + it.ref.name } ?: others
    } catch (_: StorageException) {
        listed.mapTo(mutableSetOf()) { it.name }
    }
}

/**
 * Recordings and folders in one storage location. Every function throws [StorageException].
 *
 * Names are taken as given (see `sanitizeName`). A name that is taken gets " (2)" and so on;
 * nothing is ever overwritten. The returned value holds the name actually used.
 *
 * Names that are blank or start with "." are never listed, nor are files other than `.wav`.
 */
interface RecordingStore {
    /** Identifies the storage location. */
    val location: String

    suspend fun listFolders(folder: FolderPath): List<String>
    suspend fun listRecordings(folder: FolderPath): List<RecordingEntry>
    suspend fun createFolder(parent: FolderPath, name: String): FolderPath
    suspend fun renameFolder(folder: FolderPath, newName: String): FolderPath

    /** False if the folder is not empty; it may hold files the app does not list. */
    suspend fun deleteFolder(folder: FolderPath): Boolean

    /** Not interrupted by cancellation, so the caller always learns of the new file. */
    suspend fun createRecording(folder: FolderPath, name: String): RecordingRef

    /** Opened as "rw", without truncating. The caller always gets the descriptor and closes it. */
    suspend fun openWrite(ref: RecordingRef): ParcelFileDescriptor
    suspend fun openRead(ref: RecordingRef): ParcelFileDescriptor
    suspend fun rename(ref: RecordingRef, newName: String): RecordingRef
    suspend fun move(ref: RecordingRef, target: FolderPath): RecordingRef

    /** Permanent. */
    suspend fun delete(ref: RecordingRef)
    suspend fun moveToTrash(ref: RecordingRef): RecordingRef

    /** It gets [name] if that is free in [target], and otherwise keeps the one it has in the trash. */
    suspend fun restoreFromTrash(trashRef: RecordingRef, target: FolderPath, name: String): RecordingRef

    /**
     * All files in [folder], also hidden ones. Opens none of them. A provider may still list
     * what is deleted, or not yet list what is new, see [lookUp].
     */
    suspend fun listFiles(folder: FolderPath): List<StoredFile>

    /**
     * Opens the file with [uri], whatever is listed, and returns it with its present name. Null
     * if it is not there; fails if that cannot be told.
     */
    suspend fun lookUp(folder: FolderPath, uri: String): StoredFile?

    /** Fails if [delete] certainly would, as far as that can be told without trying. */
    suspend fun checkDeletable(ref: RecordingRef)

    /** Fails with [StorageError.CANNOT_RENAME] if [rename] certainly would. */
    suspend fun checkRenamable(ref: RecordingRef)

    /** A [rename] to the name of a file that was deleted, even if [deletedUri] is still listed. */
    suspend fun takePlace(ref: RecordingRef, newName: String, deletedUri: String): RecordingRef

    /** Does nothing if the storage does not allow it. */
    suspend fun setModified(ref: RecordingRef, time: Instant)

    /** Complete, or it fails. */
    suspend fun listTrash(): List<RecordingEntry>
}

/** All recordings in [folder] and below. A folder that disappears meanwhile is left out, but not [folder] itself. */
suspend fun RecordingStore.listRecordingsBelow(folder: FolderPath): List<RecordingEntry> =
    listRecordings(folder) + listFolders(folder).flatMap {
        try {
            listRecordingsBelow(folder + it)
        } catch (e: StorageException) {
            if (e.error != StorageError.NOT_FOUND) throw e
            emptyList()
        }
    }

private val nameLocks = ConcurrentHashMap<String, Any>()

private const val TAG = "RecordingStore"
private const val EXTENSION = ".wav"
private const val HEADER_BYTES = 8 * 1024
private const val MAX_NAME_ATTEMPTS = 1000
private val TRASH = FolderPath(".trash")

/** Returns once the content is on the storage. */
internal fun syncFile(file: FileDescriptor) {
    try {
        Os.fsync(file)
    } catch (e: ErrnoException) {
        // EINVAL: the provider hands out a pipe instead of a file.
        if (e.errno != OsConstants.EINVAL) throw e
    }
}

/**
 * What all stores share: names, trash, durations and errors. [N] is a file or folder.
 *
 * The functions a subclass provides are blocking and may throw anything. Those that take a
 * file name return null if that name is taken, even by something the app cannot list.
 */
abstract class TreeStore<N : Any> : RecordingStore {
    private class CacheKey(val uri: Uri, val size: Long, val modified: Long) {
        override fun hashCode() = uri.hashCode()
        override fun equals(other: Any?) =
            other is CacheKey && uri == other.uri && size == other.size && modified == other.modified
    }

    /** Listing a folder would otherwise open every file each time. */
    private val durations = ConcurrentHashMap<CacheKey, Long>()

    /** Keeps the check for a free name and the change that uses it together. */
    private val changes = Mutex()

    /**
     * Held for a moment while a name is checked and taken, or a folder is found empty and
     * deleted. Shared by all stores of the same location, but not with others: a slow
     * provider must not delay a recording elsewhere.
     */
    protected val nameLock: Any by lazy { nameLocks.computeIfAbsent(location) { Any() } }

    /** Null if it does not exist. */
    protected abstract fun findFolder(folder: FolderPath): N?
    protected abstract fun createRoot(): N
    protected abstract fun findFile(ref: RecordingRef, folder: N): N

    /** All of them, or it throws. */
    protected abstract fun children(folder: N): List<N>
    protected abstract fun create(folder: N, fileName: String, isFolder: Boolean): N?
    protected abstract fun rename(node: N, folder: N, fileName: String): N?
    protected abstract fun move(node: N, from: N, to: N, fileName: String): N?
    protected abstract fun remove(node: N)

    /** False if it is not empty. */
    protected abstract fun removeFolder(folder: N): Boolean
    protected abstract fun open(node: N, writable: Boolean): ParcelFileDescriptor
    protected abstract fun checkDeletable(node: N)
    protected abstract fun checkRenamable(node: N)
    protected abstract fun setModified(node: N, time: Long)
    protected abstract fun isReachable(): Boolean

    protected abstract val N.fileName: String
    protected abstract val N.isFolder: Boolean
    protected abstract val N.size: Long
    protected abstract val N.modified: Long
    protected abstract val N.uri: Uri

    override suspend fun listFolders(folder: FolderPath) = io {
        childrenOf(folder).filter { it.isFolder && !it.isHidden }.map { it.fileName }
    }

    override suspend fun listRecordings(folder: FolderPath) = io { recordings(folder) }

    override suspend fun listFiles(folder: FolderPath) = io {
        childrenOf(folder).filter { !it.isFolder }.map { stored(folder, it, it.size) }
    }

    override suspend fun lookUp(folder: FolderPath, uri: String) = io { lookUpNow(folder, uri) }

    private fun lookUpNow(folder: FolderPath, uri: String): StoredFile? =
        try {
            val file = findFile(
                RecordingRef(folder, "", Uri.parse(uri)),
                findFolder(folder) ?: throw FileNotFoundException(folder.toString()),
            )
            stored(folder, file, open(file, writable = false).use { it.sizeOr(file.size) })
        } catch (e: Exception) {
            e.toStorageException().let { if (it.error == StorageError.NOT_FOUND) null else throw it }
        }

    /** Not every provider hands out a file with a size, but then something has to come out of it. */
    private fun ParcelFileDescriptor.sizeOr(listed: Long): Long {
        if (statSize >= 0) return statSize
        if (listed > 0 && FileInputStream(fileDescriptor).read() < 0) throw IOException("Nothing to read")
        return listed
    }

    private fun stored(folder: FolderPath, file: N, size: Long) =
        StoredFile(ref(folder, file), size, Instant.ofEpochMilli(file.modified))

    override suspend fun checkDeletable(ref: RecordingRef) = io { checkDeletable(node(ref)) }

    override suspend fun checkRenamable(ref: RecordingRef) = io { checkRenamable(node(ref)) }

    override suspend fun setModified(ref: RecordingRef, time: Instant) = uncancelled {
        try {
            setModified(node(ref), time.toEpochMilli())
        } catch (e: Exception) {
            Log.d(TAG, "The file keeps its new date", e)
        }
        Unit
    }

    override suspend fun listTrash() = io {
        when {
            findFolder(TRASH) != null -> recordings(TRASH)
            isReachable() -> emptyList()
            else -> throw StorageException(StorageError.LOCATION_GONE)
        }
    }

    override suspend fun createFolder(parent: FolderPath, name: String) = change {
        val folder = require(parent)
        val created = firstFree(name, folder.names(""), "") { create(folder, it, isFolder = true) }
        parent + created.fileName
    }

    override suspend fun renameFolder(folder: FolderPath, newName: String) = change {
        if (newName == folder.name) return@change folder
        val renamed = relabel(require(folder), require(folder.parent), newName, "")
        folder.parent + renamed.fileName
    }

    override suspend fun deleteFolder(folder: FolderPath) = change {
        require(!folder.isRoot) { "The storage location itself is never deleted" }
        removeFolder(require(folder))
    }

    // Not under the lock: a long copy must not delay the start of a recording.
    override suspend fun createRecording(folder: FolderPath, name: String) = uncancelled {
        val parent = require(folder)
        val created = firstFree(name, parent.names(EXTENSION), EXTENSION) {
            create(parent, it, isFolder = false)
        }
        ref(folder, created)
    }

    override suspend fun openWrite(ref: RecordingRef) = uncancelled { open(node(ref), writable = true) }

    override suspend fun openRead(ref: RecordingRef) = uncancelled { open(node(ref), writable = false) }

    override suspend fun rename(ref: RecordingRef, newName: String) = change {
        if (newName == ref.name) return@change ref
        val folder = require(ref.folder)
        ref(ref.folder, relabel(findFile(ref, folder), folder, newName, EXTENSION))
    }

    override suspend fun takePlace(ref: RecordingRef, newName: String, deletedUri: String) = change {
        val folder = require(ref.folder)
        val listed = children(folder).filter { it.fileName.endsWith(EXTENSION, ignoreCase = true) }
        val taken = takenNames(listed.map { ref(ref.folder, it) }, deletedUri) { lookUpNow(ref.folder, deletedUri) }
        ref(ref.folder, relabel(findFile(ref, folder), folder, newName, EXTENSION, taken))
    }

    override suspend fun move(ref: RecordingRef, target: FolderPath) = change { moveFile(ref, target) }

    override suspend fun delete(ref: RecordingRef) = change { remove(node(ref)) }

    override suspend fun moveToTrash(ref: RecordingRef) = change {
        if (findFolder(TRASH) == null) {
            val root = require(FolderPath.ROOT)
            // Null means it exists after all.
            create(root, TRASH.name, isFolder = true)?.let(::hideFromMediaApps)
        }
        moveFile(ref, TRASH)
    }

    override suspend fun restoreFromTrash(trashRef: RecordingRef, target: FolderPath, name: String) =
        change { namedIfFree(moveFile(trashRef, target), name) }

    /** Not before moving, because in the trash the name may be taken. The recording is back in any case. */
    private fun namedIfFree(ref: RecordingRef, name: String): RecordingRef {
        if (ref.name == name) return ref
        return try {
            val folder = require(ref.folder)
            val file = findFile(ref, folder)
            if (folder.names(EXTENSION).any { it.equals(name, ignoreCase = true) }) return ref
            rename(file, folder, name + file.fileName.takeLast(EXTENSION.length))?.let { ref(ref.folder, it) } ?: ref
        } catch (e: Exception) {
            Log.w(TAG, "Restored without its original name", e)
            ref
        }
    }

    /** Android refuses this in its own media folders, where the leading dot does the job. */
    private fun hideFromMediaApps(trash: N) {
        try {
            create(trash, ".nomedia", isFolder = false)
        } catch (_: Exception) {
        }
    }

    private fun moveFile(ref: RecordingRef, target: FolderPath): RecordingRef {
        if (ref.folder == target) return ref
        val from = require(ref.folder)
        val to = require(target)
        val file = findFile(ref, from)
        // Kept as it is written, ".WAV" would otherwise be a rename.
        val extension = file.fileName.takeLast(EXTENSION.length)
        return ref(target, firstFree(ref.name, to.names(EXTENSION), extension) { move(file, from, to, it) })
    }

    private fun relabel(
        node: N, folder: N, wanted: String, extension: String, taken: Set<String> = folder.names(extension),
    ): N {
        val renamed = firstFree(wanted, taken, extension) { rename(node, folder, it) }
        if (!node.fileName.equals(wanted + extension, ignoreCase = true)) return renamed
        // The file system ignores case, so the old name blocked the new one. It is free now.
        return try {
            rename(renamed, folder, wanted + extension)
        } catch (_: Exception) {
            null
        } ?: renamed
    }

    /** [attempt] returns null if the name turns out to be taken by something not listed. */
    private fun firstFree(wanted: String, taken: Set<String>, extension: String, attempt: (String) -> N?): N {
        require(wanted.isNotBlank() && wanted != "." && wanted != ".." && '/' !in wanted) { "Not a name: $wanted" }
        val used = taken.toMutableSet()
        repeat(MAX_NAME_ATTEMPTS) {
            val name = uniqueName(wanted, used)
            attempt(name + extension)?.let { return it }
            used += name
        }
        throw StorageException(StorageError.FAILED)
    }

    private fun N.names(extension: String): Set<String> = children(this).map { it.fileName }
        .filter { it.endsWith(extension, ignoreCase = true) }
        .mapTo(mutableSetOf()) { it.dropLast(extension.length) }

    private fun childrenOf(folder: FolderPath): List<N> {
        val node = findFolder(folder)
        // The default location is only created with the first recording.
        if (node == null && folder.isRoot && isReachable()) return emptyList()
        return children(node ?: throw FileNotFoundException(folder.toString()))
    }

    private fun recordings(folder: FolderPath): List<RecordingEntry> = childrenOf(folder)
        .filter { !it.isFolder && !it.isHidden && it.fileName.endsWith(EXTENSION, ignoreCase = true) }
        .map { RecordingEntry(ref(folder, it), it.size, Instant.ofEpochMilli(it.modified), duration(it)) }

    private fun duration(file: N): Long {
        val key = CacheKey(file.uri, file.size, file.modified)
        durations[key]?.let { return it }
        val duration = try {
            open(file, writable = false).use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { wavDurationMs(it.readStart(), file.size) }
            }
        } catch (_: Exception) {
            0
        }
        // A recording in progress has no length yet and may keep its size when it gets one.
        if (duration > 0) durations[key] = duration
        return duration
    }

    private fun FileInputStream.readStart(): ByteArray {
        val bytes = ByteArray(HEADER_BYTES)
        var length = 0
        while (length < bytes.size) {
            val count = read(bytes, length, bytes.size - length)
            if (count < 0) break
            length += count
        }
        return bytes.copyOf(length)
    }

    private val N.isHidden get() = fileName.isBlank() || fileName.startsWith(".")

    private fun require(folder: FolderPath): N = findFolder(folder)
        ?: if (folder.isRoot) createRoot() else throw FileNotFoundException(folder.toString())

    private fun node(ref: RecordingRef): N = findFile(ref, require(ref.folder))

    private fun ref(folder: FolderPath, file: N) =
        RecordingRef(folder, file.fileName.dropLast(EXTENSION.length), file.uri)

    private suspend fun <T> change(block: () -> T): T = changes.withLock { uncancelled(block) }

    /**
     * Switching back from another dispatcher drops the result if the caller was cancelled
     * meanwhile. Within [NonCancellable] it does not.
     */
    private suspend fun <T> uncancelled(block: () -> T): T = withContext(NonCancellable) { io(block) }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw e.toStorageException()
        }
    }

    private fun Exception.toStorageException(): StorageException {
        if (this is StorageException) return this
        val errno = generateSequence<Throwable>(this) { it.cause }
            .filterIsInstance<ErrnoException>().firstOrNull()?.errno
        val error = when {
            errno == OsConstants.ENOSPC || errno == OsConstants.EDQUOT -> StorageError.STORAGE_FULL
            !isReachable() -> StorageError.LOCATION_GONE
            errno == OsConstants.EACCES || errno == OsConstants.EPERM -> StorageError.NO_ACCESS
            errno == OsConstants.ENOENT || this is FileNotFoundException -> StorageError.NOT_FOUND
            this is SecurityException -> StorageError.NO_ACCESS
            else -> StorageError.FAILED
        }
        return StorageException(error, this)
    }
}
