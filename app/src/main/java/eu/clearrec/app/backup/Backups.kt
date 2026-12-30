package eu.clearrec.app.backup

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.cloud.CloudException
import eu.clearrec.app.cloud.CloudLink
import eu.clearrec.app.cloud.CloudStatus
import eu.clearrec.app.cloud.LocalException
import eu.clearrec.app.core.SortOrder
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.record.isStorageFull
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.listRecordingsBelow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "Backups"
private const val NOW = "backup"
private const val DAILY = "daily-backup"

enum class BackupTask { EXPORT, IMPORT, UPLOAD, DOWNLOAD }

/** [progress] is 0..1, null as long as nobody knows. */
data class RunningBackup(val task: BackupTask, val progress: Float? = null)

sealed interface BackupProblem {
    data class Storage(val error: StorageError) : BackupProblem
    data class InCloud(val error: CloudError) : BackupProblem

    /** The chosen file can no longer be written or read. */
    data object File : BackupProblem

    /** The chosen file has something in it, maybe an earlier backup. */
    data object NotEmpty : BackupProblem

    /** It is no backup of clearrec, or damaged. */
    data object Unreadable : BackupProblem
    data object Newer : BackupProblem

    /** There was nothing to put into it. */
    data object Nothing : BackupProblem
}

/** With a [problem], what is [done] stays done. */
data class BackupResult(
    val task: BackupTask, val done: Int = 0, val present: Int = 0, val failed: Int = 0, val problem: BackupProblem? = null,
)

/** Backup files and the backup in the cloud. One at a time, also with the app closed, see [BackupWorker]. */
class Backups(private val app: ClearRecApp, private val scope: CoroutineScope) {
    val link = CloudLink(app)
    private val work get() = WorkManager.getInstance(app)
    private val busy = Mutex()
    private val notes = BackupNotes(app.getSharedPreferences("backup", Context.MODE_PRIVATE))

    /** What is being done now, whoever started it. */
    @Volatile
    private var current: Job? = null

    private val _running = MutableStateFlow<RunningBackup?>(null)
    val running: StateFlow<RunningBackup?> = _running.asStateFlow()

    /** Of what the user started, until [acknowledge]d, also if the app was closed meanwhile. */
    private val _result = MutableStateFlow(notes.result())
    val result: StateFlow<BackupResult?> = _result.asStateFlow()

    private val _signIn = MutableStateFlow<Result<Boolean>?>(null)

    /** How signing in ended; true if connected, false if declined. */
    val signIn: StateFlow<Result<Boolean>?> = _signIn.asStateFlow()

    fun acknowledge(result: BackupResult) {
        if (_result.compareAndSet(result, null)) notes.setResult(null)
    }

    fun acknowledgeSignIn() {
        _signIn.value = null
    }

    /** Google's question; null if there is none, because it is connected now. */
    suspend fun askGoogle(): IntentSender? = link.askGoogle().also { schedule() }

    fun onSignInAnswer(answer: Uri) = signingIn { link.finishSignIn(answer) }

    fun onGoogleAnswer(answer: Intent?) = signingIn { link.finishGoogle(answer) }

    private fun signingIn(finish: suspend () -> Boolean) {
        scope.launch {
            _signIn.value = try {
                // For another account, the daily backup is off.
                Result.success(finish().also { schedule() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Not signed in", e)
                Result.failure(e)
            }
        }
    }

    /** [file] is what the user chose for [BackupTask.EXPORT] and [BackupTask.IMPORT]. */
    fun start(task: BackupTask, file: Uri? = null) {
        // At once, so that a double tap does not start another.
        if (!_running.compareAndSet(null, RunningBackup(task))) return
        // Otherwise the access could end with the activity.
        if (file != null) grant(file) { takePersistableUriPermission(file, it) }
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInputData(workDataOf(BackupWorker.TASK to task.name, BackupWorker.FILE to file?.toString()))
            .build()
        work.enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancel() {
        work.cancelUniqueWork(NOW)
        // The daily backup only stops for today.
        current?.cancel()
        // If it has not even begun, nobody else says that it is over.
        if (busy.tryLock()) {
            _running.value = null
            busy.unlock()
        }
    }

    fun disconnect() {
        if (_running.value?.task.let { it == BackupTask.UPLOAD || it == BackupTask.DOWNLOAD }) cancel()
        link.disconnect()
        schedule()
    }

    fun update(change: (CloudStatus) -> CloudStatus) {
        link.update(change)
        schedule()
    }

    private fun schedule() {
        val status = link.status.value
        if (status == null || !status.isAutomatic) {
            work.cancelUniqueWork(DAILY)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (status.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<BackupWorker>(1, TimeUnit.DAYS).setConstraints(constraints).build()
        work.enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * [isManual]: the user waits for the result. [isCancelled] tells, when the work has to stop, whether
     * that is for good or Android starts it again later. False if something else is running.
     */
    internal suspend fun run(task: BackupTask, file: Uri?, isManual: Boolean, isCancelled: suspend () -> Boolean): Boolean {
        // Switched off, but not yet cancelled.
        if (!isManual && link.status.value?.isAutomatic != true) return true
        if (!busy.tryLock()) return false
        try {
            _running.value = RunningBackup(task)
            val provider = link.status.value?.provider
            val result = coroutineScope {
                async(Dispatchers.IO) { attempt(task, file) }.also { current = it }.await()
            }
            if (task == BackupTask.UPLOAD || task == BackupTask.DOWNLOAD) {
                link.update { if (it.provider == provider) it.after(result, isManual) else it }
            }
            if (isManual) {
                notes.setResult(result)
                _result.value = result
            }
            if (file != null) letGo(file, isFinished = result.problem == null)
            return true
        } catch (e: CancellationException) {
            val isStopped = !currentCoroutineContext().isActive
            withContext(NonCancellable + Dispatchers.IO) {
                if (file != null && (!isStopped || isCancelled())) letGo(file, isFinished = false)
            }
            if (isStopped) throw e
            return true
        } finally {
            current = null
            _running.value = null
            busy.unlock()
        }
    }

    /** Android interrupted it again and again, so that place is too slow. */
    internal suspend fun giveUp(task: BackupTask, file: Uri) {
        letGo(file, isFinished = false)
        val result = BackupResult(task, problem = BackupProblem.File)
        notes.setResult(result)
        _result.value = result
        _running.value = null
    }

    private fun CloudStatus.after(result: BackupResult, isManual: Boolean): CloudStatus {
        val problem = result.problem
        val isComplete = result.task == BackupTask.UPLOAD && problem == null && result.failed == 0
        val now = copy(
            error = (problem as? BackupProblem.InCloud)?.error,
            storageError = (problem as? BackupProblem.Storage)?.error,
            missing = result.failed,
            lastBackup = if (isComplete) System.currentTimeMillis() else lastBackup,
        )
        // The same problem every day is told only once.
        val isKnown = isSeen && now.error == error && now.storageError == storageError
        return now.copy(isSeen = isManual || problem == null || isKnown)
    }

    /** What the picker gave is no longer needed. Half a backup would only pretend to be one. */
    private suspend fun letGo(file: Uri, isFinished: Boolean) = withContext(Dispatchers.IO) {
        if (notes.ownFile == file.toString()) {
            if (!isFinished) discard(file)
            notes.ownFile = null
        }
        grant(file) { releasePersistableUriPermission(file, it) }
    }

    /** Reading and writing one by one, because the picker grants only what was asked for. */
    private fun grant(file: Uri, change: ContentResolver.(flag: Int) -> Unit) {
        for (flag in listOf(Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
            try {
                app.contentResolver.change(flag)
            } catch (_: SecurityException) {
            }
        }
    }

    private suspend fun attempt(task: BackupTask, file: Uri?): BackupResult {
        return try {
            // Interrupted recordings get their length.
            app.recovery.run()
            val store = app.stores.chosen()
            val tally = when (task) {
                BackupTask.EXPORT -> export(checkNotNull(file), store) ?: return BackupResult(task, problem = BackupProblem.Nothing)
                BackupTask.IMPORT -> import(checkNotNull(file), store)
                BackupTask.UPLOAD -> CloudBackup.upload(cloud(), store, finished(store), ::onProgress)
                BackupTask.DOWNLOAD -> CloudBackup.download(cloud(), Restorer(store), ::onProgress)
            }
            BackupResult(task, tally.done, tally.present, tally.failed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed: $task", e)
            BackupResult(task, problem = problemOf(e, isFile = file != null))
        }
    }

    private fun problemOf(e: Throwable, isFile: Boolean): BackupProblem = when {
        e is LocalException -> problemOf(e.cause, isFile)
        e is CloudException -> BackupProblem.InCloud(e.error)
        e is NotEmptyException -> BackupProblem.NotEmpty
        e is NewerBackupException -> BackupProblem.Newer
        e is BadBackupException -> BackupProblem.Unreadable
        e is StorageException -> BackupProblem.Storage(e.error)
        e.isStorageFull() -> BackupProblem.Storage(StorageError.STORAGE_FULL)
        isFile -> BackupProblem.File
        else -> BackupProblem.Storage(StorageError.FAILED)
    }

    private fun cloud() = link.cloud(link.status.value?.provider ?: throw CloudException(CloudError.SIGNED_OUT))

    /** Without what is being recorded. */
    private suspend fun finished(store: RecordingStore): List<RecordingEntry> {
        val entries = store.listRecordingsBelow(FolderPath.ROOT)
        // Asked afterwards: one that began meanwhile may be listed.
        return entries.filterNot { app.activeRecordings.isLive(it.ref.uri.toString()) }
    }

    /** Null if there is nothing to save. */
    private suspend fun export(file: Uri, store: RecordingStore): Tally? {
        val isOwn = notes.ownFile == file.toString()
        // The picker also gives files that exist. An earlier backup must not be lost for one that may fail.
        val size = if (isOwn) 0 else sizeOf(file)
        if (size != null && size > 0) throw NotEmptyException()
        // Without a size nobody knows whose content it is. Then nothing is deleted, whatever happens.
        if (size != null) notes.ownFile = file.toString()
        val entries = finished(store)
        if (entries.isEmpty()) return null
        val positions = entries.mapNotNull { app.db.meta().get(it.ref.uri.toString()) }.associate { it.key to it.playbackPositionMs }
        // "wt": what the file held before may have been longer.
        val output = app.contentResolver.openOutputStream(file, "wt") ?: throw IOException("Not writable")
        return BackupFile.write(output, store, entries, app.settings.sortOrder.first().name, positions, ::onProgress)
    }

    private class NotEmptyException : IOException("Not empty")

    /** Null if it cannot be told. */
    private fun sizeOf(file: Uri): Long? = try {
        app.contentResolver.openFileDescriptor(file, "r")?.use { it.statSize }?.takeIf { it >= 0 }
    } catch (e: Exception) {
        Log.w(TAG, "Size not known", e)
        null
    }

    private suspend fun import(file: Uri, store: RecordingStore): Tally {
        val input = app.contentResolver.openInputStream(file) ?: throw IOException("Not readable")
        return BackupFile.read(
            input, Restorer(store), ::onProgress,
            onExtras = { name -> SortOrder.entries.firstOrNull { it.name == name }?.let { app.settings.setSortOrder(it) } },
            onRestored = { ref, position ->
                if (position > 0) app.db.meta().put(RecordingMeta(ref.uri.toString(), position))
            },
        )
    }

    private fun discard(file: Uri) {
        try {
            DocumentsContract.deleteDocument(app.contentResolver, file)
        } catch (e: Exception) {
            Log.w(TAG, "Unfinished file not deleted", e)
        }
    }

    private fun onProgress(done: Long, total: Long) {
        val progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
        // In whole percent, or every piece would draw the screen anew.
        _running.value = _running.value?.let {
            if (((it.progress ?: -1f) * 100).toInt() == ((progress ?: -1f) * 100).toInt()) it else it.copy(progress = progress)
        }
    }
}
