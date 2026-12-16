package com.korenskoy.yandexmusic.data.player.eq

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.exoplayer.audio.AudioOutput
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EqOutputTest {
    private var settings = EqSettings()
    private val active = EqSettings(enabled = true, preamp = -6f, noClipping = false)
    private var allowed = Int.MAX_VALUE
    private var feeds = 0
    private lateinit var seen: ByteBuffer
    private val raw = Proxy.newProxyInstance(
        AudioOutput::class.java.classLoader, arrayOf(AudioOutput::class.java)
    ) { _, method, args ->
        when (method.name) {
            "write" -> {
                seen = args[0] as ByteBuffer
                seen.position(seen.position() + minOf(allowed, seen.remaining()))
                !seen.hasRemaining()
            }
            "flush", "release" -> null
            else -> error(method.name)
        }
    } as AudioOutput

    private fun sink(encoding: Int = C.ENCODING_PCM_16BIT) =
        EqOutput(raw, AudioFormat(48_000, 2, encoding), { settings }, { feeds++ })

    private fun pcm() = ByteBuffer.allocateDirect(8192).order(ByteOrder.nativeOrder()).apply {
        repeat(4096) { putShort(10_000) }
        flip()
    }

    @Test fun disabledUsesOriginalEvenWhenOutputBlocks() {
        val sink = sink()
        val input = pcm()
        allowed = 0
        assertFalse(sink.write(input, 1, 0))
        assertSame(input, seen)
        assertEquals(0, feeds)
        allowed = 400
        assertFalse(sink.write(input, 1, 0))
        assertEquals(400, input.position())
        allowed = Int.MAX_VALUE
        assertTrue(sink.write(input, 1, 0))
        assertSame(input, seen)
        assertEquals(2, feeds)
        assertEquals(10_000, input.getShort(0).toInt())
    }

    @Test fun activeFiltersOnceAndPreservesInputAcrossRetries() {
        settings = active
        val sink = sink()
        val input = pcm().apply { position(12) }
        allowed = 128
        assertFalse(sink.write(input, 1, 0))
        val filtered = seen
        assertNotSame(input, filtered)
        assertTrue(filtered.getShort(0).toInt() in 5000..5020)
        assertEquals(140, input.position())
        assertEquals(10_000, input.getShort(12).toInt())
        settings = EqSettings()
        allowed = Int.MAX_VALUE
        assertTrue(sink.write(input, 1, 0))
        assertSame(filtered, seen)
        assertEquals(0, input.remaining())
    }

    @Test fun togglesLiveAndStopsCopyingAfterFade() {
        val sink = sink()
        val input = pcm()
        sink.write(input, 1, 0)
        settings = active
        sink.write(pcm(), 1, 0)
        assertNotSame(input, seen)
        assertTrue(seen.getShort(8190).toInt() in 5000..5020)
        settings = active.copy(enabled = false)
        val fade = pcm()
        sink.write(fade, 1, 0)
        assertNotSame(fade, seen)
        val dry = pcm()
        sink.write(dry, 1, 0)
        assertSame(dry, seen)
    }

    @Test fun flushDropsPendingFloatOutputAndResetsFilters() {
        settings = active
        val sink = sink(C.ENCODING_PCM_FLOAT)
        val input = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        repeat(4) { input.putFloat(0.5f) }
        input.flip()
        allowed = 8
        assertFalse(sink.write(input, 1, 0))
        assertEquals(0.2506f, seen.getFloat(0), 0.001f)
        sink.flush()
        settings = EqSettings()
        allowed = Int.MAX_VALUE
        val next = input.duplicate()
        assertTrue(sink.write(next, 1, 0))
        assertSame(next, seen)
        sink.release()
    }
}
