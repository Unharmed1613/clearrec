package eu.clearrec.app.core

/** Peak below which a working microphone is not expected to stay, about -60 dB. */
const val SILENCE_LEVEL = 0.001f
const val SILENCE_MS = 10_000L

class SilenceDetector {
    private var silentMs = 0L

    /** True once everything in the last [SILENCE_MS] was below [SILENCE_LEVEL]. */
    fun add(level: Float, durationMs: Long): Boolean {
        silentMs = if (level < SILENCE_LEVEL) silentMs + durationMs else 0
        return silentMs >= SILENCE_MS
    }

    fun reset() {
        silentMs = 0
    }
}
