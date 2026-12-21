package eu.clearrec.app.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavTest {
    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun chunk(id: String, body: ByteArray, declared: Long = body.size.toLong()): ByteArray =
        id.toByteArray() + le(4).putInt(declared.toInt()).array() + body + ByteArray(body.size % 2)

    private fun riff(vararg chunks: ByteArray): ByteArray {
        val body = chunks.fold("WAVE".toByteArray()) { all, c -> all + c }
        return "RIFF".toByteArray() + le(4).putInt(body.size).array() + body
    }

    private fun fmt(
        tag: Int = 1,
        channels: Int = 1,
        rate: Int = 44_100,
        block: Int = 2,
        bits: Int = 16,
        extra: Int = 0,
    ): ByteArray = chunk(
        "fmt ",
        le(16 + extra).putShort(tag.toShort()).putShort(channels.toShort()).putInt(rate)
            .putInt(rate * block).putShort(block.toShort()).putShort(bits.toShort()).array(),
    )

    private val data = chunk("data", ByteArray(0), declared = 1000)

    @Test
    fun headerLayout() {
        val header = wavHeader(AudioFormat(), 88_200)
        assertEquals(44, header.size)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        fun text(at: Int) = String(header, at, 4, Charsets.US_ASCII)
        assertEquals("RIFF", text(0))
        assertEquals(88_236, b.getInt(4))
        assertEquals("WAVE", text(8))
        assertEquals("fmt ", text(12))
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt())
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(44_100, b.getInt(24))
        assertEquals(88_200, b.getInt(28))
        assertEquals(2, b.getShort(32).toInt())
        assertEquals(16, b.getShort(34).toInt())
        assertEquals("data", text(36))
        assertEquals(88_200, b.getInt(40))
    }

    @Test
    fun parsesOwnHeader() {
        val format = AudioFormat(48_000, 2, 16)
        assertEquals(WavInfo(format, 44, 4000), parseWavHeader(wavHeader(format, 4000)))
    }

    @Test
    fun readsSizesAsUnsigned() {
        val info = parseWavHeader(wavHeader(AudioFormat(), 3_000_000_000L))
        assertEquals(3_000_000_000L, info?.dataBytes)
    }

    @Test
    fun rejectsForeignBytes() {
        val mp3 = byteArrayOf(0x49, 0x44, 0x33, 0x04) + ByteArray(60) { 0x55 }
        assertNull(parseWavHeader(mp3))
        assertNull(parseWavHeader(ByteArray(10)))
        assertNull(parseWavHeader(ByteArray(0)))
    }

    @Test
    fun skipsChunksBeforeDataAndAcceptsLongFmt() {
        // The 3-byte LIST body is padded to an even length.
        val bytes = riff(chunk("JUNK", ByteArray(4)), fmt(extra = 2), chunk("LIST", ByteArray(3)), data)
        val info = parseWavHeader(bytes)
        assertEquals(WavInfo(AudioFormat(), bytes.size.toLong(), 1000), info)
    }

    @Test
    fun rejectsMalformedHeaders() {
        assertNull(parseWavHeader(riff(fmt(tag = 3), data)))
        assertNull(parseWavHeader(riff(fmt(block = 0), data)))
        assertNull(parseWavHeader(riff(fmt(channels = 0), data)))
        assertNull(parseWavHeader(riff(fmt(rate = 0), data)))
        assertNull(parseWavHeader(riff(fmt(rate = -1), data)))
        assertNull(parseWavHeader(riff(fmt(bits = 12), data)))
        assertNull(parseWavHeader(riff(fmt(block = 4), data)))
        assertNull(parseWavHeader(riff(data, fmt())))
        assertNull(parseWavHeader(riff(fmt())))
        assertNull(parseWavHeader(riff(chunk("fmt ", ByteArray(8)), data)))
        assertNull(parseWavHeader(riff(fmt(), chunk("LIST", ByteArray(4), declared = 5000), data)))
        assertNull(parseWavHeader(riff(fmt(), chunk("LIST", ByteArray(4), declared = 0xFFFFFFFFL), data)))
        assertNull(parseWavHeader(wavHeader(AudioFormat(), 10).copyOf(30)))
    }

    @Test
    fun repairsToWholeFrames() {
        assertArrayEquals(wavHeader(AudioFormat(), 1000), repairedHeader(44 + 1001L, AudioFormat()))
    }

    @Test
    fun repairsTooShortFileToEmptyData() {
        for (size in listOf(0L, 10L, 44L)) {
            assertArrayEquals(wavHeader(AudioFormat(), 0), repairedHeader(size, AudioFormat()))
        }
    }

    @Test
    fun repairsOversizedFileWithinTheHeaderLimit() {
        val info = parseWavHeader(repairedHeader(10_000_000_000L, AudioFormat()))
        assertEquals(0xFFFFFFFFL - 36 - 1, info?.dataBytes)
    }

    @Test
    fun durationIgnoresWhatTheFileDoesNotHold() {
        val header = wavHeader(AudioFormat(), 88_200)
        assertEquals(1000, wavDurationMs(header, 44 + 88_200L))
        assertEquals(500, wavDurationMs(header, 44 + 44_100L))
        assertEquals(1000, wavDurationMs(header, 1_000_000))
        assertEquals(0, wavDurationMs(header, 10))
        assertEquals(0, wavDurationMs(ByteArray(100), 100))
    }
}
