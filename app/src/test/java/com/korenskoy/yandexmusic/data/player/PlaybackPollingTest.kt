package com.korenskoy.yandexmusic.data.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackPollingTest {
    private fun interval(
        position: Long = 30_000, duration: Long = 90_000, transitioning: Boolean = false,
        seeking: Boolean = false, eco: Boolean = true
    ) = PlaybackPolling.intervalMs(eco, position, duration, 3_000, transitioning, seeking)

    @Test fun steadyPlaybackAndRadioRespectTheOutputWatch() {
        assertEquals(250L, interval())
        assertEquals(250L, interval(duration = Long.MIN_VALUE + 1))
        assertEquals(100L, interval(eco = false))
    }

    @Test fun startSeekAndTransitionUseTheFineClock() {
        assertEquals(100L, interval(position = 900))
        assertEquals(100L, interval(seeking = true))
        assertEquals(100L, interval(transitioning = true))
        assertEquals(250L, interval(position = 85_999))
        assertEquals(100L, interval(position = 86_000))
        assertEquals(100L, interval(position = 90_000))
    }

    @Test fun overlappingLyricsReadersRestoreTheSlowClockOnlyAfterBothStop() {
        PlaybackPolling.startLyrics()
        try {
            PlaybackPolling.startLyrics()
            PlaybackPolling.stopLyrics()
            assertEquals(100L, interval())
        } finally {
            PlaybackPolling.stopLyrics()
        }
        assertEquals(250L, interval())
    }
}
