// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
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

/** Subtitle auto-scroll policy: animate only single-step transitions while visible. */
internal object SubtitleFollow {
    fun animate(previous: Int, current: Int, visible: Boolean, reducedMotion: Boolean): Boolean =
        !reducedMotion &&
            visible &&
            previous >= 0 &&
            previous != current &&
            abs(current - previous) <= 1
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
    val scriptIds = remember(scripts) { scripts.map { it.id } }
    var selectedId by
        rememberSaveable(scriptIds) {
            mutableStateOf(preferredId ?: scripts.first().id)
        }
    LaunchedEffect(preferredId) {
        if (preferredId != null && scripts.any { it.id == preferredId }) {
            selectedId = preferredId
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
                        color = Rose,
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
                                    color = Cream.copy(alpha = 0.92f),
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
) {
    if (
        subtitles.cues.isEmpty() &&
            track.subtitleId == null &&
            subtitles.embeddedSubtitle.isNotBlank() &&
            activeTrackId == track.id
    ) {
        Box(
            modifier.testTag("subtitle-pane").verticalScroll(rememberScrollState()).padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                subtitles.embeddedSubtitle,
                color = Cream,
                fontSize = subtitleSize.sp,
                lineHeight = (subtitleSize + 10).sp,
                textAlign = TextAlign.Center,
            )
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
                fallbackPosition,
                subtitles.trackOffsetMs,
                scrubPreviewState,
            ) {
                derivedStateOf(structuralEqualityPolicy()) {
                    val pos =
                        scrubPreviewState.value
                            ?: if (activeTrackId == track.id) timeline.value else fallbackPosition
                    val position = (pos - subtitles.trackOffsetMs).coerceAtLeast(0)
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
        LaunchedEffect(dragging) { if (dragging) following = false }
        LaunchedEffect(subtitles.followSignal) {
            if (subtitles.followSignal > 0) following = true
        }
        BoxWithConstraints(modifier.testTag("subtitle-pane"), contentAlignment = Alignment.Center) {
            val inset = maxHeight * .24f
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
                        tween(180, easing = FastOutSlowInEasing),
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
                            color = Rose,
                            strokeWidth = 2.dp,
                        )
                    subtitles.error != null ->
                        FilledTonalButton(onClick = { playback.subtitles.retry(track.id) }) {
                            Text("重试字幕", fontSize = 15.sp)
                        }
                    else -> Text("暂无字幕", color = Muted.copy(alpha = 0.7f), fontSize = 16.sp)
                }
            } else {
                val cueShape = remember { RoundedCornerShape(14.dp) }
                LazyColumn(
                    Modifier.fillMaxSize()
                        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                        .drawWithContent {
                            drawContent()
                            val edgePx = 40.dp.toPx().coerceAtMost(size.height * 0.22f)
                            val frac =
                                (edgePx / size.height.coerceAtLeast(1f)).coerceIn(0.01f, 0.25f)
                            drawRect(
                                brush =
                                    Brush.verticalGradient(
                                        0f to Color.Transparent,
                                        frac to Color.Black,
                                        1f - frac to Color.Black,
                                        1f to Color.Transparent,
                                    ),
                                blendMode = BlendMode.DstIn,
                            )
                        },
                    state = list,
                    contentPadding =
                        PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = inset,
                            bottom = maxHeight * .65f,
                        ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(effectiveDisplay, key = { index, _ -> index }) { index, cue ->
                        val isActive = index == active
                        val distance = if (active >= 0) abs(index - active) else 0
                        val targetColor =
                            when {
                                isActive -> Cream
                                active >= 0 && index < active ->
                                    when {
                                        distance == 1 -> Muted.copy(alpha = 0.48f)
                                        distance == 2 -> Muted.copy(alpha = 0.36f)
                                        else -> Muted.copy(alpha = 0.26f)
                                    }
                                else ->
                                    when {
                                        distance <= 1 -> Muted.copy(alpha = 0.72f)
                                        distance == 2 -> Muted.copy(alpha = 0.54f)
                                        else -> Muted.copy(alpha = 0.38f)
                                    }
                            }
                        val color by
                            animateColorAsState(
                                targetColor,
                                tween(if (reduced) 0 else 160),
                                label = "subtitle-highlight",
                            )
                        val highlightAlphaState =
                            animateFloatAsState(
                                if (isActive) 0.12f else 0f,
                                tween(if (reduced) 0 else 180),
                                label = "subtitle-bg",
                            )
                        val focusScaleState =
                            animateFloatAsState(
                                if (isActive && !reduced) 1.035f else 1f,
                                tween(if (reduced) 0 else 180, easing = FastOutSlowInEasing),
                                label = "subtitle-scale",
                            )
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(cueShape)
                                .drawBehind {
                                    val alpha = highlightAlphaState.value
                                    if (alpha > 0.001f) drawRect(Rose.copy(alpha = alpha))
                                }
                                .combinedClickable(
                                    hapticFeedbackEnabled = LocalTouchFeedback.current,
                                    onClickLabel = "跳转到这句",
                                    onClick = { onDirectSeek(cue.toCue()) },
                                    onLongClickLabel = "字幕操作",
                                    onLongClick = { onLongPress(cue.toCue()) },
                                )
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                                .graphicsLayer {
                                    val s = focusScaleState.value
                                    scaleX = s
                                    scaleY = s
                                },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                cue.text,
                                color = color,
                                fontSize = subtitleSize.sp,
                                lineHeight = (subtitleSize + 10).sp,
                                fontWeight =
                                    if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().testTag("subtitle-$index"),
                            )
                            if (!cue.secondaryText.isNullOrBlank()) {
                                Text(
                                    cue.secondaryText,
                                    color =
                                        if (isActive) Lavender.copy(alpha = 0.88f)
                                        else color.copy(alpha = 0.62f),
                                    fontSize = (subtitleSize - 4).coerceAtLeast(13).sp,
                                    lineHeight = (subtitleSize + 3).sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
                                )
                            }
                        }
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
                        .clickable(onClickLabel = "跟随当前播放字幕") { following = true }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.clip(pillShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .border(0.5.dp, Rose.copy(alpha = 0.35f), pillShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            WhispIcons.Outlined.MyLocation,
                            null,
                            tint = Rose,
                            modifier = Modifier.size(16.dp),
                        )
                        Text("回到当前", style = MaterialTheme.typography.labelMedium, color = Cream)
                    }
                }
            }
        }
    }
}
