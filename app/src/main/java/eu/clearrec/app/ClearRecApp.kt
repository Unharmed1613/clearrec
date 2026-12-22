package eu.clearrec.app

import android.app.Application
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.Settings
import eu.clearrec.app.record.ActiveRecordings
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.Recovery
import eu.clearrec.app.storage.RecordingRepository
import eu.clearrec.app.storage.purgeAtStart
import eu.clearrec.app.storage.StoreProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class ClearRecApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val db by lazy { AppDb.open(this) }
    val stores by lazy { StoreProvider(this, Settings(this)) }
    val recordings by lazy { RecordingRepository(db) { stores.current() } }
    val activeRecordings by lazy { ActiveRecordings(File(filesDir, "active-recording")) }
    val recovery by lazy { Recovery(activeRecordings) { stores.at(it) } }

    override fun onCreate() {
        super.onCreate()
        RecorderService.createChannel(this)
        scope.launch { recovery.run() }
        scope.launch {
            purgeAtStart { recordings }
        }
    }
}
