package eu.clearrec.app.record

import android.media.AudioManager

/** MODE_IN_CALL and MODE_IN_COMMUNICATION; ringing does not count. */
fun isCall(audioMode: Int): Boolean =
    audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION

/** Tells when a call begins. A call that is already there at [reset] is none. */
class CallWatch(private val inCall: () -> Boolean) {
    private var before = false

    fun reset() {
        before = inCall()
    }

    /** True only once per call. */
    fun hasBegun(): Boolean {
        val now = inCall()
        return (now && !before).also { before = now }
    }
}
