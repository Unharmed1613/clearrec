package eu.clearrec.app.play

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * WAV files with the extensible header say where their channels belong, and mono ones usually say
 * "front center". Media3 (1.11.2) passes that on, but Android only opens mono output on the
 * left, so the file would not play. Without the mask Media3 uses the normal mono output.
 */
@OptIn(UnstableApi::class)
internal class MonoMaskAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    @Suppress("DEPRECATION") // As long as Media3 still reads the buffer size, it is passed on.
    override fun configure(config: AudioSink.AudioSinkConfig) {
        if (config.format.channelCount != 1 || config.format.channelMask == Format.NO_VALUE) {
            return super.configure(config)
        }
        val format = config.format.buildUpon().setChannelMask(Format.NO_VALUE).build()
        super.configure(
            AudioSink.AudioSinkConfig.Builder(format)
                .setPreferredBufferSizeOverride(config.preferredBufferSizeOverride)
                .setOutputChannelMapping(config.outputChannelMapping)
                .setTimeline(config.timeline)
                .setMediaPeriodId(config.mediaPeriodId)
                .build(),
        )
    }
}

@OptIn(UnstableApi::class)
internal class RenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParams: Boolean,
    ): AudioSink? =
        super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)?.let(::MonoMaskAudioSink)
}
