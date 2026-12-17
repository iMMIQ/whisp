// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
    val playlists by graph.library.playlists.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()
    var newName by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }

    fun addTo(playlistId: String, playlistName: String, dismiss: () -> Unit) {
        scope.launchGuarded(onError = { graph.messages.tryEmit(it.message ?: "加入歌单失败") }) {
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
    }

    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("加入歌单", style = MaterialTheme.typography.headlineSmall, color = Cream)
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
                            addTo(id, title, dismiss)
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
                    color = Muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    itemsIndexed(playlists, key = { _, item -> item.id }) { _, pl ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { addTo(pl.id, pl.name, dismiss) }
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
                                    color = Cream,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${pl.itemCount} 条",
                                    style = MaterialTheme.typography.bodySmall.tnum,
                                    color = Muted,
                                )
                            }
                            Icon(WhispIcons.Outlined.Add, null, tint = Rose)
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
    val rawItems by
        remember(playlist.id) { graph.library.observePlaylistItems(playlist.id) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
    val resolvedState by
        produceState<List<ResolvedPlaylistItem>?>(null, rawItems) {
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

    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    playlist.name,
                    style = MaterialTheme.typography.headlineSmall,
                    color = Cream,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${resolved.size} 条曲目/片段",
                    style = MaterialTheme.typography.bodySmall.tnum,
                    color = Muted,
                )
            }
            if (resolved.size > 1) {
                IconAction(
                    WhispIcons.Outlined.SwapVert,
                    if (reorderMode) "完成排序" else "调整顺序",
                    tint = if (reorderMode) Rose else Muted,
                    haptic = HapticKind.Tick,
                ) {
                    reorderMode = !reorderMode
                }
            }
            IconAction(
                WhispIcons.Outlined.Description,
                "重命名歌单",
                Muted,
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
        if (resolvedState == null && rawItems.isNotEmpty()) {
            Box(
                Modifier.fillMaxWidth().padding(vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), color = Rose, strokeWidth = 2.dp)
            }
        } else if (resolved.isEmpty()) {
            Text(
                "歌单为空，可在作品曲目或书签中选择「加入歌单」",
                style = MaterialTheme.typography.bodyMedium,
                color = Muted,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
            )
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).navigationBarsPadding(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(resolved, key = { _, entry -> entry.item.id }) { idx, entry ->
                    WhispCardRow(
                        radius = 14.dp,
                        padding =
                            PaddingValues(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                        onClick = {
                            haptics.tick()
                            graph.playback.playPlaylist(playlist.id, startItemId = entry.item.id)
                            dismiss()
                            onPlay()
                        },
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
                                color = Cream,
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
                                    color = Muted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (reorderMode) {
                            IconAction(
                                WhispIcons.Outlined.KeyboardArrowUp,
                                "上移",
                                Muted,
                                enabled = idx > 0,
                                haptic = HapticKind.Tick,
                            ) {
                                scope.launch {
                                    graph.library.movePlaylistItem(playlist.id, entry.item.id, -1)
                                }
                            }
                            IconAction(
                                WhispIcons.Outlined.KeyboardArrowDown,
                                "下移",
                                Muted,
                                enabled = idx < resolved.lastIndex,
                                haptic = HapticKind.Tick,
                            ) {
                                scope.launch {
                                    graph.library.movePlaylistItem(playlist.id, entry.item.id, 1)
                                }
                            }
                        } else {
                            IconAction(
                                WhispIcons.Outlined.Close,
                                "移出歌单",
                                Muted,
                                haptic = HapticKind.Tick,
                            ) {
                                scope.launch {
                                    graph.library.removePlaylistItem(playlist.id, entry.item.id)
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
