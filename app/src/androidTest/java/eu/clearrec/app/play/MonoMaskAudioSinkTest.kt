package eu.clearrec.app.play

import android.media.AudioFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

@OptIn(UnstableApi::class)
class MonoMaskAudioSinkTest {
    private var received: AudioSink.AudioSinkConfig? = null
    private val sink = MonoMaskAudioSink(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AudioSink::class.java)) { _, method, args ->
            if (method.name == "configure") received = args[0] as AudioSink.AudioSinkConfig
            null
        } as AudioSink,
    )

    @Suppress("DEPRECATION")
    private fun configured(channels: Int, mask: Int): AudioSink.AudioSinkConfig {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setSampleRate(44_100).setChannelCount(channels).setChannelMask(mask).build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(format).setPreferredBufferSizeOverride(1234).build())
        return received!!
    }

    @Suppress("DEPRECATION")
    @Test
    fun onlyTheMaskOfMonoIsDropped() {
        val mono = configured(1, AudioFormat.CHANNEL_OUT_FRONT_CENTER)
        assertEquals(Format.NO_VALUE, mono.format.channelMask)
        assertEquals(1, mono.format.channelCount)
        assertEquals(1234, mono.preferredBufferSizeOverride)
        val stereo = configured(2, AudioFormat.CHANNEL_OUT_STEREO)
        assertEquals(AudioFormat.CHANNEL_OUT_STEREO, stereo.format.channelMask)
        assertEquals(1234, stereo.preferredBufferSizeOverride)
    }
}
