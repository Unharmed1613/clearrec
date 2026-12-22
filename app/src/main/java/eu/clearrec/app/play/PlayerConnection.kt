package eu.clearrec.app.play

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.storage.RecordingRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "PlayerConnection"
private const val UPDATE_INTERVAL_MS = 100L

enum class PlaybackProblem {
    /** The file no longer exists. */
    MISSING,

    /** The file cannot be read, for example without permission or with its SD card removed. */
    UNREADABLE,

    /** It is damaged or no audio Android can play. */
    UNPLAYABLE,
}

data class PlaybackError(val ref: RecordingRef, val problem: PlaybackProblem)

/**
 * [ref] is null if nothing is loaded; it follows the file when that is renamed or moved.
 * [durationMs] is 0 until the player knows it. [isPlaying] tells what the button should show.
 * [error] stays until [PlayerConnection.acknowledgeError]. [isPreview]: only a part of it is
 * loaded, see [PlayerConnection.preview]; the times are those within this part.
 */
data class PlayerUiState(
    val ref: RecordingRef? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val isPlaying: Boolean = false,
    val error: PlaybackError? = null,
    val isPreview: Boolean = false,
)

/**
 * The player for the user interface, one for the whole app; the service exists only from the
 * first [play] on. All functions belong on the main thread and return at once.
 */
@OptIn(UnstableApi::class)
class PlayerConnection(private val context: Context, private val positions: PositionSaver) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var controller: MediaController? = null
    private var opening: Job? = null
    private var openingPreview = false
    private var error: PlaybackError? = null
    private val _state = MutableStateFlow(PlayerUiState())

    /** While it plays, the position only advances for collectors. */
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    init {
        scope.launch { positions.loaded.collect { refresh() } }
        scope.launch {
            // One collector is this one.
            combine(_state, _state.subscriptionCount) { state, count -> state.isPlaying && count > 1 }
                .distinctUntilChanged()
                .collectLatest {
                    while (it) {
                        refresh()
                        delay(UPDATE_INTERVAL_MS)
                    }
                }
        }
    }

    /**
     * Goes on where [ref] was left. Does nothing from the start of a recording until it is
     * complete, see [RecorderStateHolder.busy], and while [ref] is being replaced.
     * [fromMs]: start there instead.
     */
    fun play(ref: RecordingRef, fromMs: Long? = null) {
        if (RecorderStateHolder.busy.value) return
        opening?.cancel()
        val current = controller
        if (current != null && _state.value.ref?.uri == ref.uri && !_state.value.isPreview) {
            fromMs?.let(::seekTo)
            current.play()
            return
        }
        open(ref, fromMs, part = null)
    }

    /** Plays only [part] of [ref], from its start, and leaves the position of [ref] as it is. */
    fun preview(ref: RecordingRef, part: TrimRange) {
        if (RecorderStateHolder.busy.value) return
        opening?.cancel()
        open(ref, fromMs = 0, part)
    }

    /** Without effect on anything but a preview. */
    fun endPreview() {
        if (openingPreview) opening?.cancel()
        if (_state.value.isPreview) controller?.clearMediaItems()
    }

    private fun open(ref: RecordingRef, fromMs: Long?, part: TrimRange?) {
        openingPreview = part != null
        opening = scope.launch {
            // Opened first: a service that has nothing else to do waits for it instead of ending.
            val (id, position) = positions.open(ref, isPreview = part != null) ?: return@launch
            val player = try {
                ensureActive()
                connect()
            } catch (e: CancellationException) {
                positions.close(id)
                throw e
            } catch (e: ExecutionException) {
                Log.w(TAG, "No player", e)
                positions.close(id)
                fail(ref, PlaybackProblem.UNPLAYABLE)
                return@launch
            }
            player.setMediaItem(mediaItem(id, ref, part), fromMs ?: position)
            player.prepare()
            player.play()
        }
    }

    fun pause() {
        controller?.pause()
    }

    /** Between play and pause. Like [play], it does not start anything during a recording. */
    fun toggle() {
        val player = controller ?: return
        if (!Util.shouldShowPlayButton(player)) {
            player.pause()
        } else if (!RecorderStateHolder.busy.value) {
            player.play()
        }
    }

    /** Within the recording; without effect if nothing is loaded. */
    fun seekTo(ms: Long) {
        val player = controller?.takeIf { it.mediaItemCount > 0 } ?: return
        player.seekTo(clampPosition(ms, player.duration))
    }

    fun skip(deltaMs: Long) {
        controller?.let { seekTo(it.currentPosition + deltaMs) }
    }

    fun acknowledgeError() {
        error = null
        refresh()
    }

    /** Called by the service right away, so that the next [play] connects anew. */
    internal fun onServiceEnded() {
        val ended = controller ?: return
        controller = null
        ended.release()
        refresh()
    }

    private suspend fun connect(): MediaController {
        controller?.let { return it }
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).setListener(connectionListener).buildAsync()
        val connected = suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { MediaController.releaseFuture(future) }
            future.addListener({
                if (!waiting.isActive) return@addListener
                try {
                    waiting.resume(future.get())
                } catch (e: ExecutionException) {
                    waiting.resumeWithException(e)
                } catch (e: CancellationException) {
                    waiting.resumeWithException(ExecutionException(e))
                }
            }, ContextCompat.getMainExecutor(context))
        }
        connected.addListener(playerListener)
        controller = connected
        return connected
    }

    private val connectionListener = object : MediaController.Listener {
        /** The service ended. Letting go of it allows Android to remove it. */
        override fun onDisconnected(controller: MediaController) {
            controller.release()
            if (this@PlayerConnection.controller == controller) {
                this@PlayerConnection.controller = null
                refresh()
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = refresh()

        override fun onPlayerError(error: PlaybackException) {
            val ref = _state.value.ref
            controller?.clearMediaItems()
            if (ref != null) fail(ref, problem(error.errorCode))
        }
    }

    private fun fail(ref: RecordingRef, problem: PlaybackProblem) {
        error = PlaybackError(ref, problem)
        refresh()
    }

    private fun refresh() {
        val player = controller
        val loaded = player?.currentMediaItem?.let { positions.loaded.value[it.mediaId] }?.takeIf { !it.stopped }
        val ref = loaded?.ref
        _state.value = if (player == null || ref == null) {
            PlayerUiState(error = error)
        } else {
            val duration = player.duration.coerceAtLeast(0)
            PlayerUiState(
                ref = ref,
                // Estimated between the player's reports, so it may be slightly beyond the end.
                positionMs = clampPosition(player.currentPosition, duration),
                durationMs = duration,
                isPlaying = !Util.shouldShowPlayButton(player),
                error = error,
                isPreview = loaded.isPreview,
            )
        }
    }
}

/** By the groups of [PlaybackException.errorCode]. */
internal fun problem(errorCode: Int): PlaybackProblem = when (errorCode) {
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackProblem.MISSING
    in 2000..2999 -> PlaybackProblem.UNREADABLE
    else -> PlaybackProblem.UNPLAYABLE
}
