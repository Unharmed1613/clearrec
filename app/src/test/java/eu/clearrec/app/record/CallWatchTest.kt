package eu.clearrec.app.record

import org.junit.Assert.assertEquals
import org.junit.Test

class CallWatchTest {
    private var inCall = false
    private val watch = CallWatch { inCall }

    private fun look(vararg calls: Boolean) = calls.map {
        inCall = it
        watch.hasBegun()
    }

    @Test
    fun aCallBeginsOnce() {
        watch.reset()
        assertEquals(listOf(false, true, false, false), look(false, true, true, false))
        assertEquals(listOf(true, false), look(true, true))
    }

    @Test
    fun aCallThatIsAlreadyThereDoesNotCount() {
        inCall = true
        watch.reset()
        assertEquals(listOf(false, false, false, true), look(true, true, false, true))
    }

    /** Null fails. */
    private fun lookOrFail(vararg calls: Boolean?): List<Boolean> {
        val left = calls.toMutableList()
        val watch = CallWatch { left.removeAt(0) ?: throw IllegalStateException() }
        watch.reset()
        return List(left.size) { watch.hasBegun() }
    }

    @Test
    fun aFailedLookChangesNothing() {
        // The call that was there is still the same one.
        assertEquals(listOf(false, false, false, true), lookOrFail(true, null, true, false, true))
        assertEquals(listOf(false, true, false, false), lookOrFail(false, null, true, null, true))
    }

    @Test
    fun afterAFailedResetTheNextLookOnlyTellsHowItIs() {
        assertEquals(listOf(false, false, false, true), lookOrFail(null, null, true, false, true))
        assertEquals(listOf(false, true), lookOrFail(null, false, true))
    }

    /** What was known before the pause may be out of date. */
    @Test
    fun aFailedResetForgetsWhatWasBefore() {
        var fails = false
        val watch = CallWatch { if (fails) throw IllegalStateException() else inCall }
        watch.reset()
        fails = true
        watch.reset()
        fails = false
        inCall = true
        assertEquals(false, watch.hasBegun())
    }

    @Test
    fun ringingIsNoCall() {
        // Normal, ringing, in a call, in communication, call screening.
        assertEquals(listOf(false, false, true, true, false), (0..4).map(::isCall))
    }
}
