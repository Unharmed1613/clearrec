package eu.clearrec.app.record

import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.MAX_WAV_BYTES
import eu.clearrec.app.core.WAV_HEADER_SIZE
import eu.clearrec.app.core.repairedHeader
import eu.clearrec.app.core.wavHeader
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Writes a recording into an empty file. The header gets its lengths only in [finish]. */
class WavWriter(
    private val channel: FileChannel,
    private val format: AudioFormat,
    private val maxBytes: Long = MAX_WAV_BYTES,
) {
    private var position = 0L
    private var forced = 0L
    private var canForce = true
    private var buffer = ByteBuffer.allocate(0)

    private val dataBytes: Long get() = (position - WAV_HEADER_SIZE).coerceAtLeast(0)

    val elapsedMs: Long get() = format.bytesToMs(dataBytes)
    val isFull: Boolean get() = maxBytes - position < format.bytesPerFrame

    fun start() {
        write(ByteBuffer.wrap(wavHeader(format, 0)))
        try {
            force()
        } catch (_: IOException) {
            // Files of some providers cannot do this. A real problem shows with the next write.
            canForce = false
        }
    }

    /** Drops what no longer fits into the largest allowed file; see [isFull]. */
    fun write(samples: ShortArray, count: Int) {
        val room = (maxBytes - position) / format.bytesPerFrame * format.channels
        val fitting = minOf(count.toLong(), room).toInt()
        if (buffer.capacity() < fitting * 2) {
            buffer = ByteBuffer.allocateDirect(fitting * 2).order(ByteOrder.LITTLE_ENDIAN)
        }
        buffer.clear()
        buffer.asShortBuffer().put(samples, 0, fitting)
        buffer.limit(fitting * 2)
        write(buffer)
        if (position - forced >= format.bytesPerSecond) force()
    }

    /** What was written so far now survives a power failure. */
    fun force() {
        if (canForce) channel.force(false)
        forced = position
    }

    /**
     * False if there is no audio; the file is then still without a valid header. Throws if the
     * file claims to be empty although audio was written.
     */
    fun finish(): Boolean {
        // A failed write may have left a part behind, so the file itself counts.
        val size = channel.size()
        if (size < WAV_HEADER_SIZE + format.bytesPerFrame) {
            if (dataBytes > 0) throw IOException("$size bytes left of $position")
            return false
        }
        channel.writeFully(ByteBuffer.wrap(repairedHeader(size, format)), 0)
        force()
        return true
    }

    private fun write(bytes: ByteBuffer) {
        val count = bytes.remaining()
        channel.writeFully(bytes, position)
        position += count
    }
}

enum class Repair {
    REPAIRED,

    /** The recording ended before any audio was written. */
    EMPTY,

    /** Already complete, or a different file by now. */
    NOT_NEEDED,
}

/**
 * Enters the lengths a recording that ended without [WavWriter.finish] is missing. [input]
 * and [output] are the same file. Any other file stays as it is.
 */
fun repairWav(input: FileChannel, output: FileChannel, format: AudioFormat = AudioFormat()): Repair {
    val size = input.size()
    val start = ByteBuffer.allocate(minOf(size, WAV_HEADER_SIZE.toLong()).toInt())
    while (start.hasRemaining()) {
        if (input.read(start, start.position().toLong()) < 0) throw IOException("File got shorter")
    }
    val header = start.array()
    // After a power failure the header may be missing although later parts were written.
    val unfinished = header.all { it == 0.toByte() } ||
        header.contentEquals(wavHeader(format, 0).copyOf(header.size))
    return when {
        !unfinished -> Repair.NOT_NEEDED
        size < WAV_HEADER_SIZE + format.bytesPerFrame -> {
            // An empty file gets deleted, so its reported size alone is not enough.
            val frame = ByteBuffer.allocate(format.bytesPerFrame)
            if (input.read(frame, WAV_HEADER_SIZE.toLong()) == frame.capacity()) {
                throw IOException("There is audio beyond the reported $size bytes")
            }
            Repair.EMPTY
        }
        else -> {
            output.writeFully(ByteBuffer.wrap(repairedHeader(size, format)), 0)
            output.force(true)
            Repair.REPAIRED
        }
    }
}

private fun FileChannel.writeFully(bytes: ByteBuffer, at: Long) {
    var position = at
    while (bytes.hasRemaining()) {
        val count = write(bytes, position)
        if (count <= 0) throw IOException("Nothing written")
        position += count
    }
}
