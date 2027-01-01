// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.whisp.data.WhispImage
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun WhispImageLightbox(
    image: WhispImage,
    title: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val reduced = LocalReducedMotion.current
    val haptics = rememberWhispHaptics()
    // Direct float states avoid per-frame coroutine launches at 120Hz touch sampling; Animatables
    // are used only during smooth spring settling and double-tap zoom transitions.
    var liveScale by remember { mutableFloatStateOf(1f) }
    var liveOffsetX by remember { mutableFloatStateOf(0f) }
    var liveOffsetY by remember { mutableFloatStateOf(0f) }
    var liveDismissY by remember { mutableFloatStateOf(0f) }
    var animatingZoom by remember { mutableStateOf(false) }
    var settlingDismiss by remember { mutableStateOf(false) }
    var zoomJob by remember { mutableStateOf<Job?>(null) }
    var dismissJob by remember { mutableStateOf<Job?>(null) }
    val scaleAnim = remember { Animatable(1f) }
    val offsetXAnim = remember { Animatable(0f) }
    val offsetYAnim = remember { Animatable(0f) }
    val dismissYAnim = remember { Animatable(0f) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var showChrome by remember { mutableStateOf(true) }

    fun currentScale() = if (animatingZoom) scaleAnim.value else liveScale

    fun currentOffsetX() = if (animatingZoom) offsetXAnim.value else liveOffsetX

    fun currentOffsetY() = if (animatingZoom) offsetYAnim.value else liveOffsetY

    fun currentDismissY() = if (settlingDismiss) dismissYAnim.value else liveDismissY

    fun clampOffset(rawX: Float, rawY: Float, currentScale: Float): Offset {
        if (currentScale <= 1.02f || containerSize.width == 0 || containerSize.height == 0) {
            return Offset.Zero
        }
        val maxX = ((containerSize.width * (currentScale - 1f)) / 2f).coerceAtLeast(0f)
        val maxY = ((containerSize.height * (currentScale - 1f)) / 2f).coerceAtLeast(0f)
        return Offset(rawX.coerceIn(-maxX, maxX), rawY.coerceIn(-maxY, maxY))
    }

    val showChromeVisible by remember {
        derivedStateOf {
            val h = containerSize.height.coerceAtLeast(1) * 0.32f
            val progress = (abs(currentDismissY()) / h).coerceIn(0f, 1f)
            showChrome && progress < 0.12f
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier.fillMaxSize()
                .onSizeChanged { nextSize ->
                    containerSize = nextSize
                    val s = currentScale()
                    val clamped = clampOffset(liveOffsetX, liveOffsetY, s)
                    liveOffsetX = clamped.x
                    liveOffsetY = clamped.y
                    if (animatingZoom) {
                        zoomJob?.cancel()
                        animatingZoom = false
                        liveScale = s
                    }
                }
                .drawBehind {
                    val h = (size.height.coerceAtLeast(1f) * 0.32f)
                    val progress = (abs(currentDismissY()) / h).coerceIn(0f, 1f)
                    val bgAlpha = (0.96f * (1f - progress * 0.65f)).coerceIn(0.2f, 0.96f)
                    drawRect(ScrimDark.copy(alpha = bgAlpha))
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { showChrome = !showChrome },
                        onDoubleTap = { tap ->
                            zoomJob?.cancel()
                            var launched: Job? = null
                            launched = scope.launch {
                                val startScale = currentScale()
                                val startX = currentOffsetX()
                                val startY = currentOffsetY()
                                scaleAnim.snapTo(startScale)
                                offsetXAnim.snapTo(startX)
                                offsetYAnim.snapTo(startY)
                                animatingZoom = true
                                val spec: AnimationSpec<Float> =
                                    if (reduced) snap()
                                    else
                                        spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMedium,
                                        )
                                val targetScale: Float
                                val desired: Offset
                                if (startScale > 1.2f) {
                                    targetScale = 1f
                                    desired = Offset.Zero
                                } else {
                                    targetScale = 2.4f
                                    val cx = containerSize.width / 2f
                                    val cy = containerSize.height / 2f
                                    desired =
                                        clampOffset(
                                            (cx - tap.x) * (targetScale - 1f),
                                            (cy - tap.y) * (targetScale - 1f),
                                            targetScale,
                                        )
                                }
                                val j1 = launch { scaleAnim.animateTo(targetScale, spec) }
                                val j2 = launch { offsetXAnim.animateTo(desired.x, spec) }
                                val j3 = launch { offsetYAnim.animateTo(desired.y, spec) }
                                j1.join()
                                j2.join()
                                j3.join()
                                if (zoomJob === launched) {
                                    liveScale = scaleAnim.value
                                    liveOffsetX = offsetXAnim.value
                                    liveOffsetY = offsetYAnim.value
                                    animatingZoom = false
                                    zoomJob = null
                                }
                            }
                            zoomJob = launched
                        },
                    )
                }
                .pointerInput(onDismiss) {
                    val thresholdPx = 110.dp.toPx()
                    val slopPx = viewConfiguration.touchSlop
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        zoomJob?.cancel()
                        zoomJob = null
                        if (animatingZoom) {
                            liveScale = scaleAnim.value
                            liveOffsetX = offsetXAnim.value
                            liveOffsetY = offsetYAnim.value
                            animatingZoom = false
                        }
                        dismissJob?.cancel()
                        dismissJob = null
                        if (settlingDismiss) {
                            liveDismissY = dismissYAnim.value
                            settlingDismiss = false
                        }
                        val velocityTracker = VelocityTracker()
                        var seededVelocity = false
                        var crossedThreshold = false
                        var dismissing = false
                        var zoomingOrPanning = false
                        var totalDx = 0f
                        var totalDy = 0f
                        fun settleDismissToOrigin() {
                            val start = liveDismissY
                            dismissJob?.cancel()
                            var launched: Job? = null
                            launched = scope.launch {
                                dismissYAnim.snapTo(start)
                                settlingDismiss = true
                                liveDismissY = 0f
                                dismissYAnim.animateTo(
                                    0f,
                                    if (reduced) snap()
                                    else
                                        spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMedium,
                                        ),
                                )
                                if (dismissJob === launched) {
                                    settlingDismiss = false
                                    dismissJob = null
                                }
                            }
                            dismissJob = launched
                        }
                        var gestureCompleted = false
                        try {
                            do {
                                val event = awaitPointerEvent()
                                val pressedCount = event.changes.count { it.pressed }
                                if (pressedCount == 0) {
                                    if (zoomingOrPanning || dismissing) {
                                        event.changes.forEach { it.consume() }
                                    }
                                    break
                                }
                                val zoomChange = if (pressedCount > 1) event.calculateZoom() else 1f
                                val panChange = event.calculatePan()
                                totalDx += panChange.x
                                totalDy += panChange.y
                                if (
                                    zoomingOrPanning ||
                                        pressedCount > 1 ||
                                        abs(zoomChange - 1f) > 0.01f ||
                                        (liveScale > 1.02f && hypot(totalDx, totalDy) > slopPx)
                                ) {
                                    zoomingOrPanning = true
                                    dismissing = false
                                    seededVelocity = false
                                    val nextScale = (liveScale * zoomChange).coerceIn(1f, 4f)
                                    val clamped =
                                        clampOffset(
                                            liveOffsetX + panChange.x,
                                            liveOffsetY + panChange.y,
                                            nextScale,
                                        )
                                    liveScale = nextScale
                                    liveOffsetX = clamped.x
                                    liveOffsetY = clamped.y
                                    liveDismissY = 0f
                                    event.changes.forEach {
                                        if (it.positionChanged()) it.consume()
                                    }
                                } else if (
                                    liveScale <= 1.02f &&
                                        (dismissing ||
                                            (abs(totalDy) > slopPx && abs(totalDy) > abs(totalDx)))
                                ) {
                                    dismissing = true
                                    val nextY = liveDismissY + panChange.y
                                    event.changes.firstOrNull()?.let {
                                        if (!seededVelocity) {
                                            velocityTracker.addPosition(
                                                it.previousUptimeMillis,
                                                it.previousPosition,
                                            )
                                            seededVelocity = true
                                        }
                                        velocityTracker.addPosition(it.uptimeMillis, it.position)
                                        if (it.positionChanged()) it.consume()
                                    }
                                    liveDismissY = nextY
                                    val nowCrossed = abs(nextY) >= thresholdPx
                                    if (nowCrossed && !crossedThreshold) {
                                        crossedThreshold = true
                                        haptics.tick()
                                    } else if (!nowCrossed) {
                                        crossedThreshold = false
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                            gestureCompleted = true
                        } finally {
                            if (!gestureCompleted && abs(liveDismissY) > 0.5f) {
                                settleDismissToOrigin()
                            }
                        }
                        if (dismissing) {
                            val velocityY = velocityTracker.calculateVelocity().y
                            if (abs(liveDismissY) >= thresholdPx || abs(velocityY) > 1200f) {
                                liveDismissY = 0f
                                onDismiss()
                            } else {
                                settleDismissToOrigin()
                            }
                        } else if (abs(liveDismissY) > 0.5f && liveScale <= 1.02f) {
                            settleDismissToOrigin()
                        }
                    }
                },
        ) {
            Artwork(
                image = image,
                description = title,
                scale = ContentScale.Fit,
                backgroundColor = Color.Transparent,
                modifier =
                    Modifier.fillMaxSize().graphicsLayer {
                        val dy = currentDismissY()
                        val h = size.height.coerceAtLeast(1f) * 0.32f
                        val progress = (abs(dy) / h).coerceIn(0f, 1f)
                        val dismissScale = (1f - progress * 0.14f).coerceIn(0.84f, 1f)
                        val s = currentScale()
                        val effectiveScale = s * dismissScale
                        val maxX =
                            if (s > 1.02f) ((size.width * (s - 1f)) / 2f).coerceAtLeast(0f) else 0f
                        val maxY =
                            if (s > 1.02f) ((size.height * (s - 1f)) / 2f).coerceAtLeast(0f) else 0f
                        scaleX = effectiveScale
                        scaleY = effectiveScale
                        translationX = currentOffsetX().coerceIn(-maxX, maxX)
                        translationY = currentOffsetY().coerceIn(-maxY, maxY) + dy
                    },
            )
            WhispFadeVisibility(visible = showChromeVisible, enterMs = 150, exitMs = 120) {
                Row(
                    Modifier.fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(ScrimDark.copy(alpha = 0.80f), Color.Transparent),
                            ),
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        color = Cream,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 12.dp),
                    )
                    IconAction(WhispIcons.Outlined.Close, "关闭预览", Cream, action = onDismiss)
                }
            }
        }
    }
}
