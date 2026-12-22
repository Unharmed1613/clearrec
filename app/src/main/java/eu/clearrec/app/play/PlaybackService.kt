package eu.clearrec.app.play

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommands
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.R
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.storage.RecordingRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.util.UUID

private const val TAG = "PlaybackService"
private const val SKIP_MS = 10_000L
private const val SAVE_INTERVAL_MS = 5_000L
private const val SILENCE_TIMEOUT_MS = 500L

/** A renamed file is not found for a moment; more than two attempts would only delay the error. */
private const val LOAD_RETRIES = 2
private const val START_NOTIFICATION = 2

/**
 * Plays recordings with the app in the background; use [PlayerConnection]. Media3 provides the
 * notification and passes on headset keys. Everything runs on the main thread.
 *
 * Exported, because the system has to reach it. See [onGetSession] for who else may.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as ClearRecApp
    private var playback: Playback? = null

    override fun onCreate() {
        super.onCreate()
        pauseRunning = { playback?.pauseForRecording() }
        scope.launch { app.uiOpen.collect { if (!it) playback?.endIfUnused() } }
    }

    /**
     * The app itself, the system, and apps that the user allowed to control media. Only the app
     * itself creates a player.
     */
    override fun onGetSession(controllerInfo: ControllerInfo): MediaSession? = when {
        controllerInfo.uid == Process.myUid() -> (playback ?: Playback().also { playback = it }).session
        controllerInfo.mayControl() -> playback?.session
        else -> null
    }

    /** Not sticky: after a crash there is nothing to go on with. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Media3 is in the foreground already when it starts the service itself.
        if (!isPlaybackOngoing()) keepForegroundPromise()
        super.onStartCommand(intent, flags, startId)
        if (playback == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    /**
     * Whoever used startForegroundService(), like the notification's play button before Android
     * 13, promised a foreground service. If then nothing plays, Android would crash the app, and
     * with it a running recording.
     */
    @SuppressLint("InlinedApi") // ServiceCompat drops the type where it is not known yet.
    private fun keepForegroundPromise() {
        val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        val name = getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(channel, name, NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.ic_stat_mic).build()
        try {
            ServiceCompat.startForeground(
                this, START_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: IllegalStateException) {
            Log.d(TAG, "Started without that promise", e)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) = app.onTaskRemoved()

    override fun onDestroy() {
        pauseRunning = null
        playback?.end()
        scope.cancel()
        super.onDestroy()
    }

    private inner class Playback : Player.Listener, MediaSession.Callback {
        private val saver = app.positions
        private val exo = createPlayer()

        /** Loaded, but not known to the player yet. */
        private var opening = false
        private var currentId: String? = null
        private var saving: Job? = null

        val session: MediaSession = MediaSession.Builder(
            this@PlaybackService, GuardedPlayer(exo) { RecorderStateHolder.busy.value },
        )
            // Part of the notification's intents; others cannot send them without it.
            .setId(UUID.randomUUID().toString())
            .setCallback(this)
            .setMediaButtonPreferences(
                listOf(
                    button(CommandButton.ICON_SKIP_BACK_10, Player.COMMAND_SEEK_BACK, R.string.skip_back),
                    button(CommandButton.ICON_SKIP_FORWARD_10, Player.COMMAND_SEEK_FORWARD, R.string.skip_forward),
                ),
            )
            .apply {
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    val flags = PendingIntent.FLAG_IMMUTABLE
                    setSessionActivity(PendingIntent.getActivity(this@PlaybackService, 0, it, flags))
                }
            }
            .build()

        private val following = scope.launch {
            launch { RecorderStateHolder.busy.collect { offerPlay(!it) } }
            saver.loaded.collect(::follow)
        }

        init {
            exo.addListener(this)
        }

        private fun createPlayer(): ExoPlayer {
            val files = ResolvingDataSource.Factory(DefaultDataSource.Factory(this@PlaybackService)) {
                it.withUri(currentUri(it.uri.schemeSpecificPart))
            }
            val speech = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
            return ExoPlayer.Builder(this@PlaybackService, RenderersFactory(this@PlaybackService))
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(files)
                        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(LOAD_RETRIES)),
                )
                .setAudioAttributes(speech, /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .setSeekBackIncrementMs(SKIP_MS)
                .setSeekForwardIncrementMs(SKIP_MS)
                .build()
        }

        /** On the loading thread. */
        private fun currentUri(id: String): Uri = saver.loaded.value[id]?.ref?.uri
            ?: throw DataSourceException(FileNotFoundException(), PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)

        private fun button(icon: Int, command: Int, name: Int) =
            CommandButton.Builder(icon).setPlayerCommand(command).setDisplayName(getString(name)).build()

        // Who may do what

        override fun onConnect(session: MediaSession, controller: ControllerInfo): ConnectionResult = when {
            // What the notification may do is also what the system offers elsewhere.
            controller.uid == Process.myUid() && !session.isMediaNotificationController(controller) ->
                ConnectionResult.accept(
                    ConnectionResult.DEFAULT_SESSION_COMMANDS, ConnectionResult.DEFAULT_PLAYER_COMMANDS,
                )
            controller.mayControl() ->
                ConnectionResult.accept(SessionCommands.EMPTY, remoteCommands(!RecorderStateHolder.busy.value))
            else -> ConnectionResult.reject()
        }

        /**
         * Android turns its play button into a pause button as soon as it is pressed, and leaves it
         * like that if nothing plays then. So there is none while [GuardedPlayer] would refuse.
         */
        private fun offerPlay(offered: Boolean) {
            for (controller in session.connectedControllers) {
                if (controller.uid == Process.myUid() && !session.isMediaNotificationController(controller)) continue
                session.setAvailableCommands(controller, SessionCommands.EMPTY, remoteCommands(offered))
            }
        }

        private fun remoteCommands(canPlay: Boolean) =
            REMOTE_COMMANDS.buildUpon().removeIf(Player.COMMAND_PLAY_PAUSE, !canPlay).build()

        /** Only the app itself gets here. The current recording is about to be replaced. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            save()
            opening = true
            return Futures.immediateFuture(
                mediaItems.map { it.buildUpon().setUri(Uri.fromParts("clearrec", it.mediaId, null)).build() },
            )
        }

        // Position

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            saving?.cancel()
            save()
            if (isPlaying) {
                saving = scope.launch {
                    while (true) {
                        delay(SAVE_INTERVAL_MS)
                        save()
                    }
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) save()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem?.mediaId == currentId) return
            currentId?.let(saver::close)
            currentId = mediaItem?.mediaId
            if (mediaItem == null) endIfUnused()
        }

        private fun save() {
            if (opening) return
            val id = currentId ?: return
            val ended = exo.playbackState == Player.STATE_ENDED
            positionToSave(exo.currentPosition, exo.duration, ended)?.let { saver.save(id, it) }
        }

        // State

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_READY && playbackState != Player.STATE_ENDED) return
            if (opening) {
                opening = false
                // The file may be shorter than when the position was saved.
                val position = exo.currentPosition
                if (position > 0 && resumePosition(position, exo.duration) == 0L) {
                    exo.seekTo(0)
                    return
                }
            }
            if (playbackState == Player.STATE_ENDED) {
                save()
                exo.pause()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) endIfUnused()
        }

        override fun onPlayerError(error: PlaybackException) {
            // PlayerConnection tells the user and unloads the recording.
            Log.w(TAG, "Not playable", error)
            save()
        }

        /** The file was renamed, moved or deleted. */
        private fun follow(loaded: Map<String, LoadedRecording>) {
            // The recording this service was waiting for may not come after all.
            val item = exo.currentMediaItem ?: return endIfUnused()
            val recording = loaded[item.mediaId]
            if (recording == null || recording.stopped) {
                save()
                exo.stop()
                exo.clearMediaItems()
            } else if (recording.ref.name != item.mediaMetadata.title) {
                // The same uri, so it plays on.
                exo.replaceMediaItem(0, item.buildUpon().setMediaMetadata(recording.ref.metadata()).build())
            }
        }

        /** Returns once nothing more can be heard. */
        suspend fun pauseForRecording() {
            if (!exo.playWhenReady) return
            exo.pause()
            // Behind the pause in the queue of the playback thread.
            val silent = CompletableDeferred<Unit>()
            exo.createMessage { _, _ -> silent.complete(Unit) }.send()
            withTimeoutOrNull(SILENCE_TIMEOUT_MS) { silent.await() }
        }

        /** There is a service as long as something is loaded, and with the app closed, as long as it plays. */
        fun endIfUnused() {
            // Not from within a callback of the player.
            scope.launch(Dispatchers.Main) {
                if (playback != this@Playback) return@launch
                val plays = exo.playWhenReady &&
                    exo.playbackState != Player.STATE_IDLE && exo.playbackState != Player.STATE_ENDED
                val unused = if (exo.mediaItemCount == 0) !isAnotherOpening() else !plays && !app.uiOpen.value
                if (unused) {
                    end()
                    stopSelf()
                }
            }
        }

        /** [PlayerConnection] has opened a recording that has not arrived here yet. */
        private fun isAnotherOpening() = saver.loaded.value.any { (id, it) -> id != currentId && !it.stopped }

        /** The controllers let go of the service when the session is gone. */
        fun end() {
            playback = null
            save()
            currentId?.let(saver::close)
            saving?.cancel()
            following.cancel()
            exo.removeListener(this)
            removeSession(session)
            session.release()
            exo.release()
            // The news of the released session would take a while, and commands until then get lost.
            app.player.onServiceEnded()
        }
    }

    companion object {
        /** All that anyone but the app itself may do. */
        private val REMOTE_COMMANDS = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TIMELINE,
        ).build()

        /** Set while there is a service. */
        @VisibleForTesting
        internal var pauseRunning: (suspend () -> Unit)? = null

        /** To be called on the main thread before the microphone is opened. */
        suspend fun pauseForRecording() {
            pauseRunning?.invoke()
        }
    }
}

/** What others see of a recording: its name, and an id without meaning. */
@OptIn(UnstableApi::class)
internal fun mediaItem(id: String, ref: RecordingRef, part: TrimRange? = null): MediaItem =
    MediaItem.Builder().setMediaId(id).setMediaMetadata(ref.metadata()).apply {
        if (part != null) {
            setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(part.startMs).setEndPositionMs(part.endMs).build(),
            )
        }
    }.build()

private fun RecordingRef.metadata() = MediaMetadata.Builder().setTitle(name).build()

/** Before Android 9 nobody can tell who uses the system's token, which only trusted apps get. */
@OptIn(UnstableApi::class)
internal fun ControllerInfo.mayControl(sdk: Int = Build.VERSION.SDK_INT): Boolean = uid == Process.myUid() ||
    isTrusted || sdk < 28 && packageName == ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME
