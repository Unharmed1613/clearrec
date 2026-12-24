package eu.clearrec.app.record

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.time.Instant

private const val TAG = "ExitReasons"

/** OsConstants.SIGKILL, which is only known on the device. */
private const val SIGKILL = 9

/** One end of the app's process, with the values of ApplicationExitInfo. */
data class ProcessExit(val reason: Int, val status: Int, val at: Instant)

/** Whether the system ended the recording begun at [startedAt]. The first exit after that counts. */
@SuppressLint("InlinedApi") // Older versions of Android never report the newer reasons.
fun wasEndedBySystem(exits: List<ProcessExit>, startedAt: Instant, updatedAt: Instant): Boolean {
    // An update ends the app, too.
    if (updatedAt > startedAt) return false
    val exit = exits.filter { it.at > startedAt }.minByOrNull { it.at } ?: return false
    return when (exit.reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_FREEZER,
        ApplicationExitInfo.REASON_OTHER,
        -> true
        // How some manufacturers save battery.
        ApplicationExitInfo.REASON_SIGNALED -> exit.status == SIGKILL
        else -> false
    }
}

/** Empty before Android 11. */
fun processExits(context: Context): List<ProcessExit> {
    if (Build.VERSION.SDK_INT < 30) return emptyList()
    return try {
        context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 0)
            .map { ProcessExit(it.reason, it.status, Instant.ofEpochMilli(it.timestamp)) }
    } catch (e: Exception) {
        Log.w(TAG, "Exits not known", e)
        emptyList()
    }
}
