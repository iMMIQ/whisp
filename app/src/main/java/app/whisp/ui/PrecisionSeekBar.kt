// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.os.SystemClock
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Pure fine-scrubbing gesture state: pulling vertically away from the bar zooms to a fine window.
 * Supplying [initialPositionMs] preserves the current position when grabbing near the thumb.
 */
class PrecisionScrubber(
    private val durationMs: Long,
    private val widthPx: Float,
    startX: Float,
    private val startY: Float,
    private val fineThresholdPx: Float,
    private val fineWindowMs: Long = 60_000L,
    initialPositionMs: Long? = null,
) {
    var positionMs: Long =
        (initialPositionMs ?: ((startX / widthPx.coerceAtLeast(1f)) * durationMs).toLong())
            .coerceIn(0L, durationMs)
        private set

    var fine: Boolean = false
        private set

    var rangeStart: Long = 0L
        private set

    var rangeEnd: Long = durationMs
        private set

    private var anchorX: Float = startX
    private var anchorPositionMs: Long = positionMs

    fun move(x: Float, y: Float, snappedPositionMs: Long? = null): Long {
        val wantFine = abs(y - startY) >= fineThresholdPx
        if (wantFine != fine) {
            fine = wantFine
            if (fine && snappedPositionMs != null) {
                positionMs = snappedPositionMs.coerceIn(0L, durationMs)
            }
            anchorX = x
            anchorPositionMs = positionMs
            if (fine) {
                val half = fineWindowMs / 2
                rangeStart = (positionMs - half).coerceAtLeast(0L)
                rangeEnd = (positionMs + half).coerceAtMost(durationMs)
            } else {
                rangeStart = 0L
                rangeEnd = durationMs
            }
            return positionMs
        }
        val span = if (fine) fineWindowMs.coerceAtMost(durationMs) else durationMs
        val delta = (((x - anchorX) / widthPx.coerceAtLeast(1f)) * span).toLong()
        positionMs = (anchorPositionMs + delta).coerceIn(rangeStart, rangeEnd)
        return positionMs
    }
}

@Composable
internal fun PrecisionSeekBar(
    positionProvider: () -> Long,
    duration: Long,
    enabled: Boolean,
    loopStart: Long,
    loopEnd: Long,
    onPreview: (Long?) -> Unit,
    onSeek: (Long) -> Unit,
    playing: Boolean = false,
    bufferedProvider: () -> Long = { 0L },
    bookmarkPositions: List<Long> = emptyList(),
    onFineBounds: ((LongRange?) -> Unit)? = null,
    previewCaptionProvider: ((Long) -> String?)? = null,
    onScrubbingChange: ((Boolean) -> Unit)? = null,
    lowPowerMotion: Boolean = false,
) {
    val ext = whispColors
    var drag by remember { mutableStateOf<PrecisionScrubber?>(null) }
    var preview by remember { mutableStateOf<Long?>(null) }
    var fine by remember { mutableStateOf(false) }
    var snappedBookmark by remember { mutableStateOf<Long?>(null) }
    var showFineHint by remember { mutableStateOf(false) }
    var barWidthPx by remember { mutableIntStateOf(0) }
    val seek by rememberUpdatedState(onSeek)
    val update by rememberUpdatedState(onPreview)
    val updateBounds by rememberUpdatedState(onFineBounds)
    val scrubbingChange by rememberUpdatedState(onScrubbingChange)
    val positionLookup by rememberUpdatedState(positionProvider)
    val currentBookmarks by rememberUpdatedState(bookmarkPositions)
    val haptics = rememberWhispHaptics()
    val currentHaptics by rememberUpdatedState(haptics)
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    val trackBg = MaterialTheme.colorScheme.surfaceContainerHighest

    val isDragging = preview != null
    LaunchedEffect(isDragging, fine) {
        if (isDragging && !fine) {
            delay(450L)
            showFineHint = true
        } else {
            showFineHint = false
        }
    }

    val motionSpec =
        if (reduced) snap<Float>()
        else
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium,
            )
    val trackStrokeDpState =
        animateFloatAsState(if (isDragging) 6f else 3.8f, motionSpec, label = "seek-stroke")
    val thumbRadiusDpState =
        animateFloatAsState(if (isDragging) 8.5f else 5.5f, motionSpec, label = "seek-thumb")
    val haloRadiusDpState =
        animateFloatAsState(if (isDragging) 17f else 0f, motionSpec, label = "seek-halo")
    val fineTicksAlphaState =
        animateFloatAsState(
            if (fine) 1f else 0f,
            tween(if (reduced) 0 else 180),
            label = "seek-fine-ticks",
        )
    var lastFineRange by remember(duration) { mutableStateOf<LongRange?>(null) }

    val squiggleActive = playing && !isDragging && !fine && !reduced && enabled && duration > 0L
    val squiggleAmpDpState =
        animateFloatAsState(
            targetValue = if (squiggleActive) 2.2f else 0f,
            animationSpec = tween(if (reduced) 0 else 280),
            label = "seek-squiggle-amp",
        )
    val lifecycleOwner = LocalLifecycleOwner.current
    var wavePhase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(squiggleActive, lowPowerMotion, lifecycleOwner) {
        if (!squiggleActive) return@LaunchedEffect
        // Cap wave updates to ~30 fps (~16 fps in dim mode) to avoid forcing 120 Hz refresh.
        val stepDelayMs = if (lowPowerMotion) 60L else 33L
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var lastElapsedMs = SystemClock.elapsedRealtime()
            val twoPi = (2.0 * PI).toFloat()
            while (isActive) {
                delay(stepDelayMs)
                val nowMs = SystemClock.elapsedRealtime()
                val dtSec = ((nowMs - lastElapsedMs) * 1e-3f).coerceIn(0f, 0.1f)
                lastElapsedMs = nowMs
                wavePhase = (wavePhase + dtSec * 3.8f) % twoPi
            }
        }
    }
    val wavePath = remember { Path() }
    val cachedWaveStroke = remember {
        object {
            var widthPx = -1f
            var stroke = Stroke(width = 1f, cap = StrokeCap.Round, join = StrokeJoin.Round)

            fun get(w: Float): Stroke {
                if (w != widthPx) {
                    widthPx = w
                    stroke = Stroke(width = w, cap = StrokeCap.Round, join = StrokeJoin.Round)
                }
                return stroke
            }
        }
    }

    fun clear() {
        drag = null
        preview = null
        fine = false
        snappedBookmark = null
        showFineHint = false
        update(null)
        updateBounds?.invoke(null)
        scrubbingChange?.invoke(false)
    }

    Box(Modifier.fillMaxWidth().height(48.dp).onSizeChanged { barWidthPx = it.width }) {
        val currentPreview = preview
        if (currentPreview != null) {
            val start = if (fine) drag?.rangeStart ?: 0L else 0L
            val end = if (fine) drag?.rangeEnd ?: duration else duration
            val span = (end - start).coerceAtLeast(1L)
            val padPx = with(density) { 8.dp.toPx() }
            val usableWidth = (barWidthPx - padPx * 2f).coerceAtLeast(1f)
            val fraction = ((currentPreview - start).toFloat() / span).coerceIn(0f, 1f)
            val centerX = padPx + fraction * usableWidth
            // Float cleanly above the thumb in physical left-to-right coordinates regardless of
            // layout direction so RTL mirroring never reverses pill tracking.
            val aboveGapPx = with(density) { 26.dp.toPx() }.roundToInt()
            val popupPositionProvider =
                remember(centerX, aboveGapPx) {
                    object : PopupPositionProvider {
                        override fun calculatePosition(
                            anchorBounds: IntRect,
                            windowSize: IntSize,
                            layoutDirection: LayoutDirection,
                            popupContentSize: IntSize,
                        ): IntOffset {
                            val maxLeft =
                                (anchorBounds.width - popupContentSize.width).coerceAtLeast(0)
                            val pillLeft =
                                (centerX - popupContentSize.width / 2f)
                                    .roundToInt()
                                    .coerceIn(0, maxLeft)
                            return IntOffset(
                                x = anchorBounds.left + pillLeft,
                                y = anchorBounds.top - popupContentSize.height - aboveGapPx,
                            )
                        }
                    }
                }
            val caption = previewCaptionProvider?.invoke(currentPreview)?.takeIf { it.isNotBlank() }
            Popup(
                popupPositionProvider = popupPositionProvider,
                properties = PopupProperties(focusable = false, clippingEnabled = false),
            ) {
                Column(
                    Modifier.widthIn(max = 264.dp)
                        .whispGlassSurface(
                            shape = RoundedCornerShape(16.dp),
                            borderColor =
                                if (fine || snappedBookmark != null) ext.accent.copy(alpha = 0.62f)
                                else ext.glassBorder,
                        )
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (caption != null) {
                        Text(
                            caption,
                            color = ext.textPrimary,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            when {
                                snappedBookmark != null -> "★ ${clock(currentPreview)}"
                                fine -> "${clock(currentPreview)} · 精细"
                                else -> clock(currentPreview)
                            },
                            color = ext.accent,
                            style = MaterialTheme.typography.labelMedium.tnum,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                        )
                        if (showFineHint && !fine && snappedBookmark == null) {
                            Text(
                                "上下拉微调",
                                color = ext.textSecondary.copy(alpha = 0.85f),
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
        }
        DisposableEffect(Unit) { onDispose { clear() } }
        val semanticPositionMs by remember {
            derivedStateOf { (positionLookup().coerceAtLeast(0L) / 1000L) * 1000L }
        }
        Canvas(
            Modifier.fillMaxSize()
                .testTag("seek-bar")
                .focusable(enabled = enabled)
                .onPreviewKeyEvent { keyEvent ->
                    if (!enabled || duration <= 0L || keyEvent.type != KeyEventType.KeyDown) {
                        return@onPreviewKeyEvent false
                    }
                    val step = (duration / 40L).coerceIn(5_000L, 15_000L)
                    when (keyEvent.key) {
                        Key.DirectionLeft -> {
                            seek((positionLookup() - step).coerceIn(0L, duration))
                            true
                        }
                        Key.DirectionRight -> {
                            seek((positionLookup() + step).coerceIn(0L, duration))
                            true
                        }
                        else -> false
                    }
                }
                .semantics {
                    contentDescription = "播放进度"
                    stateDescription = "${clock(semanticPositionMs)} / ${clock(duration)}"
                    progressBarRangeInfo =
                        ProgressBarRangeInfo(
                            semanticPositionMs.toFloat(),
                            0f..duration.coerceAtLeast(1).toFloat(),
                        )
                    if (!enabled) disabled()
                    setProgress { value ->
                        if (enabled) {
                            seek(value.toLong().coerceIn(0, duration))
                            true
                        } else false
                    }
                }
                .pointerInput(duration, enabled) {
                    if (!enabled) return@pointerInput
                    val pad = 8.dp.toPx()
                    val fineThreshold = 36.dp.toPx()
                    val thumbGrabTolerance = 26.dp.toPx()
                    val adaptiveFineWindow = if (duration in 1L..300_000L) 30_000L else 60_000L
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                        val downX = (down.position.x - pad).coerceIn(0f, usable)
                        val currentPos = positionLookup().coerceIn(0L, duration)
                        val thumbX =
                            if (duration > 0L) (currentPos.toFloat() / duration) * usable else 0f
                        val grabNearThumb = abs(downX - thumbX) <= thumbGrabTolerance
                        val session =
                            PrecisionScrubber(
                                durationMs = duration,
                                widthPx = usable,
                                startX = downX,
                                startY = down.position.y,
                                fineThresholdPx = fineThreshold,
                                fineWindowMs = adaptiveFineWindow,
                                initialPositionMs = if (grabNearThumb) currentPos else null,
                            )
                        drag = session
                        preview = session.positionMs
                        fine = false
                        snappedBookmark = null
                        currentHaptics.tick()
                        scrubbingChange?.invoke(true)
                        update(preview)
                        updateBounds?.invoke(null)
                        down.consume()

                        var committed = true
                        var lastSnapped: Long? = null
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change =
                                    event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                if (!change.pressed) {
                                    if (change.isConsumed) committed = false
                                    change.consume()
                                    break
                                }
                                change.consume()
                                val wasFine = session.fine
                                val rawNext =
                                    session.move(
                                        change.position.x - pad,
                                        change.position.y,
                                        snappedPositionMs = snappedBookmark,
                                    )
                                val visibleStart = if (session.fine) session.rangeStart else 0L
                                val visibleEnd = if (session.fine) session.rangeEnd else duration
                                val visibleSpan = (visibleEnd - visibleStart).coerceAtLeast(1L)
                                val snapThresholdMs =
                                    (visibleSpan * 0.015f).toLong().coerceIn(600L, 3_500L)
                                val magneticTarget =
                                    findMagneticBookmarkTarget(
                                        bookmarks = currentBookmarks,
                                        rawNext = rawNext,
                                        visibleStart = visibleStart,
                                        visibleEnd = visibleEnd,
                                        snapThresholdMs = snapThresholdMs,
                                    )
                                if (magneticTarget != null && magneticTarget != lastSnapped) {
                                    currentHaptics.tick()
                                }
                                lastSnapped = magneticTarget
                                snappedBookmark = magneticTarget
                                val effectiveNext = magneticTarget ?: rawNext
                                preview = effectiveNext
                                fine = session.fine
                                if (fine) lastFineRange = session.rangeStart..session.rangeEnd
                                if (fine != wasFine) {
                                    currentHaptics.tick()
                                    updateBounds?.invoke(
                                        if (fine) session.rangeStart..session.rangeEnd else null,
                                    )
                                }
                                update(effectiveNext)
                            }
                            val finalPos = preview
                            clear()
                            if (committed && finalPos != null) seek(finalPos)
                        } finally {
                            if (preview != null || drag != null) clear()
                        }
                    }
                },
        ) {
            val pad = 8.dp.toPx()
            val usableWidth = (size.width - pad * 2f).coerceAtLeast(1f)
            val start = if (fine) drag?.rangeStart ?: 0L else 0L
            val end = if (fine) drag?.rangeEnd ?: duration else duration
            val span = (end - start).coerceAtLeast(1L)
            fun x(time: Long) =
                pad + ((time - start).toFloat() / span).coerceIn(0f, 1f) * usableWidth
            val y = size.height * 0.54f
            val trackStroke = trackStrokeDpState.value.dp.toPx()
            val tint = if (enabled) ext.accent else ext.textSecondary.copy(alpha = .35f)

            drawLine(
                trackBg,
                Offset(pad, y),
                Offset(size.width - pad, y),
                trackStroke,
                StrokeCap.Round,
            )

            // Use the captured fine window during fade-out so releasing on long tracks stays O(1).
            val fineAlpha = fineTicksAlphaState.value
            val tickRange = if (fine) drag?.let { it.rangeStart..it.rangeEnd } else lastFineRange
            if (fineAlpha > 0.01f && tickRange != null) {
                val tickStart = tickRange.first
                val tickEnd = tickRange.last
                val tickSpan = tickEnd - tickStart
                if (tickSpan in 1L..180_000L) {
                    val firstTick = ((tickStart / 5_000L) + 1) * 5_000L
                    var tick = firstTick
                    while (tick < tickEnd) {
                        val tx =
                            pad +
                                ((tick - tickStart).toFloat() / tickSpan).coerceIn(0f, 1f) *
                                    usableWidth
                        val major = tick % 15_000L == 0L
                        val halfH =
                            (if (major) 6.5.dp else 3.5.dp).toPx() * (0.6f + 0.4f * fineAlpha)
                        drawLine(
                            ext.textSecondary.copy(
                                alpha = (if (major) 0.50f else 0.28f) * fineAlpha,
                            ),
                            Offset(tx, y - halfH),
                            Offset(tx, y + halfH),
                            1.1.dp.toPx(),
                            StrokeCap.Round,
                        )
                        tick += 5_000L
                    }
                }
            }

            val buffered = bufferedProvider()
            if (!fine && buffered > 0L && duration > 0L) {
                drawLine(
                    ext.textSecondary.copy(alpha = 0.26f),
                    Offset(pad, y),
                    Offset(x(buffered.coerceAtMost(duration)), y),
                    trackStroke,
                    StrokeCap.Round,
                )
            }

            if (bookmarkPositions.isNotEmpty() && duration > 0L) {
                val markerHalfH = 5.dp.toPx()
                val markerStroke = 1.8.dp.toPx()
                bookmarkPositions.forEach { pos ->
                    if (pos in start..end) {
                        val bx = x(pos)
                        val isSnapped = snappedBookmark == pos
                        drawLine(
                            if (isSnapped) ext.accent else ext.textPrimary.copy(alpha = 0.72f),
                            Offset(bx, y - if (isSnapped) markerHalfH * 1.4f else markerHalfH),
                            Offset(bx, y + if (isSnapped) markerHalfH * 1.4f else markerHalfH),
                            if (isSnapped) 2.4.dp.toPx() else markerStroke,
                            StrokeCap.Round,
                        )
                    }
                }
            }

            if (loopStart >= 0) {
                if (loopEnd > loopStart && loopEnd >= start && loopStart <= end) {
                    drawLine(
                        ext.accent.copy(alpha = .32f),
                        Offset(x(loopStart), y),
                        Offset(x(loopEnd), y),
                        10.dp.toPx(),
                        StrokeCap.Round,
                    )
                }
                val markerStroke = 2.dp.toPx()
                val markerHalfHeight = 8.dp.toPx()
                if (loopStart in start..end) {
                    drawLine(
                        ext.accent,
                        Offset(x(loopStart), y - markerHalfHeight),
                        Offset(x(loopStart), y + markerHalfHeight),
                        markerStroke,
                        StrokeCap.Round,
                    )
                }
                if (loopEnd != loopStart && loopEnd in start..end) {
                    drawLine(
                        ext.accent,
                        Offset(x(loopEnd), y - markerHalfHeight),
                        Offset(x(loopEnd), y + markerHalfHeight),
                        markerStroke,
                        StrokeCap.Round,
                    )
                }
            }

            val value = preview ?: positionProvider()
            val thumbX = x(value)
            val ampPx = squiggleAmpDpState.value.dp.toPx()
            val activeLen = (thumbX - pad).coerceAtLeast(0f)
            if (ampPx > 0.15f && activeLen > 12.dp.toPx()) {
                val wavelengthPx = 22.dp.toPx()
                val stepPx = 4.dp.toPx()
                val taperPx = 14.dp.toPx()
                val k = (2.0 * PI).toFloat() / wavelengthPx
                val phase = wavePhase
                wavePath.reset()
                wavePath.moveTo(pad, y)
                var prevX = pad
                var prevY = y
                var dx = stepPx
                while (dx < activeLen) {
                    val edgeTaper = minOf(dx / taperPx, (activeLen - dx) / taperPx).coerceIn(0f, 1f)
                    val curX = pad + dx
                    val curY = y + sin(dx * k - phase) * ampPx * edgeTaper
                    val midX = (prevX + curX) * 0.5f
                    val midY = (prevY + curY) * 0.5f
                    wavePath.quadraticTo(prevX, prevY, midX, midY)
                    prevX = curX
                    prevY = curY
                    dx += stepPx
                }
                wavePath.quadraticTo(prevX, prevY, thumbX, y)
                drawPath(
                    path = wavePath,
                    color = tint,
                    style = cachedWaveStroke.get(trackStroke),
                )
            } else {
                drawLine(tint, Offset(pad, y), Offset(thumbX, y), trackStroke, StrokeCap.Round)
            }

            val haloRadius = haloRadiusDpState.value
            if (haloRadius > 0.5f) {
                drawCircle(ext.accent.copy(alpha = 0.22f), haloRadius.dp.toPx(), Offset(thumbX, y))
            }
            drawCircle(tint, thumbRadiusDpState.value.dp.toPx(), Offset(thumbX, y))
        }
    }
}

internal fun findMagneticBookmarkTarget(
    bookmarks: List<Long>,
    rawNext: Long,
    visibleStart: Long,
    visibleEnd: Long,
    snapThresholdMs: Long,
): Long? =
    bookmarks
        .asSequence()
        .filter { it in visibleStart..visibleEnd }
        .minByOrNull { abs(it - rawNext) }
        ?.takeIf { abs(it - rawNext) <= snapThresholdMs }
