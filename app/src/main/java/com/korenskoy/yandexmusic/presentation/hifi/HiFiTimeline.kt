package com.korenskoy.yandexmusic.presentation.hifi

import com.korenskoy.yandexmusic.BuildConfig.LOW_RESOURCE_MODE
import android.os.Build
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.TextUnit
import java.util.Locale
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.korenskoy.yandexmusic.R
import kotlinx.coroutines.launch
import kotlin.math.abs

/** The cache supplies a new recorder whenever layout or palette changes. Owned by this timeline. */
private class TimelineRecorder {
    var refresh: (() -> Unit)? = null
}

/** Keep the full playback position for lyrics and audio. Only invalidate progress bars once per second. */
@Composable
internal fun rememberDisplayProgress(progress: () -> Long, durationMs: Long): () -> Long {
    if (!LOW_RESOURCE_MODE) return progress
    val current by rememberUpdatedState(progress)
    return remember(durationMs) {
        val position = derivedStateOf(structuralEqualityPolicy()) {
            TimelineMath.displayPosition(current(), durationMs)
        }
        val read: () -> Long = { position.value }
        read
    }
}

/** Timeline arithmetic shared by the player and the car screen. Pure; unit-tested. */
object TimelineMath {
    /** Only the presentation clock is quantized. Never round a seek or a synced lyric timestamp. */
    internal fun displayPosition(positionMs: Long, durationMs: Long): Long = when {
        durationMs <= 0L || positionMs <= 0L -> 0L
        positionMs >= durationMs -> durationMs
        else -> positionMs / 1000L * 1000L
    }

    /** Played part 0..1; 0 for an unknown duration. */
    fun fraction(positionMs: Long, durationMs: Long): Float =
        if (durationMs <= 0L) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** The finger at [x] on a track [width] wide → fraction 0..1. */
    fun fractionAt(x: Float, width: Float): Float = if (width <= 0f) 0f else (x / width).coerceIn(0f, 1f)

    /** Where the track is sought to when the finger is lifted at [fraction]. */
    fun seekPosition(fraction: Float, durationMs: Long): Long =
        if (durationMs <= 0L) 0L else (fraction.coerceIn(0f, 1f) * durationMs).toLong()

    /** A change of the position larger than this is a jump (new track, seek), not playback. */
    const val JUMP = 0.03f

    /** "1:22" — minutes without a leading zero, as on the player. */
    fun clock(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    /** The two labels under the player timeline: elapsed and "−remaining". */
    fun readout(positionMs: Long, durationMs: Long): Pair<String, String> {
        val pos = positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
        return clock(pos) to "−" + clock((durationMs - pos).coerceAtLeast(0L))
    }
}

/**
 * The Hi-Fi timeline. At rest a thin recessed groove with a white played part (a highlight runs along
 * it while music plays) and a small metal bead; under the finger the groove thickens and the bead grows
 * on a spring, the track is sought where the finger is lifted. A new track or a seek glides instead of
 * jumping. Everything is read and drawn in the draw phase: nothing recomposes while it moves.
 * Sizes are in "units" ([unit] each): 48 tall, groove 6→12, bead 18→32 — the car scales them up.
 * [onScrub] gets the finger position while it is down and null when it is lifted.
 */
@Composable
fun HiFiTimeline(
    progress: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    unit: Dp = 1.dp,
    height: Float = 48f,
    readoutSize: TextUnit = 13.sp,
    readoutHeight: TextUnit = 16.sp,
    readoutLift: Dp = 4.dp,
    onScrub: (Float?) -> Unit = {}
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val lite = LocalHiFiLite.current
    val duration by rememberUpdatedState(durationMs)
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    fun u(v: Float): Dp = unit * v

    var touching by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    // A jump (new track, seek) glides: the offset from the old position springs back to 0
    val clock = rememberDisplayProgress(progress, durationMs)
    val glide = if (LOW_RESOURCE_MODE) null else remember { Animatable(0f) }
    if (glide != null) LaunchedEffect(Unit) {
        var last = TimelineMath.fraction(progress(), duration)
        snapshotFlow { TimelineMath.fraction(progress(), duration) }.collect { now ->
            val jump = last - now
            last = now
            if (!touching && abs(jump) > TimelineMath.JUMP) {
                launch {
                    glide.snapTo((glide.value + jump).coerceIn(-1f, 1f))
                    glide.animateTo(0f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow))
                }
            }
        }
    }

    val groove = if (LOW_RESOURCE_MODE) 6f else animateFloatAsState(if (touching) 12f else 6f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow), label = "tl_groove").value
    val bead = if (LOW_RESOURCE_MODE) 16f else animateFloatAsState(if (touching) 32f else 18f, spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow), label = "tl_bead").value
    // The running highlight: only while music plays and effects are on
    val sheen: State<Float>? = if (isPlaying && !lite) {
        rememberInfiniteTransition(label = "tl_sheen").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2800, easing = LinearEasing), RepeatMode.Restart),
            label = "tl_sheen_phase"
        )
    } else null

    val shown = {
        if (touching) dragFraction else (TimelineMath.fraction(clock(), duration) + (glide?.value ?: 0f)).coerceIn(0f, 1f)
    }
    val percent by remember(clock) { derivedStateOf { (shown() * 100).toInt() } }
    val description = stringResource(R.string.car_timeline)

    val palette = HiFi.palette
    val labels = if (LOW_RESOURCE_MODE) with(LocalDensity.current) { readoutHeight.toDp() } else 0.dp
    fun labelPair() = TimelineMath.readout(
        if (touching) TimelineMath.seekPosition(dragFraction, duration) else clock(), duration
    )
    // The API 26-28 View-backed layer toggles visibility when recorded. Doing that inside
    // dispatchDraw schedules a redundant traversal. Record the small child before traversal
    // and leave its parent display list intact. Keep the normal path for software canvases.
    val layer = if (LOW_RESOURCE_MODE && Build.VERSION.SDK_INT <= 28 && view.isHardwareAccelerated) {
        rememberGraphicsLayer()
    } else null
    val recorder = if (layer != null) remember(layer) { TimelineRecorder() } else null
    if (recorder != null) LaunchedEffect(recorder, clock, durationMs) {
        snapshotFlow { if (touching) dragFraction to 0L else null to clock() }.collect {
            recorder.refresh?.invoke()
            view.invalidate()
        }
    }
    val boxDescription = description
    val isDark = palette.isDark
    Box(
        modifier
            .fillMaxWidth()
            .height(u(height) + labels)
            .semantics {
                contentDescription = boxDescription
                if (LOW_RESOURCE_MODE) {
                    val (elapsed, remaining) = labelPair()
                    stateDescription = "$elapsed, $remaining"
                }
                progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f)
                setProgress { target ->
                    seek(TimelineMath.seekPosition(target, duration))
                    true
                }
            }
            .pointerInput(height, unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (LOW_RESOURCE_MODE && down.position.y > u(height).toPx()) return@awaitEachGesture
                    down.consume()
                    if (duration <= 0L) return@awaitEachGesture
                    touching = true
                    dragFraction = TimelineMath.fractionAt(down.position.x, size.width.toFloat())
                    scrub(dragFraction)
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    var lastTick = (dragFraction * 20).toInt()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) break
                        dragFraction = TimelineMath.fractionAt(change.position.x, size.width.toFloat())
                        scrub(dragFraction)
                        val tick = (dragFraction * 20).toInt()
                        if (tick != lastTick) {
                            lastTick = tick
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    val target = dragFraction
                    if (glide != null) scope.launch { glide.snapTo(0f) }
                    seek(TimelineMath.seekPosition(target, duration))
                    view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    touching = false
                    scrub(null)
                }
            }
            .drawWithCache {
                if (LOW_RESOURCE_MODE) {
                    val line = u(5f).toPx()
                    val thumb = minOf(u(8f).toPx(), size.width / 2f, size.height / 2f)
                    val mid = u(height).toPx() / 2f
                    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = readoutSize.toPx()
                        typeface = Typeface.DEFAULT_BOLD
                        fontFeatureSettings = "tnum"
                    }
                    val baseline = size.height - labels.toPx() / 2f - readoutLift.toPx() -
                        (text.ascent() + text.descent()) / 2f
                    val start = Offset(0f, mid)
                    val ink = palette.textPrimary
                    fun DrawScope.drawClock(
                        times: Pair<String, String>, fraction: Float, dragging: Boolean
                    ) {
                        val (elapsed, remaining) = times
                        val canvas = drawContext.canvas.nativeCanvas
                        text.color = (if (dragging) palette.textPrimary else palette.textSecondary).toArgb()
                        text.textAlign = Paint.Align.LEFT
                        canvas.drawText(elapsed, 0f, baseline, text)
                        text.textAlign = Paint.Align.RIGHT
                        canvas.drawText(remaining, size.width, baseline, text)
                        val x = size.width * fraction
                        drawLine(ink.copy(alpha = 0.25f), start, Offset(size.width, mid), line)
                        drawLine(ink, start, Offset(x, mid), line)
                        drawCircle(ink, thumb, Offset(x.coerceIn(thumb, maxOf(thumb, size.width - thumb)), mid))
                    }
                    if (layer == null || recorder == null || size.width < 1f || size.height < 1f) {
                        recorder?.refresh = null
                        return@drawWithCache onDrawBehind { drawClock(labelPair(), shown(), touching) }
                    }
                    val bounds = IntSize(size.width.roundToInt(), size.height.roundToInt())
                    val density = this
                    val direction = layoutDirection
                    val record = {
                        // Capture plain values so replay never subscribes the parent to the clock.
                        val times = labelPair()
                        val fraction = shown()
                        val dragging = touching
                        layer.record(density, direction, bounds) { drawClock(times, fraction, dragging) }
                    }
                    recorder.refresh = record
                    Snapshot.withoutReadObservation { record() }
                    return@drawWithCache onDrawBehind { drawLayer(layer) }
                }
                val rest = if (isDark) {
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.White.copy(alpha = 0.10f)))
                } else {
                    Brush.verticalGradient(listOf(Color(0xFF11141C).copy(alpha = 0.16f), Color(0xFF11141C).copy(alpha = 0.08f)))
                }
                val restStroke = if (isDark) Color.Black.copy(alpha = 0.55f) else Color(0xFF11141C).copy(alpha = 0.14f)
                val playedFill = if (isDark) {
                    Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0.55f), Color.White))
                } else {
                    Brush.horizontalGradient(listOf(Color(0xFF11131A).copy(alpha = 0.70f), Color(0xFF11131A)))
                }
                val beadCenterCol = if (isDark) listOf(Color(0xFF3A3F4B), palette.anodizedDark) else listOf(Color.White, Color(0xFFCBD2DF))
                val sheenWidth = u(120f).toPx()
                onDrawBehind {
                    val h = u(groove).toPx()
                    val top = (size.height - h) / 2f
                    val r = CornerRadius(h / 2f)
                    val f = shown()
                    val playedW = (size.width * f).coerceAtLeast(h)
                    // Groove
                    drawRoundRect(rest, Offset(0f, top), Size(size.width, h), r)
                    drawRoundRect(restStroke, Offset(0f, top), Size(size.width, h), r, style = Stroke(1f))
                    // Played part with the running highlight
                    drawRoundRect(playedFill, Offset(0f, top), Size(playedW, h), r)
                    sheen?.value?.let { p ->
                        val x = -sheenWidth + p * (playedW + sheenWidth)
                        clipRect(0f, top, playedW, top + h) {
                            drawRect(
                                Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0f), Color.White.copy(alpha = if (isDark) 0.85f else 0.50f), Color.White.copy(alpha = 0f)), startX = x, endX = x + sheenWidth),
                                Offset(x, top),
                                Size(sheenWidth, h)
                            )
                        }
                    }
                    // Metal bead
                    val beadR = u(bead).toPx() / 2f
                    val c = Offset((size.width * f).coerceIn(beadR, size.width - beadR), size.height / 2f)
                    drawCircle(Color.Black.copy(alpha = if (isDark) 0.45f else 0.22f), beadR + u(3f).toPx(), c + Offset(0f, u(3f).toPx()))
                    drawCircle(Brush.sweepGradient(palette.metalSweep, center = c), beadR, c)
                    drawCircle(
                        Brush.radialGradient(beadCenterCol, center = c + Offset(0f, -beadR * 0.4f), radius = beadR * 1.3f),
                        beadR - u(1.5f).toPx(),
                        c
                    )
                }
            }
    )
}

/** A live stream has no timeline: a quiet line with the blinking on-air mark in the middle. */
@Composable
fun HiFiLiveLine(modifier: Modifier = Modifier, unit: Dp = 1.dp, height: Float = 48f) {
    val lite = LocalHiFiLite.current
    val palette = HiFi.palette
    val blink: State<Float>? = if (!lite) {
        rememberInfiniteTransition(label = "live").animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
            label = "live_alpha"
        )
    } else null
    Row(
        modifier.fillMaxWidth().height(unit * height),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(unit * 14f)
    ) {
        LiveGroove(Modifier.weight(1f).height(unit * 6f), fadeToRight = false)
        Box(
            Modifier.size(unit * 9f).drawWithCache {
                onDrawBehind { drawCircle(palette.live.copy(alpha = blink?.value ?: 1f)) }
            }
        )
        Text(
            stringResource(R.string.radio_on_air),
            color = palette.textPrimary,
            fontSize = (13f * unit.value).sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.14.em
        )
        LiveGroove(Modifier.weight(1f).height(unit * 6f), fadeToRight = true)
    }
}

@Composable
private fun LiveGroove(modifier: Modifier, fadeToRight: Boolean) {
    val base = if (HiFi.palette.isDark) Color.White else Color(0xFF11141C)
    Spacer(
        modifier.drawWithCache {
            val colors = listOf(base.copy(alpha = 0.06f), base.copy(alpha = 0.30f))
            val brush = Brush.horizontalGradient(if (fadeToRight) colors.reversed() else colors)
            onDrawBehind { drawRoundRect(brush, cornerRadius = CornerRadius(size.height / 2f)) }
        }
    )
}
