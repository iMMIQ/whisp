// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class PlaylistAddRequest(
    val workId: String,
    val trackIds: List<String>,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val label: String? = null,
)

@Composable
internal fun AddToPlaylistSheet(
    graph: AppGraph,
    request: PlaylistAddRequest,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val playlists by graph.library.playlists.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()
    var newName by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }

    suspend fun performAddTo(playlistId: String, playlistName: String, dismiss: () -> Unit) {
        if (request.trackIds.size == 1 && (request.startMs != null || request.label != null)) {
            graph.library.addToPlaylist(
                playlistId = playlistId,
                workId = request.workId,
                trackId = request.trackIds.first(),
                startMs = request.startMs,
                endMs = request.endMs,
                label = request.label,
            )
        } else {
            graph.library.addTracksToPlaylist(playlistId, request.workId, request.trackIds)
        }
        haptics.confirm()
        graph.messages.tryEmit("已加入「$playlistName」")
        dismiss()
    }

    fun addTo(playlistId: String, playlistName: String, dismiss: () -> Unit) {
        scope.launchGuarded(
            onBusy = { creating = it },
            onError = { graph.messages.tryEmit(it.message ?: "加入歌单失败") },
        ) {
            performAddTo(playlistId, playlistName, dismiss)
        }
    }

    WhispSheet(onDismissRequest = { if (!creating) onDismiss() }, dismissible = !creating) { dismiss
        ->
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("加入歌单", style = MaterialTheme.typography.headlineSmall, color = ext.textPrimary)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WhispTextField(
                    value = newName,
                    onValueChange = { newName = it.take(80) },
                    label = "新建歌单（如：睡前助眠）",
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    enabled = !creating && newName.isNotBlank(),
                    onClick = {
                        val title = newName.trim()
                        scope.launchGuarded(
                            onBusy = { creating = it },
                            onError = { graph.messages.tryEmit(it.message ?: "创建歌单失败") },
                        ) {
                            val id = graph.library.createPlaylist(title)
                            newName = ""
                            performAddTo(id, title, dismiss)
                        }
                    },
                    modifier = Modifier.heightIn(min = 52.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("新建")
                }
            }
            if (playlists.isEmpty()) {
                Text(
                    "输入名称创建第一个跨作品助眠歌单",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    itemsIndexed(playlists, key = { _, item -> item.id }) { _, pl ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(enabled = !creating) { addTo(pl.id, pl.name, dismiss) }
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(
                                image = pl.coverId?.let { WhispImage.Asset(it) },
                                description = null,
                                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
                            )
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(
                                    pl.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = ext.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${pl.itemCount} 条",
                                    style = MaterialTheme.typography.bodySmall.tnum,
                                    color = ext.textSecondary,
                                )
                            }
                            Icon(WhispIcons.Outlined.Add, null, tint = ext.accent)
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun BatchAddWorksToPlaylistSheet(
    graph: AppGraph,
    workIds: List<String>,
    onDone: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val playlists by graph.library.playlists.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    suspend fun performAddAllTo(playlistId: String, playlistName: String, dismiss: () -> Unit) {
        val editionPref = graph.settings.settingsUpdates.first().editionPreference
        val tracksByWork =
            withContext(Dispatchers.IO) {
                chunkedQuery(workIds) { graph.library.dao.tracksForWorks(it) }.groupBy { it.workId }
            }
        var totalTracks = 0
        workIds.forEach { workId ->
            val trackIds =
                TrackSections.groups(tracksByWork[workId].orEmpty(), editionPref)
                    .flatMap { it.tracks }
                    .map { it.id }
            if (trackIds.isNotEmpty()) {
                graph.library.addTracksToPlaylist(playlistId, workId, trackIds)
                totalTracks += trackIds.size
            }
        }
        haptics.confirm()
        graph.messages.tryEmit("已将 $totalTracks 首曲目加入「$playlistName」")
        dismiss()
        onDone()
    }

    fun addAllTo(playlistId: String, playlistName: String, dismiss: () -> Unit) {
        scope.launchGuarded(
            onBusy = { busy = it },
            onError = { graph.messages.tryEmit(it.message ?: "批量加入歌单失败") },
        ) {
            performAddAllTo(playlistId, playlistName, dismiss)
        }
    }

    WhispSheet(onDismissRequest = { if (!busy) onDismiss() }, dismissible = !busy) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "将 ${workIds.size} 部作品加入歌单",
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WhispTextField(
                    value = newName,
                    onValueChange = { newName = it.take(80) },
                    label = "新建歌单",
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    enabled = !busy && newName.isNotBlank(),
                    onClick = {
                        val title = newName.trim()
                        scope.launchGuarded(
                            onBusy = { busy = it },
                            onError = { graph.messages.tryEmit(it.message ?: "创建歌单失败") },
                        ) {
                            val id = graph.library.createPlaylist(title)
                            newName = ""
                            performAddAllTo(id, title, dismiss)
                        }
                    },
                    modifier = Modifier.heightIn(min = 52.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("新建")
                }
            }
            if (playlists.isNotEmpty()) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    itemsIndexed(playlists, key = { _, item -> item.id }) { _, pl ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(enabled = !busy) { addAllTo(pl.id, pl.name, dismiss) }
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(
                                image = pl.coverId?.let { WhispImage.Asset(it) },
                                description = null,
                                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
                            )
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(
                                    pl.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = ext.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${pl.itemCount} 条",
                                    style = MaterialTheme.typography.bodySmall.tnum,
                                    color = ext.textSecondary,
                                )
                            }
                            Icon(WhispIcons.Outlined.Add, null, tint = ext.accent)
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private data class ResolvedPlaylistItem(
    val item: PlaylistItemEntity,
    val track: TrackEntity?,
    val work: WorkEntity?,
)

@Composable
internal fun PlaylistDetailSheet(
    graph: AppGraph,
    playlist: PlaylistSummary,
    onPlay: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val rawItemsState by
        remember(playlist.id) { graph.library.observePlaylistItems(playlist.id) }
            .collectAsStateWithLifecycle(initialValue = null)
    val resolvedState by
        produceState<List<ResolvedPlaylistItem>?>(null, playlist.id, rawItemsState) {
            val rawItems = rawItemsState ?: return@produceState
            value =
                if (rawItems.isEmpty()) emptyList()
                else
                    withContext(Dispatchers.IO) {
                        val tracks =
                            chunkedQuery(rawItems.map { it.trackId }.distinct()) {
                                    graph.library.dao.tracksByIds(it)
                                }
                                .associateBy { it.id }
                        val works =
                            chunkedQuery(rawItems.map { it.workId }.distinct()) {
                                    graph.library.dao.worksByIds(it)
                                }
                                .associateBy { it.id }
                        rawItems.map { item ->
                            ResolvedPlaylistItem(item, tracks[item.trackId], works[item.workId])
                        }
                    }
        }
    val resolved = resolvedState.orEmpty()
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()
    var renaming by remember { mutableStateOf(false) }
    var renameText by remember(playlist.id) { mutableStateOf(playlist.name) }
    var confirmingDelete by remember { mutableStateOf(false) }
    var reorderMode by remember { mutableStateOf(false) }

    if (confirmingDelete) {
        WhispConfirmDialog(
            title = "删除歌单",
            message = "删除歌单「${playlist.name}」？不会删除原作品与本地文件。",
            confirmLabel = "删除",
            onConfirm = {
                confirmingDelete = false
                scope.launch {
                    graph.library.deletePlaylist(playlist.id)
                    onDismiss()
                }
            },
            onDismiss = { confirmingDelete = false },
        )
        return
    }

    if (renaming) {
        WhispTextInputDialog(
            title = "重命名歌单",
            value = renameText,
            onValueChange = { renameText = it },
            confirmLabel = "保存",
            onConfirm = { next ->
                renaming = false
                scope.launch { graph.library.renamePlaylist(playlist.id, next) }
            },
            onDismiss = { renaming = false },
        )
    }

    val rowHeightPx = with(LocalDensity.current) { 64.dp.toPx() }
    var draggingItemId by remember(playlist.id) { mutableStateOf<String?>(null) }
    var dragAccumulatedY by remember(playlist.id) { mutableFloatStateOf(0f) }
    var localOrder by remember(playlist.id) { mutableStateOf<List<ResolvedPlaylistItem>?>(null) }
    val moveMutex = remember(playlist.id) { Mutex() }
    var inFlightMoves by remember(playlist.id) { mutableIntStateOf(0) }
    val displayItems = if (reorderMode) localOrder ?: resolved else resolved
    val latestDisplayItems by rememberUpdatedState(displayItems)

    LaunchedEffect(reorderMode, playlist.id) {
        if (!reorderMode) {
            draggingItemId = null
            dragAccumulatedY = 0f
            localOrder = null
        }
    }
    LaunchedEffect(resolved, draggingItemId, inFlightMoves) {
        if (draggingItemId != null || inFlightMoves > 0) return@LaunchedEffect
        val currentLocal = localOrder ?: return@LaunchedEffect
        if (resolved.map { it.item.id } == currentLocal.map { it.item.id }) {
            localOrder = null
        } else {
            delay(600L)
            if (draggingItemId == null && inFlightMoves == 0) {
                localOrder = null
            }
        }
    }

    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    playlist.name,
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (resolvedState == null) "${playlist.itemCount} 条曲目/片段"
                    else "${displayItems.size} 条曲目/片段",
                    style = MaterialTheme.typography.bodySmall.tnum,
                    color = ext.textSecondary,
                )
            }
            if (displayItems.size > 1) {
                IconAction(
                    WhispIcons.Outlined.SwapVert,
                    if (reorderMode) "完成排序" else "调整顺序",
                    tint = if (reorderMode) ext.accent else ext.textSecondary,
                    haptic = HapticKind.Tick,
                ) {
                    val nextMode = !reorderMode
                    reorderMode = nextMode
                    if (!nextMode) {
                        draggingItemId = null
                        dragAccumulatedY = 0f
                        localOrder = null
                    }
                }
            }
            IconAction(
                WhispIcons.Outlined.Description,
                "重命名歌单",
                ext.textSecondary,
                haptic = HapticKind.Tick,
            ) {
                renameText = playlist.name
                renaming = true
            }
            IconAction(
                WhispIcons.Outlined.DeleteOutline,
                "删除歌单",
                MaterialTheme.colorScheme.error,
                haptic = HapticKind.Tick,
            ) {
                confirmingDelete = true
            }
        }
        if (resolved.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        haptics.confirm()
                        graph.playback.playPlaylist(playlist.id)
                        dismiss()
                        onPlay()
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(WhispIcons.Filled.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("顺序播放", fontWeight = FontWeight.SemiBold)
                }
                FilledTonalButton(
                    onClick = {
                        haptics.confirm()
                        graph.playback.playPlaylist(playlist.id, shuffle = true)
                        dismiss()
                        onPlay()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(WhispIcons.Outlined.Shuffle, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("随机")
                }
            }
        }
        if (reorderMode && resolved.size > 1) {
            Text(
                "按住右侧手柄上下拖动即可调整顺序",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        if (resolvedState == null) {
            Box(
                Modifier.fillMaxWidth().padding(vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    Modifier.size(22.dp),
                    color = ext.accent,
                    strokeWidth = 2.dp,
                )
            }
        } else if (displayItems.isEmpty()) {
            Text(
                "歌单为空，可在作品曲目或书签中选择「加入歌单」",
                style = MaterialTheme.typography.bodyMedium,
                color = ext.textSecondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
            )
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).navigationBarsPadding(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(displayItems, key = { _, entry -> entry.item.id }) { idx, entry ->
                    val isDragging = reorderMode && draggingItemId == entry.item.id
                    DisposableEffect(entry.item.id) {
                        onDispose {
                            if (draggingItemId == entry.item.id) {
                                draggingItemId = null
                                dragAccumulatedY = 0f
                            }
                        }
                    }
                    WhispCardRow(
                        modifier =
                            Modifier.then(
                                    if (reduced || isDragging) Modifier else Modifier.animateItem(),
                                )
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer {
                                    if (isDragging) {
                                        translationY = dragAccumulatedY
                                        scaleX = 1.02f
                                        scaleY = 1.02f
                                    }
                                }
                                .semantics {
                                    if (reorderMode) {
                                        val actions = buildList {
                                            if (idx > 0) {
                                                add(
                                                    CustomAccessibilityAction("上移") {
                                                        graph.scope.launch {
                                                            withContext(NonCancellable) {
                                                                moveMutex.withLock {
                                                                    graph.library.movePlaylistItem(
                                                                        playlist.id,
                                                                        entry.item.id,
                                                                        -1,
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        true
                                                    },
                                                )
                                            }
                                            if (idx < displayItems.lastIndex) {
                                                add(
                                                    CustomAccessibilityAction("下移") {
                                                        graph.scope.launch {
                                                            withContext(NonCancellable) {
                                                                moveMutex.withLock {
                                                                    graph.library.movePlaylistItem(
                                                                        playlist.id,
                                                                        entry.item.id,
                                                                        1,
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        true
                                                    },
                                                )
                                            }
                                        }
                                        if (actions.isNotEmpty()) customActions = actions
                                    }
                                },
                        radius = 14.dp,
                        border =
                            if (isDragging) ext.accent.copy(alpha = 0.5f)
                            else MaterialTheme.colorScheme.outlineVariant,
                        padding =
                            PaddingValues(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 6.dp),
                        onClick =
                            if (!reorderMode) {
                                {
                                    haptics.tick()
                                    graph.playback.playPlaylist(
                                        playlist.id,
                                        startItemId = entry.item.id,
                                    )
                                    dismiss()
                                    onPlay()
                                }
                            } else null,
                    ) {
                        Artwork(
                            image = entry.work?.coverId?.let { WhispImage.Asset(it) },
                            description = null,
                            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
                        )
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(
                                entry.item.label?.takeIf(String::isNotBlank)
                                    ?: entry.track?.title
                                    ?: "曲目",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ext.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitleParts = buildList {
                                entry.work?.let { add(shortTitle(it.title).ifBlank { it.title }) }
                                if (entry.item.startMs != null) {
                                    val range =
                                        if (entry.item.endMs != null)
                                            "${clock(entry.item.startMs)}–${clock(entry.item.endMs)}"
                                        else clock(entry.item.startMs)
                                    add(range)
                                }
                            }
                            if (subtitleParts.isNotEmpty()) {
                                Text(
                                    subtitleParts.joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall.tnum,
                                    color = ext.textSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (reorderMode) {
                            Box(
                                Modifier.size(44.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (isDragging) ext.accent.copy(alpha = 0.16f)
                                        else Color.Transparent,
                                    )
                                    .pointerInput(entry.item.id, rowHeightPx, reorderMode) {
                                        try {
                                            detectDragGestures(
                                                onDragStart = {
                                                    localOrder = latestDisplayItems
                                                    draggingItemId = entry.item.id
                                                    dragAccumulatedY = 0f
                                                    haptics.tick()
                                                },
                                                onDragEnd = {
                                                    if (draggingItemId == entry.item.id) {
                                                        draggingItemId = null
                                                        dragAccumulatedY = 0f
                                                    }
                                                },
                                                onDragCancel = {
                                                    if (draggingItemId == entry.item.id) {
                                                        draggingItemId = null
                                                        dragAccumulatedY = 0f
                                                    }
                                                },
                                                onDrag = { change, dragAmount ->
                                                    change.consume()
                                                    val curList = localOrder ?: latestDisplayItems
                                                    val curIdx = curList.indexOfFirst {
                                                        it.item.id == entry.item.id
                                                    }
                                                    if (curIdx >= 0) {
                                                        val maxUp =
                                                            if (curIdx == 0) 0f
                                                            else -rowHeightPx * 1.25f
                                                        val maxDown =
                                                            if (curIdx == curList.lastIndex) 0f
                                                            else rowHeightPx * 1.25f
                                                        dragAccumulatedY =
                                                            (dragAccumulatedY + dragAmount.y)
                                                                .coerceIn(maxUp, maxDown)
                                                        val delta =
                                                            when {
                                                                dragAccumulatedY >= rowHeightPx &&
                                                                    curIdx < curList.lastIndex -> 1
                                                                dragAccumulatedY <= -rowHeightPx &&
                                                                    curIdx > 0 -> -1
                                                                else -> 0
                                                            }
                                                        if (delta != 0) {
                                                            val nextIdx = curIdx + delta
                                                            val mutable = curList.toMutableList()
                                                            val moved = mutable.removeAt(curIdx)
                                                            mutable.add(nextIdx, moved)
                                                            localOrder = mutable
                                                            val nextMaxUp =
                                                                if (nextIdx == 0) 0f
                                                                else -rowHeightPx * 1.25f
                                                            val nextMaxDown =
                                                                if (nextIdx == mutable.lastIndex) 0f
                                                                else rowHeightPx * 1.25f
                                                            dragAccumulatedY =
                                                                (dragAccumulatedY -
                                                                        delta * rowHeightPx)
                                                                    .coerceIn(
                                                                        nextMaxUp,
                                                                        nextMaxDown,
                                                                    )
                                                            haptics.tick()
                                                            inFlightMoves++
                                                            graph.scope.launch {
                                                                try {
                                                                    withContext(NonCancellable) {
                                                                        moveMutex.withLock {
                                                                            graph.library
                                                                                .movePlaylistItem(
                                                                                    playlist.id,
                                                                                    entry.item.id,
                                                                                    delta,
                                                                                )
                                                                        }
                                                                    }
                                                                } finally {
                                                                    withContext(
                                                                        Dispatchers.Main.immediate +
                                                                            NonCancellable,
                                                                    ) {
                                                                        inFlightMoves =
                                                                            (inFlightMoves - 1)
                                                                                .coerceAtLeast(0)
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                },
                                            )
                                        } finally {
                                            if (draggingItemId == entry.item.id) {
                                                draggingItemId = null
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
                        } else {
                            IconAction(
                                WhispIcons.Outlined.Close,
                                "移出歌单",
                                ext.textSecondary,
                                haptic = HapticKind.Tick,
                            ) {
                                graph.scope.launch {
                                    withContext(NonCancellable) {
                                        graph.library.removePlaylistItem(playlist.id, entry.item.id)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.navigationBarsPadding().height(6.dp))
    }
}
