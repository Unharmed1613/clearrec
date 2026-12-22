package eu.clearrec.app.edit

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.core.WAV_HEADER_SIZE
import eu.clearrec.app.core.WavInfo
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.suffixedName
import eu.clearrec.app.core.temporaryName
import eu.clearrec.app.core.trimByteRange
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.record.isStorageFull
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream

private const val TAG = "Trimmer"
private const val CHUNK_BYTES = 256 * 1024

enum class TrimMode {
    COPY,

    /** For good, the original does not go to the trash. */
    REPLACE,
}

/** [progress] is 0..1. */
data class RunningTrim(val source: RecordingRef, val mode: TrimMode, val progress: Float)

/** What [Trimmer] needs of [eu.clearrec.app.storage.RecordingRepository]. */
interface TrimAccess {
    /**
     * Runs [change] alone, like any change of a recording, once [ref] is finished. No recording
     * starts in the meantime, so it has to be quick.
     */
    suspend fun <T> exclusively(ref: RecordingRef, change: suspend (RecordingStore) -> T): T

    /** Forgets where [ref] was left. Not within [exclusively]. */
    suspend fun forgetPosition(ref: RecordingRef)

    /** Meanwhile [ref] cannot be played; what plays of it is stopped. */
    suspend fun <T> withoutPlayback(ref: RecordingRef, block: suspend () -> T): T
}

/**
 * Cuts off the beginning and the end of recordings. The result is written to a hidden temporary
 * file, which gets its name only when it is complete. The steps are noted in [unfinished], so
 * that a trim can be ended properly wherever it was interrupted.
 *
 * [copyMark] is what the name of a copy ends with.
 */
class Trimmer(
    private val access: TrimAccess,
    private val unfinished: UnfinishedTrims,
    private val sync: (FileDescriptor) -> Unit = ::syncFile,
    private val copyMark: () -> String,
) {
    private val _running = MutableStateFlow<RunningTrim?>(null)

    /** At most one at a time, for the whole app. */
    val running: StateFlow<RunningTrim?> = _running.asStateFlow()

    /**
     * Returns the new recording; with [TrimMode.REPLACE] it has the name and date of [source].
     * If it throws a [StorageException] or is cancelled, [source] is unchanged and nothing else is
     * left, except for [StorageError.TRIM_UNFINISHED], where the recovery goes on.
     * [StorageError.CHANGED]: the file is no longer the one [source] describes.
     */
    suspend fun trim(source: RecordingEntry, range: TrimRange, mode: TrimMode): RecordingRef =
        withContext(Dispatchers.IO) {
            if (!_running.compareAndSet(null, RunningTrim(source.ref, mode, 0f))) {
                throw StorageException(StorageError.FAILED)
            }
            try {
                when (mode) {
                    TrimMode.COPY -> run(source, range, mode)
                    TrimMode.REPLACE -> access.withoutPlayback(source.ref) { run(source, range, mode) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is StorageException && e.error != StorageError.FAILED) throw e
                throw StorageException(if (e.isStorageFull()) StorageError.STORAGE_FULL else StorageError.FAILED, e)
            } finally {
                _running.value = null
            }
        }

    private suspend fun run(source: RecordingEntry, range: TrimRange, mode: TrimMode): RecordingRef {
        val (store, begun) = access.exclusively(source.ref) { store ->
            store.requireUnchanged(source)
            if (mode == TrimMode.REPLACE) store.checkDeletable(source.ref)
            store to unfinished.begin(store, source)
        }
        var note = begun
        var copyName: String? = null
        return try {
            val temporary = write(store, source, range, mode, note)
            access.exclusively(source.ref) { now ->
                // Another one may stand in, because this one cannot be reached any more.
                if (now.location != store.location) throw StorageException(StorageError.LOCATION_GONE)
                withContext(NonCancellable) {
                    if (mode == TrimMode.REPLACE) {
                        store.requireUnchanged(source)
                        note = unfinished.replaces(note, temporary)
                        store.delete(source.ref)
                        // Counts from now on, even if it cannot be saved.
                        note = note.copy(deleted = true)
                        unfinished.save(note)
                        store.takePlace(temporary.ref, note.name, note.uri)
                    } else {
                        val name = suffixedName(source.ref.name, " (${copyMark()})")
                        // Only for [settle]; after a restart it does not matter any more.
                        note = note.describing(temporary)
                        copyName = name
                        store.rename(temporary.ref, name)
                    }.also {
                        syncName(store, it)
                        unfinished.remove(note)
                    }
                }
            }
        } catch (e: Exception) {
            withContext(NonCancellable) { settle(store, note, copyName, e) }
        } finally {
            unfinished.release(note)
        }.also { if (mode == TrimMode.REPLACE) withContext(NonCancellable) { forgetPosition(source.ref) } }
    }

    /** The recording is replaced, whatever happens here. */
    private suspend fun forgetPosition(ref: RecordingRef) = try {
        access.forgetPosition(ref)
    } catch (e: Exception) {
        Log.w(TAG, "Old position not forgotten", e)
    }

    /**
     * After [cause], what counts is what is on the storage: throws [cause] if the original is
     * still there, and returns the new recording if that has taken its place. A copy counts if it
     * got its name, [copyName].
     */
    private suspend fun settle(store: RecordingStore, note: TrimNote, copyName: String?, cause: Exception): RecordingRef {
        val outcome = try {
            unfinished.settleNow(note, store, copyName)
        } catch (e: Exception) {
            Log.w(TAG, "Trim not ended, tried again later", e)
            TrimOutcome.Unknown
        }
        when (outcome) {
            is TrimOutcome.Replaced -> return outcome.ref
            is TrimOutcome.Original -> throw cause
            // Until the note says so, nothing is deleted.
            TrimOutcome.Unknown -> throw if (note.replaces) StorageException(StorageError.TRIM_UNFINISHED, cause) else cause
        }
    }

    /** Also checks what was written. */
    private suspend fun write(
        store: RecordingStore, source: RecordingEntry, range: TrimRange, mode: TrimMode, note: TrimNote,
    ): StoredFile = store.openRead(source.ref).use { from ->
        val input = FileInputStream(from.fileDescriptor)
        val start = input.readStart()
        val info = parseWavHeader(start)?.within(from.statSize.takeIf { it >= 0 } ?: source.sizeBytes)
        val part = info?.let { trimByteRange(it, range) } ?: throw StorageException(StorageError.FAILED)
        val result = WavInfo(info.format, WAV_HEADER_SIZE.toLong(), part.last - part.first + 1)

        val temporary = store.createRecording(source.ref.folder, temporaryName(source.ref.name, note.id))
        store.checkRenamable(temporary)
        store.openWrite(temporary).use { to ->
            if (to.hasNoRoomFor(result.dataBytes)) throw StorageException(StorageError.STORAGE_FULL)
            val output = FileOutputStream(to.fileDescriptor)
            output.write(wavHeader(result.format, result.dataBytes))
            copy(input.from(part.first, start), output, result.dataBytes) {
                _running.value = RunningTrim(source.ref, mode, it)
            }
            sync(to.fileDescriptor)
        }
        if (mode == TrimMode.REPLACE) store.setModified(temporary, source.modified)
        store.verified(temporary, result)
    }

    private suspend fun copy(input: InputStream, output: OutputStream, count: Long, onProgress: (Float) -> Unit) {
        val bytes = ByteArray(CHUNK_BYTES)
        var left = count
        var shown = 0
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val read = input.read(bytes, 0, minOf(left, bytes.size.toLong()).toInt())
            if (read < 0) throw IOException("The source ended $left bytes early")
            output.write(bytes, 0, read)
            left -= read
            val percent = ((count - left) * 100 / count).toInt()
            if (percent > shown) onProgress(percent / 100f)
            shown = percent
        }
    }

    /** What was written has to be there before anything is deleted for it. */
    private suspend fun RecordingStore.verified(temporary: RecordingRef, expected: WavInfo): StoredFile {
        val start = openRead(temporary).use { FileInputStream(it.fileDescriptor).readStart() }
        val file = lookUp(temporary.folder, temporary.uri.toString())
        if (file?.sizeBytes != expected.dataOffset + expected.dataBytes || parseWavHeader(start) != expected) {
            throw IOException("Written file has ${file?.sizeBytes} bytes, expected $expected")
        }
        return file
    }

    /** The note must not be gone after a power failure while the new name is. */
    private suspend fun syncName(store: RecordingStore, ref: RecordingRef) {
        try {
            store.openRead(ref).use { sync(it.fileDescriptor) }
        } catch (e: Exception) {
            Log.d(TAG, "New name not synced", e)
        }
    }

    private suspend fun RecordingStore.requireUnchanged(entry: RecordingEntry) {
        val now = lookUp(entry.ref.folder, entry.ref.uri.toString())
            ?: throw StorageException(StorageError.NOT_FOUND)
        if (now.sizeBytes != entry.sizeBytes || now.modified != entry.modified) {
            throw StorageException(StorageError.CHANGED)
        }
    }
}

/** So that a trim that cannot work does not first take the last space from a running recording. */
internal fun ParcelFileDescriptor.hasNoRoomFor(bytes: Long): Boolean = try {
    // Without blocks it is about a pipe or socket and says nothing.
    Os.fstatvfs(fileDescriptor)?.let { it.f_blocks > 0 && it.f_bavail * it.f_frsize < bytes } == true
} catch (_: ErrnoException) {
    false // Not every provider can tell.
}

internal fun InputStream.readStart(): ByteArray {
    val bytes = ByteArray(CHUNK_BYTES)
    var length = 0
    while (length < bytes.size) {
        val count = read(bytes, length, bytes.size - length)
        if (count < 0) break
        length += count
    }
    return bytes.copyOf(length)
}

/** The file from [position] on, of which [start] has been read. Not every provider can go back. */
private fun InputStream.from(position: Long, start: ByteArray): InputStream {
    if (position < start.size) {
        val offset = position.toInt()
        return SequenceInputStream(ByteArrayInputStream(start, offset, start.size - offset), this)
    }
    var left = position - start.size
    while (left > 0) {
        val skipped = skip(left)
        if (skipped <= 0) throw IOException("The source ended $left bytes early")
        left -= skipped
    }
    return this
}
