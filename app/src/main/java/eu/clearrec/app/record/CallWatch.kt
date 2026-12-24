package eu.clearrec.app.record

import android.media.AudioManager
import android.util.Log

private const val TAG = "CallWatch"

/** MODE_IN_CALL and MODE_IN_COMMUNICATION; ringing does not count. */
fun isCall(audioMode: Int): Boolean =
    audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION

/**
 * Tells when a call begins. A call that is already there at [reset] is none. If [inCall] fails,
 * nothing has changed: the recording matters more than noticing a call.
 */
class CallWatch(private val inCall: () -> Boolean) {
    /** Null if unknown; then the next look only finds out, as the call may be an old one. */
    private var before: Boolean? = null
    private var failureLogged = false

    fun reset() {
        before = look()
    }

    /** True only once per call. */
    fun hasBegun(): Boolean {
        val now = look() ?: return false
        return (now && before == false).also { before = now }
    }

    /** Null if it fails. */
    private fun look(): Boolean? = try {
        inCall()
    } catch (e: RuntimeException) {
        // Once is enough, there is a look every second.
        if (!failureLogged) Log.w(TAG, "Calls may go unnoticed", e)
        failureLogged = true
        null
    }
}
