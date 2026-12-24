package eu.clearrec.app.share

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.os.SystemClock
import android.util.Log
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.WavInfo
import eu.clearrec.app.edit.hasNoRoomFor
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.roundToLong

private const val TAG = "M4aEncoder"
private const val BITS_PER_SECOND = 64_000
private const val INPUT_BYTES = 64 * 1024
private const val WAIT_US = 10_000L
private const val FRAMES_PER_PACKET = 1024L
private const val WARM_UP_PACKETS = 4
private const val MAX_FRUITLESS = 3
private const val MAX_BREAK_MS = 2_000L
private const val MAX_STILL_MS = 10_000L

/** With less than this left, a failure is put down to the storage. */
private const val HARDLY_ANY_BYTES = 1024 * 1024L

/** Those AAC knows, as far as every encoder of Android has to take them. */
private val SAMPLE_RATES = setOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000)

/** 16 bit, one or two channels, 8 to 48 kHz at a standard rate. */
fun canEncode(format: AudioFormat): Boolean =
    format.bitsPerSample == 16 && format.channels in 1..2 && format.sampleRate in SAMPLE_RATES

/** Makes small copies with the encoder of Android. */
class M4aEncoder(
    private val createCodec: () -> MediaCodec = { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) },
) {
    /**
     * AAC LC, 64 kbit/s per channel. Stops when cancelled. [onProgress] gets 0..1.
     *
     * An encoder that is lost on the way is replaced. That happens when Android freezes the app in the
     * background for a while. Fails rather than leave a gap.
     *
     * [input] is a WAV file with a format that [canEncode], wherever it has been read to. If this
     * fails, [output] is of no use. [StorageError.STORAGE_FULL]: there is no room for it.
     */
    suspend fun encode(input: FileInputStream, info: WavInfo, output: File, onProgress: (Float) -> Unit) {
        require(canEncode(info.format)) { "${info.format}" }
        withContext(Dispatchers.IO) {
            ParcelFileDescriptor.open(output, MODE_READ_WRITE or MODE_CREATE or MODE_TRUNCATE).use { to ->
                val seconds = info.dataBytes / info.format.bytesPerSecond
                if (to.hasNoRoomFor(seconds * info.format.channels * BITS_PER_SECOND / 8)) {
                    throw StorageException(StorageError.STORAGE_FULL)
                }
                try {
                    val written = mux(to) { muxer ->
                        Packets(muxer, info).also { transcode(input.channel, info, it, onProgress) }.bytes
                    }
                    if (to.statSize < written) throw IOException("${to.statSize} of $written bytes arrived")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The muxer does not say what went wrong.
                    throw if (to.hasNoRoomFor(HARDLY_ANY_BYTES)) StorageException(StorageError.STORAGE_FULL, e) else e
                }
            }
        }
    }

    private inline fun <T> mux(to: ParcelFileDescriptor, block: (MediaMuxer) -> T): T {
        val muxer = MediaMuxer(to.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            return block(muxer).also { muxer.stop() }
        } finally {
            try {
                muxer.release()
            } catch (e: IllegalStateException) {
                // It stops first if that has not been done, and there may be nothing to complete.
                Log.d(TAG, "Muxer not stopped", e)
            }
        }
    }

    private suspend fun transcode(source: FileChannel, info: WavInfo, packets: Packets, onProgress: (Float) -> Unit) {
        var percent = 0
        fun show(progress: Float) {
            val now = (progress * 100).toInt()
            if (now > percent) onProgress(now / 100f)
            percent = maxOf(percent, now)
        }
        var fruitless = 0
        while (true) {
            val before = packets.bytes
            try {
                return transcode(source, info, packets.nextStart(), packets, ::show)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                // Only for the codec, see [Packets].
                fruitless = if (packets.bytes > before) 0 else fruitless + 1
                if (fruitless == MAX_FRUITLESS) throw e
                Log.w(TAG, "Encoder lost, going on with another one", e)
            }
        }
    }

    /** From the frame [start] to the end, with one codec. */
    private suspend fun transcode(
        source: FileChannel, info: WavInfo, start: Long, packets: Packets, onProgress: (Float) -> Unit,
    ) {
        val codec = createCodec()
        try {
            codec.configure(aac(info.format), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val frames = info.dataBytes / info.format.bytesPerFrame
            source.position(info.dataOffset + start * info.format.bytesPerFrame)
            var fed = start
            var isFed = false
            val pulse = Pulse()
            while (!packets.takeFrom(codec, if (isFed) WAIT_US else 0, pulse)) {
                currentCoroutineContext().ensureActive()
                val index = if (isFed) -1 else codec.dequeueInputBuffer(WAIT_US)
                if (index < 0) continue
                pulse.moved()
                val buffer = codec.getInputBuffer(index)!!
                val room = (buffer.remaining() / info.format.bytesPerFrame).toLong()
                // Whole packets, for encoders that count the time anew with each buffer.
                val whole = if (room > FRAMES_PER_PACKET) room - room % FRAMES_PER_PACKET else room
                val count = minOf(whole, frames - fed).toInt()
                val size = count * info.format.bytesPerFrame
                buffer.limit(buffer.position() + size)
                source.readFully(buffer)
                // From the number of frames, so that no rounding errors add up.
                val timeUs = info.format.framesToUs(fed)
                fed += count
                isFed = fed == frames
                codec.queueInputBuffer(index, 0, size, timeUs, if (isFed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                if (frames > 0) onProgress(fed.toFloat() / frames)
            }
            packets.checkComplete()
        } finally {
            codec.release()
        }
    }

    private fun aac(format: AudioFormat) =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, format.sampleRate, format.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITS_PER_SECOND * format.channels)
            // Many packets at once make it about twice as fast.
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_BYTES)
        }

    private fun FileChannel.readFully(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            if (read(buffer) < 0) throw IOException("The source ended early")
        }
    }

    /**
     * Frozen for a while, a codec may drop packets without a word, or never answer again. Fails if
     * that has to be expected.
     */
    private class Pulse {
        // Also counts while the device sleeps.
        private var checked = SystemClock.elapsedRealtime()
        private var moved = checked

        fun moved() {
            moved = SystemClock.elapsedRealtime()
        }

        fun check() {
            val now = SystemClock.elapsedRealtime()
            // Without a break this is called every few milliseconds.
            check(now - checked < MAX_BREAK_MS) { "Interrupted for ${now - checked} ms" }
            check(now - moved < MAX_STILL_MS) { "No answer" }
            checked = now
        }
    }

    /**
     * What goes to [muxer], from one codec or several. The input of each begins where a packet does,
     * so theirs match, and nothing is missing or doubled where one takes over.
     *
     * Whether one is missing in between is told by the times, but only if the encoder gives each
     * packet its own; [checkComplete] counts them in any case.
     */
    private class Packets(private val muxer: MediaMuxer, wav: WavInfo) {
        private val format = wav.format
        private val frames = wav.dataBytes / format.bytesPerFrame
        private val info = MediaCodec.BufferInfo()
        private var track = -1
        private var lastUs = -1L

        /** What comes from a new codec has been written by the one before. */
        private var isCatchingUp = false

        /** How many times in a row were one packet after the last. */
        private var steady = 0
        private var count = 0L
        var bytes = 0L
            private set

        /** The frame that the next codec begins with. It needs a few packets to get going. */
        fun nextStart(): Long {
            if (lastUs < 0) return 0
            if (!hasExactTimes()) throw IOException("Unknown where to go on")
            isCatchingUp = true
            val last = (lastUs.toDouble() * format.sampleRate / 1_000_000 / FRAMES_PER_PACKET).roundToLong()
            return (last - WARM_UP_PACKETS).coerceAtLeast(0) * FRAMES_PER_PACKET
        }

        /** Takes all that is ready, waiting up to [waitUs] for more. True at the end. */
        fun takeFrom(codec: MediaCodec, waitUs: Long, pulse: Pulse): Boolean {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, waitUs)
                pulse.check()
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
                // Only this format has the codec-specific data. It is the same for each codec.
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && track < 0) begin(codec.outputFormat)
                if (index < 0) continue
                pulse.moved()
                if (info.size > 0 && !has(MediaCodec.BUFFER_FLAG_CODEC_CONFIG) && isNew()) {
                    write(codec.getOutputBuffer(index)!!)
                }
                val isEnd = has(MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                codec.releaseOutputBuffer(index, false)
                if (isEnd) return true
            }
        }

        /** Fails if there are fewer packets than the frames need. Most encoders add a few. */
        fun checkComplete() {
            val needed = (frames + FRAMES_PER_PACKET - 1) / FRAMES_PER_PACKET
            check(count >= needed) { "Only $count of $needed packets" }
        }

        private fun hasExactTimes() = steady >= 2

        /** Fails if there is a gap before this packet. */
        private fun checkTime() {
            if (lastUs < 0) return
            val step = (info.presentationTimeUs - lastUs).toDouble() / format.framesToUs(FRAMES_PER_PACKET)
            // The last packet is padded, and its time counts from the end of the frames: up to 2.
            val isLast = info.presentationTimeUs >= format.framesToUs(frames)
            check(!hasExactTimes() || step < if (isLast) 2.5 else 1.5) { "Gap of $step packets" }
            if (isLast) return
            if (step > 0.5 && step < 1.5) steady++ else steady = 0
        }

        private fun has(flag: Int) = info.flags and flag != 0

        private fun isNew(): Boolean {
            if (info.presentationTimeUs > lastUs + format.framesToUs(FRAMES_PER_PACKET / 2)) isCatchingUp = false
            return !isCatchingUp
        }

        private fun begin(output: MediaFormat) = muxing {
            track = muxer.addTrack(output)
            muxer.start()
        }

        private fun write(packet: ByteBuffer) {
            checkTime()
            muxing { muxer.writeSampleData(track, packet, info) }
            count++
            lastUs = info.presentationTimeUs
            bytes += info.size
        }

        /** Another codec would not help against this. */
        private inline fun muxing(block: () -> Unit) = try {
            block()
        } catch (e: IllegalStateException) {
            throw IOException("Not written", e)
        }
    }
}

private fun AudioFormat.framesToUs(frames: Long) = frames * 1_000_000 / sampleRate
