package eu.clearrec.app.record

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.SilenceDetector
import eu.clearrec.app.core.defaultName
import eu.clearrec.app.core.level
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDateTime

private const val TAG = "Recorder"

/** Pieces of 100 ms. */
private const val READS_PER_LOOK_FOR_CALL = 10

/** What the user wants. */
internal enum class Command { RECORD, PAUSE, STOP }

internal enum class CaptureEnd { STOPPED, FULL, MIC_FAILED }

/**
 * Moves audio from the microphone into the file until told to stop. Calls [pause] when a call
 * begins, which is to change [command] unless it is already to stop.
 */
internal class Capture(
    private val microphone: Microphone,
    private val writer: WavWriter,
    private val format: AudioFormat,
    private val command: StateFlow<Command>,
    inCall: () -> Boolean = { false },
    private val pause: () -> Unit,
    private val onAudio: (level: Float, quiet: Boolean) -> Unit,
    private val onPaused: (byCall: Boolean) -> Unit,
) {
    /** 100 ms. */
    private val samples = ShortArray(format.sampleRate / 10 * format.channels)
    private var listening = false
    private val callWatch = CallWatch(inCall)
    private var reads = 0
    private val silence = SilenceDetector()

    /** Whether the pause that comes next, if any, is because of a call. */
    private var byCall = false

    /** Throws an IOException if the file cannot be written. */
    suspend fun run(): CaptureEnd {
        while (!writer.isFull) {
            when (command.value) {
                Command.STOP -> {
                    stopListening()
                    return CaptureEnd.STOPPED
                }
                Command.PAUSE -> {
                    stopListening()
                    if (writer.isFull) continue
                    writer.force()
                    onPaused(byCall)
                    command.first { it != Command.PAUSE }
                }
                Command.RECORD -> if (!listen()) return CaptureEnd.MIC_FAILED
            }
        }
        return CaptureEnd.FULL
    }

    private fun listen(): Boolean {
        byCall = false
        if (!listening) {
            // Before the start, so that a call beginning meanwhile is noticed.
            callWatch.reset()
            reads = 0
            silence.reset()
            if (!microphone.start()) return false
            listening = true
        }
        val count = microphone.read(samples)
        if (count < 0) return false
        writer.write(samples, count)
        val level = level(samples, count)
        onAudio(level, isQuiet(level, count))
        if (++reads % READS_PER_LOOK_FOR_CALL == 0) pauseIfCallBegins()
        return true
    }

    /** While the microphone is silenced, the reason is known and nothing counts. */
    private fun isQuiet(level: Float, count: Int): Boolean {
        if (microphone.silenced) {
            silence.reset()
            return false
        }
        return silence.add(level, format.bytesToMs(count.toLong() * Short.SIZE_BYTES))
    }

    /** If the user has just paused or stopped, that counts and not the call. */
    private fun pauseIfCallBegins() {
        if (!callWatch.hasBegun() || command.value != Command.RECORD) return
        byCall = true
        pause()
    }

    /** If the storage was slow, there may be more waiting than the last piece. */
    private fun stopListening() {
        if (!listening) return
        do {
            val count = microphone.readAvailable(samples)
            if (count > 0) writer.write(samples, count)
        } while (count == samples.size && !writer.isFull)
        microphone.stop()
        listening = false
    }
}

/** Makes one recording. [onState] gets Recording and Paused, on the thread of [run]. */
class Recorder(
    private val folder: FolderPath,
    private val currentStore: suspend () -> RecordingStore,
    private val active: ActiveRecordings,
    private val microphone: Microphone,
    private val format: AudioFormat = AudioFormat(),
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val inCall: () -> Boolean = { false },
    private val onState: (RecorderState) -> Unit,
) {
    private class Target(val store: RecordingStore, val ref: RecordingRef, val note: ActiveRecordings.Note)

    private val command = MutableStateFlow(Command.RECORD)

    fun pause() = command.update { if (it == Command.STOP) it else Command.PAUSE }
    fun resume() = command.update { if (it == Command.STOP) it else Command.RECORD }

    /** For good. */
    fun stop() {
        command.value = Command.STOP
    }

    /**
     * Blocks its thread and must not be cancelled. Returns how it ended: Finished, Failed, or
     * Idle if it was stopped before there was any audio.
     */
    suspend fun run(): RecorderState {
        val target = try {
            create()
        } catch (e: Exception) {
            Log.w(TAG, "Recording not created", e)
            return RecorderState.Failed(failReason(e))
        }
        var failure: FailReason? = null
        var hasAudio = false
        var complete = true
        try {
            target.store.openWrite(target.ref).use { descriptor ->
                val writer = WavWriter(FileOutputStream(descriptor.fileDescriptor).channel, format)
                // From now on there may be audio in the file.
                complete = false
                failure = capture(writer, target.ref)
                hasAudio = writer.finish()
                complete = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Recording not completed", e)
            failure = failure ?: failReason(e)
        }
        // Another app may have deleted it. Depending on the storage, nothing before tells.
        val missing = if (hasAudio || !complete) whyNotOpened(target) else null
        val gone = missing == StorageError.NOT_FOUND
        if (gone) {
            failure = FailReason.STORAGE_GONE
        } else if (missing == StorageError.LOCATION_GONE && (failure == null || failure == FailReason.STORAGE_GONE)) {
            failure = FailReason.LOCATION_UNREACHABLE
        }
        when {
            // Not deleted, in case it is there after all.
            gone -> active.remove(target.note)
            !complete -> active.release(target.note)
            hasAudio -> active.remove(target.note)
            else -> discard(target)
        }
        return failure?.let(RecorderState::Failed)
            ?: if (hasAudio) RecorderState.Finished(target.ref) else RecorderState.Idle
    }

    private suspend fun create(): Target {
        val store = currentStore()
        return active.locked(store.location) {
            val name = defaultName(now())
            val ref = try {
                store.createRecording(folder, name)
            } catch (e: StorageException) {
                // The folder was deleted or the storage location changed; better there than not at all.
                if (e.error != StorageError.NOT_FOUND || folder.isRoot) throw e
                store.createRecording(FolderPath.ROOT, name)
            }
            val note = active.register(
                ActiveRecording(store.location, ref.folder.toString(), ref.name, ref.uri.toString()),
            )
            try {
                active.save(note)
            } catch (e: IOException) {
                Log.w(TAG, "Recording is not protected against a crash", e)
            }
            Target(store, ref, note)
        }
    }

    private suspend fun capture(writer: WavWriter, ref: RecordingRef): FailReason? = try {
        writer.start()
        val end = microphone.use {
            Capture(
                microphone, writer, format, command, inCall, ::pause,
                onAudio = { level, quiet ->
                    onState(RecorderState.Recording(ref, writer.elapsedMs, level, microphone.silenced, quiet))
                },
                onPaused = { onState(RecorderState.Paused(ref, writer.elapsedMs, it)) },
            ).run()
        }
        if (end == CaptureEnd.MIC_FAILED) FailReason.MIC_BUSY else null
    } catch (e: Exception) {
        Log.w(TAG, "Recording ended early", e)
        failReason(e)
    }

    /** Null if it can be opened. */
    private suspend fun whyNotOpened(target: Target): StorageError? = try {
        target.store.openRead(target.ref).close()
        null
    } catch (e: Exception) {
        Log.w(TAG, "Recording cannot be opened again", e)
        (e as? StorageException)?.error ?: StorageError.FAILED
    }

    private suspend fun discard(target: Target) {
        try {
            target.store.delete(target.ref)
        } catch (e: StorageException) {
            if (e.error != StorageError.NOT_FOUND) {
                Log.w(TAG, "Empty recording not deleted, tried again at the next start", e)
                active.release(target.note)
                return
            }
        }
        active.remove(target.note)
    }
}

internal fun failReason(e: Exception): FailReason = when {
    e is StorageException -> when (e.error) {
        StorageError.STORAGE_FULL -> FailReason.STORAGE_FULL
        // Newer versions of Android need no permission for new files.
        StorageError.NO_ACCESS if Build.VERSION.SDK_INT <= 29 -> FailReason.PERMISSION
        StorageError.NOT_FOUND, StorageError.LOCATION_GONE -> FailReason.STORAGE_GONE
        else -> FailReason.FAILED
    }
    e is IOException -> if (e.isStorageFull()) FailReason.STORAGE_FULL else FailReason.STORAGE_GONE
    e is SecurityException -> FailReason.PERMISSION
    // A busy microphone does not throw, see Microphone.start().
    else -> FailReason.FAILED
}

internal fun Throwable.isStorageFull(): Boolean {
    val errors = listOf(OsConstants.ENOSPC, OsConstants.EDQUOT)
    return generateSequence<Throwable>(this) { it.cause }.any { cause ->
        // A FileChannel only passes on the text of the error.
        if (cause is ErrnoException) cause.errno in errors
        else errors.any { errno -> Os.strerror(errno)?.let { cause.message?.contains(it) } == true }
    }
}
