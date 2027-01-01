// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.whisp.R
import app.whisp.data.*

private data class LibraryLayoutOption(
    val value: String,
    val label: String,
    val subtitle: String,
)

private val libraryLayoutOptions =
    listOf(
        LibraryLayoutOption(
            LibraryLayout.GRID,
            "标准网格",
            "双列大封面卡片",
        ),
        LibraryLayoutOption(
            LibraryLayout.COMPACT_GRID,
            "紧凑网格",
            "多列小封面，同屏显示更多",
        ),
        LibraryLayoutOption(
            LibraryLayout.LIST,
            "紧凑列表",
            "单列横排，节省空间",
        ),
    )

internal val librarySortOptions =
    listOf(
        LibrarySort.ADDED_DESC to "最近添加",
        LibrarySort.ADDED_ASC to "最早添加",
        LibrarySort.RECENT to "最近收听",
        LibrarySort.TITLE_ASC to "作品名 A–Z",
        LibrarySort.TITLE_DESC to "作品名 Z–A",
        LibrarySort.OFFLINE_FIRST to "离线优先",
    )

internal val listenFilterOptions =
    listOf(
        ListenFilter.ALL to "全部状态",
        ListenFilter.UNPLAYED to "未听",
        ListenFilter.IN_PROGRESS to "在听",
        ListenFilter.FINISHED to "已听完",
    )

internal fun libraryLayoutIcon(layout: String) =
    when (layout) {
        LibraryLayout.COMPACT_GRID -> WhispIcons.Outlined.Apps
        LibraryLayout.LIST -> WhispIcons.AutoMirrored.Outlined.ViewList
        else -> WhispIcons.Outlined.GridView
    }

@Composable
internal fun LibraryLayoutSheet(
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    WhispSelectionSheet(
        title = "作品布局",
        options = libraryLayoutOptions,
        selected =
            libraryLayoutOptions.firstOrNull { it.value == selected } ?: libraryLayoutOptions[0],
        label = { it.label },
        subtitle = { it.subtitle },
        icon = { libraryLayoutIcon(it.value) },
        onSelect = { onSelect(it.value) },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun LibrarySortSheet(
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    WhispSelectionSheet(
        title = "排序方式",
        options = librarySortOptions,
        selected = librarySortOptions.firstOrNull { it.first == selected } ?: librarySortOptions[0],
        label = { it.second },
        onSelect = { (key, _) -> onSelect(key) },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun LibraryFilterSheet(
    sourceList: List<SourceEntity>,
    filterSourceId: String?,
    filterListen: String,
    filterSubtitlesOnly: Boolean,
    filterArtist: String,
    filterTag: String,
    hasAdvancedFilter: Boolean,
    onSourceChange: (String?) -> Unit,
    onListenChange: (String) -> Unit,
    onSubtitlesOnlyChange: (Boolean) -> Unit,
    onArtistChange: (String) -> Unit,
    onTagChange: (String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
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
                    "筛选作品",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (hasAdvancedFilter) {
                    TextButton(onClick = onClearAll) { Text("重置") }
                }
                TextButton(onClick = dismiss) { Text("完成", fontWeight = FontWeight.SemiBold) }
            }
            Text("收听状态", style = MaterialTheme.typography.labelLarge, color = ext.textSecondary)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listenFilterOptions, key = { it.first }) { (key, label) ->
                    FilterChip(
                        selected = filterListen == key,
                        onClick = {
                            haptics.tick()
                            onListenChange(key)
                        },
                        label = { Text(label) },
                    )
                }
            }
            if (sourceList.isNotEmpty()) {
                Text(
                    "按来源筛选",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item(key = "src-all") {
                        FilterChip(
                            selected = filterSourceId == null,
                            onClick = {
                                haptics.tick()
                                onSourceChange(null)
                            },
                            label = { Text("全部来源") },
                        )
                    }
                    items(sourceList, key = { it.id }) { src ->
                        FilterChip(
                            selected = filterSourceId == src.id,
                            onClick = {
                                haptics.tick()
                                onSourceChange(if (filterSourceId == src.id) null else src.id)
                            },
                            label = { Text(src.name, maxLines = 1) },
                        )
                    }
                }
            }
            WhispToggleRow(
                label = "仅看含字幕作品",
                subtitle = "筛选包含 VTT / LRC / SRT / ASS 字幕的作品",
                checked = filterSubtitlesOnly,
                onCheckedChange = onSubtitlesOnlyChange,
            )
            WhispTextField(
                value = filterArtist,
                onValueChange = { onArtistChange(it.take(80)) },
                label = "声优 / 社团关键词",
            )
            WhispTextField(
                value = filterTag,
                onValueChange = { onTagChange(it.take(80)) },
                label = "标签关键词（官方标签或个人标签）",
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun PlaylistTabContent(
    playlists: List<PlaylistSummary>,
    state: LazyListState,
    modifier: Modifier = Modifier,
    searching: Boolean = false,
    onCreate: () -> Unit,
    onOpen: (PlaylistSummary) -> Unit,
    onPlay: (PlaylistSummary) -> Unit,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    if (playlists.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (searching) {
                WhispEmptyState(
                    icon = WhispIcons.Outlined.Search,
                    title = "未找到匹配的歌单",
                    subtitle = "试试其他关键词或清空搜索",
                )
            } else {
                WhispEmptyState(
                    icon = WhispIcons.AutoMirrored.Outlined.QueueMusic,
                    title = "暂无自定义歌单",
                    subtitle = "把不同作品的曲目或片段加入同一歌单播放",
                ) {
                    FilledTonalButton(onClick = onCreate) {
                        Icon(WhispIcons.Outlined.Add, null)
                        Spacer(Modifier.width(8.dp))
                        Text("新建歌单")
                    }
                }
            }
        }
        return
    }
    val bottomChrome = LocalBottomChromePadding.current
    LazyColumn(
        modifier.fillMaxSize(),
        state = state,
        contentPadding =
            PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp + bottomChrome),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "create-playlist-btn") {
            OutlinedButton(
                onClick = onCreate,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Icon(WhispIcons.Outlined.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("新建跨作品歌单")
            }
        }
        items(playlists, key = { it.id }) { pl ->
            WhispCardRow(
                modifier = if (reduced) Modifier else Modifier.animateItem(),
                padding = PaddingValues(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 8.dp),
                onClick = { onOpen(pl) },
            ) {
                Artwork(
                    image = pl.coverId?.let { WhispImage.Asset(it) },
                    description = null,
                    modifier = Modifier.size(54.dp).clip(RoundedCornerShape(12.dp)),
                )
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(
                        pl.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = ext.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${pl.itemCount} 条曲目/片段",
                        style = MaterialTheme.typography.bodySmall.tnum,
                        color = ext.textSecondary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (pl.itemCount > 0) {
                    IconAction(
                        WhispIcons.Filled.PlayArrow,
                        "播放歌单",
                        ext.accent,
                        haptic = HapticKind.Confirm,
                    ) {
                        onPlay(pl)
                    }
                }
            }
        }
    }
}

@Composable
internal fun LibraryViewStatusBar(
    sortKey: String,
    layout: String,
    activeFilterCount: Int,
    horizontalPadding: Dp = 16.dp,
    onOpenSort: () -> Unit,
    onOpenFilter: () -> Unit,
    onOpenLayout: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    val sortLabel =
        remember(sortKey) {
            librarySortOptions.firstOrNull { it.first == sortKey }?.second ?: "最近添加"
        }
    val sortActive = sortKey != LibrarySort.ADDED_DESC
    val filterActive = activeFilterCount > 0
    val layoutActive = layout != LibraryLayout.GRID
    Row(
        Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusStripChip(
            icon = WhispIcons.Outlined.SwapVert,
            label = sortLabel,
            active = sortActive,
            accent = ext.accent,
            description = stringResource(R.string.action_toggle_order),
        ) {
            haptics.tick()
            onOpenSort()
        }
        StatusStripChip(
            icon = WhispIcons.Outlined.Tune,
            label = if (filterActive) "筛选 · $activeFilterCount" else "筛选",
            active = filterActive,
            accent = ext.secondaryAccent,
            description = "筛选作品",
        ) {
            haptics.tick()
            onOpenFilter()
        }
        Spacer(Modifier.weight(1f))
        StatusStripChip(
            icon = libraryLayoutIcon(layout),
            label =
                when (layout) {
                    LibraryLayout.COMPACT_GRID -> "紧凑"
                    LibraryLayout.LIST -> "列表"
                    else -> "网格"
                },
            active = layoutActive,
            accent = ext.accent,
            description = stringResource(R.string.action_switch_layout),
        ) {
            haptics.tick()
            onOpenLayout()
        }
    }
}

@Composable
internal fun StatusStripChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    accent: Color,
    description: String,
    onClick: () -> Unit,
) {
    val ext = whispColors
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier.heightIn(min = 34.dp)
            .clip(shape)
            .background(
                if (active) accent.copy(alpha = 0.14f)
                else MaterialTheme.colorScheme.surfaceContainerLow,
            )
            .border(
                0.5.dp,
                if (active) accent.copy(alpha = 0.36f)
                else MaterialTheme.colorScheme.outlineVariant,
                shape,
            )
            .semantics { contentDescription = description }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            icon,
            null,
            tint = if (active) accent else ext.textSecondary,
            modifier = Modifier.size(15.dp),
        )
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.tnum,
            color = if (active) accent else ext.textSecondary,
            maxLines = 1,
        )
    }
}

@Composable
internal fun WorkQuickActionsSheet(
    work: WorkEntity,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDownload: () -> Unit,
    canDownload: Boolean = work.sourceId != null && !work.offlineAttachments,
    onOpenDetail: () -> Unit,
    onStartMultiSelect: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val coverImage = remember(work.coverId) { work.coverId?.let { WhispImage.Asset(it) } }
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Artwork(
                image = coverImage,
                description = null,
                modifier =
                    Modifier.size(width = 54.dp, height = 44.dp).clip(RoundedCornerShape(10.dp)),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    shortTitle(work.title).ifBlank { work.title },
                    style = MaterialTheme.typography.titleMedium,
                    color = ext.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (work.artist.isNotBlank()) {
                    Text(
                        work.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant,
        )
        WhispSheetRow(
            icon = WhispIcons.Filled.PlayArrow,
            title = "立即播放",
            tint = ext.accent,
        ) {
            dismiss()
            onPlay()
        }
        WhispSheetRow(
            icon =
                if (work.favorite) WhispIcons.Filled.Favorite
                else WhispIcons.Outlined.FavoriteBorder,
            title = if (work.favorite) "取消收藏" else "加入收藏",
            tint = ext.accent,
        ) {
            dismiss()
            onToggleFavorite()
        }
        if (canDownload) {
            WhispSheetRow(
                icon = WhispIcons.Outlined.Download,
                title = "离线下载",
                tint = ext.positive,
            ) {
                dismiss()
                onDownload()
            }
        }
        onStartMultiSelect?.let { startSelect ->
            WhispSheetRow(
                icon = WhispIcons.Outlined.Checklist,
                title = "批量选择",
                tint = ext.secondaryAccent,
            ) {
                dismiss()
                startSelect()
            }
        }
        WhispSheetRow(
            icon = WhispIcons.Outlined.Info,
            title = "作品详情",
            tint = ext.secondaryAccent,
        ) {
            dismiss()
            onOpenDetail()
        }
        Spacer(Modifier.navigationBarsPadding().height(8.dp))
    }
}

@Composable
internal fun ContinueListeningBanner(
    work: WorkEntity,
    progress: ProgressEntity,
    progressFraction: Float? = null,
    onOpenDetail: () -> Unit,
    onResumePlay: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    val reduced = LocalReducedMotion.current
    val amoled = LocalAmoledBlack.current
    val cacheEpoch = LocalImageCacheEpoch.current
    val coverImage = remember(work.coverId) { work.coverId?.let { WhispImage.Asset(it) } }
    var ambient by
        remember(work.coverId, cacheEpoch) {
            mutableStateOf(cachedAmbientPalette(coverImage?.diskKey, cacheEpoch)?.primary)
        }
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    val cardColor by
        animateColorAsState(
            targetValue =
                ambient?.let { amb ->
                    lerp(
                        base,
                        amb,
                        when {
                            !ext.isDark -> 0.12f
                            amoled -> 0.16f
                            else -> 0.28f
                        },
                    )
                } ?: base,
            animationSpec = tween(if (reduced) 0 else 280),
            label = "continue-ambient",
        )
    WhispCard(
        radius = 20.dp,
        color = cardColor,
        border = ext.accent.copy(alpha = 0.26f),
        padding = PaddingValues(0.dp),
        spacing = 0.dp,
        onClick = onOpenDetail,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Artwork(
                image = coverImage,
                // Keep null so onNodeWithContentDescription(work.title) uniquely targets the grid
                // card.
                description = null,
                modifier =
                    Modifier.size(width = 72.dp, height = 56.dp).clip(RoundedCornerShape(12.dp)),
                onAmbientPalette = { ambient = it.primary },
            )
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "继续收听",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (progress.positionMs > 0L) {
                        Text(
                            " · ${clock(progress.positionMs)}",
                            style = MaterialTheme.typography.labelSmall.tnum,
                            color = ext.textSecondary,
                        )
                    }
                }
                Text(
                    shortTitle(work.title).ifBlank { work.title },
                    style = MaterialTheme.typography.titleMedium,
                    color = ext.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
                if (work.artist.isNotBlank()) {
                    Text(
                        work.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            Box(
                Modifier.size(48.dp)
                    .clip(CircleShape)
                    .background(ext.accent.copy(alpha = 0.18f))
                    .clickable {
                        haptics.confirm()
                        onResumePlay()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    WhispIcons.Filled.PlayArrow,
                    "立即继续收听",
                    tint = ext.accent,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        if (progressFraction != null && progressFraction > 0f) {
            Box(
                Modifier.fillMaxWidth()
                    .height(2.5.dp)
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.45f)),
            ) {
                Box(
                    Modifier.fillMaxHeight()
                        .fillMaxWidth(progressFraction.coerceIn(0.04f, 1f))
                        .background(ext.accent),
                )
            }
        }
    }
}

@Composable
internal fun SeriesSummaryCard(summary: SeriesSummary, onClick: () -> Unit) {
    val ext = whispColors
    WhispCardRow(onClick = onClick) {
        Artwork(
            image = summary.coverId?.let { WhispImage.Asset(it) },
            description = null,
            modifier =
                Modifier.size(width = 56.dp, height = 46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .border(
                        0.5.dp,
                        MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(10.dp),
                    ),
        )
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                summary.series,
                style = MaterialTheme.typography.titleMedium,
                color = ext.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${summary.workCount} 部作品",
                style = MaterialTheme.typography.bodySmall.tnum,
                color = ext.textSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Icon(WhispIcons.Outlined.ChevronRight, null, tint = ext.textSecondary)
    }
}
