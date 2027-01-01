// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.whisp.R
import app.whisp.data.TrackEntity
import app.whisp.data.WhispImage
import app.whisp.data.WorkDetails
import app.whisp.data.WorkEntity
import app.whisp.playback.PlaybackCoordinator
import kotlinx.coroutines.launch

internal enum class PlayerViewMode(val label: String) {
    COVER("封面"),
    SUBTITLES("字幕"),
    SCRIPT("台本"),
}

@Composable
internal fun PlayerTopBar(
    video: Boolean,
    audioOnly: Boolean,
    hasScripts: Boolean,
    showScript: Boolean,
    onToggleAudioOnly: () -> Unit,
    onToggleScript: () -> Unit,
    onOpenWorkDetail: (() -> Unit)?,
    back: () -> Unit,
    overlayBackdrop: Boolean,
    modifier: Modifier = Modifier,
    bedsideDimMode: Boolean = false,
    onToggleBedsideDim: (() -> Unit)? = null,
    availableModes: List<PlayerViewMode> = emptyList(),
    activeMode: PlayerViewMode? = null,
    onSelectMode: ((PlayerViewMode) -> Unit)? = null,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val haptics = rememberWhispHaptics()
    val useModeSwitcher =
        availableModes.size > 1 && activeMode != null && onSelectMode != null && !overlayBackdrop
    val defaultTint = if (overlayBackdrop) Cream else ext.textPrimary
    CompositionLocalProvider(LocalCoverControls provides overlayBackdrop) {
        Row(
            modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                WhispIcons.Outlined.KeyboardArrowDown,
                stringResource(R.string.action_collapse_player),
                tint = defaultTint,
                haptic = HapticKind.Tick,
                action = back,
            )
            if (useModeSwitcher) {
                Row(
                    Modifier.whispGlassSurface(
                            shape = RoundedCornerShape(999.dp),
                            tint =
                                if (ext.isDark)
                                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                                        alpha = 0.62f,
                                    )
                                else MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                        )
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    availableModes.forEach { mode ->
                        val selected = mode == activeMode
                        val pillBg by
                            animateColorAsState(
                                if (selected)
                                    ext.accent.copy(alpha = if (ext.isDark) 0.24f else 0.16f)
                                else Color.Transparent,
                                tween(if (reduced) 0 else 160),
                                label = "mode-pill-bg",
                            )
                        val labelColor by
                            animateColorAsState(
                                if (selected) ext.accent else ext.textSecondary,
                                tween(if (reduced) 0 else 150),
                                label = "mode-pill-text",
                            )
                        Box(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(pillBg)
                                .clickable(role = Role.Tab) {
                                    if (!selected) {
                                        haptics.tick()
                                        onSelectMode(mode)
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                mode.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight =
                                    if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = labelColor,
                            )
                        }
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (onToggleBedsideDim != null) {
                    IconAction(
                        WhispIcons.Outlined.DarkMode,
                        if (bedsideDimMode) "退出床头微光" else "开启床头微光",
                        tint = if (bedsideDimMode) ext.warm else defaultTint,
                        haptic = HapticKind.Tick,
                        action = onToggleBedsideDim,
                    )
                }
                if (!useModeSwitcher && hasScripts) {
                    IconAction(
                        WhispIcons.Outlined.Description,
                        if (showScript) "关闭台本" else "查看台本",
                        tint = if (showScript) ext.accent else defaultTint,
                        haptic = HapticKind.Tick,
                        action = onToggleScript,
                    )
                }
                if (video) {
                    IconAction(
                        if (audioOnly) WhispIcons.Outlined.Videocam
                        else WhispIcons.Outlined.Headphones,
                        if (audioOnly) "显示画面" else "只听声音",
                        tint = defaultTint,
                        haptic = HapticKind.Tick,
                        action = onToggleAudioOnly,
                    )
                }
                onOpenWorkDetail?.let { openDetail ->
                    IconAction(
                        WhispIcons.Outlined.Info,
                        "作品详情",
                        tint = defaultTint,
                        haptic = HapticKind.Tick,
                        action = openDetail,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CompactSubtitleCoverHeader(
    detail: WorkDetails,
    track: TrackEntity,
    coverImage: WhispImage?,
    video: Boolean,
    onExpandCover: () -> Unit,
    onToggleFavorite: (() -> Unit)?,
    onAmbientPalette: (AmbientPalette) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = whispColors
    val shape = RoundedCornerShape(16.dp)
    val trackLine =
        remember(track.order, track.title) {
            (if (track.order < 9999) "%02d · ".format(track.order) else "") + track.title
        }
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 4.dp)
            .whispGlassSurface(
                shape = shape,
                tint =
                    if (ext.isDark)
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.52f)
                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
            )
            .clickable(
                role = Role.Button,
                onClickLabel = "切换到封面视图",
                onClick = onExpandCover,
            )
            .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Artwork(
            image = coverImage,
            description = detail.work.title,
            modifier =
                Modifier.size(width = 48.dp, height = 40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .border(
                        0.5.dp,
                        MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(10.dp),
                    ),
            sharedKey = detail.work.id.takeUnless { video },
            onAmbientPalette = onAmbientPalette,
        )
        Column(Modifier.weight(1f)) {
            Text(
                shortTitle(detail.work.title).ifBlank { detail.work.title },
                style = MaterialTheme.typography.titleSmall,
                color = ext.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                trackLine,
                style = MaterialTheme.typography.labelSmall.tnum,
                color = ext.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        onToggleFavorite?.let { toggleFavorite ->
            IconAction(
                if (detail.work.favorite) WhispIcons.Filled.Favorite
                else WhispIcons.Outlined.FavoriteBorder,
                if (detail.work.favorite) "取消收藏" else stringResource(R.string.action_favorite),
                tint = if (detail.work.favorite) ext.accent else ext.textSecondary,
                feedback = true,
                action = toggleFavorite,
            )
        }
    }
}

@Composable
internal fun CoverTitleMeta(
    work: WorkEntity,
    titleStyle: TextStyle,
    artistStyle: TextStyle,
    onOpenWorkDetail: (() -> Unit)?,
) {
    val ext = whispColors
    Text(
        shortTitle(work.title).ifBlank { work.title },
        style = titleStyle,
        color = ext.textPrimary,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
            Modifier.clip(RoundedCornerShape(10.dp))
                .then(
                    if (onOpenWorkDetail != null) {
                        Modifier.clickable(
                            role = Role.Button,
                            onClickLabel = "查看作品详情",
                            onClick = onOpenWorkDetail,
                        )
                    } else Modifier,
                )
                .padding(horizontal = 4.dp, vertical = 2.dp),
    )
    if (work.artist.isNotBlank()) {
        Text(
            work.artist,
            style = artistStyle,
            color = ext.textSecondary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun SwipeableCoverArtwork(
    detail: WorkDetails,
    coverImage: WhispImage?,
    video: Boolean,
    playing: Boolean,
    hasNext: Boolean,
    hasPrevious: Boolean,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onAmbientPalette: (AmbientPalette) -> Unit,
    modifier: Modifier,
    cornerDp: androidx.compose.ui.unit.Dp = 24.dp,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val haptics = rememberWhispHaptics()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val coverScale by
        animateFloatAsState(
            targetValue = if (playing || reduced) 1f else 0.93f,
            animationSpec =
                if (reduced) snap()
                else
                    spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessLow,
                    ),
            label = "cover-play-scale",
        )

    var dragX by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var settleJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val settleX = remember { Animatable(0f) }
    val swipeThresholdPx = with(density) { 72.dp.toPx() }
    val currentHasNext by rememberUpdatedState(hasNext)
    val currentHasPrev by rememberUpdatedState(hasPrevious)
    val currentNext by rememberUpdatedState(onSkipNext)
    val currentPrev by rememberUpdatedState(onSkipPrevious)

    fun settleFrom(startX: Float) {
        settleJob?.cancel()
        settleJob =
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                settleX.snapTo(startX)
                dragging = false
                dragX = 0f
                settleX.animateTo(
                    0f,
                    if (reduced) snap()
                    else
                        spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                )
            }
    }

    val shape = RoundedCornerShape(cornerDp)
    Box(
        modifier
            .pointerInput(swipeThresholdPx, reduced, haptics) {
                val tracker = VelocityTracker()
                var crossed = false
                var seededVelocity = false
                try {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            settleJob?.cancel()
                            settleJob = null
                            dragX = settleX.value
                            tracker.resetTracking()
                            seededVelocity = false
                            crossed = false
                            dragging = true
                        },
                        onDragCancel = { settleFrom(dragX) },
                        onDragEnd = {
                            val vx = tracker.calculateVelocity().x
                            val finalX = dragX
                            settleFrom(finalX)
                            if (
                                (finalX <= -swipeThresholdPx || (vx < -950f && finalX < -12f)) &&
                                    currentHasNext
                            ) {
                                currentNext()
                            } else if (
                                (finalX >= swipeThresholdPx || (vx > 950f && finalX > 12f)) &&
                                    currentHasPrev
                            ) {
                                currentPrev()
                            }
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            val minX = if (currentHasNext) -swipeThresholdPx * 1.45f else -24f
                            val maxX = if (currentHasPrev) swipeThresholdPx * 1.45f else 24f
                            val next = (dragX + dragAmount).coerceIn(minX, maxX)
                            dragX = next
                            change.consume()
                            if (!seededVelocity) {
                                tracker.addPosition(
                                    change.previousUptimeMillis,
                                    change.previousPosition,
                                )
                                seededVelocity = true
                            }
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val nowCrossed =
                                (next <= -swipeThresholdPx && currentHasNext) ||
                                    (next >= swipeThresholdPx && currentHasPrev)
                            if (nowCrossed && !crossed) {
                                crossed = true
                                haptics.tick()
                            } else if (!nowCrossed) {
                                crossed = false
                            }
                        },
                    )
                } finally {
                    if (dragging) {
                        dragging = false
                        dragX = 0f
                    }
                }
            }
            .graphicsLayer {
                val x = if (dragging) dragX else settleX.value
                val ratio = (x / swipeThresholdPx.coerceAtLeast(1f)).coerceIn(-1.2f, 1.2f)
                translationX = x * 0.42f
                rotationZ = if (reduced) 0f else ratio * 2.4f
                scaleX = coverScale
                scaleY = coverScale
            },
        contentAlignment = Alignment.Center,
    ) {
        Artwork(
            image = coverImage,
            description = detail.work.title,
            modifier =
                Modifier.fillMaxSize()
                    .clip(shape)
                    .border(
                        0.75.dp,
                        ext.textPrimary.copy(alpha = if (ext.isDark) 0.14f else 0.10f),
                        shape,
                    ),
            sharedKey = detail.work.id.takeUnless { video },
            onAmbientPalette = onAmbientPalette,
        )
    }
}

@Composable
internal fun LandscapeCoverPane(
    detail: WorkDetails,
    coverImage: WhispImage?,
    video: Boolean,
    audioOnly: Boolean,
    hasScripts: Boolean,
    showScript: Boolean,
    bedsideDimMode: Boolean,
    playing: Boolean,
    hasNext: Boolean,
    hasPrevious: Boolean,
    playback: PlaybackCoordinator,
    onToggleScript: () -> Unit,
    onToggleBedsideDim: () -> Unit,
    onOpenWorkDetail: (() -> Unit)?,
    onAmbientPalette: (AmbientPalette) -> Unit,
    back: () -> Unit,
    modifier: Modifier,
    dismissDragModifier: Modifier,
) {
    Column(modifier.padding(bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        PlayerTopBar(
            video = video,
            audioOnly = audioOnly,
            hasScripts = hasScripts,
            showScript = showScript,
            bedsideDimMode = bedsideDimMode,
            onToggleAudioOnly = { playback.setAudioOnly(!audioOnly) },
            onToggleScript = onToggleScript,
            onToggleBedsideDim = onToggleBedsideDim,
            onOpenWorkDetail = onOpenWorkDetail,
            back = back,
            overlayBackdrop = false,
            modifier = dismissDragModifier,
        )
        BoxWithConstraints(
            Modifier.weight(1f)
                .fillMaxWidth()
                .then(dismissDragModifier)
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            val maxCoverHeight = (maxHeight - 84.dp).coerceAtLeast(110.dp)
            val coverWidth = minOf(maxWidth, maxCoverHeight * 1.25f)
            val scrollState = rememberScrollState()
            val canScroll by remember(scrollState) { derivedStateOf { scrollState.maxValue > 0 } }
            Column(
                Modifier.fillMaxWidth().verticalScroll(scrollState, enabled = canScroll),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SwipeableCoverArtwork(
                    detail = detail,
                    coverImage = coverImage,
                    video = video,
                    playing = playing,
                    hasNext = hasNext,
                    hasPrevious = hasPrevious,
                    onSkipNext = playback::next,
                    onSkipPrevious = playback::previous,
                    onAmbientPalette = onAmbientPalette,
                    modifier = Modifier.width(coverWidth).aspectRatio(1.25f),
                    cornerDp = 22.dp,
                )
                Spacer(Modifier.height(16.dp))
                CoverTitleMeta(
                    detail.work,
                    MaterialTheme.typography.titleLarge,
                    MaterialTheme.typography.bodySmall,
                    onOpenWorkDetail,
                )
            }
        }
    }
}

@Composable
internal fun PlayerCover(
    detail: WorkDetails,
    coverImage: WhispImage?,
    track: TrackEntity,
    state: PlaybackState,
    shownTrack: TrackEntity?,
    video: Boolean,
    showVideo: Boolean,
    audioOnly: Boolean,
    hasScripts: Boolean,
    showScript: Boolean,
    bedsideDimMode: Boolean = false,
    playback: PlaybackCoordinator,
    onToggleScript: () -> Unit,
    onToggleBedsideDim: (() -> Unit)? = null,
    onOpenWorkDetail: (() -> Unit)?,
    onAmbientPalette: (AmbientPalette) -> Unit,
    back: () -> Unit,
    onFullscreen: () -> Unit,
    modifier: Modifier,
    dismissDragModifier: Modifier,
) {
    val bg = MaterialTheme.colorScheme.background
    var videoOverlayVisible by remember(track.id, showVideo) { mutableStateOf(true) }
    val currentOnFullscreen by rememberUpdatedState(onFullscreen)
    LaunchedEffect(track.id, showVideo, videoOverlayVisible, state.playing) {
        if (showVideo && videoOverlayVisible && state.playing) {
            kotlinx.coroutines.delay(3_500L)
            videoOverlayVisible = false
        }
    }
    val showOverlay = !showVideo || videoOverlayVisible || !state.playing
    Box(
        modifier
            .background(MaterialTheme.colorScheme.surface)
            .then(dismissDragModifier)
            .then(
                if (showVideo) {
                    Modifier.pointerInput(track.id, showVideo, shownTrack != null) {
                        detectTapGestures(
                            onTap = { videoOverlayVisible = !videoOverlayVisible },
                            onDoubleTap = { if (shownTrack != null) currentOnFullscreen() },
                        )
                    }
                } else Modifier,
            ),
    ) {
        if (showVideo) {
            VideoOutput(
                playback = playback,
                trackId = track.id,
                active = shownTrack != null,
                playing = state.playing,
                manageKeepScreenOn = false,
                modifier = Modifier.matchParentSize(),
            )
        } else {
            Artwork(
                image = coverImage,
                description = detail.work.title,
                modifier = Modifier.matchParentSize(),
                sharedKey = detail.work.id.takeUnless { video },
                onAmbientPalette = onAmbientPalette,
            )
        }
        WhispFadeVisibility(
            visible = showOverlay,
            modifier = Modifier.matchParentSize(),
            enterMs = 140,
            exitMs = 140,
        ) {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to ScrimDark.copy(alpha = .48f),
                                0.34f to Color.Transparent,
                                0.68f to bg.copy(alpha = .62f),
                                1.0f to bg,
                            ),
                        ),
                )
                PlayerTopBar(
                    video = video,
                    audioOnly = audioOnly,
                    hasScripts = hasScripts,
                    showScript = showScript,
                    bedsideDimMode = bedsideDimMode,
                    onToggleAudioOnly = { playback.setAudioOnly(!audioOnly) },
                    onToggleScript = onToggleScript,
                    onToggleBedsideDim = onToggleBedsideDim,
                    onOpenWorkDetail = onOpenWorkDetail,
                    back = back,
                    overlayBackdrop = true,
                )
                Text(
                    shortTitle(detail.work.title).ifBlank { detail.work.title },
                    style = MaterialTheme.typography.headlineSmall,
                    color = whispColors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier.align(Alignment.BottomStart)
                            .padding(
                                start = 22.dp,
                                end = if (showVideo) 64.dp else 22.dp,
                                top = 12.dp,
                                bottom = 10.dp,
                            )
                            .clip(RoundedCornerShape(8.dp))
                            .then(
                                if (onOpenWorkDetail != null) {
                                    Modifier.clickable(
                                        role = Role.Button,
                                        onClickLabel = "查看作品详情",
                                        onClick = onOpenWorkDetail,
                                    )
                                } else Modifier,
                            ),
                )
                if (showVideo) {
                    CompositionLocalProvider(LocalCoverControls provides true) {
                        Box(Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                            IconAction(
                                WhispIcons.Outlined.Fullscreen,
                                "全屏",
                                enabled = shownTrack != null,
                                haptic = HapticKind.Tick,
                                action = onFullscreen,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SubtitleTeaserPillSurface(
    text: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = whispColors
    Row(
        modifier
            .widthIn(max = 340.dp)
            .whispGlassSurface(
                shape = CircleShape,
                tint =
                    if (ext.isDark)
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.62f)
                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                borderColor = ext.accent.copy(alpha = 0.28f),
            )
            .clickable(
                role = Role.Button,
                onClickLabel = "查看完整字幕",
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            WhispIcons.Outlined.Subtitles,
            contentDescription = null,
            tint = ext.accent,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text?.takeIf { it.isNotBlank() } ?: "点击查看字幕",
            style = MaterialTheme.typography.bodySmall,
            color = ext.textPrimary.copy(alpha = 0.92f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
internal fun CoverFocusPane(
    detail: WorkDetails,
    track: TrackEntity,
    coverImage: WhispImage?,
    video: Boolean,
    playing: Boolean,
    hasNext: Boolean,
    hasPrevious: Boolean,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleFavorite: (() -> Unit)?,
    onOpenWorkDetail: (() -> Unit)?,
    onAmbientPalette: (AmbientPalette) -> Unit,
    modifier: Modifier,
    dismissDragModifier: Modifier,
    subtitleTeaser: String? = null,
    onOpenSubtitles: (() -> Unit)? = null,
    subtitleTeaserContent: (@Composable () -> Unit)? = null,
) {
    val ext = whispColors
    val trackTitle = (if (track.order < 9999) "%02d · ".format(track.order) else "") + track.title
    BoxWithConstraints(
        modifier.testTag("subtitle-pane").then(dismissDragModifier).padding(horizontal = 26.dp),
        contentAlignment = Alignment.Center,
    ) {
        val reservedHeight = if (onOpenSubtitles != null) 186.dp else 136.dp
        val maxCoverHeight = (maxHeight - reservedHeight).coerceAtLeast(124.dp)
        val coverWidth = minOf(maxWidth, 348.dp, maxCoverHeight * 1.25f)
        val scrollState = rememberScrollState()
        val canScroll by remember(scrollState) { derivedStateOf { scrollState.maxValue > 0 } }
        Column(
            Modifier.fillMaxWidth().verticalScroll(scrollState, enabled = canScroll),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            SwipeableCoverArtwork(
                detail = detail,
                coverImage = coverImage,
                video = video,
                playing = playing,
                hasNext = hasNext,
                hasPrevious = hasPrevious,
                onSkipNext = onSkipNext,
                onSkipPrevious = onSkipPrevious,
                onAmbientPalette = onAmbientPalette,
                modifier = Modifier.width(coverWidth).aspectRatio(1.25f),
                cornerDp = 24.dp,
            )
            Spacer(Modifier.height(22.dp))
            CoverTitleMeta(
                detail.work,
                MaterialTheme.typography.headlineSmall,
                MaterialTheme.typography.bodyMedium,
                onOpenWorkDetail,
            )
            Row(
                Modifier.padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    trackTitle,
                    style = MaterialTheme.typography.bodySmall.tnum,
                    color = ext.accent.copy(alpha = 0.90f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                onToggleFavorite?.let { toggleFavorite ->
                    IconAction(
                        if (detail.work.favorite) WhispIcons.Filled.Favorite
                        else WhispIcons.Outlined.FavoriteBorder,
                        if (detail.work.favorite) "取消收藏"
                        else stringResource(R.string.action_favorite),
                        if (detail.work.favorite) ext.accent else ext.textSecondary,
                        feedback = true,
                        action = toggleFavorite,
                    )
                }
            }
            if (subtitleTeaserContent != null) {
                Spacer(Modifier.height(10.dp))
                subtitleTeaserContent()
            } else if (onOpenSubtitles != null) {
                Spacer(Modifier.height(10.dp))
                SubtitleTeaserPillSurface(text = subtitleTeaser, onClick = onOpenSubtitles)
            }
        }
    }
}
