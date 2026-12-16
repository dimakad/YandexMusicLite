package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections

/** What gets saved along the way, in what order, and when it stops. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReserveKeeperTest {
    private val client = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("audio".toResponseBody("audio/mpeg".toMediaType()))
                .build()
        })
        .build()
    private val reserve = RoadReserve(RuntimeEnvironment.getApplication(), client, Json { ignoreUnknownKeys = true })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val resolved = Collections.synchronizedList(mutableListOf<String>())
    private val mayFill = MutableStateFlow(true)
    private val limitMb = MutableStateFlow(100)

    private fun track(id: String, radio: Boolean = false) = TrackDetailsDto(id = JsonPrimitive(id), isRadio = radio)

    private fun start(
        upcoming: List<TrackDetailsDto>,
        more: List<TrackDetailsDto> = emptyList(),
        downloaded: Set<String> = emptySet(),
        unavailable: Set<String> = emptySet(),
        eco: Boolean = false,
        current: Set<String> = emptySet(),
        busy: () -> Boolean = { false },
        screenOn: () -> Boolean = { true },
        healthyBuffer: () -> Boolean = { true },
        resolveWithMetadata: (suspend (TrackDetailsDto) -> ResolvedStream?)? = null,
        fetch: suspend () -> Boolean = { false }
    ): ReserveKeeper {
        return ReserveKeeper(
            scope = scope,
            reserve = reserve,
            limitMb = limitMb,
            mayFill = mayFill,
            resolve = { id ->
                resolved += id
                if (id in unavailable) null else ResolvedStream("https://example.invalid/$id", StreamQuality("mp3", 192))
            },
            streamNeedsTheLine = busy,
            upcoming = { upcoming },
            moreTracks = { more },
            isDownloaded = { it in downloaded },
            fetchMore = fetch,
            onStored = {},
            resolveTrack = resolveWithMetadata,
            protectedWindow = { current to emptySet() },
            isScreenInteractive = screenOn,
            hasHealthyPlaybackBuffer = healthyBuffer,
            eco = eco
        ).also { it.start() }
    }

    private fun waitFor(condition: () -> Boolean) = runBlocking {
        withTimeout(15_000) { while (!condition()) delay(20) }
    }

    @Before
    fun clean() = runBlocking { reserve.clear() }

    @After
    fun stop() = scope.cancel()

    @Test
    fun fullReserveDoesNotDownloadEvictedTracksInALoop() {
        // The estimate of one FLAC is 30 MiB. Even the tiny first fixture must be
        // evicted to start a second request if the priority prefix is not protected.
        limitMb.value = 30
        start(upcoming = emptyList(), more = listOf(track("a"), track("b")))
        waitFor { reserve.has("a") }
        runBlocking { delay(2500) }
        assertEquals(listOf("a"), resolved.toList())
        assertTrue(reserve.has("a"))
    }

    @Test
    fun ecoFillsOnlyTwoSlotsAndWakesWhenTheQueueMoves() {
        val queue = java.util.concurrent.CopyOnWriteArrayList(listOf(track("a"), track("b"), track("c")))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val keeper = start(upcoming = queue, more = listOf(track("wave")), eco = true, fetch = {
            calls.incrementAndGet()
            false
        })
        waitFor { reserve.has("b") }
        runBlocking { delay(1400) }
        assertEquals(listOf("a", "b"), resolved.toList())
        queue.removeAt(0)
        keeper.queueChanged()
        waitFor { reserve.has("c") }
        runBlocking { delay(1300) }
        assertEquals(listOf("a", "b", "c"), resolved.toList())
        assertEquals(0, calls.get())
    }

    @Test
    fun noRequestUntilPlayerHasBandwidthAndCurrentIsNeverDownloadedAgain() {
        val busy = java.util.concurrent.atomic.AtomicBoolean(true)
        val keeper = start(
            upcoming = listOf(track("current"), track("next")),
            current = setOf("current"), busy = busy::get, eco = true
        )
        runBlocking { delay(500) }
        assertTrue(resolved.isEmpty())
        busy.set(false)
        keeper.queueChanged()
        waitFor { reserve.has("next") }
        assertEquals(listOf("next"), resolved.toList())
    }

    @Test
    fun screenOffKeepsTheNextTrackAndWakesForANewQueue() {
        val queue = java.util.concurrent.CopyOnWriteArrayList(listOf(track("a"), track("b")))
        val checked = java.util.concurrent.atomic.AtomicBoolean()
        val keeper = start(
            upcoming = queue,
            eco = true,
            screenOn = { false },
            healthyBuffer = {
                if (reserve.has("a")) checked.set(true)
                true
            }
        )
        waitFor { checked.get() }
        assertEquals(listOf("a"), resolved.toList())
        queue.removeAt(0)
        keeper.queueChanged()
        waitFor { reserve.has("b") }
        assertEquals(listOf("a", "b"), resolved.toList())
    }

    @Test
    fun shortPauseDoesNotStartANewDownloadAndResumeDoesNotDuplicateTheFirst() {
        start(upcoming = listOf(track("a"), track("b")), eco = true)
        waitFor { reserve.has("a") }
        mayFill.value = false
        runBlocking { delay(1600) }
        assertEquals(listOf("a"), resolved.toList())
        mayFill.value = true
        waitFor { reserve.has("b") }
        assertEquals(listOf("a", "b"), resolved.toList())
    }

    @Test
    fun failedResolutionDoesNotEvictOrRetryViaASecondResolver() {
        val called = java.util.concurrent.atomic.AtomicInteger()
        runBlocking {
            reserve.store(track("old"), ResolvedStream("https://example.invalid/old", StreamQuality("mp3", 192))) { false }
        }
        assertTrue(reserve.has("old"))
        limitMb.value = 30
        start(upcoming = listOf(track("candidate")), resolveWithMetadata = {
            called.incrementAndGet()
            null
        })
        waitFor { called.get() == 1 }
        runBlocking { delay(300) }
        assertTrue(resolved.isEmpty())
        assertTrue(reserve.has("old"))
    }

    @Test
    fun whatComesNextGoesFirstThenMoreOfTheWave() {
        start(upcoming = listOf(track("next1"), track("next2")), more = listOf(track("wave1")))

        waitFor { reserve.has("wave1") }

        assertEquals(listOf("next1", "next2", "wave1"), resolved.toList())
    }

    @Test
    fun radioAndDownloadsAreNotCopied() {
        start(upcoming = listOf(track("radio_x", radio = true), track("mine"), track("next")), downloaded = setOf("mine"))

        waitFor { reserve.has("next") }

        assertEquals(listOf("next"), resolved.toList())
    }

    @Test
    fun aTrackWithoutAFullStreamIsNotSaved() {
        start(upcoming = listOf(track("preview_only"), track("next")), unavailable = setOf("preview_only"))

        waitFor { resolved.isNotEmpty() }
        runBlocking { delay(300) }

        assertFalse(reserve.has("preview_only"))
        assertEquals("it is asked for only once", listOf("preview_only"), resolved.toList().filter { it == "preview_only" })
    }

    @Test
    fun nothingIsSavedWhileItMayNotFill() {
        mayFill.value = false
        start(upcoming = listOf(track("next")))

        runBlocking { delay(500) }

        assertTrue(resolved.isEmpty())
        assertFalse(reserve.has("next"))
    }

    @Test
    fun turningItOffEmptiesIt() {
        start(upcoming = listOf(track("next")))
        waitFor { reserve.has("next") }

        limitMb.value = 0

        waitFor { !reserve.has("next") }
        assertEquals(0L, reserve.usedBytes.value)
    }
}
