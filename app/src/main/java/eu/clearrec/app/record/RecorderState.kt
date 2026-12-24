package eu.clearrec.app.record

import eu.clearrec.app.storage.RecordingRef
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class FailReason {
    MIC_BUSY,
    STORAGE_FULL,

    /** The file or the whole storage cannot be found where it was; it may only have been moved. */
    STORAGE_GONE,

    /** The storage location is out of reach, so what was recorded can neither be listed nor named now. */
    LOCATION_UNREACHABLE,

    /**
     * The microphone permission is missing, up to Android 10 also the storage permission, or
     * the app was not visible when the recording should start.
     */
    PERMISSION,

    /** Anything else. */
    FAILED,
}

/** The times count what is in the file. */
sealed interface RecorderState {
    data object Idle : RecorderState

    /** [silenced]: another app or a call has the microphone, so only silence is recorded. */
    data class Recording(
        val ref: RecordingRef,
        val elapsedMs: Long,
        val level: Float,
        val silenced: Boolean = false,
    ) : RecorderState

    /** [byCall]: not by the user, but because a call has begun. */
    data class Paused(val ref: RecordingRef, val elapsedMs: Long, val byCall: Boolean = false) : RecorderState

    data class Finished(val ref: RecordingRef) : RecorderState

    /** Whatever was recorded until then is kept, unless the file itself is gone. */
    data class Failed(val reason: FailReason) : RecorderState
}

fun RecorderState.isPausedByCall() = this is RecorderState.Paused && byCall

/** What [RecorderService] is doing, for the whole app. */
object RecorderStateHolder {
    private val _state = MutableStateFlow<RecorderState>(RecorderState.Idle)
    val state: StateFlow<RecorderState> = _state.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /**
     * True from before the microphone opens until the recording is complete, unlike [state] also
     * while there is no file yet. Nothing may be played then, because it would be recorded.
     */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    internal fun setBusy(busy: Boolean) {
        _busy.value = busy
    }

    internal fun set(state: RecorderState) {
        _state.value = state
    }

    /** Back to idle once the user has seen [seen], which is Finished or Failed. */
    fun acknowledge(seen: RecorderState) {
        if (seen is RecorderState.Finished || seen is RecorderState.Failed) {
            _state.compareAndSet(seen, RecorderState.Idle)
        }
    }
}
