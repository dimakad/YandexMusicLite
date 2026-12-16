package com.korenskoy.yandexmusic

import android.app.Application
import android.os.Build
import android.widget.FrameLayout
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 29, 35], application = Application::class)
class ComposeApi28GraphicsFixTest {
    @Test
    fun firstLayerAfterAppConstructionHandlesSplitWindowResize() {
        val flag = Class.forName("androidx.compose.ui.graphics.AndroidGraphicsContext")
            .getDeclaredField("isRenderNodeCompatible").apply { isAccessible = true }
        val original = flag.getBoolean(null)
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        try {
            flag.setBoolean(null, true)
            YandexMusicApp()
            assertEquals(modern, flag.getBoolean(null))
            val graphics = GraphicsContext(FrameLayout(RuntimeEnvironment.getApplication()))
            val layer = graphics.createGraphicsLayer()
            try {
                val impl = layer.javaClass.getDeclaredField("impl").apply { isAccessible = true }
                assertEquals(if (modern) "GraphicsLayerV29" else "GraphicsViewLayer", impl.get(layer).javaClass.simpleName)
                layer.clip = true
                for (width in listOf(1280, 640, 426, 1280)) {
                    layer.setRoundRectOutline(Offset.Zero, Size(width.toFloat(), 720f), 16f)
                    layer.record(Density(1f), LayoutDirection.Ltr, IntSize(width, 720)) {}
                    assertEquals(width.toFloat(), layer.outline.bounds.width, 0f)
                }
            } finally {
                graphics.releaseGraphicsLayer(layer)
            }
        } finally {
            flag.setBoolean(null, original)
        }
    }
}
