package eu.clearrec.app.core

data class TrimRange(val startMs: Long, val endMs: Long)

/** File positions of the audio to keep, on whole frames; null if nothing remains. */
fun trimByteRange(info: WavInfo, range: TrimRange): LongRange? {
    val format = info.format
    val length = info.dataBytes - info.dataBytes % format.bytesPerFrame
    val durationMs = format.bytesToMs(length)

    // Clamping the time first keeps the multiplication from overflowing.
    fun position(ms: Long) = format.msToBytes(ms.coerceIn(0, durationMs + 1)).coerceAtMost(length)

    val start = position(range.startMs)
    // The duration is rounded down, so an end at it must still keep the last frames.
    val end = if (range.endMs >= durationMs) length else position(range.endMs)
    return if (start < end) info.dataOffset + start until info.dataOffset + end else null
}
