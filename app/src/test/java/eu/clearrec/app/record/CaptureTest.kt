package eu.clearrec.app.record

import eu.clearrec.app.core.AudioFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.channels.FileChannel

class CaptureTest {
    /** [onRead] runs before the read with this number, counted from 1. */
    private class FakeMicrophone(private val onRead: (Int) -> Unit = {}) : Microphone {
        var available = true
        var fails = false
        var waiting = 0
        var reads = 0
        val calls = mutableListOf<String>()
        var sample: Short = 16384
        override var silenced = false

        override fun start() = available.also { calls += "start" }
        override fun read(samples: ShortArray): Int {
            onRead(++reads)
            samples.fill(sample)
            return if (fails) -3 else samples.size
        }

        override fun readAvailable(samples: ShortArray): Int {
            val count = minOf(waiting, samples.size)
            waiting -= count
            return count
        }

        override fun stop() {
            calls += "stop"
        }

        override fun close() = Unit
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val format = AudioFormat()
    private val command = MutableStateFlow(Command.RECORD)
    private val events = mutableListOf<String>()
    private var audioMode = 0

    /** Like the one of the recorder. */
    private fun pause() = command.update { if (it == Command.STOP) it else Command.PAUSE }

    private fun capture(
        microphone: Microphone,
        channel: FileChannel = folder.newFile().channel(),
        maxBytes: Long = Long.MAX_VALUE,
        inCall: () -> Boolean = { isCall(audioMode) },
        pause: () -> Unit = ::pause,
        onPaused: () -> Unit = {},
    ): Pair<CaptureEnd, Long> = channel.use {
        val writer = WavWriter(it, format, maxBytes)
        writer.start()
        val end = runBlocking {
            Capture(
                microphone, writer, format, command, inCall, pause,
                onAudio = { level, quiet -> events += "${writer.elapsedMs} $level" + if (quiet) " quiet" else "" },
                onPaused = { byCall ->
                    events += "paused ${writer.elapsedMs}" + if (byCall) " by call" else ""
                    onPaused()
                },
            ).run()
        }
        end to writer.elapsedMs
    }

    @Test
    fun recordsUntilStopped() {
        val microphone = FakeMicrophone { if (it == 3) command.value = Command.STOP }
        assertEquals(CaptureEnd.STOPPED to 300L, capture(microphone))
        assertEquals(listOf("100 0.5", "200 0.5", "300 0.5"), events)
        assertEquals(listOf("start", "stop"), microphone.calls)
    }

    @Test
    fun aPauseDoesNotCount() {
        val microphone = FakeMicrophone { if (it == 2) command.value = Command.PAUSE; if (it == 3) command.value = Command.STOP }
        assertEquals(CaptureEnd.STOPPED to 300L, capture(microphone) { command.value = Command.RECORD })
        assertEquals(listOf("100 0.5", "200 0.5", "paused 200", "300 0.5"), events)
        assertEquals(listOf("start", "stop", "start", "stop"), microphone.calls)
    }

    @Test
    fun canBeStoppedWhilePaused() {
        val microphone = FakeMicrophone { command.value = Command.PAUSE }
        assertEquals(CaptureEnd.STOPPED to 100L, capture(microphone) { command.value = Command.STOP })
        assertEquals(listOf("start", "stop"), microphone.calls)
    }

    @Test
    fun stoppedBeforeItBeganTheMicrophoneStaysOff() {
        val microphone = FakeMicrophone()
        command.value = Command.STOP
        assertEquals(CaptureEnd.STOPPED to 0L, capture(microphone))
        assertEquals(emptyList<String>(), microphone.calls)
    }

    @Test
    fun nothingThatIsStillWaitingGetsLost() {
        val microphone = FakeMicrophone { command.value = Command.STOP }.apply { waiting = 44_100 + 441 }
        assertEquals(CaptureEnd.STOPPED to 1110L, capture(microphone))
    }

    @Test
    fun reportsAMicrophoneThatIsNotAvailableOrFails() {
        assertEquals(CaptureEnd.MIC_FAILED to 0L, capture(FakeMicrophone().apply { available = false }))
        lateinit var microphone: FakeMicrophone
        microphone = FakeMicrophone { if (it == 3) microphone.fails = true }
        assertEquals(CaptureEnd.MIC_FAILED to 200L, capture(microphone))
    }

    @Test
    fun endsAtTheLargestSize() {
        assertEquals(CaptureEnd.FULL to 250L, capture(FakeMicrophone(), maxBytes = 44L + format.msToBytes(250)))
    }

    @Test
    fun aFullDiskEndsIt() {
        val channel = LimitedChannel(folder.newFile().channel(), limit = 20_000)
        assertThrows(IOException::class.java) { capture(FakeMicrophone(), channel) }
        assertEquals(listOf("100 0.5", "200 0.5"), events)
    }

    @Test
    fun reachingTheLimitWhilePausingEndsIt() {
        val microphone = FakeMicrophone { command.value = Command.PAUSE }.apply { waiting = 44_100 }
        val end = capture(microphone, maxBytes = 44L + format.msToBytes(250)) { command.value = Command.STOP }
        assertEquals(CaptureEnd.FULL to 250L, end)
        assertEquals(listOf("100 0.5"), events)
    }

    private fun pauses() = events.filter { it.startsWith("paused") }

    @Test
    fun aCallPausesTheRecording() {
        val microphone = FakeMicrophone {
            if (it == 12) audioMode = 2
            if (it == 25) command.value = Command.STOP
        }.apply { waiting = 4410 }
        // 20 pieces, one that was still waiting, then 5 more into the same file.
        assertEquals(CaptureEnd.STOPPED to 2600L, capture(microphone) { command.value = Command.RECORD })
        assertEquals(listOf("paused 2100 by call"), pauses())
        assertEquals(listOf("start", "stop", "start", "stop"), microphone.calls)
    }

    @Test
    fun resumingDuringACallRecordsOn() {
        val microphone = FakeMicrophone {
            if (it == 2) audioMode = 3
            if (it == 60) command.value = Command.STOP
        }
        assertEquals(CaptureEnd.STOPPED to 6000L, capture(microphone) { command.value = Command.RECORD })
        assertEquals(listOf("paused 1000 by call"), pauses())
    }

    @Test
    fun aCallThatWasThereFromTheBeginningIsRecorded() {
        audioMode = 2
        val microphone = FakeMicrophone { if (it == 30) command.value = Command.STOP }
        assertEquals(CaptureEnd.STOPPED to 3000L, capture(microphone))
        assertEquals(emptyList<String>(), pauses())
    }

    @Test
    fun aRingingPhoneChangesNothing() {
        val microphone = FakeMicrophone {
            if (it == 2) audioMode = 1
            if (it == 30) command.value = Command.STOP
        }
        assertEquals(CaptureEnd.STOPPED to 3000L, capture(microphone))
        assertEquals(emptyList<String>(), pauses())
    }

    @Test
    fun aPauseByHandIsNotByCall() {
        val microphone = FakeMicrophone {
            if (it == 5) audioMode = 2
            if (it == 15) command.value = Command.PAUSE
            if (it == 20) command.value = Command.STOP
        }
        capture(microphone) { command.value = Command.RECORD }
        assertEquals(listOf("paused 1000 by call", "paused 1500"), pauses())
    }

    /** The call begins, but the user was faster. */
    @Test
    fun aPauseByHandInTheSameMomentIsNotByCall() {
        val microphone = FakeMicrophone {
            if (it == 10) {
                audioMode = 2
                command.value = Command.PAUSE
            }
        }
        capture(microphone) { command.value = Command.STOP }
        assertEquals(listOf("paused 1000"), pauses())
    }

    /** Resumed before the recording has even paused; the next pause has nothing to do with the call. */
    @Test
    fun resumingInTheSameMomentLeavesNoTrace() {
        val microphone = FakeMicrophone {
            if (it == 5) audioMode = 2
            if (it == 35) command.value = Command.PAUSE
        }
        var asked = 0
        val pause = {
            asked++
            pause()
            command.value = Command.RECORD
        }
        capture(microphone, pause = pause) { command.value = Command.STOP }
        assertEquals(1, asked)
        assertEquals(listOf("paused 3500"), pauses())
    }

    /** Ends by itself, if nothing else does. */
    private fun callAt5() = FakeMicrophone {
        if (it == 5) audioMode = 2
        if (it == 50) command.value = Command.STOP
    }

    /** Stopped right before the recording is to pause, and right after. */
    @Test
    fun stopWinsOverACall() {
        val before = callAt5()
        val stopThenPause = {
            command.value = Command.STOP
            pause()
        }
        assertEquals(CaptureEnd.STOPPED to 1000L, capture(before, pause = stopThenPause))

        audioMode = 0
        command.value = Command.RECORD
        val after = callAt5()
        val pauseThenStop = {
            pause()
            command.value = Command.STOP
        }
        assertEquals(CaptureEnd.STOPPED to 1000L, capture(after, pause = pauseThenStop))
        assertEquals(emptyList<String>(), pauses())
    }

    @Test
    fun aFailedLookForACallDoesNotEndTheRecording() {
        var looks = 0
        // At the start and at the second look after it; the call begins at the third.
        val inCall = { if (++looks in listOf(1, 3)) throw IllegalStateException() else looks >= 4 }
        val microphone = FakeMicrophone { if (it == 45) command.value = Command.STOP }
        assertEquals(CaptureEnd.STOPPED to 4500L, capture(microphone, inCall = inCall) { command.value = Command.RECORD })
        assertEquals(listOf("paused 3000 by call"), pauses())
    }

    @Test
    fun looksForACallOncePerSecond() {
        var looks = 0
        val microphone = FakeMicrophone { if (it == 35) command.value = Command.STOP }
        capture(microphone, inCall = { looks++; false })
        // Once more when the microphone starts.
        assertEquals(4, looks)
    }

    /** Runs with silence, except that [onRead] may change that, and tells when it was reported. */
    private fun quietAt(reads: Int, onRead: FakeMicrophone.(Int) -> Unit = {}): List<Int> {
        lateinit var microphone: FakeMicrophone
        microphone = FakeMicrophone {
            microphone.onRead(it)
            if (it == reads) command.value = Command.STOP
        }.apply { sample = 0 }
        capture(microphone) { command.value = Command.RECORD }
        return events.filter { it.endsWith(" quiet") }.map { it.substringBefore(' ').toInt() }
    }

    @Test
    fun reportsWhenNoSoundArrives() {
        assertEquals(listOf(10_000, 10_100), quietAt(103) { if (it == 102) sample = 16384 })
    }

    @Test
    fun aPauseStartsTheCountAgain() {
        assertEquals(listOf(15_000), quietAt(150) { if (it == 50) command.value = Command.PAUSE })
    }

    /** Then the reason is known, and afterwards it takes a while to know more. */
    @Test
    fun whileSilencedNothingCounts() {
        assertEquals(listOf(25_000), quietAt(250) { silenced = it in 51..150 })
    }
}
