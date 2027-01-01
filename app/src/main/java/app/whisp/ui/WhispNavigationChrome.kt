// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.whisp.R
import app.whisp.data.*
import app.whisp.playback.PlaybackCoordinator
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

@Stable
internal class ChromeScrollState {
    var bottomBarVisible by mutableStateOf(true)
        private set

    private var accumulatedDy = 0f

    fun show() {
        accumulatedDy = 0f
        bottomBarVisible = true
    }

    fun onScrollDelta(dy: Float, hideThresholdPx: Float) {
        if (dy == 0f) return
        if ((dy < 0f && accumulatedDy > 0f) || (dy > 0f && accumulatedDy < 0f)) {
            accumulatedDy = 0f
        }
        accumulatedDy += dy
        if (accumulatedDy < -hideThresholdPx && bottomBarVisible) {
            bottomBarVisible = false
            accumulatedDy = 0f
        } else if (accumulatedDy > hideThresholdPx * 0.4f && !bottomBarVisible) {
            bottomBarVisible = true
            accumulatedDy = 0f
        }
    }
}

internal val LocalChromeScrollState = staticCompositionLocalOf<ChromeScrollState?> { null }

@Composable
internal fun Modifier.whispChromeScroll(enabled: Boolean = true): Modifier {
    val chrome = LocalChromeScrollState.current ?: return this
    if (!enabled) return this
    val thresholdPx = with(LocalDensity.current) { 28.dp.toPx() }
    val connection =
        remember(chrome, thresholdPx) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput) {
                        chrome.onScrollDelta(available.y, thresholdPx)
                    }
                    return Offset.Zero
                }
            }
        }
    return this.nestedScroll(connection)
}

private data class NavTabItem(
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val label: String,
)

@Composable
private fun rememberNavTabs(): List<NavTabItem> {
    val libLabel = stringResource(R.string.nav_library)
    val srcLabel = stringResource(R.string.nav_sources)
    val setLabel = stringResource(R.string.nav_settings)
    return remember(libLabel, srcLabel, setLabel) {
        listOf(
            NavTabItem(WhispIcons.Filled.LibraryMusic, WhispIcons.Outlined.LibraryMusic, libLabel),
            NavTabItem(WhispIcons.Filled.Folder, WhispIcons.Outlined.FolderOpen, srcLabel),
            NavTabItem(WhispIcons.Filled.Settings, WhispIcons.Outlined.Settings, setLabel),
        )
    }
}

@Composable
internal fun WhispNavRail(
    activeTabIndex: Int,
    expanded: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val haptics = rememberWhispHaptics()
    val tabs = rememberNavTabs()
    Row(
        Modifier.fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .windowInsetsPadding(
                WindowInsets.statusBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Start),
            )
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
    ) {
        if (expanded) {
            Column(
                Modifier.width(212.dp)
                    .fillMaxHeight()
                    .selectableGroup()
                    .padding(horizontal = 14.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier.size(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(ext.accent.copy(alpha = if (ext.isDark) 0.2f else 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            WhispIcons.Outlined.Headphones,
                            contentDescription = null,
                            tint = ext.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Text(
                        "Whisp",
                        style = MaterialTheme.typography.titleLarge,
                        color = ext.textPrimary,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(6.dp))
                tabs.forEachIndexed { index, tab ->
                    val selected = activeTabIndex == index
                    val bg by
                        animateColorAsState(
                            if (selected) ext.accent.copy(alpha = if (ext.isDark) 0.18f else 0.14f)
                            else Color.Transparent,
                            tween(if (reduced) 0 else 180),
                            label = "drawer-rail-bg",
                        )
                    val tint by
                        animateColorAsState(
                            if (selected) ext.accent else ext.textSecondary,
                            tween(if (reduced) 0 else 160),
                            label = "drawer-rail-tint",
                        )
                    Row(
                        Modifier.fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(bg)
                            .selectable(
                                selected = selected,
                                role = Role.Tab,
                                onClick = {
                                    haptics.tick()
                                    onSelect(index)
                                },
                            )
                            .semantics { contentDescription = tab.label }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            if (selected) tab.selectedIcon else tab.unselectedIcon,
                            contentDescription = null,
                            tint = tint,
                            modifier = Modifier.size(21.dp),
                        )
                        Text(
                            tab.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = tint,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else {
            NavigationRail(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                contentColor = ext.textPrimary,
            ) {
                Spacer(Modifier.height(16.dp))
                tabs.forEachIndexed { index, tab ->
                    val selected = activeTabIndex == index
                    NavigationRailItem(
                        selected = selected,
                        onClick = {
                            haptics.tick()
                            onSelect(index)
                        },
                        modifier = Modifier.semantics { contentDescription = tab.label },
                        icon = {
                            Icon(
                                if (selected) tab.selectedIcon else tab.unselectedIcon,
                                contentDescription = null,
                            )
                        },
                        label = { Text(tab.label) },
                        colors =
                            NavigationRailItemDefaults.colors(
                                selectedIconColor = ext.accent,
                                selectedTextColor = ext.accent,
                                indicatorColor =
                                    ext.accent.copy(alpha = if (ext.isDark) 0.18f else 0.14f),
                                unselectedIconColor = ext.textSecondary,
                                unselectedTextColor = ext.textSecondary,
                            ),
                    )
                }
            }
        }
        VerticalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun WhispBottomNav(activeTabIndex: Int, onSelect: (Int) -> Unit) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val amoled = LocalAmoledBlack.current
    val haptics = rememberWhispHaptics()
    val tabs = rememberNavTabs()
    val pillShape = RoundedCornerShape(28.dp)
    Box(
        Modifier.widthIn(max = 368.dp)
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .then(
                if (amoled) Modifier
                else
                    Modifier.shadow(
                        elevation = 10.dp,
                        shape = pillShape,
                        ambientColor = Color.Black.copy(alpha = if (ext.isDark) 0.42f else 0.14f),
                        spotColor = Color.Black.copy(alpha = if (ext.isDark) 0.42f else 0.14f),
                    ),
            )
            .whispGlassSurface(
                shape = pillShape,
                tint =
                    if (ext.isDark) {
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f)
                    } else {
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                    },
                borderColor = if (amoled) ext.textPrimary.copy(alpha = 0.16f) else ext.glassBorder,
            ),
    ) {
        Row(
            Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, tab ->
                val selected = activeTabIndex == index
                val tint by
                    animateColorAsState(
                        if (selected) ext.accent else ext.textSecondary,
                        tween(if (reduced) 0 else 170),
                        label = "nav-tint",
                    )
                val capsule by
                    animateColorAsState(
                        if (selected) ext.accent.copy(alpha = if (ext.isDark) 0.18f else 0.13f)
                        else Color.Transparent,
                        tween(if (reduced) 0 else 190),
                        label = "nav-capsule",
                    )
                val iconScale by
                    animateFloatAsState(
                        targetValue = if (selected) 1.07f else 1f,
                        animationSpec =
                            if (reduced) snap()
                            else
                                spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium,
                                ),
                        label = "nav-icon-scale",
                    )
                Column(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(capsule)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = {
                                haptics.tick()
                                onSelect(index)
                            },
                        )
                        .semantics { contentDescription = tab.label }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        if (selected) tab.selectedIcon else tab.unselectedIcon,
                        contentDescription = null,
                        tint = tint,
                        modifier =
                            Modifier.size(21.dp).graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            },
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        tab.label,
                        color = tint,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

private enum class MiniDragAxis {
    None,
    Vertical,
    Horizontal,
}

@Composable
internal fun MiniPlayer(
    detail: WorkDetails,
    track: TrackEntity,
    state: PlaybackState,
    fallbackPosition: Long,
    playback: PlaybackCoordinator,
    onToggle: () -> Unit,
    shareCover: Boolean,
    artworkDynamicAccent: Boolean = true,
    onExpandProgress: (Float) -> Unit = {},
    onClick: () -> Unit,
) {
    val ext = whispColors
    val shape = RoundedCornerShape(20.dp)
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    val amoled = LocalAmoledBlack.current
    val haptics = rememberWhispHaptics()
    val scope = rememberCoroutineScope()

    // Direct float states during active pointer drag eliminate per-frame coroutine jitter at 120Hz.
    var dragY by remember { mutableFloatStateOf(0f) }
    var dragX by remember { mutableFloatStateOf(0f) }
    var draggingY by remember { mutableStateOf(false) }
    var draggingX by remember { mutableStateOf(false) }
    val settleY = remember { Animatable(0f) }
    val settleX = remember { Animatable(0f) }

    val expandThresholdPx = with(density) { 44.dp.toPx() }
    val swipeTrackThresholdPx = with(density) { 54.dp.toPx() }
    val currentState by rememberUpdatedState(state)
    val currentClick by rememberUpdatedState(onClick)
    val currentExpandProgress by rememberUpdatedState(onExpandProgress)

    val springSpec: AnimationSpec<Float> =
        if (reduced) snap()
        else
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium,
            )

    LaunchedEffect(expandThresholdPx) {
        snapshotFlow {
            val y = if (draggingY) dragY else settleY.value
            (-y / (expandThresholdPx * 1.4f)).coerceIn(0f, 1f)
        }
            .distinctUntilChanged()
            .collect { currentExpandProgress(it) }
    }
    DisposableEffect(Unit) { onDispose { currentExpandProgress(0f) } }

    val liftedHighlight by
        remember(expandThresholdPx) {
            derivedStateOf {
                val y = if (draggingY) dragY else settleY.value
                abs(y) / expandThresholdPx.coerceAtLeast(1f) > 0.55f
            }
        }
    val cacheEpoch = LocalImageCacheEpoch.current
    val coverImage =
        remember(detail.work.coverId) { detail.work.coverId?.let { WhispImage.Asset(it) } }
    var miniAmbient by
        remember(detail.work.coverId, cacheEpoch) {
            mutableStateOf(cachedAmbientPalette(coverImage?.diskKey, cacheEpoch)?.primary)
        }
    val accent by
        animateColorAsState(
            targetValue =
                if (artworkDynamicAccent && miniAmbient != null) {
                    deriveArtworkAccent(miniAmbient!!, ext.isDark)
                } else {
                    ext.accent
                },
            animationSpec = tween(if (reduced) 0 else 360),
            label = "mini-accent",
        )
    val baseContainer =
        if (ext.isDark) MaterialTheme.colorScheme.surfaceContainerHigh
        else MaterialTheme.colorScheme.surface
    val tintedContainer by
        animateColorAsState(
            targetValue =
                miniAmbient
                    ?.let { amb ->
                        lerp(
                            baseContainer,
                            amb,
                            when {
                                !ext.isDark -> 0.12f
                                amoled -> 0.18f
                                else -> 0.30f
                            },
                        )
                    }
                    ?.copy(alpha = if (ext.isDark) 0.90f else 0.94f)
                    ?: baseContainer.copy(alpha = if (ext.isDark) 0.90f else 0.94f),
            animationSpec = tween(if (reduced) 0 else 320),
            label = "mini-ambient",
        )

    Column(
        Modifier.testTag("mini-player")
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .pointerInput(expandThresholdPx, swipeTrackThresholdPx, reduced, haptics) {
                val slopPx = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val velocityTracker = VelocityTracker()
                    var axis = MiniDragAxis.None
                    var totalDx = 0f
                    var totalDy = 0f
                    var crossed = false
                    var releasedCleanly = false
                    var seededVelocity = false
                    fun canSwipeLeft() = currentState.trackId != null && currentState.hasNext
                    fun canSwipeRight() =
                        currentState.trackId != null &&
                            (currentState.hasPrevious || playback.currentPosition() > 3000L)
                    fun updateCrossed(nowCrossed: Boolean) {
                        if (nowCrossed && !crossed) {
                            crossed = true
                            haptics.tick()
                        } else if (!nowCrossed) crossed = false
                    }
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change =
                                event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                            if (!change.pressed) {
                                releasedCleanly = change.changedToUp()
                                break
                            }
                            val delta = change.positionChange()
                            totalDx += delta.x
                            totalDy += delta.y
                            if (axis == MiniDragAxis.None) {
                                if (abs(totalDy) > slopPx && abs(totalDy) > abs(totalDx)) {
                                    if (totalDy < 0f) {
                                        axis = MiniDragAxis.Vertical
                                        draggingY = true
                                    }
                                } else if (abs(totalDx) > slopPx && abs(totalDx) > abs(totalDy)) {
                                    if (
                                        (totalDx < 0f && canSwipeLeft()) ||
                                            (totalDx > 0f && canSwipeRight())
                                    ) {
                                        axis = MiniDragAxis.Horizontal
                                        draggingX = true
                                    }
                                }
                            }
                            when (axis) {
                                MiniDragAxis.Vertical -> {
                                    change.consume()
                                    if (!seededVelocity) {
                                        seededVelocity = true
                                        velocityTracker.addPosition(
                                            change.previousUptimeMillis,
                                            Offset(0f, totalDy - delta.y),
                                        )
                                    }
                                    velocityTracker.addPosition(
                                        change.uptimeMillis,
                                        Offset(0f, totalDy),
                                    )
                                    val nextY = totalDy.coerceIn(-expandThresholdPx * 1.6f, 0f)
                                    dragY = nextY
                                    updateCrossed(nextY <= -expandThresholdPx)
                                }
                                MiniDragAxis.Horizontal -> {
                                    change.consume()
                                    if (!seededVelocity) {
                                        seededVelocity = true
                                        velocityTracker.addPosition(
                                            change.previousUptimeMillis,
                                            Offset(totalDx - delta.x, 0f),
                                        )
                                    }
                                    velocityTracker.addPosition(
                                        change.uptimeMillis,
                                        Offset(totalDx, 0f),
                                    )
                                    val minX =
                                        if (canSwipeLeft()) -swipeTrackThresholdPx * 1.25f else 0f
                                    val maxX =
                                        if (canSwipeRight()) swipeTrackThresholdPx * 1.25f else 0f
                                    val nextX = totalDx.coerceIn(minX, maxX)
                                    dragX = nextX
                                    updateCrossed(abs(nextX) >= swipeTrackThresholdPx)
                                }
                                MiniDragAxis.None -> Unit
                            }
                        }
                    } finally {
                        when (axis) {
                            MiniDragAxis.Vertical -> {
                                val vy = velocityTracker.calculateVelocity().y
                                val finalY = dragY
                                val expand =
                                    releasedCleanly && (finalY <= -expandThresholdPx || vy < -850f)
                                scope.launch {
                                    settleY.snapTo(finalY)
                                    draggingY = false
                                    dragY = 0f
                                    settleY.animateTo(0f, springSpec)
                                }
                                if (expand) currentClick()
                            }
                            MiniDragAxis.Horizontal -> {
                                val vx = velocityTracker.calculateVelocity().x
                                val finalX = dragX
                                scope.launch {
                                    settleX.snapTo(finalX)
                                    draggingX = false
                                    dragX = 0f
                                    settleX.animateTo(0f, springSpec)
                                }
                                if (releasedCleanly) {
                                    if (
                                        (finalX <= -swipeTrackThresholdPx || vx < -950f) &&
                                            currentState.hasNext
                                    ) {
                                        playback.next()
                                    } else if (
                                        (finalX >= swipeTrackThresholdPx || vx > 950f) &&
                                            canSwipeRight()
                                    ) {
                                        playback.previous()
                                    }
                                }
                            }
                            MiniDragAxis.None -> Unit
                        }
                    }
                }
            }
            .graphicsLayer {
                val y = if (draggingY) dragY else settleY.value
                val liftFraction = (abs(y) / expandThresholdPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                translationY = y * 0.62f
                val liftScale = 1f + liftFraction * 0.028f
                scaleX = liftScale
                scaleY = liftScale
            }
            .then(
                if (amoled) Modifier
                else
                    Modifier.shadow(
                        elevation = 8.dp,
                        shape = shape,
                        ambientColor = Color.Black.copy(alpha = if (ext.isDark) 0.38f else 0.12f),
                        spotColor = Color.Black.copy(alpha = if (ext.isDark) 0.38f else 0.12f),
                    ),
            )
            .whispGlassSurface(
                shape = shape,
                tint = tintedContainer,
                borderColor =
                    when {
                        liftedHighlight -> accent.copy(alpha = 0.58f)
                        state.playing -> accent.copy(alpha = 0.28f)
                        else -> ext.glassBorder
                    },
                borderWidth = if (liftedHighlight) 1.dp else 0.75.dp,
            )
            .semantics {
                val actions = buildList {
                    if (currentState.trackId != null && currentState.hasNext) {
                        add(
                            CustomAccessibilityAction("下一曲") {
                                playback.next()
                                true
                            },
                        )
                    }
                    if (
                        currentState.trackId != null &&
                            (currentState.hasPrevious || playback.currentPosition() > 3000L)
                    ) {
                        add(
                            CustomAccessibilityAction("上一曲") {
                                playback.previous()
                                true
                            },
                        )
                    }
                }
                if (actions.isNotEmpty()) customActions = actions
            }
            .clickable(onClickLabel = "展开播放器", onClick = onClick),
    ) {
        // Subtle top lift-handle cue signaling upward drag-to-expand.
        Box(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.width(24.dp)
                    .height(2.5.dp)
                    .clip(CircleShape)
                    .background(
                        if (liftedHighlight) accent.copy(alpha = 0.72f)
                        else ext.textSecondary.copy(alpha = 0.28f),
                    ),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                val threshold = swipeTrackThresholdPx.coerceAtLeast(1f)
                Icon(
                    WhispIcons.Outlined.SkipPrevious,
                    null,
                    tint = accent,
                    modifier =
                        Modifier.align(Alignment.CenterStart)
                            .padding(start = 8.dp)
                            .size(20.dp)
                            .graphicsLayer {
                                val x = if (draggingX) dragX else settleX.value
                                val f = (x / threshold).coerceIn(-1f, 1f)
                                alpha = if (f > 0.15f) f else 0f
                            },
                )
                Icon(
                    WhispIcons.Outlined.SkipNext,
                    null,
                    tint = accent,
                    modifier =
                        Modifier.align(Alignment.CenterEnd)
                            .padding(end = 8.dp)
                            .size(20.dp)
                            .graphicsLayer {
                                val x = if (draggingX) dragX else settleX.value
                                val f = (x / threshold).coerceIn(-1f, 1f)
                                alpha = if (f < -0.15f) -f else 0f
                            },
                )
                Row(
                    Modifier.fillMaxWidth().graphicsLayer {
                        val x = if (draggingX) dragX else settleX.value
                        translationX = x * 0.45f
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(
                        image = coverImage,
                        description = null,
                        modifier = Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)),
                        sharedKey = detail.work.id.takeIf { shareCover },
                        onAmbientPalette = { miniAmbient = it.primary },
                    )
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(
                            shortTitle(detail.work.title).ifBlank { detail.work.title },
                            style = MaterialTheme.typography.titleSmall,
                            color = ext.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            track.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 1.dp),
                        )
                    }
                }
            }
            // Dedicated separated tap zone to reduce accidental full-player expansion.
            Box(
                Modifier.width(1.dp)
                    .height(26.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
            Box(
                Modifier.padding(start = 4.dp).size(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                IconAction(
                    if (state.playWhenReady) WhispIcons.Filled.Pause
                    else WhispIcons.Filled.PlayArrow,
                    playControlLabel(state),
                    accent,
                    haptic = HapticKind.Confirm,
                    action = onToggle,
                )
                if (state.buffering) {
                    CircularProgressIndicator(
                        Modifier.size(34.dp),
                        color = accent,
                        trackColor = accent.copy(alpha = 0.2f),
                        strokeWidth = 2.dp,
                    )
                }
            }
        }
        MiniPlayerProgressBar(
            track = track,
            state = state,
            fallbackPosition = fallbackPosition,
            playback = playback,
            accent = accent,
        )
    }
}

@Composable
private fun MiniPlayerProgressBar(
    track: TrackEntity,
    state: PlaybackState,
    fallbackPosition: Long,
    playback: PlaybackCoordinator,
    accent: Color,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var liveDisplayPos by
        remember(track.id, state.trackId, state.positionMs, fallbackPosition) {
            mutableLongStateOf(
                if (state.trackId == track.id) playback.currentPosition() else fallbackPosition,
            )
        }
    // Sample directly from ExoPlayer locally without mutating PlaybackCoordinator.positionMs.
    LaunchedEffect(track.id, state.trackId, state.playing, lifecycleOwner) {
        if (state.trackId == track.id && state.playing) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    liveDisplayPos = playback.currentPosition()
                    delay(1000L)
                }
            }
        } else if (state.trackId == track.id) {
            liveDisplayPos = playback.currentPosition()
        }
    }
    val duration =
        state.durationMs.takeIf { state.trackId == track.id && it > 0 } ?: track.durationMs
    if (duration > 0) {
        val trackBg = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
        Canvas(Modifier.fillMaxWidth().height(2.5.dp)) {
            val pos = if (state.trackId == track.id) liveDisplayPos else fallbackPosition
            val fraction = (pos.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
            drawRect(color = trackBg)
            if (fraction > 0f) {
                drawRoundRect(
                    color = accent,
                    size = size.copy(width = size.width * fraction),
                    cornerRadius = CornerRadius(size.height / 2f, size.height / 2f),
                )
            }
        }
    }
}
