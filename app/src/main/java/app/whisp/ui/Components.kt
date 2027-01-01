// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.whisp.R
import app.whisp.data.TextEncoding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Tactile press-scale modifier implemented via [ModifierNodeElement]. */
internal fun Modifier.whispPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.975f,
): Modifier = this then WhispPressScaleElement(interactionSource, pressedScale)

private data class WhispPressScaleElement(
    val interactionSource: InteractionSource,
    val pressedScale: Float,
) : ModifierNodeElement<WhispPressScaleNode>() {
    override fun create(): WhispPressScaleNode =
        WhispPressScaleNode(interactionSource, pressedScale)

    override fun update(node: WhispPressScaleNode) {
        node.update(interactionSource, pressedScale)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "whispPressScale"
        properties["pressedScale"] = pressedScale
    }
}

private class WhispPressScaleNode(
    private var interactionSource: InteractionSource,
    private var pressedScale: Float,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {
    private var scale = Animatable(1f)
    private var observeJob: Job? = null
    private var animateJob: Job? = null

    override fun onAttach() {
        restartObservation()
    }

    override fun onDetach() {
        observeJob?.cancel()
        observeJob = null
        animateJob?.cancel()
        animateJob = null
        scale = Animatable(1f)
    }

    override fun onReset() {
        observeJob?.cancel()
        observeJob = null
        animateJob?.cancel()
        animateJob = null
        scale = Animatable(1f)
    }

    fun update(nextSource: InteractionSource, nextScale: Float) {
        pressedScale = nextScale
        if (interactionSource !== nextSource) {
            interactionSource = nextSource
            animateJob?.cancel()
            animateJob = null
            if (isAttached) {
                animateJob =
                    coroutineScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        scale.snapTo(1f)
                    }
                restartObservation()
            } else {
                scale = Animatable(1f)
            }
        }
    }

    private fun restartObservation() {
        observeJob?.cancel()
        observeJob = coroutineScope.launch {
            val activePresses = mutableListOf<PressInteraction.Press>()
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> activePresses += interaction
                    is PressInteraction.Release -> activePresses -= interaction.press
                    is PressInteraction.Cancel -> activePresses -= interaction.press
                }
                val reduced = currentValueOf(LocalReducedMotion)
                val target = if (activePresses.isNotEmpty() && !reduced) pressedScale else 1f
                animateJob?.cancel()
                animateJob = coroutineScope.launch {
                    if (reduced) scale.snapTo(1f)
                    else
                        scale.animateTo(
                            target,
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessHigh,
                            ),
                        )
                }
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val s = scale.value
                if (s != 1f) {
                    scaleX = s
                    scaleY = s
                }
            }
        }
    }
}

/** Shared shimmer phase state so skeleton grids/lists run a single InfiniteTransition. */
@Composable
internal fun rememberShimmerPhase(): State<Float> {
    val reduced = LocalReducedMotion.current
    if (reduced) return remember { mutableFloatStateOf(Float.NaN) }
    val transition = rememberInfiniteTransition(label = "whisp-shimmer")
    return transition.animateFloat(
        initialValue = -0.6f,
        targetValue = 1.6f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = 1350, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart,
            ),
        label = "whisp-shimmer-x",
    )
}

/** Draw-phase shimmer modifier reading [phaseState] directly in [drawBehind]. */
@Composable
internal fun Modifier.whispShimmer(phaseState: State<Float>): Modifier {
    val base = MaterialTheme.colorScheme.surfaceContainerHighest
    val highlight = whispColors.textPrimary.copy(alpha = if (whispColors.isDark) 0.12f else 0.35f)
    val baseColor = remember(base) { base.copy(alpha = 0.38f) }
    val reducedColor = remember(base) { base.copy(alpha = 0.42f) }
    val gradientColors = remember(baseColor, highlight) { listOf(baseColor, highlight, baseColor) }
    return this.drawBehind {
        val p = phaseState.value
        if (p.isNaN()) {
            drawRect(reducedColor)
        } else {
            val w = size.width.coerceAtLeast(1f)
            val h = size.height.coerceAtLeast(1f)
            drawRect(
                Brush.linearGradient(
                    colors = gradientColors,
                    start = Offset(p * (w + 280f) - 280f, p * h * 0.4f - 80f),
                    end = Offset(p * (w + 280f) + 180f, p * h * 0.4f + 120f),
                ),
            )
        }
    }
}

/** Diagonal shimmer sweep brush for standalone skeleton loading placeholders. */
@Composable
internal fun rememberShimmerBrush(): Brush {
    val reduced = LocalReducedMotion.current
    val base = MaterialTheme.colorScheme.surfaceContainerHighest
    if (reduced) {
        return remember(base) {
            Brush.linearGradient(listOf(base.copy(alpha = 0.42f), base.copy(alpha = 0.42f)))
        }
    }
    val highlight = whispColors.textPrimary.copy(alpha = if (whispColors.isDark) 0.12f else 0.35f)
    val phase by rememberShimmerPhase()
    return Brush.linearGradient(
        colors = listOf(base.copy(alpha = 0.38f), highlight, base.copy(alpha = 0.38f)),
        start = Offset(phase * 700f - 280f, phase * 220f - 120f),
        end = Offset(phase * 700f + 220f, phase * 220f + 160f),
    )
}

@Composable
internal fun WhispSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onClear: (() -> Unit)? = null,
    onSubmit: (() -> Unit)? = null,
    clearLabel: String = "清空搜索",
    submitLabel: String = "搜索",
) {
    val colors = whispColors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        shape = RoundedCornerShape(22.dp),
        textStyle =
            MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary, fontSize = 15.sp),
        placeholder = {
            Text(placeholder, color = colors.textSecondary.copy(alpha = 0.8f), fontSize = 15.sp)
        },
        leadingIcon = {
            Icon(
                WhispIcons.Outlined.Search,
                null,
                tint = colors.textSecondary,
                modifier = Modifier.size(20.dp),
            )
        },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (value.isNotEmpty()) {
                    IconAction(WhispIcons.Outlined.Close, clearLabel, colors.textSecondary) {
                        if (onClear != null) onClear() else onValueChange("")
                    }
                }
                if (onSubmit != null) {
                    IconAction(
                        WhispIcons.Outlined.Search,
                        submitLabel,
                        colors.accent,
                        action = onSubmit,
                    )
                }
            }
        },
        colors =
            OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                focusedBorderColor = colors.accent.copy(alpha = 0.72f),
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                cursorColor = colors.accent,
            ),
        keyboardOptions =
            if (onSubmit != null) KeyboardOptions(imeAction = ImeAction.Search)
            else KeyboardOptions.Default,
        keyboardActions =
            if (onSubmit != null) KeyboardActions(onSearch = { onSubmit() })
            else KeyboardActions.Default,
    )
}

@Composable
@UiComposable
internal fun <T> WhispTabBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable @UiComposable () -> Unit)? = null,
) {
    val reduced = LocalReducedMotion.current
    val colors = whispColors
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (value, label) ->
                val isSelected = selected == value
                val bg by
                    animateColorAsState(
                        if (isSelected) colors.accent.copy(alpha = 0.16f) else Color.Transparent,
                        tween(if (reduced) 0 else 160),
                        label = "tab-bg",
                    )
                val fg by
                    animateColorAsState(
                        if (isSelected) colors.accent else colors.textSecondary,
                        tween(if (reduced) 0 else 160),
                        label = "tab-fg",
                    )
                val border by
                    animateColorAsState(
                        if (isSelected) colors.accent.copy(alpha = 0.32f) else Color.Transparent,
                        tween(if (reduced) 0 else 160),
                        label = "tab-border",
                    )
                Box(
                    Modifier.heightIn(min = 40.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(bg)
                        .border(0.75.dp, border, RoundedCornerShape(999.dp))
                        .selectable(
                            selected = isSelected,
                            role = androidx.compose.ui.semantics.Role.Tab,
                            onClick = { onSelect(value) },
                        )
                        .padding(horizontal = 15.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        color = fg,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
        trailing?.invoke()
    }
}

@Composable
internal fun WhispEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = whispColors
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                null,
                tint = colors.accent.copy(alpha = 0.85f),
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = colors.textPrimary,
            textAlign = TextAlign.Center,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Spacer(Modifier.height(20.dp))
            action()
        }
    }
}

@Composable
internal fun rememberBreathingAlpha(
    minAlpha: Float = 0.28f,
    maxAlpha: Float = 0.54f,
): State<Float> {
    val reduced = LocalReducedMotion.current
    if (reduced) {
        return remember(minAlpha, maxAlpha) { mutableFloatStateOf((minAlpha + maxAlpha) * 0.5f) }
    }
    val transition = rememberInfiniteTransition(label = "whisp-breathe")
    return transition.animateFloat(
        initialValue = minAlpha,
        targetValue = maxAlpha,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = 1400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "whisp-breathe-alpha",
    )
}

@Composable
internal fun AnimatedPlayingBars(
    color: Color,
    modifier: Modifier = Modifier,
    active: Boolean = true,
) {
    val reduced = LocalReducedMotion.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val animate = active && !reduced
    var phase by remember { mutableFloatStateOf(0f) }
    // Cap tiny 11–16dp equalizer badge to ~22 FPS so Library/Detail/Queue lists never lock 120Hz
    // LTPO panels while audio plays in the background.
    LaunchedEffect(animate, lifecycleOwner) {
        if (!animate) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var lastMs = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(45L)
                val nowMs = SystemClock.elapsedRealtime()
                val dtMs = (nowMs - lastMs).coerceIn(0L, 120L)
                lastMs = nowMs
                phase = (phase + dtMs / 1200f) % 1f
            }
        }
    }
    Canvas(modifier.size(16.dp)) {
        val barWidth = size.width * 0.20f
        val gap = (size.width - barWidth * 3f) / 2f
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
        val heights =
            if (animate) {
                val p = phase
                val twoPi = (Math.PI * 2.0)
                floatArrayOf(
                    (0.38f + 0.50f * ((kotlin.math.sin(p * twoPi) + 1.0) * 0.5).toFloat()),
                    (0.45f + 0.52f * ((kotlin.math.sin(p * twoPi + 2.1) + 1.0) * 0.5).toFloat()),
                    (0.32f + 0.54f * ((kotlin.math.sin(p * twoPi + 4.2) + 1.0) * 0.5).toFloat()),
                )
            } else if (active) {
                floatArrayOf(0.46f, 0.86f, 0.62f)
            } else {
                floatArrayOf(0.30f, 0.42f, 0.30f)
            }
        heights.forEachIndexed { idx, frac ->
            val h = size.height * frac.coerceIn(0.24f, 0.96f)
            val left = idx * (barWidth + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(left, size.height - h),
                size = Size(barWidth, h),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
internal fun IconAction(
    icon: ImageVector,
    label: String,
    tint: Color = Color.Unspecified,
    enabled: Boolean = true,
    feedback: Boolean = false,
    haptic: HapticKind = if (feedback) HapticKind.Confirm else HapticKind.None,
    stateDescription: String? = null,
    action: () -> Unit,
) {
    val haptics = rememberWhispHaptics()
    val backdrop = LocalCoverControls.current
    val reduced = LocalReducedMotion.current
    val colors = whispColors
    val resolvedTint =
        if (tint != Color.Unspecified) tint else if (backdrop) Cream else colors.textPrimary
    val scope = rememberCoroutineScope()
    val popScale = remember { Animatable(1f) }
    IconButton(
        onClick = {
            when (haptic) {
                HapticKind.Confirm -> haptics.confirm()
                HapticKind.Tick -> haptics.tick()
                HapticKind.None -> Unit
            }
            if (feedback && !reduced) {
                scope.launch {
                    popScale.snapTo(1.24f)
                    popScale.animateTo(
                        1f,
                        spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                    )
                }
            }
            action()
        },
        enabled = enabled,
        modifier =
            (if (backdrop)
                    Modifier.padding(2.dp)
                        .clip(CircleShape)
                        .background(ScrimDark.copy(alpha = .50f))
                        .border(0.6.dp, Cream.copy(alpha = 0.16f), CircleShape)
                else Modifier)
                .then(
                    if (stateDescription != null)
                        Modifier.semantics { this.stateDescription = stateDescription }
                    else Modifier,
                ),
    ) {
        Icon(
            icon,
            label,
            tint = if (enabled) resolvedTint else resolvedTint.copy(alpha = .35f),
            modifier =
                if (feedback && !reduced)
                    Modifier.graphicsLayer {
                        val s = popScale.value
                        scaleX = s
                        scaleY = s
                    }
                else Modifier,
        )
    }
}

@Composable
internal fun SyncedSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onPreview: ((Float) -> Unit)? = null,
    debounceCommitMs: Long = 180L,
    onValueChange: (Float) -> Unit,
) {
    val coerced = value.coerceIn(range.start, range.endInclusive)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnPreview by rememberUpdatedState(onPreview)
    val latestCoerced by rememberUpdatedState(coerced)
    key(range.start, range.endInclusive, steps) {
        val sliderState = rememberSliderState(value = coerced, trackRange = range, steps = steps)
        var dragging by remember { mutableStateOf(false) }
        var pendingCommit by remember { mutableStateOf<Float?>(null) }
        var lastCommitted by remember { mutableFloatStateOf(coerced) }
        var lastExternalValue by remember { mutableFloatStateOf(coerced) }
        var awaitingExternalEcho by remember { mutableStateOf(false) }
        LaunchedEffect(coerced, dragging) {
            val externalChanged = coerced != lastExternalValue
            lastExternalValue = coerced
            if (!dragging) {
                if (externalChanged || !awaitingExternalEcho) {
                    awaitingExternalEcho = false
                    sliderState.value = coerced
                    lastCommitted = coerced
                    latestOnPreview?.invoke(coerced)
                }
            }
        }
        LaunchedEffect(awaitingExternalEcho, dragging) {
            if (awaitingExternalEcho && !dragging) {
                kotlinx.coroutines.delay(500L)
                awaitingExternalEcho = false
                sliderState.value = latestCoerced
                lastCommitted = latestCoerced
                latestOnPreview?.invoke(latestCoerced)
            }
        }
        LaunchedEffect(pendingCommit, debounceCommitMs) {
            val target = pendingCommit ?: return@LaunchedEffect
            if (debounceCommitMs > 0L) kotlinx.coroutines.delay(debounceCommitMs)
            if (pendingCommit == target) {
                pendingCommit = null
                if (target != lastCommitted) {
                    lastCommitted = target
                    latestOnValueChange(target)
                }
            }
        }
        Slider(
            state = sliderState,
            onValueChange = { next ->
                sliderState.value = next
                dragging = true
                awaitingExternalEcho = false
                onPreview?.invoke(next)
                if (debounceCommitMs <= 0L) {
                    if (next != lastCommitted) {
                        lastCommitted = next
                        latestOnValueChange(next)
                    }
                } else {
                    pendingCommit = next
                }
            },
            onValueChangeFinished = {
                dragging = false
                val finalVal = pendingCommit ?: sliderState.value
                pendingCommit = null
                if (finalVal != lastCommitted) {
                    lastCommitted = finalVal
                    latestOnValueChange(finalVal)
                }
                awaitingExternalEcho = finalVal != latestCoerced
            },
        )
    }
}

@Composable
internal fun EncodingChips(
    selected: String,
    onSelect: (String) -> Unit,
    horizontalPadding: Dp = 0.dp,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(TextEncoding.supported, key = { it }) { candidate ->
            FilterChip(
                selected = selected == candidate,
                onClick = { onSelect(candidate) },
                label = {
                    Text(
                        if (candidate == TextEncoding.AUTO)
                            stringResource(R.string.label_encoding_auto)
                        else candidate,
                        fontSize = 13.sp,
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WhispCard(
    modifier: Modifier = Modifier,
    radius: Dp = 20.dp,
    color: Color = MaterialTheme.colorScheme.surface,
    border: Color = MaterialTheme.colorScheme.outlineVariant,
    padding: PaddingValues = PaddingValues(18.dp),
    spacing: Dp = 10.dp,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val interactive = onClick != null || onLongClick != null
    val interactionSource = remember { MutableInteractionSource() }
    val interactionModifier =
        when {
            onClick != null && onLongClick != null ->
                Modifier.combinedClickable(
                    interactionSource = interactionSource,
                    indication = ripple(),
                    hapticFeedbackEnabled = LocalTouchFeedback.current,
                    onClick = onClick,
                    onLongClickLabel = "快捷操作",
                    onLongClick = onLongClick,
                )
            onClick != null ->
                Modifier.clickable(
                    interactionSource = interactionSource,
                    indication = ripple(),
                    onClick = onClick,
                )
            else -> Modifier
        }
    Column(
        modifier
            .fillMaxWidth()
            .then(if (interactive) Modifier.whispPressScale(interactionSource) else Modifier)
            .clip(shape)
            .background(color)
            .border(0.6.dp, border, shape)
            .then(interactionModifier)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

@Composable
internal fun WhispCardRow(
    modifier: Modifier = Modifier,
    radius: Dp = 18.dp,
    color: Color = MaterialTheme.colorScheme.surface,
    border: Color = MaterialTheme.colorScheme.outlineVariant,
    padding: PaddingValues = PaddingValues(12.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.whispPressScale(interactionSource) else Modifier)
            .clip(shape)
            .background(color)
            .border(0.6.dp, border, shape)
            .then(
                if (onClick != null)
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = ripple(),
                        onClick = onClick,
                    )
                else Modifier,
            )
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun <T> WhispSegmentedRow(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tickHaptic: Boolean = true,
    tnum: Boolean = false,
    textStyle: TextStyle = MaterialTheme.typography.labelMedium,
    tag: ((T) -> String)? = null,
) {
    val haptics = rememberWhispHaptics()
    val style = if (tnum) textStyle.tnum else textStyle
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = selected == option,
                onClick = {
                    if (tickHaptic) haptics.tick()
                    onSelect(option)
                },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                modifier = tag?.invoke(option)?.let { Modifier.testTag(it) } ?: Modifier,
            ) {
                Text(
                    label(option),
                    style = style,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun WhispTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    password: Boolean = false,
    keyboardType: KeyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
    radius: Dp = 14.dp,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    if (password) {
        // Keep password/token state strictly in memory (non-saveable) so plaintext credentials
        // are never serialized into savedInstanceState.
        val state = remember { TextFieldState(initialText = value) }
        val latestOnValueChange by rememberUpdatedState(onValueChange)
        var lastSyncedValue by remember { mutableStateOf(value) }
        val pendingLocalValues = remember { ArrayDeque<String>() }
        LaunchedEffect(state) {
            snapshotFlow { state.text.toString() }
                .collect { current ->
                    if (current != lastSyncedValue) {
                        lastSyncedValue = current
                        pendingLocalValues.addLast(current)
                        if (pendingLocalValues.size > 32) pendingLocalValues.removeFirst()
                        latestOnValueChange(current)
                    }
                }
        }
        LaunchedEffect(value) {
            val pendingIndex = pendingLocalValues.lastIndexOf(value)
            if (pendingIndex >= 0) {
                repeat(pendingIndex + 1) { pendingLocalValues.removeFirst() }
                return@LaunchedEffect
            }
            if (value != lastSyncedValue) {
                pendingLocalValues.clear()
                lastSyncedValue = value
                if (state.text.toString() != value) {
                    state.setTextAndPlaceCursorAtEnd(value)
                }
            }
        }
        SideEffect {
            if (value == lastSyncedValue && pendingLocalValues.isNotEmpty()) {
                pendingLocalValues.clear()
            }
        }
        OutlinedSecureTextField(
            state = state,
            modifier = modifier.fillMaxWidth(),
            label = label?.let { { Text(it) } },
            placeholder = placeholder?.let { { Text(it) } },
            enabled = enabled,
            shape = RoundedCornerShape(radius),
            keyboardOptions =
                KeyboardOptions(
                    keyboardType =
                        if (keyboardType != KeyboardType.Text) keyboardType
                        else KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
            trailingIcon = trailingIcon,
        )
        return
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let { { Text(it) } },
        enabled = enabled,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        shape = RoundedCornerShape(radius),
        keyboardOptions =
            if (keyboardType != KeyboardType.Text) KeyboardOptions(keyboardType = keyboardType)
            else KeyboardOptions.Default,
        trailingIcon = trailingIcon,
    )
}

@Composable
internal fun WhispErrorBanner(
    message: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f))
            .border(
                0.5.dp,
                MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
internal fun RemovableFilterChip(
    label: String,
    closeDescription: String? = "移除 $label",
    iconSize: Dp = 15.dp,
    onRemove: () -> Unit,
) {
    InputChip(
        selected = true,
        onClick = onRemove,
        label = { Text(label) },
        trailingIcon = {
            Icon(WhispIcons.Outlined.Close, closeDescription, Modifier.size(iconSize))
        },
    )
}

@Composable
internal fun WhispFadeVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enterMs: Int = 180,
    exitMs: Int = 150,
    reducedMs: Int = 0,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val reduced = LocalReducedMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(if (reduced) reducedMs else enterMs)),
        exit = fadeOut(tween(if (reduced) reducedMs else exitMs)),
        content = content,
    )
}

@Composable
internal fun WhispExpandVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val reduced = LocalReducedMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reduced) EnterTransition.None else fadeIn() + expandVertically(),
        exit = if (reduced) ExitTransition.None else fadeOut() + shrinkVertically(),
        content = content,
    )
}
