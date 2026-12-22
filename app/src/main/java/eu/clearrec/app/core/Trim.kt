package eu.clearrec.app.core

/** The part of a recording to keep. */
data class TrimRange(val startMs: Long, val endMs: Long)

/** What is left has to be at least this long. */
const val MIN_TRIM_MS = 500L

/** Below that there is nothing to choose. */
fun canTrim(durationMs: Long): Boolean = durationMs > MIN_TRIM_MS

/** Stops short of the end. */
fun TrimRange.withStart(ms: Long): TrimRange = copy(startMs = ms.coerceIn(0, endMs - MIN_TRIM_MS))

/** Stops short of the start. */
fun TrimRange.withEnd(ms: Long, durationMs: Long): TrimRange =
    copy(endMs = ms.coerceIn(startMs + MIN_TRIM_MS, durationMs))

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
