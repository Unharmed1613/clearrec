package eu.clearrec.app

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import eu.clearrec.app.backup.Backups
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.Settings
import eu.clearrec.app.edit.TrimNote
import eu.clearrec.app.edit.Trimmer
import eu.clearrec.app.edit.UnfinishedTrims
import eu.clearrec.app.play.PlayerConnection
import eu.clearrec.app.play.PositionSaver
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecordingProcess
import eu.clearrec.app.record.Recovery
import eu.clearrec.app.record.processExits
import eu.clearrec.app.record.wasEndedBySystem
import eu.clearrec.app.share.SharedFiles
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingRepository
import eu.clearrec.app.storage.purgeAtStart
import eu.clearrec.app.storage.StoreProvider
import eu.clearrec.app.waveform.WaveformCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

class ClearRecApp : Application() {
    /** Whether the app is open or in the recents list, as opposed to closed or swiped away. */
    val uiOpen: StateFlow<Boolean> get() = _uiOpen
    private val _uiOpen = MutableStateFlow(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val db by lazy { AppDb.open(this) }
    val settings by lazy { Settings(this) }
    val stores: StoreProvider by lazy { 
        StoreProvider(this, settings) { unfinishedTrims.needs(it) || activeRecordings.needs(it) }
    }
    val recordings by lazy { RecordingRepository(db, recovery, positions = positions) { stores.current() } }
    val positions by lazy { PositionSaver(db.meta()) { fileExists(it.uri) } }
    val player by lazy { PlayerConnection(this, positions) }
    val waveforms by lazy { WaveformCache(File(cacheDir, "waveforms")) }
    val sharedFiles by lazy { SharedFiles(File(cacheDir, "shared")) }
    val activeRecordings by lazy { ActiveRecordings(File(filesDir, "active-recording")) }
    val unfinishedTrims: UnfinishedTrims by lazy {
        UnfinishedTrims(File(filesDir, "trimming"), activeRecordings, ::onTrimEnded, { stores.current() }) { stores.at(it) }
    }
    val recovery by lazy {
        Recovery(activeRecordings, unfinishedTrims, stores::releaseUnneeded, ::endedBySystem) { stores.at(it) }
    }
    val backups by lazy { Backups(this, scope) }
    val trimmer by lazy { Trimmer(recordings, unfinishedTrims) { getString(R.string.trimmed_mark) } }

    override fun onCreate() {
        super.onCreate()
        RecorderService.createChannel(this)
        scope.launch { recovery.run() }
        // A location that was out of reach may be back.
        registerActivityLifecycleCallbacks(Activities({ scope.launch { recovery.run() } }, { _uiOpen.value = it }))
        scope.launch {
            purgeAtStart { recordings }
        }
        scope.launch(Dispatchers.IO) { sharedFiles.purge() }
    }

    /** Android may have removed the activity long before, without closing the app. */
    fun onTaskRemoved() {
        _uiOpen.value = false
    }

    private fun endedBySystem(process: RecordingProcess): Boolean {
        val updatedAt = Instant.ofEpochMilli(packageManager.getPackageInfo(packageName, 0).lastUpdateTime)
        return wasEndedBySystem(processExits(this), process, updatedAt)
    }

    /** After a restart, so nobody else tidies up. */
    private suspend fun onTrimEnded(note: TrimNote, replaced: Boolean) {
        if (replaced) {
            positions.forget(RecordingRef(FolderPath.parse(note.folder), note.name, Uri.parse(note.uri)))
        }
        stores.releaseUnneeded(note.location)
    }

    /** False also if that cannot be told. */
    private suspend fun fileExists(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            if (DocumentsContract.isDocumentUri(this@ClearRecApp, uri)) {
                // Opening it might make a cloud provider download it.
                val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                contentResolver.query(uri, columns, null, null, null)?.use { it.count > 0 } == true
            } else {
                contentResolver.openFileDescriptor(uri, "r")?.close() != null
            }
        } catch (_: Exception) {
            false
        }
    }
}

/** [onForeground]: the first activity becomes visible. [onOpen]: the first is created, or the last closed. */
private class Activities(
    private val onForeground: () -> Unit,
    private val onOpen: (Boolean) -> Unit,
) : Application.ActivityLifecycleCallbacks {
    private var existing = 0
    private var visible = 0

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        existing++
        onOpen(true)
    }

    override fun onActivityDestroyed(activity: Activity) {
        // Otherwise it comes back, for example after the screen was turned.
        if (--existing == 0 && activity.isFinishing) onOpen(false)
    }

    override fun onActivityStarted(activity: Activity) {
        if (visible++ == 0) onForeground()
    }

    override fun onActivityStopped(activity: Activity) {
        visible--
    }

    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
