package eu.clearrec.app.record

import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.wavHeader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WavFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val format = AudioFormat()
    private val file by lazy { folder.newFile("a.wav") }
    private val samples = ShortArray(4410) { (it - 2000).toShort() }

    private fun File.repair() = channel().use { repairWav(it, it) }
    private fun File.dataBytes() = parseWavHeader(readBytes())!!.dataBytes

    @Test
    fun aFinishedRecordingHasItsLengthAndSamples() {
        file.channel().use {
            val writer = WavWriter(it, format)
            writer.start()
            writer.write(samples, samples.size)
            writer.write(samples, 5)
            assertEquals(100L, writer.elapsedMs)
            assertTrue(writer.finish())
        }
        val bytes = file.readBytes()
        assertEquals(44 + 8820 + 10, bytes.size)
        assertArrayEquals(wavHeader(format, 8830), bytes.copyOf(44))
        // -2000, little endian
        assertEquals(0x30.toByte(), bytes[44])
        assertEquals(0xF8.toByte(), bytes[45])
    }

    @Test
    fun withoutAudioNothingIsFinished() = file.channel().use {
        val writer = WavWriter(it, format)
        assertFalse(writer.finish())
        writer.start()
        assertFalse(writer.finish())
    }

    @Test
    fun forcesOncePerSecond() = file.channel().use {
        val channel = LimitedChannel(it, Long.MAX_VALUE)
        val writer = WavWriter(channel, format)
        writer.start()
        assertEquals(1, channel.forces)
        repeat(30) { writer.write(samples, samples.size) }
        assertEquals(1 + 3, channel.forces)
    }

    @Test
    fun recordsWhereForcingIsNotPossible() = file.channel().use {
        val writer = WavWriter(LimitedChannel(it, Long.MAX_VALUE, canForce = false), format)
        writer.start()
        repeat(30) { writer.write(samples, samples.size) }
        assertTrue(writer.finish())
        assertEquals(3000L, writer.elapsedMs)
    }

    @Test
    fun stopsAtTheLargestSize() {
        file.channel().use {
            val writer = WavWriter(it, format, maxBytes = 44 + 9001)
            writer.start()
            writer.write(samples, samples.size)
            assertFalse(writer.isFull)
            writer.write(samples, samples.size)
            assertTrue(writer.isFull)
            writer.write(samples, samples.size)
            assertTrue(writer.finish())
        }
        assertEquals(44L + 9000, file.length())
        assertEquals(9000L, file.dataBytes())
    }

    @Test
    fun aFullDiskKeepsWhatWasWritten() {
        file.channel().use {
            // Ends within a sample.
            val writer = WavWriter(LimitedChannel(it, 44 + 10_001), format)
            writer.start()
            writer.write(samples, samples.size)
            assertThrows(IOException::class.java) { writer.write(samples, samples.size) }
            assertTrue(writer.finish())
        }
        assertEquals(44L + 10_001, file.length())
        assertEquals(10_000L, file.dataBytes())
    }

    @Test
    fun repairsAnInterruptedRecording() {
        file.writeBytes(wavHeader(format, 0) + ByteArray(1001) { 7 })
        assertEquals(Repair.REPAIRED, file.repair())
        assertEquals(1000L, file.dataBytes())
        assertTrue(file.readBytes().drop(44).all { it == 7.toByte() })
        assertEquals(Repair.NOT_NEEDED, file.repair())
    }

    @Test
    fun repairsAMissingHeader() {
        file.writeBytes(ByteArray(44) + ByteArray(1000) { 7 })
        assertEquals(Repair.REPAIRED, file.repair())
        assertEquals(1000L, file.dataBytes())
    }

    @Test
    fun recognizesRecordingsWithoutAudio() {
        val header = wavHeader(format, 0)
        for (content in listOf(ByteArray(0), header.copyOf(20), header, header + 1, ByteArray(44))) {
            file.writeBytes(content)
            assertEquals(Repair.EMPTY, file.repair())
        }
    }

    @Test
    fun leavesOtherFilesAlone() {
        val stereo = wavHeader(AudioFormat(48_000, 2, 16), 0) + ByteArray(1000)
        for (content in listOf(wavHeader(format, 400) + ByteArray(1000), stereo, "short".toByteArray())) {
            file.writeBytes(content)
            assertEquals(Repair.NOT_NEEDED, file.repair())
            assertArrayEquals(content, file.readBytes())
        }
    }

    @Test
    fun aWrongSizeDoesNotMakeARecordingEmpty() {
        for (size in listOf(0L, 44L, 45L)) {
            file.delete()
            file.channel().use {
                val channel = LimitedChannel(it, reportedSize = size)
                val writer = WavWriter(channel, format)
                writer.start()
                writer.write(samples, samples.size)
                assertThrows(IOException::class.java) { writer.finish() }
                assertThrows(IOException::class.java) { repairWav(channel, channel) }
            }
            // Once the size is right, nothing is missing.
            assertEquals(Repair.REPAIRED, file.repair())
            assertEquals(8820L, file.dataBytes())
        }
    }
}
