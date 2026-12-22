package eu.clearrec.app.play

import android.net.Uri
import android.util.Log
import eu.clearrec.app.data.MetaDao
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.storage.RecordingRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

private const val TAG = "PositionSaver"

/** Whoever stopped this close to the end has heard it all. */
private const val END_MS = 1000L

/** Where to go on in a recording that was left at [positionMs]. [durationMs] is not positive if unknown. */
internal fun resumePosition(positionMs: Long, durationMs: Long): Long =
    if (durationMs > 0 && positionMs >= durationMs - END_MS) 0 else positionMs.coerceAtLeast(0)

/** Null if nothing should be saved, because the player does not know the recording yet. */
internal fun positionToSave(positionMs: Long, durationMs: Long, ended: Boolean): Long? = when {
    ended -> 0
    durationMs <= 0 -> null
    else -> resumePosition(positionMs, durationMs)
}

/** [durationMs] is not positive if unknown. */
internal fun clampPosition(positionMs: Long, durationMs: Long): Long =
    positionMs.coerceIn(0, if (durationMs > 0) durationMs else Long.MAX_VALUE)

/**
 * [ref] follows the file. [stopped]: it must not be played any longer. [isPreview]: only a part of
 * it is played, so its position means nothing and is not saved.
 */
data class LoadedRecording(val ref: RecordingRef, val stopped: Boolean = false, val isPreview: Boolean = false)

/**
 * Saves playback positions under the uri a recording has at that moment. The player knows a
 * recording only by an id, so that renaming its file neither disturbs it nor makes it save under
 * the old uri, and so that other apps see no path.
 *
 * [exists] keeps files that another app removed from getting a position.
 */
class PositionSaver(private val meta: MetaDao, private val exists: suspend (RecordingRef) -> Boolean = { true }) {
    /** One thread, so that positions are written in the order they were saved. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Keeps the uri and its entry in the database together. Nothing else is locked within. */
    private val lock = Mutex()
    private val _loaded = MutableStateFlow<Map<String, LoadedRecording>>(emptyMap())

    /** By id. */
    val loaded: StateFlow<Map<String, LoadedRecording>> = _loaded.asStateFlow()

    /** Uris of recordings that must not be opened now. */
    private val blocked = mutableSetOf<Uri>()

    /** Returns the id, valid until [close], and the saved position; null while it is [block]ed. */
    suspend fun open(ref: RecordingRef, isPreview: Boolean = false): Pair<String, Long>? = withContext(NonCancellable) {
        lock.withLock {
            if (ref.uri in blocked) return@withLock null
            val id = UUID.randomUUID().toString()
            var position = 0L
            if (!isPreview) logged { position = meta.get(ref.key)?.playbackPositionMs ?: 0 }
            _loaded.update { it + (id to LoadedRecording(ref, isPreview = isPreview)) }
            id to position
        }
    }

    /** Ends the playback of [ref] and keeps it from being opened until [unblock]. */
    suspend fun block(ref: RecordingRef) = lock.withLock {
        blocked += ref.uri
        unload(ref)
    }

    suspend fun unblock(ref: RecordingRef) = lock.withLock { blocked -= ref.uri }

    fun save(id: String, positionMs: Long) = inOrder {
        val ref = _loaded.value[id]?.takeIf { !it.isPreview }?.ref ?: return@inOrder
        logged { if (exists(ref)) meta.put(RecordingMeta(ref.key, positionMs)) }
    }

    /** After what was saved until now. */
    fun close(id: String) = inOrder { _loaded.update { it - id } }

    /** [stop] ends its playback, for the trash. */
    suspend fun moved(from: RecordingRef, to: RecordingRef, stop: Boolean = false) = lock.withLock {
        _loaded.update { all ->
            // Whatever was loaded from the new place is gone, or the name would not have been free.
            // But with some providers a document keeps its uri, whatever its name and folder.
            all.filterValues { it.ref.uri == from.uri || it.ref.uri != to.uri }.mapValues { (_, recording) ->
                if (recording.ref.uri == from.uri) recording.copy(ref = to, stopped = recording.stopped || stop) else recording
            }
        }
        meta.rekey(from.key, to.key)
    }

    /** The file is deleted or gets other content: ends its playback and forgets the position. */
    suspend fun forget(ref: RecordingRef) = lock.withLock {
        unload(ref)
        meta.delete(ref.key)
    }

    private fun unload(ref: RecordingRef) = _loaded.update { all -> all.filterValues { it.ref.uri != ref.uri } }

    private val RecordingRef.key get() = uri.toString()

    private fun inOrder(block: suspend () -> Unit) {
        scope.launch { lock.withLock { block() } }
    }

    private suspend fun logged(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Position not read or saved", e)
        }
    }
}
