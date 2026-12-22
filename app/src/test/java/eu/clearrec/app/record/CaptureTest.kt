package eu.clearrec.app.record

import eu.clearrec.app.core.AudioFormat
import kotlinx.coroutines.flow.MutableStateFlow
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
        override val silenced = false

        override fun start() = available.also { calls += "start" }
        override fun read(samples: ShortArray): Int {
            onRead(++reads)
            samples.fill(16384)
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

    private fun capture(
        microphone: Microphone,
        channel: FileChannel = folder.newFile().channel(),
        maxBytes: Long = Long.MAX_VALUE,
        onPaused: () -> Unit = {},
    ): Pair<CaptureEnd, Long> = channel.use {
        val writer = WavWriter(it, format, maxBytes)
        writer.start()
        val end = runBlocking {
            Capture(
                microphone, writer, format, command,
                onAudio = { level -> events += "${writer.elapsedMs} $level" },
                onPaused = {
                    events += "paused ${writer.elapsedMs}"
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
}
