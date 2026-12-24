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

    @Test
    fun ringingIsNoCall() {
        // Normal, ringing, in a call, in communication, call screening.
        assertEquals(listOf(false, false, true, true, false), (0..4).map(::isCall))
    }
}
