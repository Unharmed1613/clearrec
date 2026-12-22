package eu.clearrec.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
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
    val recordings by lazy { RecordingRepository(db, recovery) { stores.current() } }
    val activeRecordings by lazy { ActiveRecordings(File(filesDir, "active-recording")) }
    val recovery by lazy { Recovery(activeRecordings) { stores.at(it) } }

    override fun onCreate() {
        super.onCreate()
        RecorderService.createChannel(this)
        scope.launch { recovery.run() }
        // A location that was out of reach may be back.
        registerActivityLifecycleCallbacks(OnForeground { scope.launch { recovery.run() } })
        scope.launch {
            purgeAtStart { recordings }
        }
    }
}

/** Calls [action] whenever the first activity becomes visible. */
private class OnForeground(private val action: () -> Unit) : Application.ActivityLifecycleCallbacks {
    private var visible = 0

    override fun onActivityStarted(activity: Activity) {
        if (visible++ == 0) action()
    }

    override fun onActivityStopped(activity: Activity) {
        visible--
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
