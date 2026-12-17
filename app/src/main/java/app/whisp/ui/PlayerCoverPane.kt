// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.whisp.R
import app.whisp.data.TrackEntity
import app.whisp.data.WhispImage
import app.whisp.data.WorkDetails
import app.whisp.data.WorkEntity
import app.whisp.playback.PlaybackCoordinator

@Composable
internal fun PlayerTopBar(
    video: Boolean,
    audioOnly: Boolean,
    hasScripts: Boolean,
    showScript: Boolean,
    onToggleAudioOnly: () -> Unit,
    onToggleScript: () -> Unit,
    onOpenWorkDetail: () -> Unit,
    back: () -> Unit,
    overlayBackdrop: Boolean,
    modifier: Modifier = Modifier,
    bedsideDimMode: Boolean = false,
    onToggleBedsideDim: (() -> Unit)? = null,
    onCollapseCover: (() -> Unit)? = null,
) {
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
                haptic = HapticKind.Tick,
                action = back,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (onToggleBedsideDim != null) {
                    IconAction(
                        WhispIcons.Outlined.DarkMode,
                        if (bedsideDimMode) "退出床头微光" else "开启床头微光",
                        tint = if (bedsideDimMode) AmberWarm else Cream,
                        haptic = HapticKind.Tick,
                        action = onToggleBedsideDim,
                    )
                }
                if (hasScripts) {
                    IconAction(
                        WhispIcons.Outlined.Description,
                        if (showScript) "关闭台本" else "查看台本",
                        tint = if (showScript) Rose else Cream,
                        haptic = HapticKind.Tick,
                        action = onToggleScript,
                    )
                }
                if (video) {
                    IconAction(
                        if (audioOnly) WhispIcons.Outlined.Videocam
                        else WhispIcons.Outlined.Headphones,
                        if (audioOnly) "显示画面" else "只听声音",
                        haptic = HapticKind.Tick,
                        action = onToggleAudioOnly,
                    )
                }
                if (onCollapseCover != null) {
                    IconAction(
                        WhispIcons.Outlined.KeyboardArrowUp,
                        "收起封面以扩大字幕区",
                        haptic = HapticKind.Tick,
                        action = onCollapseCover,
                    )
                }
                IconAction(
                    WhispIcons.Outlined.Info,
                    "作品详情",
                    haptic = HapticKind.Tick,
                    action = onOpenWorkDetail,
                )
            }
        }
    }
}

@Composable
internal fun CollapsedPlayerCoverBar(
    detail: WorkDetails,
    coverImage: WhispImage?,
    video: Boolean,
    audioOnly: Boolean,
    hasScripts: Boolean,
    showScript: Boolean,
    bedsideDimMode: Boolean,
    onToggleAudioOnly: () -> Unit,
    onToggleScript: () -> Unit,
    onToggleBedsideDim: () -> Unit,
    onExpandCover: () -> Unit,
    onOpenWorkDetail: () -> Unit,
    onAmbientPalette: (AmbientPalette) -> Unit,
    back: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 6.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(
            WhispIcons.Outlined.KeyboardArrowDown,
            stringResource(R.string.action_collapse_player),
            haptic = HapticKind.Tick,
            action = back,
        )
        Row(
            Modifier.weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .clickable(
                    role = Role.Button,
                    onClickLabel = "展开封面",
                    onClick = onExpandCover,
                )
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Artwork(
                image = coverImage,
                description = detail.work.title,
                modifier =
                    Modifier.size(width = 46.dp, height = 38.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .border(
                            0.5.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(9.dp),
                        ),
                sharedKey = detail.work.id.takeUnless { video },
                onAmbientPalette = onAmbientPalette,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    shortTitle(detail.work.title).ifBlank { detail.work.title },
                    style = MaterialTheme.typography.titleSmall,
                    color = Cream,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.work.artist.isNotBlank()) {
                    Text(
                        detail.work.artist,
                        style = MaterialTheme.typography.labelSmall,
                        color = Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        IconAction(
            WhispIcons.Outlined.DarkMode,
            if (bedsideDimMode) "退出床头微光" else "开启床头微光",
            tint = if (bedsideDimMode) AmberWarm else Muted,
            haptic = HapticKind.Tick,
            action = onToggleBedsideDim,
        )
        if (hasScripts) {
            IconAction(
                WhispIcons.Outlined.Description,
                if (showScript) "关闭台本" else "查看台本",
                tint = if (showScript) Rose else Muted,
                haptic = HapticKind.Tick,
                action = onToggleScript,
            )
        }
        if (video) {
            IconAction(
                if (audioOnly) WhispIcons.Outlined.Videocam else WhispIcons.Outlined.Headphones,
                if (audioOnly) "显示画面" else "只听声音",
                tint = Muted,
                haptic = HapticKind.Tick,
                action = onToggleAudioOnly,
            )
        }
        IconAction(
            WhispIcons.Outlined.Info,
            "作品详情",
            tint = Muted,
            haptic = HapticKind.Tick,
            action = onOpenWorkDetail,
        )
    }
}

@Composable
internal fun CoverTitleMeta(
    work: WorkEntity,
    titleStyle: TextStyle,
    artistStyle: TextStyle,
    onOpenWorkDetail: () -> Unit,
) {
    Text(
        shortTitle(work.title).ifBlank { work.title },
        style = titleStyle,
        color = Cream,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
            Modifier.clip(RoundedCornerShape(8.dp))
                .clickable(
                    role = Role.Button,
                    onClickLabel = "查看作品详情",
                    onClick = onOpenWorkDetail,
                ),
    )
    if (work.artist.isNotBlank()) {
        Text(
            work.artist,
            style = artistStyle,
            color = Muted,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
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
    playback: PlaybackCoordinator,
    onToggleScript: () -> Unit,
    onToggleBedsideDim: () -> Unit,
    onOpenWorkDetail: () -> Unit,
    onAmbientPalette: (AmbientPalette) -> Unit,
    back: () -> Unit,
    modifier: Modifier,
    dismissDragModifier: Modifier,
) {
    val reduced = LocalReducedMotion.current
    val coverScale by
        animateFloatAsState(
            targetValue = if (playing || reduced) 1f else 0.94f,
            animationSpec =
                if (reduced) snap()
                else
                    spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessLow,
                    ),
            label = "landscape-cover-scale",
        )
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
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val shape = RoundedCornerShape(20.dp)
                Artwork(
                    image = coverImage,
                    description = detail.work.title,
                    modifier =
                        Modifier.width(coverWidth)
                            .aspectRatio(1.25f)
                            .graphicsLayer {
                                scaleX = coverScale
                                scaleY = coverScale
                            }
                            .clip(shape)
                            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, shape),
                    sharedKey = detail.work.id.takeUnless { video },
                    onAmbientPalette = onAmbientPalette,
                )
                Spacer(Modifier.height(14.dp))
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
    onCollapseCover: (() -> Unit)? = null,
    onOpenWorkDetail: () -> Unit,
    onAmbientPalette: (AmbientPalette) -> Unit,
    back: () -> Unit,
    onFullscreen: () -> Unit,
    modifier: Modifier,
    dismissDragModifier: Modifier,
) {
    val bg = MaterialTheme.colorScheme.background
    var videoOverlayVisible by remember(track.id, showVideo) { mutableStateOf(true) }
    LaunchedEffect(showVideo, videoOverlayVisible, state.playing) {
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
                    Modifier.pointerInput(shownTrack != null) {
                        detectTapGestures(
                            onTap = { videoOverlayVisible = !videoOverlayVisible },
                            onDoubleTap = { if (shownTrack != null) onFullscreen() },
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
                                0.0f to bg.copy(alpha = .44f),
                                0.32f to Color.Transparent,
                                0.66f to bg.copy(alpha = .58f),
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
                    onCollapseCover = onCollapseCover,
                    onOpenWorkDetail = onOpenWorkDetail,
                    back = back,
                    overlayBackdrop = true,
                )
                Text(
                    shortTitle(detail.work.title).ifBlank { detail.work.title },
                    style = MaterialTheme.typography.headlineSmall,
                    color = Cream,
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
                            .clickable(
                                role = Role.Button,
                                onClickLabel = "查看作品详情",
                                onClick = onOpenWorkDetail,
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
internal fun CoverFocusPane(
    detail: WorkDetails,
    track: TrackEntity,
    coverImage: WhispImage?,
    video: Boolean,
    playing: Boolean,
    onToggleFavorite: () -> Unit,
    onOpenWorkDetail: () -> Unit,
    onAmbientPalette: (AmbientPalette) -> Unit,
    modifier: Modifier,
    dismissDragModifier: Modifier,
) {
    val reduced = LocalReducedMotion.current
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
            label = "focus-cover-scale",
        )
    val trackTitle = (if (track.order < 9999) "%02d · ".format(track.order) else "") + track.title
    BoxWithConstraints(
        modifier.testTag("subtitle-pane").then(dismissDragModifier).padding(horizontal = 28.dp),
        contentAlignment = Alignment.Center,
    ) {
        val maxCoverHeight = (maxHeight - 132.dp).coerceAtLeast(120.dp)
        val coverWidth = minOf(maxWidth, 340.dp, maxCoverHeight * 1.25f)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val shape = RoundedCornerShape(22.dp)
            Artwork(
                image = coverImage,
                description = detail.work.title,
                modifier =
                    Modifier.width(coverWidth)
                        .aspectRatio(1.25f)
                        .graphicsLayer {
                            scaleX = coverScale
                            scaleY = coverScale
                        }
                        .clip(shape)
                        .border(0.5.dp, Cream.copy(alpha = 0.14f), shape),
                sharedKey = detail.work.id.takeUnless { video },
                onAmbientPalette = onAmbientPalette,
            )
            Spacer(Modifier.height(20.dp))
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
                    color = Rose.copy(alpha = 0.88f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                IconAction(
                    if (detail.work.favorite) WhispIcons.Filled.Favorite
                    else WhispIcons.Outlined.FavoriteBorder,
                    if (detail.work.favorite) "取消收藏" else stringResource(R.string.action_favorite),
                    if (detail.work.favorite) Rose else Muted,
                    feedback = true,
                    action = onToggleFavorite,
                )
            }
        }
    }
}
