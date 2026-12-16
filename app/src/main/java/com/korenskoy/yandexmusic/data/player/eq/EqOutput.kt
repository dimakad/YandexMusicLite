package com.korenskoy.yandexmusic.data.player.eq

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import java.nio.ByteBuffer

/** The Eco path applies EQ after the sink processors (including boost), at the final PCM format. */
@UnstableApi
internal class EqOutputProvider(
    delegate: AudioOutputProvider,
    private val settings: () -> EqSettings,
    private val onFed: () -> Unit
) : ForwardingAudioOutputProvider(delegate) {
    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val raw = super.getAudioOutput(config)
        val channels = Integer.bitCount(config.channelMask)
        if (config.isOffload || config.isTunneling || channels == 0 ||
            (config.encoding != C.ENCODING_PCM_16BIT && config.encoding != C.ENCODING_PCM_FLOAT)
        ) return raw
        return EqOutput(raw, AudioFormat(config.sampleRate, channels, config.encoding), settings, onFed)
    }
}

@UnstableApi
internal class EqOutput(
    delegate: AudioOutput,
    format: AudioFormat,
    settings: () -> EqSettings,
    private val onFed: () -> Unit
) : ForwardingAudioOutput(delegate) {
    private val eq = EqualizerProcessor(settings).apply {
        configure(format)
        flush()
    }
    private var pending: ByteBuffer? = null

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        // Media3 retries the same buffer until accepted. Never run a filter or a fade twice on its tail.
        val output = pending ?: eq.forOutput(buffer).also { pending = it }
        val before = output.position()
        val done = super.write(output, encodedAccessUnitCount, presentationTimeUs)
        val written = output.position() - before
        if (output !== buffer) buffer.position(buffer.position() + written)
        if (done) pending = null
        if (written > 0) onFed()
        return done
    }

    override fun flush() {
        pending = null
        eq.flush()
        super.flush()
    }

    override fun release() {
        pending = null
        eq.reset()
        super.release()
    }
}
