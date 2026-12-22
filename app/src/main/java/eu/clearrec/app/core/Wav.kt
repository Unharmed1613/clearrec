package eu.clearrec.app.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

const val WAV_HEADER_SIZE = 44

/** Largest file a recording may grow to; the header sizes are unsigned 32-bit. */
const val MAX_WAV_BYTES = 4_000_000_000L

private const val MAX_UINT = 0xFFFF_FFFFL

/** The RIFF size field also counts the header bytes that follow it. */
private const val MAX_DATA_BYTES = MAX_UINT - (WAV_HEADER_SIZE - 8)

private const val PCM = 1
private const val FMT_SIZE = 16

data class WavInfo(val format: AudioFormat, val dataOffset: Long, val dataBytes: Long) {
    /** Without what the header declares beyond the end of the file. */
    fun within(fileSize: Long) = copy(dataBytes = dataBytes.coerceIn(0, (fileSize - dataOffset).coerceAtLeast(0)))
}

fun wavHeader(format: AudioFormat, dataBytes: Long): ByteArray {
    require(dataBytes in 0..MAX_DATA_BYTES) { "Data length $dataBytes does not fit a WAV header" }
    return ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray())
        .putInt((dataBytes + WAV_HEADER_SIZE - 8).toInt())
        .put("WAVE".toByteArray())
        .put("fmt ".toByteArray())
        .putInt(FMT_SIZE)
        .putShort(PCM.toShort())
        .putShort(format.channels.toShort())
        .putInt(format.sampleRate)
        .putInt(format.bytesPerSecond)
        .putShort(format.bytesPerFrame.toShort())
        .putShort(format.bitsPerSample.toShort())
        .put("data".toByteArray())
        .putInt(dataBytes.toInt())
        .array()
}

/**
 * Reads the start of a WAV file, up to at least the beginning of the audio data. Returns
 * null unless it is well-formed PCM. [WavInfo.dataBytes] is what the header declares,
 * which may be more than the file holds.
 */
fun parseWavHeader(bytes: ByteArray): WavInfo? {
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun id(at: Int) = String(bytes, at, 4, Charsets.ISO_8859_1)
    fun uint(at: Int) = buffer.getInt(at).toLong() and MAX_UINT

    if (bytes.size < 12 || id(0) != "RIFF" || id(8) != "WAVE") return null

    var format: AudioFormat? = null
    var position = 12
    while (position <= bytes.size - 8) {
        val chunk = id(position)
        val size = uint(position + 4)
        val body = position + 8
        if (chunk == "data") return format?.let { WavInfo(it, body.toLong(), size) }
        if (size > bytes.size - body) return null
        if (chunk == "fmt ") format = parseFormat(buffer, body, size) ?: return null
        // Chunks are padded to an even length.
        val next = body + size + (size and 1)
        if (next > bytes.size) return null
        position = next.toInt()
    }
    return null
}

private fun parseFormat(buffer: ByteBuffer, at: Int, size: Long): AudioFormat? {
    if (size < FMT_SIZE) return null
    fun ushort(offset: Int) = buffer.getShort(at + offset).toInt() and 0xFFFF

    val channels = ushort(2)
    val sampleRate = buffer.getInt(at + 4)
    val blockSize = ushort(12)
    val bits = ushort(14)
    val valid = ushort(0) == PCM &&
        channels > 0 &&
        sampleRate > 0 &&
        bits > 0 && bits % 8 == 0 &&
        blockSize.toLong() == channels.toLong() * bits / 8 &&
        sampleRate.toLong() * blockSize <= Int.MAX_VALUE
    return if (valid) AudioFormat(sampleRate, channels, bits) else null
}

/** Header for a file whose recording ended without writing its final lengths. */
fun repairedHeader(fileSize: Long, format: AudioFormat): ByteArray {
    val data = (fileSize - WAV_HEADER_SIZE).coerceIn(0, MAX_DATA_BYTES)
    return wavHeader(format, data - data % format.bytesPerFrame)
}

/**
 * Duration of a WAV file of [fileSize] bytes that starts with [start]; 0 if it cannot be
 * parsed. A declared length beyond the end of the file does not count.
 */
fun wavDurationMs(start: ByteArray, fileSize: Long): Long {
    val info = parseWavHeader(start)?.within(fileSize) ?: return 0
    return info.format.bytesToMs(info.dataBytes)
}
