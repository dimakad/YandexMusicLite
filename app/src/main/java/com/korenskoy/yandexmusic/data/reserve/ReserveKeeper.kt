package com.korenskoy.yandexmusic.data.reserve

import android.util.Log
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fills the road reserve along the way: one track at a time, while the music plays and the link is good.
 * Head units are on only on the road, so waiting for a night on Wi-Fi would never fill it. What comes next
 * in the queue goes first, then more of the wave.
 */
internal class ReserveKeeper(
    private val scope: CoroutineScope,
    private val reserve: RoadReserve,
    private val limitMb: Flow<Int>,
    private val mayFill: Flow<Boolean>,
    private val resolve: suspend (String) -> ResolvedStream?,
    private val streamNeedsTheLine: () -> Boolean,
    private val upcoming: () -> List<TrackDetailsDto>,
    private val moreTracks: () -> List<TrackDetailsDto>,
    private val isDownloaded: (String) -> Boolean,
    private val fetchMore: suspend () -> Boolean,
    private val onStored: (TrackDetailsDto) -> Unit,
    private val resolveTrack: (suspend (TrackDetailsDto) -> ResolvedStream?)? = null,
    private val protectedWindow: () -> Pair<Set<String>, Set<String>> = { emptySet<String>() to emptySet() },
    private val isCompatibleSound: () -> Boolean = { false },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isScreenInteractive: () -> Boolean = { true },
    private val hasHealthyPlaybackBuffer: () -> Boolean = { true },
    private val eco: Boolean = false
) {
    private val changed = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var allowed = false

    /** Wake an idle keeper on queue changes without restarting a download for an unchanged next track. */
    fun queueChanged() {
        changed.trySend(Unit)
    }

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            // Changing the quota cancels and joins its previous writer before trimming or clearing.
            limitMb.distinctUntilChanged().collectLatest { mb ->
                val (hard, soft) = keepSetsFor(mb)
                withContext(ioDispatcher) {
                    if (mb <= 0) reserve.clear()
                    else reserve.makeRoomWithWindow(mb.toBytes(), 0L, hard, soft)
                }
                if (mb <= 0) return@collectLatest
                mayFill.distinctUntilChanged()
                    .onEach {
                        val resumed = !allowed && it
                        allowed = it
                        if (resumed) queueChanged()
                    }
                    // Do not restart the same file when playback flickers during a track change.
                    .debounce { if (it) 0L else STOP_GRACE_MS }
                    .distinctUntilChanged()
                    .collectLatest { enabled -> if (enabled) fill(mb.toBytes()) }
            }
        }
    }

    private suspend fun waitForChange(timeoutMs: Long = IDLE_MS) {
        withTimeoutOrNull(timeoutMs) { changed.receive() }
    }

    private suspend fun fill(limitBytes: Long) = withContext(ioDispatcher) {
        val failed = mutableSetOf<String>()
        var askedForMore = false
        while (true) {
            if (!allowed) {
                waitForChange()
                continue
            }
            // The plan below reads the latest queue; only later updates need to wake it.
            changed.tryReceive()
            if (!isScreenInteractive() && hasHealthyPlaybackBuffer() && upcoming().firstOrNull()?.let { reserve.has(it.idString) } == true) {
                waitForChange()
                continue
            }
            val estBytes = estimatedTrackBytes()
            val (hard, soft) = keepWindow()
            val plan = nextTrack(failed, hard)
            if (plan == null) {
                if (!eco && !askedForMore && reserve.usedBytes.value + estBytes <= limitBytes) {
                    askedForMore = true
                    try {
                        if (fetchMore()) continue
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to extend the reserve queue", e)
                    }
                }
                waitForChange()
                askedForMore = false
                continue
            }
            val (track, earlier) = plan
            val minFree = if (reserve.onDrive) MIN_FREE_DRIVE_BYTES else MIN_FREE_BYTES
            // Plan with the estimate, but evict only after a validated file arrives, using its real size.
            val victims = ReservePolicy.toEvictWithWindow(
                reserve.entries.value.values, limitBytes, estBytes, hard, soft + earlier
            )
            if (victims == null || reserve.freeBytes() in 1L until minFree) {
                waitForChange()
                continue
            }
            // Avoid resolving a URL or holding an open HTTP connection while the player needs bandwidth.
            if (streamNeedsTheLine()) {
                waitForChange(YIELD_MS)
                continue
            }
            val id = track.idString
            val stream = if (resolveTrack != null) resolveTrack.invoke(track) else resolve(id)
            if (!allowed || nextTrack(failed, protectedWindow().first)?.track?.idString != id) continue
            if (stream != null && reserve.store(track, stream, streamNeedsTheLine)) {
                val (postHard, postSoft) = keepWindow()
                if (reserve.makeRoomWithWindow(limitBytes, 0L, postHard + id, postSoft + earlier)) {
                    onStored(track)
                } else {
                    reserve.remove(id)
                    failed += id
                }
                delay(BETWEEN_TRACKS_MS)
            } else {
                Log.w(TAG, "No copy of $id this time")
                failed += id
                delay(AFTER_FAILURE_MS)
            }
        }
    }

    private fun estimatedTrackBytes(): Long =
        if (isCompatibleSound()) COMPATIBLE_ESTIMATE_BYTES else FLAC_ESTIMATE_BYTES

    private data class Plan(val track: TrackDetailsDto, val earlier: Set<String>)

    // A lower-priority request must never evict a higher-priority copy. Otherwise the next
    // iteration will immediately select that evicted track again, even with a stationary queue.
    private fun nextTrack(failed: Set<String>, current: Set<String>): Plan? {
        val queue = upcoming().asSequence()
        val candidates = if (eco) queue else queue + moreTracks().asSequence()
        val earlier = mutableSetOf<String>()
        for (track in candidates) {
            val id = track.idString
            if (track.isRadio || track.isLocal || id.isEmpty() || id in current || id in earlier) continue
            if (eco && earlier.size >= UPCOMING_KEEP_COUNT) break
            if (id !in failed && !reserve.has(id) && !isDownloaded(id)) return Plan(track, earlier)
            earlier += id
        }
        return null
    }

    private fun upcomingIds(): Set<String> = upcoming().take(UPCOMING_KEEP_COUNT).mapTo(mutableSetOf()) { it.idString }

    private fun keepWindow(): Pair<Set<String>, Set<String>> {
        val (hard, prevAndNext) = protectedWindow()
        val combinedSoft = prevAndNext + upcomingIds()
        return hard to combinedSoft
    }

    private fun keepSetsFor(mb: Int): Pair<Set<String>, Set<String>> =
        if (mb > 0) keepWindow() else (emptySet<String>() to emptySet())

    private fun Int.toBytes(): Long = this * 1024L * 1024L

    private companion object {
        const val TAG = "ReserveKeeper"
        const val STOP_GRACE_MS = 10_000L
        const val YIELD_MS = 2_000L
        const val IDLE_MS = 60_000L
        const val BETWEEN_TRACKS_MS = 1_000L
        const val AFTER_FAILURE_MS = 30_000L
        const val MIN_FREE_BYTES = 128L * 1024L * 1024L
        const val MIN_FREE_DRIVE_BYTES = 64L * 1024L * 1024L
        const val UPCOMING_KEEP_COUNT = 2
        const val FLAC_ESTIMATE_BYTES = 30L * 1024L * 1024L
        const val COMPATIBLE_ESTIMATE_BYTES = 6L * 1024L * 1024L
    }
}
