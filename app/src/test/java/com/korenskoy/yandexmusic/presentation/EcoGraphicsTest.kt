package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.presentation.hifi.HiFiTimeline
import com.korenskoy.yandexmusic.presentation.hifi.TimelineMath
import com.korenskoy.yandexmusic.presentation.hifi.rememberDisplayProgress
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EcoGraphicsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun tenPlaybackTicksProduceOneDisplayUpdateButSeekingStaysPrecise() {
        val raw = mutableLongStateOf(0L)
        var sought = -1L
        lateinit var display: () -> Long
        compose.setContent {
            display = rememberDisplayProgress({ raw.longValue }, 10_500L)
            HiFiTimeline({ raw.longValue }, 10_500L, true, { sought = it }, Modifier.testTag("timeline"))
        }
        val samples = (0..10).map { tick ->
            compose.runOnIdle {
                raw.longValue = tick * 100L
                display()
            }
        }
        assertEquals(if (BuildConfig.LOW_RESOURCE_MODE) listOf(0L, 1000L) else (0..10).map { it * 100L }, samples.distinct())
        if (BuildConfig.LOW_RESOURCE_MODE) {
            fun readout() = compose.onNodeWithTag("timeline").fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
            assertEquals("0:01, −0:09", readout())
            compose.runOnIdle { raw.longValue = 2_250L }
            assertEquals("0:02, −0:08", readout())
        }
        compose.onNodeWithTag("timeline").performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        assertEquals(5250L, sought)
        compose.runOnIdle {
            raw.longValue = 10_500L
            assertEquals(10_500L, display())
            raw.longValue = 0L
            assertEquals(0L, display())
        }
    }

    @Test
    fun displayClockClampsUnknownDurationAndFinishesShortTracks() {
        assertEquals(0L, TimelineMath.displayPosition(100L, 0L))
        assertEquals(0L, TimelineMath.displayPosition(-10L, 300L))
        assertEquals(300L, TimelineMath.displayPosition(301L, 300L))
        assertEquals(2000L, TimelineMath.displayPosition(2999L, 3200L))
    }
}
