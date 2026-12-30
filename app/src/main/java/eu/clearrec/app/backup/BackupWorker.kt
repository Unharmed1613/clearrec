package eu.clearrec.app.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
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

/** So often Android may interrupt a backup file. It cannot be continued, only begun again. */
private const val MAX_INTERRUPTIONS = 3

/**
 * What the user starts goes on with the app closed, for about ten minutes at a time. Then Android starts
 * it again later: restoring goes on with what is missing, a backup file begins anew. The daily backup has
 * no [TASK].
 */
class BackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val app = context.applicationContext as ClearRecApp

    override suspend fun doWork(): Result = coroutineScope {
        val task = inputData.getString(TASK)?.let(BackupTask::valueOf)
        val file = inputData.getString(FILE)?.let(Uri::parse)
        if (task == BackupTask.EXPORT && file != null && runAttemptCount >= MAX_INTERRUPTIONS) {
            app.backups.giveUp(task, file)
            // From an attempt that ended with the process.
            app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
            return@coroutineScope Result.failure()
        }
        val notifying = if (task == null) null else launch { showProgress(task) }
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
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.channel_backup), NotificationManager.IMPORTANCE_LOW),
        )
        while (true) {
            // More often, Android drops some.
            delay(1000)
            val running = app.backups.running.value ?: continue
            manager.notify(NOTIFICATION, notification(task, running.progress))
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
