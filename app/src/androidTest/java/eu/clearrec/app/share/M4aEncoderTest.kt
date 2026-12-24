package eu.clearrec.app.share

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.WavInfo
import eu.clearrec.app.core.level
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.storage.context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

private const val SECONDS = 10

/** Takes up to [count] packets away, so that they really are missing. Returns how many. */
internal fun losePackets(codec: MediaCodec, count: Int): Int {
    val info = MediaCodec.BufferInfo()
    var lost = 0
    while (lost < count) {
        val index = codec.dequeueOutputBuffer(info, 200_000)
        if (index < 0) return lost
        codec.releaseOutputBuffer(index, false)
        lost++
    }
    return lost
}

/** With the encoder of this device. */
class M4aEncoderTest {
    private val dir = File(context.cacheDir, "m4a-test")
    private val wav = File(dir, "a.wav")
    private val m4a = File(dir, "a.m4a")

    @Before
    fun setUp() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** 440 Hz at half of the full level. */
    private fun sine(format: AudioFormat): WavInfo {
        val frames = format.sampleRate * SECONDS
        val data = ByteBuffer.allocate(frames * format.bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            val sample = (sin(2 * PI * 440 * frame / format.sampleRate) * 16_000).toInt().toShort()
            repeat(format.channels) { data.putShort(sample) }
        }
        val header = wavHeader(format, data.capacity().toLong())
        wav.writeBytes(header + data.array())
        return parseWavHeader(header)!!
    }

    private suspend fun encode(info: WavInfo, encoder: M4aEncoder = M4aEncoder(), onProgress: (Float) -> Unit = {}) =
        wav.inputStream().use { encoder.encode(it, info, m4a, onProgress) }

    private fun assertEncodes(
        format: AudioFormat, shrinksBy: Int = 5, toleranceMs: Long = 100, encoder: M4aEncoder = M4aEncoder(),
        onProgress: (Float) -> Unit = {},
    ) {
        val info = sine(format)
        val progress = mutableListOf<Float>()
        runBlocking {
            encode(info, encoder) {
                progress += it
                onProgress(it)
            }
        }
        assertEquals(progress.sorted(), progress)
        assertTrue("$progress", progress.first() < 1f && progress.last() == 1f)
        assertTrue("${m4a.length()} of ${wav.length()}", m4a.length() < wav.length() / shrinksBy)

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(m4a.path)
            assertEquals(1, extractor.trackCount)
            val track = extractor.getTrackFormat(0)
            assertEquals("audio/mp4a-latm", track.getString(MediaFormat.KEY_MIME))
            assertEquals(format.sampleRate, track.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            assertEquals(format.channels, track.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            val durationMs = track.getLong(MediaFormat.KEY_DURATION) / 1000
            assertTrue("$durationMs ms", abs(durationMs - SECONDS * 1000) <= toleranceMs)
            extractor.selectTrack(0)
            val levels = decodedLevels(extractor, track)
            assertTrue("${levels.max()}", levels.max() > 0.1f)
            // Neither at the beginning nor at the end, where silence is added.
            val lowest = levels.drop(10).dropLast(10).min()
            assertTrue("$lowest", lowest > 0.4f)
        } finally {
            extractor.release()
        }
    }

    /** Of each decoded piece, which are about 20 ms. */
    private fun decodedLevels(extractor: MediaExtractor, track: MediaFormat): List<Float> {
        val codec = MediaCodec.createDecoderByType(track.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(track, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val levels = mutableListOf<Float>()
            var isFed = false
            while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
                val input = if (isFed) -1 else codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    isFed = size < 0
                    val flags = if (isFed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    codec.queueInputBuffer(input, 0, maxOf(size, 0), maxOf(extractor.sampleTime, 0), flags)
                    extractor.advance()
                }
                val output = codec.dequeueOutputBuffer(info, 10_000)
                if (output >= 0) {
                    val samples = codec.getOutputBuffer(output)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    if (samples.hasRemaining()) levels += level(ShortArray(samples.remaining()).also(samples::get), samples.limit())
                    codec.releaseOutputBuffer(output, false)
                }
            }
            return levels
        } finally {
            codec.release()
        }
    }

    @Test
    fun aRecordingOfClearrecGetsSmall() = assertEncodes(AudioFormat(44_100, 1))

    @Test
    fun stereoStaysStereo() = assertEncodes(AudioFormat(48_000, 2))

    /** There the encoder cannot use all of the bits it is offered, and what it adds is up to three frames of 128 ms. */
    @Test
    fun theLowestRateWorks() = assertEncodes(AudioFormat(8_000, 1), shrinksBy = 2, toleranceMs = 384)

    /** As when Android freezes the app in the background: afterwards the encoder is of no use. */
    @Test
    fun itGoesOnWithoutAGapIfTheEncoderIsLost() {
        val codecs = mutableListOf<MediaCodec>()
        val encoder = M4aEncoder { MediaCodec.createEncoderByType("audio/mp4a-latm").also(codecs::add) }
        var lost = 0
        assertEncodes(AudioFormat(), encoder = encoder) {
            if (it > 0.3f * (lost + 1) && lost < 2) {
                // Either it fails, or it has silently dropped something.
                if (lost++ == 0) codecs.last().stop() else SystemClock.sleep(2500)
            }
        }
        assertEquals(3, codecs.size)
    }

    /** Loses [count] packets once, as soon as the progress is [at]. Only the first [codecs] encoders work. */
    private inner class Losing(private val at: Float, private val count: Int, private val codecs: Int) {
        val created = mutableListOf<MediaCodec>()
        var lost = 0
        val encoder = M4aEncoder {
            MediaCodec.createEncoderByType("audio/mp4a-latm").also {
                created += it
                if (created.size > codecs) it.release()
            }
        }

        fun onProgress(progress: Float) {
            if (progress >= at && lost == 0) lost = losePackets(created.last(), count)
        }
    }

    private fun assertRepaired(losing: Losing) {
        assertEncodes(AudioFormat(), encoder = losing.encoder, onProgress = losing::onProgress)
        assertTrue(losing.lost > 0)
        assertEquals(2, losing.created.size)
    }

    @Test
    fun aSinglePacketThatIsMissingIsMadeAgain() = assertRepaired(Losing(at = 0.5f, count = 1, codecs = 2))

    @Test
    fun severalPacketsThatAreMissingAreMadeAgain() = assertRepaired(Losing(at = 0.5f, count = 5, codecs = 2))

    @Test
    fun packetsMissingNearTheEndAreMadeAgain() = assertRepaired(Losing(at = 1f, count = 10, codecs = 2))

    /** With the sign of the end, so nothing more comes. */
    @Test
    fun aMissingEndIsMadeAgain() = assertRepaired(Losing(at = 1f, count = 1000, codecs = 2))

    @Test
    fun withoutAnotherEncoderMissingPacketsAreAFailure() {
        val info = sine(AudioFormat())
        for (at in listOf(0.5f, 1f)) {
            val losing = Losing(at, if (at < 1f) 5 else 1000, codecs = 1)
            assertThrows("$at", IllegalStateException::class.java) {
                runBlocking { encode(info, losing.encoder, losing::onProgress) }
            }
            assertTrue(losing.lost > 0)
        }
    }

    @Test
    fun anEncoderThatNeverWorksIsNotTriedForever() {
        val info = sine(AudioFormat())
        var count = 0
        val encoder = M4aEncoder {
            count++
            MediaCodec.createEncoderByType("audio/mp4a-latm").also { it.release() }
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { encode(info, encoder) } }
        assertEquals(3, count)
    }

    @Test
    fun itStopsWhenCancelled() {
        val info = sine(AudioFormat())
        val progress = mutableListOf<Float>()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                withContext(Dispatchers.Default) {
                    encode(info) {
                        progress += it
                        cancel()
                    }
                }
            }
        }
        assertEquals(1, progress.size)
    }

    /** The original is complete, and so has to be what is shared. */
    @Test
    fun aFileThatEndsEarlyIsNotTakenForComplete() {
        val info = sine(AudioFormat())
        wav.writeBytes(wav.readBytes().copyOf(wav.length().toInt() / 2))
        assertThrows(IOException::class.java) { runBlocking { encode(info) } }
    }

    @Test
    fun onlyWhatTheEncoderOfAndroidKnowsIsAccepted() {
        assertTrue(canEncode(AudioFormat()))
        assertTrue(canEncode(AudioFormat(48_000, 2)))
        assertTrue(canEncode(AudioFormat(8_000)))
        assertFalse(canEncode(AudioFormat(bitsPerSample = 24)))
        assertFalse(canEncode(AudioFormat(96_000)))
        assertFalse(canEncode(AudioFormat(channels = 4)))
        assertFalse(canEncode(AudioFormat(44_000)))
    }
}
