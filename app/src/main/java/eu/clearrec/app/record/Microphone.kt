package eu.clearrec.app.record

import android.annotation.SuppressLint
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import eu.clearrec.app.core.AudioFormat
import java.util.concurrent.Executor
import android.media.AudioFormat as AndroidAudioFormat

private const val TAG = "Microphone"

/** Used by one thread at a time. */
interface Microphone : AutoCloseable {
    /** Another app or a call has the microphone, or the access to it is switched off; the samples are silence. */
    val silenced: Boolean

    /** False if the microphone is not available. */
    fun start(): Boolean

    /** Waits until [samples] is full. Returns the number of samples, negative after an error. */
    fun read(samples: ShortArray): Int

    /** What is already there, without waiting. */
    fun readAvailable(samples: ShortArray): Int
    fun stop()
}

class SystemMicrophone(private val format: AudioFormat) : Microphone {
    private var record: AudioRecord? = null
    private var silenceWatcher: SilenceWatcher? = null

    override val silenced: Boolean get() = silenceWatcher?.silenced == true

    override fun start(): Boolean = try {
        val record = record ?: create()?.also { record = it }
        record?.startRecording()
        record?.recordingState == AudioRecord.RECORDSTATE_RECORDING
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Not started", e)
        false
    }

    /** The service has checked the permission; without it the recorder is not initialized. */
    @SuppressLint("MissingPermission")
    private fun create(): AudioRecord? {
        val mask = if (format.channels == 1) AndroidAudioFormat.CHANNEL_IN_MONO else AndroidAudioFormat.CHANNEL_IN_STEREO
        val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
        val smallest = AudioRecord.getMinBufferSize(format.sampleRate, mask, encoding)
        // Bridges the time when the storage is slow. The large one may not fit on small devices.
        for (seconds in listOf(5, 2)) {
            val size = maxOf(smallest, seconds * format.bytesPerSecond)
            val record = AudioRecord(MediaRecorder.AudioSource.MIC, format.sampleRate, mask, encoding, size)
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "Buffer holds ${record.bufferSizeInFrames} frames")
                if (Build.VERSION.SDK_INT >= 29) {
                    silenceWatcher = SilenceWatcher(record.audioSessionId).also {
                        record.registerAudioRecordingCallback(Executor(Runnable::run), it)
                    }
                }
                return record
            }
            record.release()
        }
        return null
    }

    override fun read(samples: ShortArray): Int {
        repeat(EMPTY_READS) {
            val count = record?.read(samples, 0, samples.size) ?: AudioRecord.ERROR_INVALID_OPERATION
            if (count != 0) return count
            // An interrupted read is no error yet.
            Thread.sleep(EMPTY_READ_PAUSE_MS)
        }
        return AudioRecord.ERROR
    }

    override fun readAvailable(samples: ShortArray): Int =
        record?.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING) ?: 0

    override fun stop() {
        try {
            record?.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Not stopped", e)
        }
    }

    override fun close() {
        record?.let { record ->
            if (Build.VERSION.SDK_INT >= 29) silenceWatcher?.let(record::unregisterAudioRecordingCallback)
            record.release()
        }
        record = null
    }

    private class SilenceWatcher(private val session: Int) : AudioManager.AudioRecordingCallback() {
        @Volatile
        var silenced = false

        @RequiresApi(29)
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            silenced = configs.any { it.clientAudioSessionId == session && it.isClientSilenced }
        }
    }

    private companion object {
        const val EMPTY_READS = 100
        const val EMPTY_READ_PAUSE_MS = 20L
    }
}
