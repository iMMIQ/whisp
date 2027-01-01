// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.whisp.R
import app.whisp.data.*
import app.whisp.playback.PlaybackCoordinator
import app.whisp.playback.SleepTimer
import app.whisp.playback.TimerStartAnchor
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

internal val playbackSpeeds = listOf(0.75f, 0.85f, 0.9f, 1.0f, 1.1f, 1.25f, 1.5f, 2.0f)

internal fun formatSpeedLabel(speed: Float): String =
    when (speed) {
        1.0f -> "1x"
        2.0f -> "2x"
        else -> "${speed}x"
    }

@Composable
internal fun rememberRemainingTimerMinutes(timerEnd: Long): Int {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var nowElapsed by remember(timerEnd) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(timerEnd, lifecycle) {
        if (timerEnd <= 0L) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                nowElapsed = now
                val remainingMs = timerEnd - now
                if (remainingMs <= 0L) break
                val delayMs = ((remainingMs - 1L) % 60_000L) + 1L
                delay(delayMs.coerceAtLeast(1_000L))
            }
        }
    }
    return SleepTimer.remainingMinutes(timerEnd, nowElapsed)
}

internal data class BookmarkDraft(
    val workId: String,
    val trackId: String,
    val position: Long,
    val end: Long?,
    val title: String,
) {
    companion object {
        fun fromCue(workId: String, trackId: String, cue: Cue, offsetMs: Long): BookmarkDraft {
            val position = (cue.startMs + offsetMs).coerceAtLeast(0L)
            val end =
                cue.endMs
                    .takeIf { it < Long.MAX_VALUE }
                    ?.let { (it + offsetMs).coerceAtLeast(0L) }
                    ?.takeIf { it > position }
            return BookmarkDraft(
                workId = workId,
                trackId = trackId,
                position = position,
                end = end,
                title = cue.text,
            )
        }

        fun atPosition(
            workId: String,
            trackId: String,
            position: Long,
            title: String,
        ): BookmarkDraft = BookmarkDraft(workId, trackId, position.coerceAtLeast(0L), null, title)

        fun forLoop(
            workId: String,
            trackId: String,
            start: Long,
            end: Long,
            title: String,
        ): BookmarkDraft {
            val safeStart = start.coerceAtLeast(0L)
            val safeEnd = end.takeIf { it > safeStart }
            return BookmarkDraft(workId, trackId, safeStart, safeEnd, title)
        }

        fun forCurrentLoop(
            workId: String,
            trackId: String,
            state: PlaybackState,
            cues: List<Cue>,
            offsetMs: Long,
        ): BookmarkDraft {
            val clipStart = state.clipStartMs.coerceAtLeast(0L)
            val absStart = clipStart + state.loopStart.coerceAtLeast(0L)
            val absEnd = clipStart + state.loopEnd.coerceAtLeast(0L)
            val cueIndex = SubtitleTimeline.anchor(cues, (absStart - offsetMs).coerceAtLeast(0L))
            return forLoop(
                workId = workId,
                trackId = trackId,
                start = absStart,
                end = absEnd,
                title = cues.getOrNull(cueIndex)?.text ?: "${clock(absStart)}–${clock(absEnd)}",
            )
        }
    }
}

@Composable
internal fun PlayerQueueSheet(
    queueTracks: List<TrackEntity>,
    activeTrackId: String?,
    queueEntryKeys: List<String> = emptyList(),
    activeQueueIndex: Int = -1,
    playing: Boolean = true,
    shuffleEnabled: Boolean = false,
    onToggleShuffle: (() -> Unit)? = null,
    onMoveTrack: ((String, Int) -> Unit)? = null,
    onRemoveTrack: ((String) -> Unit)? = null,
    onSelect: (String) -> Unit,
    onMoveIndex: ((Int, Int) -> Unit)? = null,
    onRemoveIndex: ((Int) -> Unit)? = null,
    onSelectIndex: ((Int) -> Unit)? = null,
    onDismiss: () -> Unit,
    detail: WorkDetails? = null,
    onSwitchSectionTrack: ((String) -> Unit)? = null,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val sections = remember(detail?.tracks) { detail?.tracks?.let(TrackSections::groups).orEmpty() }
    val listState = rememberLazyListState()
    val haptics = rememberWhispHaptics()
    var reorderMode by remember { mutableStateOf(false) }
    val resolvedKeys =
        remember(queueTracks, queueEntryKeys) {
            if (
                queueEntryKeys.size == queueTracks.size &&
                    queueEntryKeys.distinct().size == queueTracks.size
            ) {
                queueEntryKeys
            } else {
                val seen = HashMap<String, Int>(queueTracks.size)
                queueTracks.map { track ->
                    val count = seen.getOrDefault(track.id, 0)
                    seen[track.id] = count + 1
                    if (count == 0) track.id else "${track.id}#$count"
                }
            }
        }
    val resolvedActiveIndex =
        remember(queueTracks, activeTrackId, activeQueueIndex) {
            if (activeQueueIndex in queueTracks.indices) activeQueueIndex
            else queueTracks.indexOfFirst { it.id == activeTrackId }
        }
    val activeSectionKey =
        remember(sections, activeTrackId) {
            sections.firstOrNull { section -> section.tracks.any { it.id == activeTrackId } }?.key
        }
    val remainingDurationMs =
        remember(queueTracks, resolvedActiveIndex) {
            val activeIdx = resolvedActiveIndex.coerceAtLeast(0)
            queueTracks.drop(activeIdx).sumOf { it.durationMs.coerceAtLeast(0L) }
        }
    var didInitialScroll by remember { mutableStateOf(false) }
    LaunchedEffect(queueTracks.isNotEmpty(), resolvedActiveIndex) {
        if (!didInitialScroll && queueTracks.isNotEmpty()) {
            didInitialScroll = true
            if (resolvedActiveIndex > 1)
                listState.scrollToItem((resolvedActiveIndex - 2).coerceAtLeast(0))
        }
    }
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.action_queue),
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                )
                val summary =
                    if (remainingDurationMs > 0L)
                        "${queueTracks.size} 曲 · 剩余 ${clock(remainingDurationMs)}"
                    else "${queueTracks.size} 曲"
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall.tnum,
                    color = ext.textSecondary,
                )
            }
            if (onToggleShuffle != null && queueTracks.size > 1) {
                IconAction(
                    WhispIcons.Outlined.Shuffle,
                    if (shuffleEnabled) "关闭随机播放" else "开启随机播放",
                    tint = if (shuffleEnabled) ext.accent else ext.textSecondary,
                    haptic = HapticKind.Tick,
                ) {
                    if (!shuffleEnabled) reorderMode = false
                    onToggleShuffle()
                }
            }
            if (onMoveTrack != null && !shuffleEnabled && queueTracks.size > 1) {
                IconAction(
                    WhispIcons.Outlined.SwapVert,
                    if (reorderMode) "完成排序" else "调整队列顺序",
                    tint = if (reorderMode) ext.accent else ext.textSecondary,
                    haptic = HapticKind.Tick,
                ) {
                    reorderMode = !reorderMode
                }
            }
        }
        if (sections.size > 1 && onSwitchSectionTrack != null) {
            LazyRow(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                contentPadding = PaddingValues(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sections, key = { it.key }) { section ->
                    FilterChip(
                        selected = section.key == activeSectionKey,
                        onClick = {
                            if (section.key != activeSectionKey) {
                                haptics.tick()
                                onSwitchSectionTrack(section.tracks.first().id)
                                dismiss()
                            }
                        },
                        label = {
                            Text(
                                "${section.title} (${section.tracks.size})",
                                style = MaterialTheme.typography.labelMedium.tnum,
                            )
                        },
                    )
                }
            }
        }
        val canMove = onMoveIndex != null || onMoveTrack != null
        val canRemove = onRemoveIndex != null || onRemoveTrack != null
        LaunchedEffect(queueTracks.size, shuffleEnabled) {
            if (queueTracks.size <= 1 || shuffleEnabled) reorderMode = false
        }
        val showReorder = reorderMode && canMove && !shuffleEnabled && queueTracks.size > 1
        val rowHeightPx = with(LocalDensity.current) { 54.dp.toPx() }
        var draggingKey by remember { mutableStateOf<String?>(null) }
        var dragAccumulatedY by remember { mutableFloatStateOf(0f) }
        val latestKeys by rememberUpdatedState(resolvedKeys)
        val latestTracks by rememberUpdatedState(queueTracks)
        LaunchedEffect(showReorder) {
            if (!showReorder) {
                draggingKey = null
                dragAccumulatedY = 0f
            }
        }
        if (showReorder) {
            Text(
                "按住右侧手柄上下拖动排序，或点击移除",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().heightIn(max = 500.dp).navigationBarsPadding(),
        ) {
            items(queueTracks.size, key = { resolvedKeys[it] }) { index ->
                val item = queueTracks[index]
                val itemKey = resolvedKeys[index]
                val isDragging = showReorder && draggingKey == itemKey
                DisposableEffect(itemKey) {
                    onDispose {
                        if (draggingKey == itemKey) {
                            draggingKey = null
                            dragAccumulatedY = 0f
                        }
                    }
                }
                val isActive =
                    if (resolvedActiveIndex in queueTracks.indices) index == resolvedActiveIndex
                    else item.id == activeTrackId
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (reduced || isDragging) Modifier else Modifier.animateItem())
                        .zIndex(if (isDragging) 1f else 0f)
                        .graphicsLayer {
                            if (isDragging) {
                                translationY = dragAccumulatedY
                                scaleX = 1.02f
                                scaleY = 1.02f
                            }
                        }
                        .padding(end = if (showReorder) 10.dp else 0.dp)
                        .semantics {
                            if (showReorder) {
                                val actions = buildList {
                                    if (index > 0) {
                                        add(
                                            CustomAccessibilityAction("上移曲目") {
                                                if (onMoveIndex != null) onMoveIndex(index, -1)
                                                else onMoveTrack?.invoke(item.id, -1)
                                                true
                                            },
                                        )
                                    }
                                    if (index < queueTracks.lastIndex) {
                                        add(
                                            CustomAccessibilityAction("下移曲目") {
                                                if (onMoveIndex != null) onMoveIndex(index, 1)
                                                else onMoveTrack?.invoke(item.id, 1)
                                                true
                                            },
                                        )
                                    }
                                }
                                if (actions.isNotEmpty()) customActions = actions
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        TrackRow(
                            track = item,
                            active = isActive,
                            playing = isActive && playing,
                        ) {
                            haptics.tick()
                            if (onSelectIndex != null) onSelectIndex(index) else onSelect(item.id)
                            dismiss()
                        }
                    }
                    if (showReorder) {
                        Box(
                            Modifier.size(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isDragging) ext.accent.copy(alpha = 0.16f)
                                    else Color.Transparent,
                                )
                                .pointerInput(itemKey, rowHeightPx, showReorder) {
                                    var dragIdx = -1
                                    try {
                                        detectDragGestures(
                                            onDragStart = {
                                                dragIdx = latestKeys.indexOf(itemKey)
                                                draggingKey = itemKey
                                                dragAccumulatedY = 0f
                                                haptics.tick()
                                            },
                                            onDragEnd = {
                                                dragIdx = -1
                                                if (draggingKey == itemKey) {
                                                    draggingKey = null
                                                    dragAccumulatedY = 0f
                                                }
                                            },
                                            onDragCancel = {
                                                dragIdx = -1
                                                if (draggingKey == itemKey) {
                                                    draggingKey = null
                                                    dragAccumulatedY = 0f
                                                }
                                            },
                                            onDrag = { change, dragAmount ->
                                                change.consume()
                                                if (dragIdx !in latestTracks.indices) {
                                                    dragIdx = latestKeys.indexOf(itemKey)
                                                }
                                                if (dragIdx in latestTracks.indices) {
                                                    val maxUp =
                                                        if (dragIdx == 0) 0f
                                                        else -rowHeightPx * 1.25f
                                                    val maxDown =
                                                        if (dragIdx == latestTracks.lastIndex) 0f
                                                        else rowHeightPx * 1.25f
                                                    dragAccumulatedY =
                                                        (dragAccumulatedY + dragAmount.y).coerceIn(
                                                            maxUp,
                                                            maxDown,
                                                        )
                                                    while (
                                                        dragAccumulatedY >= rowHeightPx &&
                                                            dragIdx < latestTracks.lastIndex
                                                    ) {
                                                        if (onMoveIndex != null) {
                                                            onMoveIndex(dragIdx, 1)
                                                        } else {
                                                            onMoveTrack?.invoke(item.id, 1)
                                                        }
                                                        dragIdx++
                                                        dragAccumulatedY -= rowHeightPx
                                                        haptics.tick()
                                                    }
                                                    while (
                                                        dragAccumulatedY <= -rowHeightPx &&
                                                            dragIdx > 0
                                                    ) {
                                                        if (onMoveIndex != null) {
                                                            onMoveIndex(dragIdx, -1)
                                                        } else {
                                                            onMoveTrack?.invoke(item.id, -1)
                                                        }
                                                        dragIdx--
                                                        dragAccumulatedY += rowHeightPx
                                                        haptics.tick()
                                                    }
                                                    val nextMaxUp =
                                                        if (dragIdx == 0) 0f
                                                        else -rowHeightPx * 1.25f
                                                    val nextMaxDown =
                                                        if (dragIdx == latestTracks.lastIndex) 0f
                                                        else rowHeightPx * 1.25f
                                                    dragAccumulatedY =
                                                        dragAccumulatedY.coerceIn(
                                                            nextMaxUp,
                                                            nextMaxDown,
                                                        )
                                                }
                                            },
                                        )
                                    } finally {
                                        if (draggingKey == itemKey) {
                                            draggingKey = null
                                            dragAccumulatedY = 0f
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                WhispIcons.Outlined.DragHandle,
                                contentDescription = "拖动排序",
                                tint = if (isDragging) ext.accent else ext.textSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        if (canRemove && queueTracks.size > 1) {
                            IconAction(
                                WhispIcons.Outlined.Close,
                                "从队列移除",
                                ext.textSecondary,
                                haptic = HapticKind.Tick,
                            ) {
                                if (onRemoveIndex != null) onRemoveIndex(index)
                                else onRemoveTrack?.invoke(item.id)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayerFragmentsSheet(
    detail: WorkDetails,
    track: TrackEntity,
    state: PlaybackState,
    markA: Long,
    shownTrack: TrackEntity?,
    cues: List<Cue>,
    trackOffsetMs: Long = 0L,
    bookmarks: List<BookmarkEntity>,
    playback: PlaybackCoordinator,
    onDeleteBookmark: (BookmarkEntity) -> Unit,
    onAddBookmarkToPlaylist: ((BookmarkEntity) -> Unit)? = null,
    haptics: WhispHaptics,
    onCreateBookmark: (BookmarkDraft) -> Unit,
    onOpenInlineAb: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.action_fragments),
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.weight(1f),
            )
            if (shownTrack != null) {
                TextButton(
                    onClick = {
                        onOpenInlineAb()
                        dismiss()
                    },
                ) {
                    Text("页内 A–B 条")
                }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 500.dp).navigationBarsPadding()) {
            item(key = "loop-controls") {
                Column(
                    Modifier.padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (state.loopStart >= 0 || markA >= 0) {
                        WhispCardRow(
                            radius = 14.dp,
                            color = ext.accent.copy(alpha = 0.12f),
                            border = ext.accent.copy(alpha = 0.28f),
                            padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Text(
                                if (state.loopStart >= 0)
                                    "${clock(state.loopStart)} — ${clock(state.loopEnd)}"
                                else "起点 ${clock(markA)}",
                                color = ext.accent,
                                style = MaterialTheme.typography.titleMedium.tnum,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = playback::clearLoop) { Text("取消循环") }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                playback.markLoopStart()
                                haptics.tick()
                            },
                            enabled = shownTrack != null,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text("设起点")
                        }
                        OutlinedButton(
                            onClick = { if (playback.markLoopEnd()) haptics.confirm() },
                            enabled = shownTrack != null && markA >= 0,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text("设终点")
                        }
                    }
                    val canSaveBookmarks = !detail.work.id.startsWith("external|")
                    if (
                        canSaveBookmarks && state.loopStart >= 0L && state.loopEnd > state.loopStart
                    ) {
                        FilledTonalButton(
                            onClick = {
                                onCreateBookmark(
                                    BookmarkDraft.forCurrentLoop(
                                        detail.work.id,
                                        track.id,
                                        state,
                                        cues,
                                        trackOffsetMs,
                                    ),
                                )
                                dismiss()
                            },
                            enabled = shownTrack != null,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Icon(WhispIcons.Outlined.Repeat, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("将当前 A–B 存为循环片段")
                        }
                    }
                    if (canSaveBookmarks) {
                        FilledTonalButton(
                            onClick = {
                                val position =
                                    state.clipStartMs.coerceAtLeast(0L) +
                                        playback.currentPosition().coerceAtLeast(0L)
                                val cueIndex =
                                    SubtitleTimeline.anchor(
                                        cues,
                                        (position - trackOffsetMs).coerceAtLeast(0),
                                    )
                                onCreateBookmark(
                                    BookmarkDraft.atPosition(
                                        detail.work.id,
                                        track.id,
                                        position,
                                        cues.getOrNull(cueIndex)?.text ?: track.title,
                                    ),
                                )
                                dismiss()
                            },
                            enabled = shownTrack != null,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Icon(WhispIcons.Outlined.BookmarkAdd, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("保存当前位置")
                        }
                    } else {
                        Text(
                            "外部文件仅支持临时 A–B 循环，不支持保存片段到作品库",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
            if (bookmarks.isEmpty()) {
                item(key = "empty-fragments") {
                    Text(
                        "暂无片段",
                        color = ext.textSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
                    )
                }
            }
            items(bookmarks, key = { it.id }) { item ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            haptics.tick()
                            playback.playBookmark(detail, item)
                            dismiss()
                        }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            clock(item.positionMs),
                            color = ext.accent,
                            style = MaterialTheme.typography.labelLarge.tnum,
                        )
                        item.endMs?.let { end ->
                            Text(
                                "→ ${clock(end)}",
                                color = ext.textSecondary,
                                style = MaterialTheme.typography.labelSmall.tnum,
                            )
                        }
                    }
                    Text(
                        item.title,
                        Modifier.weight(1f).padding(horizontal = 14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ext.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.endMs != null) {
                        IconAction(
                            WhispIcons.Outlined.Repeat,
                            "循环播放片段",
                            ext.textSecondary,
                            haptic = HapticKind.Tick,
                        ) {
                            playback.playBookmark(detail, item, repeat = true)
                            dismiss()
                        }
                    }
                    onAddBookmarkToPlaylist?.let { addToPlaylist ->
                        IconAction(
                            WhispIcons.AutoMirrored.Outlined.QueueMusic,
                            "加入歌单",
                            ext.textSecondary,
                            haptic = HapticKind.Tick,
                        ) {
                            dismiss()
                            addToPlaylist(item)
                        }
                    }
                    IconAction(
                        WhispIcons.Outlined.DeleteOutline,
                        "删除片段",
                        ext.textSecondary,
                        haptic = HapticKind.Tick,
                    ) {
                        onDeleteBookmark(item)
                    }
                }
            }
        }
    }
}

private val BedsideTimerPresets = listOf(15, 30, 45, 60)
private val TimerExtendOptions = listOf(5, 10, 15)

@Composable
private fun SleepTimerDial(
    minutes: Int,
    activeRemainingMs: Long,
    onMinutesChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val haptics = rememberWhispHaptics()
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val minVal = 5
    val maxVal = 120
    val targetFraction = ((minutes - minVal).toFloat() / (maxVal - minVal)).coerceIn(0f, 1f)
    val animatedFraction by
        animateFloatAsState(
            targetValue = targetFraction,
            animationSpec =
                if (reduced) snap()
                else
                    spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMedium,
                    ),
            label = "sleep-dial-arc",
        )
    val currentMinutes by rememberUpdatedState(minutes)
    val currentOnChange by rememberUpdatedState(onMinutesChange)

    fun angleToMinutes(offset: Offset, size: Size): Int {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val deg =
            (atan2((offset.y - cy).toDouble(), (offset.x - cx).toDouble()) * 180.0 / PI).toFloat()
        // Arc runs from 150° clockwise through 270° (top) to 390° (30°), sweep = 240°.
        val normalized = ((deg - 150f) % 360f + 360f) % 360f
        val fraction =
            when {
                normalized <= 240f -> normalized / 240f
                normalized > 300f -> 0f
                else -> 1f
            }
        val raw = minVal + fraction * (maxVal - minVal)
        return ((raw / 5f).roundToInt() * 5).coerceIn(minVal, maxVal)
    }

    Box(modifier.size(196.dp), contentAlignment = Alignment.Center) {
        Canvas(
            Modifier.fillMaxSize()
                .pointerInput(haptics) {
                    detectTapGestures { pos ->
                        val next =
                            angleToMinutes(pos, Size(size.width.toFloat(), size.height.toFloat()))
                        if (next != currentMinutes) {
                            haptics.tick()
                            currentOnChange(next)
                        }
                    }
                }
                .pointerInput(haptics) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val next =
                            angleToMinutes(
                                change.position,
                                Size(size.width.toFloat(), size.height.toFloat()),
                            )
                        if (next != currentMinutes) {
                            haptics.tick()
                            currentOnChange(next)
                        }
                    }
                },
        ) {
            val strokePx = 11.dp.toPx()
            val inset = strokePx / 2f + 10.dp.toPx()
            val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
            val topLeft = Offset(inset, inset)
            val startAngle = 150f
            val totalSweep = 240f
            val activeSweep = totalSweep * animatedFraction

            // Subtle tick marks along the outer perimeter
            val radius = arcSize.width / 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            for (step in 0..23) {
                val deg = startAngle + (step / 23f) * totalSweep
                val rad = deg * (PI / 180.0)
                val major = step % 4 == 0
                val inner = radius - strokePx * 0.9f
                val outer = inner - if (major) 6.dp.toPx() else 3.dp.toPx()
                drawLine(
                    color = ext.textSecondary.copy(alpha = if (major) 0.42f else 0.22f),
                    start =
                        Offset(
                            center.x + (cos(rad) * inner).toFloat(),
                            center.y + (sin(rad) * inner).toFloat(),
                        ),
                    end =
                        Offset(
                            center.x + (cos(rad) * outer).toFloat(),
                            center.y + (sin(rad) * outer).toFloat(),
                        ),
                    strokeWidth = if (major) 1.5.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            drawArc(
                color = trackColor,
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            drawArc(
                color = ext.accent,
                startAngle = startAngle,
                sweepAngle = activeSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            // Thumb knob
            val thumbRad = (startAngle + activeSweep) * (PI / 180.0)
            val thumbCenter =
                Offset(
                    center.x + (cos(thumbRad) * radius).toFloat(),
                    center.y + (sin(thumbRad) * radius).toFloat(),
                )
            drawCircle(color = ext.onAccent, radius = 9.dp.toPx(), center = thumbCenter)
            drawCircle(color = ext.accent, radius = 6.5.dp.toPx(), center = thumbCenter)
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (activeRemainingMs > 0L) {
                Text(
                    "倒计时",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.accent,
                )
                Text(
                    clock(activeRemainingMs),
                    style = MaterialTheme.typography.headlineMedium.tnum,
                    color = ext.textPrimary,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "拖动调节 · ${minutes}分",
                    style = MaterialTheme.typography.labelSmall.tnum,
                    color = ext.textSecondary,
                )
            } else {
                Text(
                    minutes.toString(),
                    style = MaterialTheme.typography.displaySmall.tnum,
                    color = ext.textPrimary,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "分钟后停止",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.textSecondary,
                )
            }
        }
    }
}

@Composable
internal fun SleepTimerDialog(
    timerEnd: Long,
    stopAfterTrack: Boolean,
    sleepFadeSeconds: Int = 15,
    shakeExtendTimer: Boolean = false,
    bedsideDimMode: Boolean = false,
    timerStartAnchor: TimerStartAnchor? = null,
    haptics: WhispHaptics,
    onSelectMinutes: (Int) -> Unit,
    onExtendMinutes: (Int) -> Unit,
    onStopAfterTrack: (Boolean) -> Unit,
    onSelectFadeSeconds: ((Int) -> Unit)? = null,
    onToggleShakeExtend: ((Boolean) -> Unit)? = null,
    onToggleBedsideDim: ((Boolean) -> Unit)? = null,
    onJumpToStartAnchor: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var remainingMsNow by
        remember(timerEnd) {
            mutableLongStateOf(
                if (timerEnd > 0L) (timerEnd - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                else 0L,
            )
        }
    LaunchedEffect(timerEnd, lifecycle) {
        if (timerEnd <= 0L) {
            remainingMsNow = 0L
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val left = (timerEnd - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                remainingMsNow = left
                if (left <= 0L) break
                // SleepTimerDial displays MM:SS precision while this modal sheet is visible;
                // repeatOnLifecycle(RESUMED) stops ticking as soon as the sheet closes or pauses.
                delay(1_000L)
            }
        }
    }
    val remainingMin = SleepTimer.remainingMinutes(timerEnd, timerEnd - remainingMsNow)
    val hasActiveTimer = remainingMin > 0 || remainingMsNow > 0L || stopAfterTrack
    var dialMinutes by rememberSaveable {
        mutableIntStateOf(
            if (remainingMin > 0) ((remainingMin + 2) / 5 * 5).coerceIn(5, 120) else 30,
        )
    }
    var showPreferences by rememberSaveable { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var customMinutesText by remember { mutableStateOf("") }

    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.action_sleep_timer),
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (remainingMsNow > 0L) {
                    Text(
                        if (remainingMsNow < 60_000L) "剩余 ${clock(remainingMsNow)}"
                        else "剩余约 $remainingMin 分钟",
                        style = MaterialTheme.typography.labelLarge.tnum,
                        color = ext.accent,
                    )
                } else if (stopAfterTrack) {
                    Text(
                        "播完当前曲目后停",
                        style = MaterialTheme.typography.labelLarge,
                        color = ext.accent,
                    )
                }
            }

            SleepTimerDial(
                minutes = dialMinutes,
                activeRemainingMs = remainingMsNow,
                onMinutesChange = { dialMinutes = it },
            )

            Button(
                onClick = {
                    onSelectMinutes(dialMinutes)
                    haptics.confirm()
                    dismiss()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    if (remainingMsNow > 0L) "重设为 $dialMinutes 分钟" else "开始 $dialMinutes 分钟定时",
                    style = MaterialTheme.typography.titleSmall.tnum,
                )
            }

            if (remainingMin > 0) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TimerExtendOptions.forEach { mins ->
                        OutlinedButton(
                            onClick = {
                                onExtendMinutes(mins)
                                haptics.tick()
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp),
                        ) {
                            Text("+$mins 分钟", style = MaterialTheme.typography.labelLarge.tnum)
                        }
                    }
                }
            }

            // 4 large quick bedside preset pills (preserves "15 分钟" test label)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BedsideTimerPresets.forEach { minutes ->
                    val selected = dialMinutes == minutes && remainingMsNow == 0L
                    FilledTonalButton(
                        onClick = {
                            onSelectMinutes(minutes)
                            haptics.confirm()
                            dismiss()
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp),
                        colors =
                            if (selected)
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = ext.accentContainer,
                                    contentColor = ext.accent,
                                )
                            else ButtonDefaults.filledTonalButtonColors(),
                    ) {
                        Text(
                            "$minutes 分钟",
                            style = MaterialTheme.typography.labelLarge.tnum,
                            maxLines = 1,
                        )
                    }
                }
            }

            WhispCardRow(
                radius = 16.dp,
                color =
                    if (stopAfterTrack) ext.accent.copy(alpha = 0.16f)
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                border =
                    if (stopAfterTrack) ext.accent.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.outlineVariant,
                padding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                onClick = {
                    if (submitted) return@WhispCardRow
                    submitted = true
                    onStopAfterTrack(!stopAfterTrack)
                    haptics.confirm()
                    dismiss()
                },
            ) {
                Icon(
                    WhispIcons.Outlined.MusicOff,
                    null,
                    tint = if (stopAfterTrack) ext.accent else ext.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "播完当前曲目后停止",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (stopAfterTrack) ext.accent else ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (stopAfterTrack) {
                    Icon(
                        WhispIcons.Outlined.Check,
                        null,
                        tint = ext.accent,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (timerStartAnchor != null && onJumpToStartAnchor != null) {
                OutlinedButton(
                    onClick = {
                        haptics.confirm()
                        onJumpToStartAnchor()
                        dismiss()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(WhispIcons.Outlined.History, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "回到定时起点（${clock(timerStartAnchor.positionMs)}）",
                        style = MaterialTheme.typography.labelLarge.tnum,
                    )
                }
            }

            // Collapsible lower-frequency preferences & custom minutes input
            val chevronAngle by
                animateFloatAsState(
                    if (showPreferences) 180f else 0f,
                    tween(if (reduced) 0 else 200),
                    label = "timer-pref-chevron",
                )
            WhispCard(
                radius = 16.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                padding = PaddingValues(0.dp),
                spacing = 0.dp,
            ) {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            haptics.tick()
                            showPreferences = !showPreferences
                        }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "自定义时长与睡眠偏好",
                            style = MaterialTheme.typography.titleSmall,
                            color = ext.textPrimary,
                        )
                        val prefSummary = buildList {
                            add("淡出 ${sleepFadeSeconds}秒")
                            if (shakeExtendTimer) add("摇晃延长")
                            if (bedsideDimMode) add("床头微光")
                        }
                            .joinToString(" · ")
                        Text(
                            prefSummary,
                            style = MaterialTheme.typography.labelSmall.tnum,
                            color = ext.textSecondary,
                        )
                    }
                    Icon(
                        WhispIcons.Outlined.KeyboardArrowDown,
                        contentDescription = if (showPreferences) "收起偏好" else "展开偏好",
                        tint = ext.textSecondary,
                        modifier = Modifier.graphicsLayer { rotationZ = chevronAngle },
                    )
                }
                WhispExpandVisibility(showPreferences) {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val parsedCustom =
                                customMinutesText.trim().toIntOrNull()?.takeIf { it in 1..180 }
                            OutlinedTextField(
                                value = customMinutesText,
                                onValueChange = { raw ->
                                    customMinutesText = raw.filter(Char::isDigit).take(3)
                                },
                                label = { Text("自定义（1–180 分钟）") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                            )
                            FilledTonalButton(
                                enabled = parsedCustom != null,
                                onClick = {
                                    parsedCustom?.let { mins ->
                                        onSelectMinutes(mins)
                                        haptics.confirm()
                                        dismiss()
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text("设定")
                            }
                        }
                        onSelectFadeSeconds?.let { selectFade ->
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "淡出时长",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = ext.textSecondary,
                                )
                                WhispSegmentedRow(
                                    options = SupportedSleepFadeSeconds,
                                    selected = sleepFadeSeconds,
                                    onSelect = selectFade,
                                    label = { "${it}秒" },
                                    modifier = Modifier.weight(1f),
                                    tnum = true,
                                )
                            }
                        }
                        onToggleShakeExtend?.let { toggleShake ->
                            WhispToggleRow(
                                label = "摇一摇延长 15 分钟",
                                subtitle = "定时期间轻晃手机延长 15 分钟",
                                checked = shakeExtendTimer,
                                onCheckedChange = toggleShake,
                            )
                        }
                        onToggleBedsideDim?.let { toggleDim ->
                            WhispToggleRow(
                                label = "床头微光模式",
                                subtitle = "降低屏幕亮度并叠加暖色遮罩",
                                checked = bedsideDimMode,
                                onCheckedChange = toggleDim,
                            )
                        }
                    }
                }
            }

            if (hasActiveTimer) {
                OutlinedButton(
                    onClick = {
                        if (stopAfterTrack) onStopAfterTrack(false)
                        if (timerEnd > 0L || !stopAfterTrack) onSelectMinutes(0)
                        haptics.tick()
                        dismiss()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("取消定时", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
internal fun SaveBookmarkDialog(
    draft: BookmarkDraft,
    haptics: WhispHaptics,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    var title by
        rememberSaveable(draft.trackId, draft.position, draft.end) { mutableStateOf(draft.title) }
    var submitted by remember(draft) { mutableStateOf(false) }
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "保存片段",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (draft.end != null) "${clock(draft.position)}–${clock(draft.end)}"
                    else clock(draft.position),
                    style = MaterialTheme.typography.labelLarge.tnum,
                    color = ext.accent,
                )
            }
            WhispTextField(title, { title = it }, label = "名称", singleLine = false, maxLines = 3)
            WhispSheetFooter(
                confirmLabel = "保存",
                onCancel = dismiss,
                onConfirm = {
                    if (submitted) return@WhispSheetFooter
                    submitted = true
                    onSave(title)
                    haptics.confirm()
                    dismiss()
                },
            )
        }
    }
}

@Composable
private fun BentoQuickTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    accent: Color = whispColors.accent,
    onClick: () -> Unit,
) {
    val ext = whispColors
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(18.dp)
    val bg =
        if (active) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerLow
    val border =
        if (active) accent.copy(alpha = 0.42f) else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier
            .whispPressScale(interaction)
            .clip(shape)
            .background(bg)
            .border(0.5.dp, border, shape)
            .clickable(interactionSource = interaction, indication = ripple(), onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Icon(
                icon,
                null,
                tint = if (active) accent else ext.textSecondary,
                modifier = Modifier.size(20.dp),
            )
            if (active) {
                Text(
                    "已开",
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = if (active) accent else ext.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = ext.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun PlayerMoreSheet(
    context: Context,
    currentSpeed: Float,
    audioOutputLabel: String = "切换蓝牙耳机或系统输出设备",
    bedsideDimMode: Boolean = false,
    nightDynamics: Boolean = false,
    hasSubtitles: Boolean,
    hasWorkSubtitles: Boolean = hasSubtitles,
    onSpeedChange: (Float) -> Unit,
    onToggleBedsideDim: () -> Unit,
    onToggleNightDynamics: () -> Unit = {},
    onOpenDetail: (() -> Unit)?,
    onSubtitleTune: () -> Unit,
    onSubtitlePicker: () -> Unit,
    onSubtitleSearch: () -> Unit,
    onPreciseSeek: () -> Unit,
    onPreferences: () -> Unit,
    onRestart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        @Composable
        fun actionRow(icon: ImageVector, title: String, subtitle: String, action: () -> Unit) {
            WhispSheetRow(icon = icon, title = title, subtitle = subtitle) {
                action()
                dismiss()
            }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BentoQuickTile(
                        icon = WhispIcons.Outlined.DarkMode,
                        title = if (bedsideDimMode) "床头微光" else "床头微光模式",
                        subtitle = if (bedsideDimMode) "点击退出低蓝光" else "低亮暖色常亮",
                        active = bedsideDimMode,
                        accent = ext.warm,
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.tick()
                        onToggleBedsideDim()
                        dismiss()
                    }
                    BentoQuickTile(
                        icon = WhispIcons.Outlined.GraphicEq,
                        title = "夜间防炸耳",
                        subtitle = if (nightDynamics) "柔化峰值保护双耳" else "点击开启柔化",
                        active = nightDynamics,
                        accent = ext.accent,
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.tick()
                        onToggleNightDynamics()
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BentoQuickTile(
                        icon = WhispIcons.Outlined.Headphones,
                        title = "音频输出",
                        subtitle = audioOutputLabel,
                        active = false,
                        accent = ext.secondaryAccent,
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.tick()
                        openAudioOutput(context)
                        dismiss()
                    }
                    BentoQuickTile(
                        icon = WhispIcons.Outlined.Tune,
                        title = stringResource(R.string.label_playback_settings),
                        subtitle = "音效、步长与隐私",
                        active = false,
                        accent = ext.secondaryAccent,
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.tick()
                        onPreferences()
                        dismiss()
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    stringResource(R.string.label_playback_speed),
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
                PlaybackSpeedChips(currentSpeed, onSpeedChange)
            }
            Spacer(Modifier.height(4.dp))
            onOpenDetail?.let { openDetail ->
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Info,
                    title = "查看作品详情",
                    subtitle = "简介、声优、标签、台本与特典",
                ) {
                    onDismiss()
                    openDetail()
                }
            }
            if (hasWorkSubtitles) {
                actionRow(
                    WhispIcons.Outlined.Search,
                    "搜索台词",
                    "按关键词检索当前曲目或整部作品字幕",
                    onSubtitleSearch,
                )
            }
            if (hasSubtitles) {
                actionRow(
                    WhispIcons.Outlined.Subtitles,
                    "字幕微调",
                    "边看实时字幕边调本曲偏移、字号与排版",
                    onSubtitleTune,
                )
            }
            actionRow(
                WhispIcons.Outlined.Translate,
                "字幕轨与双语对照",
                "切换字幕文件或叠加第二语言字幕",
                onSubtitlePicker,
            )
            actionRow(WhispIcons.Outlined.AvTimer, "精确跳转", "在当前位置前后 30 秒内按秒微调", onPreciseSeek)
            actionRow(WhispIcons.Outlined.Replay, "从头播放", "回到作品首曲开头重新收听", onRestart)
            Spacer(Modifier.navigationBarsPadding().height(8.dp))
        }
    }
}

private val PreciseSeekSteps =
    listOf(-5_000L to "−5 秒", -1_000L to "−1 秒", 1_000L to "+1 秒", 5_000L to "+5 秒")

@Composable
internal fun PreciseSeekDialog(
    trackId: String,
    duration: Long,
    canSeek: Boolean,
    initialPosition: () -> Long,
    onSeek: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val initial =
        remember(trackId, duration) { initialPosition() }.coerceIn(0, duration.coerceAtLeast(0))
    var target by remember(trackId, duration) { mutableLongStateOf(initial) }
    val start = remember(trackId, duration) { (initial - 30_000).coerceAtLeast(0) }
    val end =
        remember(trackId, duration) {
            (initial + 30_000).coerceAtMost(duration).coerceAtLeast(start + 1)
        }
    val haptics = rememberWhispHaptics()
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "精确跳转",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${clock(start)} – ${clock(end)}",
                    style = MaterialTheme.typography.labelMedium.tnum,
                    color = ext.textSecondary,
                )
            }
            Text(
                clock(target),
                style = MaterialTheme.typography.headlineLarge.tnum,
                color = ext.accent,
            )
            SyncedSlider(
                value = target.toFloat(),
                range = start.toFloat()..end.toFloat(),
                onPreview = { target = it.toLong() },
                debounceCommitMs = 0L,
            ) {
                target = it.toLong()
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PreciseSeekSteps.forEach { (delta, label) ->
                    FilledTonalButton(
                        onClick = {
                            target = (target + delta).coerceIn(start, end)
                            haptics.tick()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(label, style = MaterialTheme.typography.labelMedium.tnum)
                    }
                }
            }
            WhispSheetFooter(
                confirmLabel = "跳转",
                confirmEnabled = canSeek && duration > 0,
                onCancel = dismiss,
                onConfirm = {
                    onSeek(target)
                    haptics.confirm()
                    dismiss()
                },
            )
        }
    }
}
