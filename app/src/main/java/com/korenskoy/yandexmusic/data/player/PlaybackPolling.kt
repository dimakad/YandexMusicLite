package com.korenskoy.yandexmusic.data.player

/** Accessed on Main by the playback loop and the visible synced lyrics screens. */
internal object PlaybackPolling {
    private var lyricReaders = 0

    fun startLyrics() { lyricReaders++ }
    fun stopLyrics() { lyricReaders-- }

    fun intervalMs(
        eco: Boolean, position: Long, duration: Long, crossfadeMs: Long,
        transitioning: Boolean, seeking: Boolean
    ): Long {
        if (!eco || lyricReaders > 0 || transitioning || seeking || position < 1_000L ||
            (duration > 0 && duration - position <= crossfadeMs + 1_000L)
        ) return 100L
        return OutputWatch.TICK_MS
    }
}
