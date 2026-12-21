package eu.clearrec.app.core

import kotlin.math.abs

/** Uncompressed PCM. */
data class AudioFormat(
    val sampleRate: Int = 44_100,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
) {
    val bytesPerFrame: Int get() = channels * bitsPerSample / 8
    val bytesPerSecond: Int get() = sampleRate * bytesPerFrame

    fun bytesToMs(bytes: Long): Long = bytes * 1000 / bytesPerSecond

    /** Rounded down to a whole frame. */
    fun msToBytes(ms: Long): Long = ms * sampleRate / 1000 * bytesPerFrame
}

private const val FULL_SCALE = 32768f

/** Peak of the first [count] samples, 0..1. */
fun level(samples: ShortArray, count: Int): Float {
    var peak = 0
    for (i in 0 until count) peak = maxOf(peak, abs(samples[i].toInt()))
    return peak / FULL_SCALE
}

fun peaks(samples: ShortArray, count: Int, buckets: Int): FloatArray =
    PeakAccumulator(count.toLong(), buckets).apply { add(samples, count) }.result()

/**
 * Waveform peaks of a recording read in pieces. Every sample counts as one frame, so for
 * multi-channel data [totalFrames] is the number of samples.
 *
 * [totalFrames] only sets the scale: missing frames leave the last buckets silent, extra
 * frames go into the last bucket.
 */
class PeakAccumulator(totalFrames: Long, private val buckets: Int) {
    private val total = totalFrames.coerceAtLeast(1)
    private val values = FloatArray(buckets)
    private var frame = 0L

    fun add(samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            val value = abs(samples[i].toInt()) / FULL_SCALE
            val first = (frame * buckets / total).coerceAtMost(buckets - 1L).toInt()
            // With fewer frames than buckets one frame covers several, so there are no gaps.
            val end = ((frame + 1) * buckets / total).coerceIn(first + 1L, buckets.toLong()).toInt()
            for (bucket in first until end) values[bucket] = maxOf(values[bucket], value)
            frame++
        }
    }

    fun result(): FloatArray = values.copyOf()
}
