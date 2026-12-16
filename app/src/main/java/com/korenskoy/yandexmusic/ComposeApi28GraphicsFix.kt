package com.korenskoy.yandexmusic

import android.os.Build
import android.util.Log
import java.lang.reflect.Modifier

/** Some head units can construct a RenderNode but fail later when Compose updates its outline in split screen. */
internal object ComposeApi28GraphicsFix {
    fun apply() {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return

        // Private to Compose UI Graphics 1.12.1. Keep this field in R8 and check the layer on upgrades.
        try {
            val flag = Class.forName("androidx.compose.ui.graphics.AndroidGraphicsContext")
                .getDeclaredField("isRenderNodeCompatible")
            if (flag.type != Boolean::class.javaPrimitiveType || !Modifier.isStatic(flag.modifiers)) {
                Log.w(TAG, "Unexpected Compose layer flag, keeping the default renderer")
                return
            }
            flag.isAccessible = true
            flag.setBoolean(null, false)
        } catch (error: ReflectiveOperationException) {
            Log.w(TAG, "Compose layer flag unavailable", error)
        } catch (error: SecurityException) {
            Log.w(TAG, "Cannot access Compose layer flag", error)
        }
    }

    private const val TAG = "ComposeGraphicsFix"
}
