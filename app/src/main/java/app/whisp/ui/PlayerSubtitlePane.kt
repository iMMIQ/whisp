// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import app.whisp.playback.PlaybackCoordinator
import kotlin.math.abs

/**
 * Subtitle auto-scroll policy: smoothly glide across nearby visible cues and snap distant seeks.
 */
internal object SubtitleFollow {
    fun animate(previous: Int, current: Int, visible: Boolean, reducedMotion: Boolean): Boolean =
        !reducedMotion &&
            visible &&
            previous >= 0 &&
            previous != current &&
            abs(current - previous) <= 4
}

@Composable
internal fun EmbeddedScriptPane(
    scripts: List<AttachmentEntity>,
    preferredId: String?,
    graph: AppGraph,
    encoding: String,
    fontSizeSp: Int,
    modifier: Modifier,
) {
    val ext = whispColors
    val scriptIds = remember(scripts) { scripts.map { it.id } }
    var selectedId by
        rememberSaveable(scriptIds) { mutableStateOf(preferredId ?: scripts.first().id) }
    var lastAppliedPreferredId by rememberSaveable(scriptIds) { mutableStateOf(preferredId) }
    LaunchedEffect(preferredId) {
        if (preferredId != lastAppliedPreferredId) {
            lastAppliedPreferredId = preferredId
            if (preferredId != null && scripts.any { it.id == preferredId }) {
                selectedId = preferredId
            }
        }
    }
    val selected = scripts.firstOrNull { it.id == selectedId } ?: scripts.first()
    val listState = key(selected.id) { rememberLazyListState() }
    val decoded = rememberDecodedAssetText(selected.id, encoding, graph, "台本读取失败")

    Column(modifier.testTag("script-pane")) {
        if (scripts.size > 1) {
            LazyRow(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(scripts, key = { it.id }) { item ->
                    FilterChip(
                        selected = item.id == selected.id,
                        onClick = { selectedId = item.id },
                        label = {
                            Text(
                                item.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 160.dp),
                            )
                        },
                    )
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                decoded.loading ->
                    CircularProgressIndicator(
                        Modifier.size(24.dp),
                        color = ext.accent,
                        strokeWidth = 2.dp,
                    )
                decoded.error != null ->
                    Text(
                        decoded.error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                decoded.chunks != null ->
                    SelectionContainer {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                        ) {
                            itemsIndexed(decoded.chunks, key = { idx, _ -> idx }) { _, chunk ->
                                Text(
                                    chunk,
                                    fontSize = (fontSizeSp - 2).coerceIn(14, 26).sp,
                                    lineHeight = (fontSizeSp + 8).coerceIn(22, 38).sp,
                                    color = ext.textPrimary.copy(alpha = 0.92f),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlayerSubtitles(
    track: TrackEntity,
    activeTrackId: String?,
    subtitles: PlayerSubtitleViewState,
    subtitleSize: Int,
    fallbackPosition: Long,
    scrubPreviewState: State<Long?>,
    playback: PlaybackCoordinator,
    onDirectSeek: (Cue) -> Unit,
    onLongPress: (Cue) -> Unit,
    modifier: Modifier,
    alignLeft: Boolean = true,
    clipStartMs: Long = 0L,
    onOpenSearch: (() -> Unit)? = null,
    onOpenTune: (() -> Unit)? = null,
) {
    val ext = whispColors
    if (
        subtitles.cues.isEmpty() &&
            track.subtitleId == null &&
            activeTrackId == track.id &&
            (subtitles.hasEmbeddedSubtitles || subtitles.embeddedSubtitle.isNotBlank())
    ) {
        Box(
            modifier.testTag("subtitle-pane").verticalScroll(rememberScrollState()).padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (subtitles.embeddedSubtitle.isNotBlank()) {
                Text(
                    subtitles.embeddedSubtitle,
                    color = ext.textPrimary,
                    fontSize = subtitleSize.sp,
                    lineHeight = (subtitleSize + 10).sp,
                    textAlign = if (alignLeft) TextAlign.Start else TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        return
    }
    // Collecting positionMs & reading scrubPreviewState inside PlayerSubtitles isolates
    // high-frequency ticks and seek-bar drags from recomposing PlayerControls or PlayerPage.
    val timeline = playback.positionMs.collectAsStateWithLifecycle()
    key(track.id) {
        val previewing by
            remember(scrubPreviewState) { derivedStateOf { scrubPreviewState.value != null } }
        val cueState by
            remember(
                subtitles.cues,
                track.id,
                activeTrackId,
                clipStartMs,
                fallbackPosition,
                subtitles.trackOffsetMs,
                scrubPreviewState,
            ) {
                derivedStateOf(structuralEqualityPolicy()) {
                    val pos =
                        scrubPreviewState.value?.let { it + clipStartMs }
                            ?: if (activeTrackId == track.id) timeline.value + clipStartMs
                            else fallbackPosition
                    val position = pos - subtitles.trackOffsetMs
                    SubtitleTimeline.anchor(subtitles.cues, position) to
                        SubtitleTimeline.current(subtitles.cues, position)
                }
            }
        val effectiveDisplay =
            remember(subtitles.cues, subtitles.displayCues) {
                if (subtitles.displayCues.size == subtitles.cues.size) subtitles.displayCues
                else subtitles.cues.map { DisplayCue(it.startMs, it.endMs, it.text) }
            }
        val (anchor, active) = cueState
        val list = rememberLazyListState()
        val reduced = LocalReducedMotion.current
        var previousAnchor by remember { mutableIntStateOf(-1) }
        val dragging by list.interactionSource.collectIsDraggedAsState()
        var following by remember { mutableStateOf(true) }
        var prePreviewScroll by remember { mutableStateOf<Pair<Int, Int>?>(null) }
        LaunchedEffect(dragging) { if (dragging) following = false }
        LaunchedEffect(subtitles.followSignal) {
            if (subtitles.followSignal > 0) {
                following = true
                prePreviewScroll = null
            }
        }
        LaunchedEffect(previewing) {
            if (previewing) {
                if (!following && prePreviewScroll == null) {
                    prePreviewScroll =
                        list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                }
            } else {
                val restore = prePreviewScroll
                prePreviewScroll = null
                if (!following && restore != null) {
                    list.scrollToItem(restore.first, restore.second)
                }
            }
        }
        val canDepthBlur = Build.VERSION.SDK_INT >= 31 && !reduced && following && !dragging
        BoxWithConstraints(modifier.testTag("subtitle-pane"), contentAlignment = Alignment.Center) {
            val inset = maxHeight * .22f
            val effectiveFollowing = following || previewing
            LaunchedEffect(
                anchor,
                effectiveFollowing,
                effectiveDisplay,
                inset,
                reduced,
                previewing,
            ) {
                if (!effectiveFollowing) {
                    previousAnchor = -1
                    return@LaunchedEffect
                }
                if (anchor < 0) return@LaunchedEffect
                val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == anchor }
                val animate =
                    !previewing &&
                        SubtitleFollow.animate(previousAnchor, anchor, item != null, reduced)
                previousAnchor = anchor
                if (animate && item != null) {
                    list.animateScrollBy(
                        item.offset.toFloat(),
                        spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                    )
                } else {
                    list.scrollToItem(anchor)
                }
            }
            if (effectiveDisplay.isEmpty()) {
                when {
                    subtitles.loading ->
                        CircularProgressIndicator(
                            Modifier.size(24.dp),
                            color = ext.accent,
                            strokeWidth = 2.dp,
                        )
                    subtitles.error != null ->
                        FilledTonalButton(onClick = { playback.subtitles.retry(track.id) }) {
                            Text("重试字幕", fontSize = 15.sp)
                        }
                    else ->
                        Text(
                            "暂无字幕",
                            color = ext.textSecondary.copy(alpha = 0.7f),
                            fontSize = 16.sp,
                        )
                }
            } else {
                val cueShape = remember { RoundedCornerShape(16.dp) }
                val textAlign = if (alignLeft) TextAlign.Start else TextAlign.Center
                val colAlign = if (alignLeft) Alignment.Start else Alignment.CenterHorizontally
                val scaleOrigin =
                    if (alignLeft) TransformOrigin(0f, 0.5f) else TransformOrigin(0.5f, 0.5f)
                val density = LocalDensity.current
                val nearBlurEffect =
                    remember(density) {
                        if (Build.VERSION.SDK_INT >= 31) {
                            val px = with(density) { 0.85.dp.toPx() }
                            BlurEffect(px, px, TileMode.Decal)
                        } else null
                    }
                val farBlurEffect =
                    remember(density) {
                        if (Build.VERSION.SDK_INT >= 31) {
                            val px = with(density) { 1.6.dp.toPx() }
                            BlurEffect(px, px, TileMode.Decal)
                        } else null
                    }
                LazyColumn(
                    Modifier.fillMaxSize()
                        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                        .drawWithCache {
                            val edgePx = 42.dp.toPx().coerceAtMost(size.height * 0.22f)
                            val frac =
                                (edgePx / size.height.coerceAtLeast(1f)).coerceIn(0.01f, 0.25f)
                            val fadeBrush =
                                Brush.verticalGradient(
                                    0f to Color.Transparent,
                                    frac to Color.Black,
                                    1f - frac to Color.Black,
                                    1f to Color.Transparent,
                                )
                            onDrawWithContent {
                                drawContent()
                                drawRect(brush = fadeBrush, blendMode = BlendMode.DstIn)
                            }
                        },
                    state = list,
                    contentPadding =
                        PaddingValues(
                            start = if (alignLeft) 18.dp else 16.dp,
                            end = 18.dp,
                            top = inset,
                            bottom = maxHeight * .65f,
                        ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(effectiveDisplay, key = { index, _ -> index }) { index, cue ->
                        val hasActive = active >= 0
                        val isActive = index == active
                        val isPast = hasActive && index < active
                        val distanceBucket =
                            if (hasActive) abs(index - active).coerceAtMost(3) else 0
                        val blurEffect =
                            if (canDepthBlur && !isActive && hasActive) {
                                when (distanceBucket) {
                                    3 -> farBlurEffect
                                    2 -> nearBlurEffect
                                    else -> null
                                }
                            } else null
                        SubtitleCueRow(
                            index = index,
                            cue = cue,
                            isActive = isActive,
                            isPast = isPast,
                            distanceBucket = distanceBucket,
                            blurEffect = blurEffect,
                            subtitleSize = subtitleSize,
                            alignLeft = alignLeft,
                            textAlign = textAlign,
                            colAlign = colAlign,
                            scaleOrigin = scaleOrigin,
                            cueShape = cueShape,
                            reduced = reduced,
                            onDirectSeek = onDirectSeek,
                            onLongPress = onLongPress,
                        )
                    }
                }
            }
            // Quick floating subtitle tools (search & live tune) at bottom-start.
            if (
                effectiveDisplay.isNotEmpty() &&
                    !previewing &&
                    (onOpenSearch != null || onOpenTune != null)
            ) {
                Row(
                    Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    onOpenTune?.let { openTune ->
                        SubtitleQuickPill(
                            icon = WhispIcons.Outlined.Tune,
                            label = "微调",
                            onClick = openTune,
                        )
                    }
                    onOpenSearch?.let { openSearch ->
                        SubtitleQuickPill(
                            icon = WhispIcons.Outlined.Search,
                            label = "搜词",
                            onClick = openSearch,
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = !following && !previewing && effectiveDisplay.isNotEmpty(),
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 10.dp),
                enter =
                    fadeIn(tween(if (reduced) 0 else 150)) +
                        slideInVertically(tween(if (reduced) 0 else 150)) { it / 2 },
                exit =
                    fadeOut(tween(if (reduced) 0 else 120)) +
                        slideOutVertically(tween(if (reduced) 0 else 120)) { it / 2 },
            ) {
                val pillShape = RoundedCornerShape(999.dp)
                Box(
                    Modifier.heightIn(min = 48.dp)
                        .clip(pillShape)
                        .semantics { contentDescription = "跟随字幕" }
                        .clickable(onClickLabel = "跟随当前播放字幕") { following = true }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.whispGlassSurface(
                                shape = pillShape,
                                borderColor = ext.accent.copy(alpha = 0.40f),
                            )
                            .padding(horizontal = 13.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            WhispIcons.Outlined.MyLocation,
                            null,
                            tint = ext.accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            "回到当前",
                            style = MaterialTheme.typography.labelMedium,
                            color = ext.textPrimary,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SubtitleCueRow(
    index: Int,
    cue: DisplayCue,
    isActive: Boolean,
    isPast: Boolean,
    distanceBucket: Int,
    blurEffect: RenderEffect?,
    subtitleSize: Int,
    alignLeft: Boolean,
    textAlign: TextAlign,
    colAlign: Alignment.Horizontal,
    scaleOrigin: TransformOrigin,
    cueShape: Shape,
    reduced: Boolean,
    onDirectSeek: (Cue) -> Unit,
    onLongPress: (Cue) -> Unit,
) {
    val ext = whispColors
    val targetColor =
        when {
            isActive -> ext.textPrimary
            isPast ->
                when (distanceBucket) {
                    1 -> ext.textSecondary.copy(alpha = 0.52f)
                    2 -> ext.textSecondary.copy(alpha = 0.36f)
                    else -> ext.textSecondary.copy(alpha = 0.26f)
                }
            else ->
                when {
                    distanceBucket <= 1 -> ext.textSecondary.copy(alpha = 0.76f)
                    distanceBucket == 2 -> ext.textSecondary.copy(alpha = 0.54f)
                    else -> ext.textSecondary.copy(alpha = 0.38f)
                }
        }
    val color by
        animateColorAsState(
            targetColor,
            tween(if (reduced) 0 else 180),
            label = "subtitle-highlight",
        )
    val highlightAlphaState =
        animateFloatAsState(
            if (isActive) (if (ext.isDark) 0.13f else 0.10f) else 0f,
            tween(if (reduced) 0 else 200),
            label = "subtitle-bg",
        )
    val focusScaleState =
        animateFloatAsState(
            if (isActive && !reduced) 1.04f else 1f,
            if (reduced) snap()
            else
                spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            label = "subtitle-scale",
        )
    Column(
        Modifier.fillMaxWidth()
            .clip(cueShape)
            .drawBehind {
                val alpha = highlightAlphaState.value
                if (alpha > 0.001f) {
                    drawRect(ext.accent.copy(alpha = alpha))
                    if (alignLeft) {
                        val barW = 3.dp.toPx()
                        val padV = 8.dp.toPx()
                        drawRoundRect(
                            color = ext.accent.copy(alpha = (alpha * 5.8f).coerceAtMost(0.95f)),
                            topLeft = Offset(4.dp.toPx(), padV),
                            size = Size(barW, (size.height - padV * 2f).coerceAtLeast(barW)),
                            cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                        )
                    }
                }
            }
            .combinedClickable(
                hapticFeedbackEnabled = LocalTouchFeedback.current,
                onClickLabel = "跳转到这句",
                onClick = { onDirectSeek(cue.toCue()) },
                onLongClickLabel = "字幕操作",
                onLongClick = { onLongPress(cue.toCue()) },
            )
            .padding(
                start = if (alignLeft) 16.dp else 14.dp,
                end = 14.dp,
                top = 8.dp,
                bottom = 8.dp,
            )
            .graphicsLayer {
                val s = focusScaleState.value
                transformOrigin = scaleOrigin
                scaleX = s
                scaleY = s
                renderEffect = blurEffect
            },
        horizontalAlignment = colAlign,
    ) {
        Text(
            cue.text,
            color = color,
            fontSize = subtitleSize.sp,
            lineHeight = (subtitleSize + 10).sp,
            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
            textAlign = textAlign,
            modifier = Modifier.fillMaxWidth().testTag("subtitle-$index"),
        )
        if (!cue.secondaryText.isNullOrBlank()) {
            Text(
                cue.secondaryText,
                color =
                    if (isActive) ext.secondaryAccent.copy(alpha = 0.90f)
                    else color.copy(alpha = 0.65f),
                fontSize = (subtitleSize - 4).coerceAtLeast(13).sp,
                lineHeight = (subtitleSize + 3).sp,
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun SubtitleQuickPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    Box(
        Modifier.heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable {
                haptics.tick()
                onClick()
            }
            .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.whispGlassSurface(
                    shape = CircleShape,
                    tint =
                        if (ext.isDark)
                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
                        else MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                )
                .padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(icon, null, tint = ext.textSecondary, modifier = Modifier.size(15.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
        }
    }
}
