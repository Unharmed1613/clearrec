package eu.clearrec.app.waveform

import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.wavHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch

class WaveformCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dir get() = File(folder.root, "waveforms")
    private val key = WaveformKey("content://a", 1000, 5)

    /** [frames] of which the second half is loud. */
    private fun wav(frames: Int, bits: Int = 16, claimed: Long? = null): ByteArray {
        val format = AudioFormat(bitsPerSample = bits)
        val width = bits / 8
        val data = ByteArray(frames * width)
        for (i in frames / 2 until frames) data[i * width + width - 1] = 0x40
        return wavHeader(format, claimed ?: data.size.toLong()) + data
    }

    private fun peaks(bytes: ByteArray, size: Long = bytes.size.toLong()) =
        runBlocking { waveform(ByteArrayInputStream(bytes), size) }

    private val halfLoud = FloatArray(400) { if (it < 200) 0f else 0.5f }

    @Test
    fun theWholeFileCounts() {
        // Several pieces, and samples split between them.
        for (bits in listOf(16, 24, 32)) assertArrayEquals(halfLoud, peaks(wav(400_000, bits)), 0.001f)
    }

    @Test
    fun aLengthBeyondTheFileDoesNotCount() {
        assertArrayEquals(halfLoud, peaks(wav(400_000, claimed = 3_000_000_000)), 0.001f)
    }

    @Test
    fun whatCannotBeReadHasNoWaveform() {
        assertNull(peaks(ByteArray(5000) { 7 }))
        assertNull(peaks(ByteArray(0)))
        assertNull(peaks(wav(0)))
        assertNull(peaks(wav(1000, bits = 8)))
    }

    /** Six hours, far more than the test may use as memory. */
    @Test
    fun longRecordingsAreReadInPieces() {
        val size = AudioFormat().msToBytes(6 * 3_600_000L)
        val header = wavHeader(AudioFormat(), size)
        var position = 0L
        val endless = object : InputStream() {
            override fun read() = error("Not used")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                assertTrue(length < 1_000_000)
                for (i in 0 until length) {
                    bytes[offset + i] = if (position < header.size) header[position.toInt()] else 0
                    position++
                }
                return length
            }
        }
        assertArrayEquals(FloatArray(400), runBlocking { waveform(endless, size + 44) }, 0f)
        assertTrue(position < size + 1_000_000)
    }

    @Test
    fun itStopsWhenCancelled() = runBlocking {
        val reading = CountDownLatch(1)
        var closed = false
        val endless = object : InputStream() {
            private val header = wavHeader(AudioFormat(), 4_000_000_000)
            private var first = true
            override fun read() = error("Not used")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (first) header.copyInto(bytes) else reading.countDown()
                first = false
                return length
            }

            override fun close() {
                closed = true
            }
        }
        val job = launch(Dispatchers.Default) {
            WaveformCache(dir).get(key.copy(sizeBytes = Long.MAX_VALUE)) { endless }
        }
        reading.await()
        job.cancelAndJoin()
        assertTrue(closed)
        assertNull(dir.list())
    }

    @Test
    fun itIsComputedOnce() = runBlocking {
        var opened = 0
        val open = suspend { opened++; ByteArrayInputStream(wav(478)) }
        val first = WaveformCache(dir).get(key, open)
        assertNotNull(first)
        assertArrayEquals(first, WaveformCache(dir).get(key, open), 0f)
        assertEquals(1, opened)
    }

    @Test
    fun aDamagedFileIsComputedAgain() = runBlocking {
        val cache = WaveformCache(dir)
        val open = suspend { ByteArrayInputStream(wav(478)) }
        val first = cache.get(key, open)
        File(dir, key.fileName).writeBytes(ByteArray(3))
        assertArrayEquals(first, cache.get(key, open), 0f)
    }

    @Test
    fun problemsAreNotKept() = runBlocking {
        val cache = WaveformCache(dir)
        assertNull(cache.get(key) { throw java.io.IOException("Test") })
        assertNotNull(cache.get(key) { ByteArrayInputStream(wav(478)) })
    }

    @Test
    fun otherContentHasAnotherKey() {
        val names = listOf(key, key.copy(uri = "content://b"), key.copy(sizeBytes = 1001), key.copy(modified = 6))
            .map { it.fileName }
        assertEquals(4, names.toSet().size)
        assertEquals(key.fileName, key.copy().fileName)
        assertNotEquals(WaveformKey("a", 11, 1).fileName, WaveformKey("a", 1, 11).fileName)
    }

    @Test
    fun onlyTheOnesUsedLastAreKept() = runBlocking {
        val cache = WaveformCache(dir, maxFiles = 3)
        fun file(number: Int) = File(dir, key.copy(modified = number.toLong()).fileName)
        suspend fun use(number: Int) = cache.get(key.copy(modified = number.toLong())) { ByteArrayInputStream(wav(478)) }
        for (number in 1..3) {
            use(number)
            file(number).setLastModified(number * 10_000L)
        }
        use(1)
        use(4)
        assertEquals(listOf(true, false, true, true), (1..4).map { file(it).exists() })
        assertEquals(3, dir.list()!!.size)
    }
}
