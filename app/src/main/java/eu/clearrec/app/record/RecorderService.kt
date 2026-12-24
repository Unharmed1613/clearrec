package eu.clearrec.app.record

import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.text.format.DateUtils
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.R
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.play.PlaybackService
import eu.clearrec.app.storage.FolderPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

private const val TAG = "RecorderService"
private const val CHANNEL = "recording"
private const val NOTIFICATION = 1

/** Longer than the longest recording. */
private const val WAKE_LOCK_MS = 14 * DateUtils.HOUR_IN_MILLIS

/**
 * Keeps the device awake while there is audio to write, but not during a pause. Follows what the
 * recorder does and not the buttons: Resume and Pause in quick succession change nothing there.
 */
internal class RecordingWakeLock(context: Context) {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clearrec:recording")
        .apply { setReferenceCounted(false) }

    val isHeld: Boolean get() = lock.isHeld

    fun acquire() = lock.acquire(WAKE_LOCK_MS)
    fun release() = lock.release()

    fun follow(state: RecorderState) {
        if (state is RecorderState.Recording) {
            if (!isHeld) acquire()
        } else {
            release()
        }
    }
}

/**
 * Records in the foreground, so that it goes on with the screen locked and without the
 * activity. Use [start] and [send]; [RecorderStateHolder] tells what happens.
 *
 * All methods run on the main thread. [Recorder.run] has its own, and from there it also reports
 * its state to [wakeLock] and [RecorderStateHolder].
 */
class RecorderService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recorder: Recorder? = null
    private var lastStartId = 0

    private val wakeLock by lazy { RecordingWakeLock(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> if (recorder == null) begin(FolderPath.parse(intent.getStringExtra(EXTRA_FOLDER).orEmpty()))
            ACTION_PAUSE -> recorder?.pause()
            ACTION_RESUME -> recorder?.resume()
            ACTION_STOP -> recorder?.stop()
        }
        if (recorder == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    /** The recording is completed even without the service. */
    override fun onDestroy() {
        recorder?.stop()
    }

    private fun begin(folder: FolderPath) {
        if (!mayRecord(this) || !enterForeground()) {
            RecorderStateHolder.set(RecorderState.Failed(FailReason.PERMISSION))
            return
        }
        wakeLock.acquire()
        RecorderStateHolder.setBusy(true)
        RecorderStateHolder.set(RecorderState.Idle)
        val app = application as ClearRecApp
        val format = AudioFormat()
        val audioManager = getSystemService(AudioManager::class.java)
        val recorder = Recorder(
            folder, { app.stores.current() }, app.activeRecordings, SystemMicrophone(format), format,
            inCall = { isCall(audioManager.mode) },
        ) {
            wakeLock.follow(it)
            RecorderStateHolder.set(it)
        }
        this.recorder = recorder
        scope.launch {
            pausePlayback()
            val updates = launch { showChanges() }
            val end = record(recorder)
            updates.cancel()
            finish(end)
        }
    }

    /** The recording matters more than what may be heard in it. */
    private suspend fun pausePlayback() {
        try {
            PlaybackService.pauseForRecording()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Playback not paused", e)
        }
    }

    private suspend fun record(recorder: Recorder): RecorderState {
        val thread = Executors.newSingleThreadExecutor { work ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                work.run()
            }, "recorder")
        }.asCoroutineDispatcher()
        return thread.use { withContext(it) { recorder.run() } }
    }

    private fun finish(end: RecorderState) {
        recorder = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        wakeLock.release()
        // Not if another start is already on its way.
        stopSelf(lastStartId)
        RecorderStateHolder.setBusy(false)
        RecorderStateHolder.set(end)
    }

    /** Only one update per change; the system itself counts the time. */
    private suspend fun showChanges() {
        val manager = getSystemService(NotificationManager::class.java)
        RecorderStateHolder.state.distinctUntilChangedBy { Triple(it::class, it.isPausedByCall(), it.soundProblem()) }.collect {
            when (it) {
                is RecorderState.Recording ->
                    manager.notify(NOTIFICATION, notification(it.ref.name, it.elapsedMs, false, problem = it.soundProblem()))
                is RecorderState.Paused -> manager.notify(NOTIFICATION, notification(it.ref.name, it.elapsedMs, true, it.byCall))
                else -> Unit
            }
        }
    }

    /**
     * Fails if the app is no longer visible: since Android 12 for every service of this kind,
     * since Android 14 especially for the microphone. ServiceCompat drops the type where it is
     * not known yet.
     */
    @SuppressLint("InlinedApi")
    private fun enterForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION, notification(getString(R.string.starting), null, false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        true
    } catch (e: SecurityException) {
        Log.w(TAG, "Microphone not allowed", e)
        false
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Foreground not allowed", e)
        false
    }

    /** [elapsedMs] is null before the first audio, [problem] see [soundProblem]. */
    private fun notification(
        title: String,
        elapsedMs: Long?,
        paused: Boolean,
        byCall: Boolean = false,
        @StringRes problem: Int? = null,
    ): Notification {
        val time = DateUtils.formatElapsedTime((elapsedMs ?: 0) / 1000)
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(title)
            .setContentText(
                when {
                    byCall -> getString(R.string.paused_by_call_at, time)
                    paused -> getString(R.string.paused_at, time)
                    problem != null -> getString(problem)
                    elapsedMs != null -> getString(R.string.recording)
                    else -> null
                },
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // The buttons are needed on the lock screen.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setShowWhen(elapsedMs != null && !paused)
            .setUsesChronometer(elapsedMs != null && !paused)
            .setWhen(System.currentTimeMillis() - (elapsedMs ?: 0))
            .addAction(
                if (paused) action(R.string.action_resume, ACTION_RESUME) else action(R.string.action_pause, ACTION_PAUSE),
            )
            .addAction(action(R.string.action_stop, ACTION_STOP))
            .build()
    }

    private fun action(label: Int, action: String) = NotificationCompat.Action(
        0, getString(label),
        PendingIntent.getService(this, 0, intent(this, action), PendingIntent.FLAG_IMMUTABLE),
    )

    companion object {
        const val ACTION_START = "eu.clearrec.app.action.START"
        const val ACTION_PAUSE = "eu.clearrec.app.action.PAUSE"
        const val ACTION_RESUME = "eu.clearrec.app.action.RESUME"
        const val ACTION_STOP = "eu.clearrec.app.action.STOP"

        /** [FolderPath] as text; the storage location itself if missing. */
        private const val EXTRA_FOLDER = "folder"

        /** The app must be visible. Does nothing if a recording is running. */
        fun start(context: Context, folder: FolderPath = FolderPath.ROOT) {
            val intent = intent(context, ACTION_START).putExtra(EXTRA_FOLDER, folder.toString())
            if (!mayRecord(context) || !deliver(context, intent)) {
                RecorderStateHolder.set(RecorderState.Failed(FailReason.PERMISSION))
            }
        }

        /** One of the other actions; without effect if nothing is being recorded. */
        fun send(context: Context, action: String) {
            deliver(context, intent(context, action))
        }

        /**
         * Not startForegroundService(): that crashes the app if the service may then not enter
         * the foreground, for example because the user has just left the app. A visible app may
         * always start a service, and so may one that is recording.
         */
        private fun deliver(context: Context, intent: Intent): Boolean = try {
            context.startService(intent)
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "App is not visible", e)
            false
        }

        private fun mayRecord(context: Context) =
            ContextCompat.checkSelfPermission(context, RECORD_AUDIO) == PERMISSION_GRANTED

        private fun intent(context: Context, action: String) =
            Intent(context, RecorderService::class.java).setAction(action)

        fun createChannel(context: Context) {
            val name = context.getString(R.string.channel_recording)
            // Lower ones are listed at the bottom, with the buttons folded away.
            val channel = NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
