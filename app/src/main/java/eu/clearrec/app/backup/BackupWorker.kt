package eu.clearrec.app.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.MainActivity
import eu.clearrec.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CHANNEL = "backup"
private const val NOTIFICATION = 20

/**
 * What the user starts goes on with the app closed, as a foreground service. The daily backup has no
 * [TASK] and gets about ten minutes from Android; the next one goes on with what is missing.
 */
class BackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val app = context.applicationContext as ClearRecApp

    override suspend fun doWork(): Result = coroutineScope {
        val task = inputData.getString(TASK)?.let(BackupTask::valueOf)
        val file = inputData.getString(FILE)?.let(Uri::parse)
        val notifying = if (task == null) null else {
            try {
                setForeground(foreground(task, null))
                launch { showProgress(task) }
            } catch (e: IllegalStateException) {
                // Android started it again with the app closed. It runs, but only for a while and without a notification.
                Log.w("BackupWorker", "Not in the foreground", e)
                null
            }
        }
        try {
            val isDone = app.backups.run(task ?: BackupTask.UPLOAD, file, isManual = task != null, ::isCancelled)
            if (isDone) Result.success() else Result.retry()
        } finally {
            if (notifying != null) withContext(NonCancellable) {
                notifying.cancelAndJoin()
                // It may have been updated once more after Android took it away.
                app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
            }
        }
    }

    /** As opposed to: Android ended it and starts it again. */
    private suspend fun isCancelled(): Boolean {
        val state = withContext(Dispatchers.IO) { WorkManager.getInstance(app).getWorkInfoById(id).get()?.state }
        return state == null || state == WorkInfo.State.CANCELLED
    }

    private suspend fun showProgress(task: BackupTask) {
        val manager = app.getSystemService(NotificationManager::class.java)
        while (true) {
            // More often, Android drops some.
            delay(1000)
            val running = app.backups.running.value ?: continue
            manager.notify(NOTIFICATION, notification(task, running.progress))
        }
    }

    private fun foreground(task: BackupTask, progress: Float?): ForegroundInfo {
        val name = app.getString(R.string.channel_backup)
        app.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW))
        val notification = notification(task, progress)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION, notification)
        }
    }

    private fun notification(task: BackupTask, progress: Float?): Notification {
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(app.getString(task.label))
            .setProgress(100, ((progress ?: 0f) * 100).toInt(), progress == null)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, app.getString(R.string.cancel), WorkManager.getInstance(app).createCancelPendingIntent(id))
            .build()
    }

    companion object {
        const val TASK = "task"
        const val FILE = "file"
    }
}

val BackupTask.label: Int
    get() = when (this) {
        BackupTask.EXPORT -> R.string.exporting
        BackupTask.IMPORT, BackupTask.DOWNLOAD -> R.string.restoring
        BackupTask.UPLOAD -> R.string.uploading
    }
