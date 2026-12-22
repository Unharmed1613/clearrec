package eu.clearrec.app.waveform

import android.util.Log
import eu.clearrec.app.core.PeakAccumulator
import eu.clearrec.app.core.parseWavHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

private const val TAG = "WaveformCache"
private const val BUCKETS = 400
private const val CHUNK_BYTES = 256 * 1024
private const val TEMPORARY = ".tmp"

/** The same key means the same content. */
data class WaveformKey(val uri: String, val sizeBytes: Long, val modified: Long) {
    val fileName: String
        get() = MessageDigest.getInstance("SHA-256").digest("$uri\n$sizeBytes\n$modified".toByteArray())
            .joinToString("") { "%02x".format(it) }
}

/** Peaks of recordings, 0..1. Keeps those of the [maxFiles] recordings used last in [dir]. */
class WaveformCache(private val dir: File, private val maxFiles: Int = 300) {
    /** Null if the recording cannot be read or is in a format without waveform. Stops when cancelled. */
    suspend fun get(key: WaveformKey, open: suspend () -> InputStream): FloatArray? = withContext(Dispatchers.IO) {
        val file = File(dir, key.fileName)
        read(file) ?: try {
            open().use { waveform(it, key.sizeBytes) }?.also { write(file, it) }
        } catch (e: IOException) {
            Log.w(TAG, "No waveform", e)
            null
        }
    }

    private fun read(file: File): FloatArray? = try {
        val bytes = if (file.length() == BUCKETS * 4L) ByteBuffer.wrap(file.readBytes()) else null
        bytes?.let {
            file.setLastModified(System.currentTimeMillis())
            FloatArray(BUCKETS) { _ -> it.getFloat() }
        }
    } catch (_: IOException) {
        null
    }

    /** Failing only means computing it again. */
    private fun write(file: File, values: FloatArray) {
        try {
            val bytes = ByteBuffer.allocate(BUCKETS * 4).apply { values.forEach(::putFloat) }.array()
            Files.createDirectories(dir.toPath())
            val temporary = File.createTempFile("waveform", TEMPORARY, dir)
            temporary.writeBytes(bytes)
            Files.move(temporary.toPath(), file.toPath(), REPLACE_EXISTING)
            // Also counts temporary files left by a crash.
            dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(maxFiles).forEach { it.delete() }
        } catch (e: IOException) {
            Log.w(TAG, "Waveform not kept", e)
        }
    }
}

/** Reads piece by piece, so the length does not matter. */
internal suspend fun waveform(input: InputStream, sizeBytes: Long): FloatArray? {
    val bytes = ByteArray(CHUNK_BYTES)
    var count = input.readFully(bytes)
    val info = parseWavHeader(bytes.copyOf(count)) ?: return null
    val width = info.format.bitsPerSample / 8
    if (width !in 2..4) return null
    // An interrupted or damaged file may claim more than there is.
    var left = info.dataBytes.coerceIn(0, (sizeBytes - info.dataOffset).coerceAtLeast(0)) / width
    if (left == 0L) return null

    val peaks = PeakAccumulator(left, BUCKETS)
    val samples = ShortArray(CHUNK_BYTES / 2)
    var from = info.dataOffset.toInt()
    while (left > 0) {
        currentCoroutineContext().ensureActive()
        val whole = minOf(((count - from) / width).toLong(), left).toInt()
        for (i in 0 until whole) {
            // The two upper bytes of each little-endian sample.
            val end = from + (i + 1) * width
            samples[i] = ((bytes[end - 1].toInt() shl 8) or (bytes[end - 2].toInt() and 0xFF)).toShort()
        }
        peaks.add(samples, whole)
        left -= whole
        // A sample may be split between two pieces.
        val rest = count - from - whole * width
        bytes.copyInto(bytes, 0, count - rest, count)
        val read = if (left > 0) input.readFully(bytes, rest) else 0
        if (read == 0) break
        count = rest + read
        from = 0
    }
    return peaks.result()
}

/** Fills [bytes] from [offset] on; returns less than fits only at the end. */
private fun InputStream.readFully(bytes: ByteArray, offset: Int = 0): Int {
    var position = offset
    while (position < bytes.size) {
        val count = read(bytes, position, bytes.size - position)
        if (count < 0) break
        position += count
    }
    return position - offset
}
