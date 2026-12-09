// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
            "双列封面卡片，适合浏览封面与视觉挑选",
        ),
        LibraryLayoutOption(
            LibraryLayout.COMPACT_GRID,
            "紧凑网格",
            "更多列数与小尺寸封面，同屏展示更多作品",
        ),
        LibraryLayoutOption(
            LibraryLayout.LIST,
            "紧凑列表",
            "横排小缩略图，无封面作品更省垂直空间",
        ),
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
    val haptics = rememberWhispHaptics()
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Text(
            "作品布局",
            style = MaterialTheme.typography.headlineSmall,
            color = Cream,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            libraryLayoutOptions.forEach { option ->
                val isSelected = selected == option.value
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            haptics.tick()
                            onSelect(option.value)
                            dismiss()
                        }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        libraryLayoutIcon(option.value),
                        null,
                        tint = if (isSelected) Rose else Muted,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(
                            option.label,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (isSelected) Rose else Cream,
                        )
                        Text(
                            option.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = Muted,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (isSelected) {
                        Icon(
                            WhispIcons.Outlined.Check,
                            null,
                            tint = Rose,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private val librarySortOptions =
    listOf(
        LibrarySort.ADDED_DESC to "最近添加",
        LibrarySort.ADDED_ASC to "最早添加",
        LibrarySort.RECENT to "最近收听",
        LibrarySort.TITLE_ASC to "作品名 A–Z",
        LibrarySort.TITLE_DESC to "作品名 Z–A",
        LibrarySort.OFFLINE_FIRST to "离线优先",
    )

private val listenFilterOptions =
    listOf(
        ListenFilter.ALL to "全部状态",
        ListenFilter.UNPLAYED to "未听",
        ListenFilter.IN_PROGRESS to "在听",
        ListenFilter.FINISHED to "已听完",
    )

@Composable
internal fun LibraryPage(
    graph: AppGraph,
    activeMiniWorkId: String? = null,
    reselectTick: Int = 0,
    open: (String) -> Unit,
    resumePlay: (String) -> Unit = open,
    sources: () -> Unit,
    openPlayer: () -> Unit = {},
) {
    val visibleCount by graph.library.visibleWorkCount.collectAsStateWithLifecycle()
    val seriesSummaries by graph.library.seriesSummaries.collectAsStateWithLifecycle()
    val playlists by graph.library.playlists.collectAsStateWithLifecycle()
    val sourceList by graph.library.sourceList.collectAsStateWithLifecycle()
    val progressList by graph.library.progress.collectAsStateWithLifecycle()
    val progressSummaries by graph.library.workProgressSummaries.collectAsStateWithLifecycle()
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf("全部") }
    var series by rememberSaveable { mutableStateOf<String?>(null) }
    var lastSeries by rememberSaveable { mutableStateOf<String?>(series) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var debouncedQuery by rememberSaveable { mutableStateOf(query) }
    var sortSheet by rememberSaveable { mutableStateOf(false) }
    var layoutSheet by rememberSaveable { mutableStateOf(false) }
    var filterSheet by rememberSaveable { mutableStateOf(false) }
    var filterSourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var filterListen by rememberSaveable { mutableStateOf(ListenFilter.ALL) }
    var filterSubtitlesOnly by rememberSaveable { mutableStateOf(false) }
    var filterArtist by rememberSaveable { mutableStateOf("") }
    var filterTag by rememberSaveable { mutableStateOf("") }
    var activePlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    var creatingPlaylist by rememberSaveable { mutableStateOf(false) }
    var newPlaylistName by rememberSaveable { mutableStateOf("") }
    val allGridState = rememberLazyGridState()
    val allListState = rememberLazyListState()
    val favGridState = rememberLazyGridState()
    val favListState = rememberLazyListState()
    val offlineGridState = rememberLazyGridState()
    val offlineListState = rememberLazyListState()
    val seriesWorksGridState = rememberLazyGridState()
    val seriesWorksListState = rememberLazyListState()
    val seriesListState = rememberLazyListState()
    val playlistListState = rememberLazyListState()
    val activeWorksGrid =
        when {
            series != null -> seriesWorksGridState
            tab == "收藏" -> favGridState
            tab == "离线" -> offlineGridState
            else -> allGridState
        }
    val activeWorksList =
        when {
            series != null -> seriesWorksListState
            tab == "收藏" -> favListState
            tab == "离线" -> offlineListState
            else -> allListState
        }
    val searchFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()

    val hasAdvancedFilter =
        filterSourceId != null ||
            filterListen != ListenFilter.ALL ||
            filterSubtitlesOnly ||
            filterArtist.isNotBlank() ||
            filterTag.isNotBlank()

    // Intercept system back for in-page series drilldown and search bar expansion.
    BackHandler(enabled = series != null) { series = null }
    BackHandler(enabled = searching && series == null) {
        searching = false
        query = ""
    }

    LaunchedEffect(series) {
        if (series != lastSeries) {
            lastSeries = series
            if (series != null) {
                seriesWorksGridState.scrollToItem(0)
                seriesWorksListState.scrollToItem(0)
            }
        }
    }

    LaunchedEffect(reselectTick) {
        if (reselectTick > 0) {
            series = null
            when {
                tab == "歌单" -> playlistListState.animateScrollToItem(0)
                tab == "系列" -> seriesListState.animateScrollToItem(0)
                settings.libraryLayout == LibraryLayout.LIST ->
                    activeWorksList.animateScrollToItem(0)
                else -> activeWorksGrid.animateScrollToItem(0)
            }
        }
    }

    LaunchedEffect(searching) {
        if (searching) {
            runCatching { searchFocus.requestFocus() }
        }
    }

    LaunchedEffect(query) {
        if (query == debouncedQuery) return@LaunchedEffect
        if (query.isBlank()) {
            debouncedQuery = ""
        } else {
            delay(200L)
            debouncedQuery = query
        }
    }

    val activeFilter =
        remember(
            tab,
            series,
            filterSourceId,
            filterListen,
            filterSubtitlesOnly,
            filterArtist,
            filterTag,
            debouncedQuery,
        ) {
            LibraryQueryFilter(
                favoriteOnly = tab == "收藏",
                offlineOnly = tab == "离线",
                series = series,
                sourceId = filterSourceId,
                artist = filterArtist.takeIf(String::isNotBlank),
                tag = filterTag.takeIf(String::isNotBlank),
                hasSubtitlesOnly = filterSubtitlesOnly,
                listenFilter = filterListen,
                query = debouncedQuery,
            )
        }
    val pagedWorksFlow =
        remember(activeFilter, settings.librarySort) {
            graph.library.pagedWorks(activeFilter, settings.librarySort)
        }
    val pagedWorks = pagedWorksFlow.collectAsLazyPagingItems()

    val filteredSeries =
        remember(seriesSummaries, debouncedQuery) {
            val trimmed = debouncedQuery.trim().lowercase()
            if (trimmed.isEmpty()) seriesSummaries
            else seriesSummaries.filter { it.series.lowercase().contains(trimmed) }
        }

    // Resolve only the single continue-listening banner work instead of loading all works in RAM.
    val latestResumeCandidate =
        remember(progressList, tab, series, debouncedQuery, hasAdvancedFilter, activeMiniWorkId) {
            if (tab != "全部" || series != null || debouncedQuery.isNotBlank() || hasAdvancedFilter)
                null
            else
                progressList.firstOrNull { it.workId != activeMiniWorkId }
                    ?: progressList.firstOrNull()?.takeIf { activeMiniWorkId == null }
        }
    val initialResume =
        remember(latestResumeCandidate) {
            latestResumeCandidate?.let { candidate ->
                graph.library.cachedResumeWork(candidate.workId)?.to(candidate)
            }
        }
    val latestResume by
        produceState<Pair<WorkEntity, ProgressEntity>?>(initialResume, latestResumeCandidate) {
            val candidate = latestResumeCandidate
            value =
                if (candidate == null) null
                else graph.library.loadResumeWork(candidate.workId)?.to(candidate)
        }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    series ?: stringResource(R.string.title_library),
                    style = MaterialTheme.typography.headlineLarge,
                    color = Cream,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconAction(
                WhispIcons.Outlined.Search,
                stringResource(R.string.action_search_works),
                tint = if (searching || query.isNotBlank()) Rose else Cream,
                haptic = HapticKind.Tick,
            ) {
                searching = !searching
                if (!searching) query = ""
            }
            IconAction(
                libraryLayoutIcon(settings.libraryLayout),
                stringResource(R.string.action_switch_layout),
                tint = if (settings.libraryLayout != LibraryLayout.GRID) Rose else Cream,
                haptic = HapticKind.Tick,
            ) {
                layoutSheet = true
            }
            IconAction(
                WhispIcons.Outlined.Tune,
                "筛选作品",
                tint = if (hasAdvancedFilter) Rose else Cream,
                haptic = HapticKind.Tick,
            ) {
                filterSheet = true
            }
            IconAction(
                WhispIcons.Outlined.SwapVert,
                stringResource(R.string.action_toggle_order),
                tint = if (settings.librarySort != LibrarySort.ADDED_DESC) Rose else Cream,
                haptic = HapticKind.Tick,
            ) {
                sortSheet = true
            }
        }
        AnimatedVisibility(
            visible = searching,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            WhispSearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = "作品、声优、社团、标签、RJ/VJ",
                modifier =
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        .focusRequester(searchFocus),
            )
        }
        WhispTabBar(
            options =
                listOf(
                    "全部" to "全部",
                    "收藏" to "收藏",
                    "系列" to "系列",
                    "歌单" to "歌单",
                    "离线" to "离线",
                ),
            selected = tab,
            onSelect = { item ->
                haptics.tick()
                tab = item
                series = null
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            trailing =
                if (series != null) {
                    {
                        IconAction(
                            WhispIcons.Outlined.Close,
                            stringResource(R.string.action_exit_series),
                            Muted,
                            haptic = HapticKind.Tick,
                        ) {
                            series = null
                        }
                    }
                } else null,
        )
        AnimatedVisibility(visible = hasAdvancedFilter && tab != "歌单") {
            LazyRow(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filterSourceId?.let { srcId ->
                    val label = sourceList.firstOrNull { it.id == srcId }?.name ?: "指定来源"
                    item(key = "chip-src") {
                        InputChip(
                            selected = true,
                            onClick = { filterSourceId = null },
                            label = { Text(label) },
                            trailingIcon = {
                                Icon(WhispIcons.Outlined.Close, null, Modifier.size(15.dp))
                            },
                        )
                    }
                }
                if (filterListen != ListenFilter.ALL) {
                    val label =
                        listenFilterOptions.firstOrNull { it.first == filterListen }?.second
                            ?: filterListen
                    item(key = "chip-listen") {
                        InputChip(
                            selected = true,
                            onClick = { filterListen = ListenFilter.ALL },
                            label = { Text(label) },
                            trailingIcon = {
                                Icon(WhispIcons.Outlined.Close, null, Modifier.size(15.dp))
                            },
                        )
                    }
                }
                if (filterSubtitlesOnly) {
                    item(key = "chip-sub") {
                        InputChip(
                            selected = true,
                            onClick = { filterSubtitlesOnly = false },
                            label = { Text("有字幕") },
                            trailingIcon = {
                                Icon(WhispIcons.Outlined.Close, null, Modifier.size(15.dp))
                            },
                        )
                    }
                }
                if (filterArtist.isNotBlank()) {
                    item(key = "chip-artist") {
                        InputChip(
                            selected = true,
                            onClick = { filterArtist = "" },
                            label = { Text("声优：$filterArtist") },
                            trailingIcon = {
                                Icon(WhispIcons.Outlined.Close, null, Modifier.size(15.dp))
                            },
                        )
                    }
                }
                if (filterTag.isNotBlank()) {
                    item(key = "chip-tag") {
                        InputChip(
                            selected = true,
                            onClick = { filterTag = "" },
                            label = { Text("标签：$filterTag") },
                            trailingIcon = {
                                Icon(WhispIcons.Outlined.Close, null, Modifier.size(15.dp))
                            },
                        )
                    }
                }
            }
        }
        when {
            tab == "歌单" ->
                PlaylistTabContent(
                    playlists = playlists,
                    state = playlistListState,
                    onCreate = {
                        newPlaylistName = ""
                        creatingPlaylist = true
                    },
                    onOpen = { activePlaylistId = it.id },
                    onPlay = { pl ->
                        graph.playback.playPlaylist(pl.id)
                        openPlayer()
                    },
                )
            visibleCount == 0 &&
                pagedWorks.itemCount == 0 &&
                pagedWorks.loadState.refresh is LoadState.NotLoading ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    WhispEmptyState(
                        icon = WhispIcons.Outlined.LibraryMusic,
                        title = "作品库还是空的",
                        subtitle = "添加本地目录、NAS 或在线来源即可开始收听",
                    ) {
                        FilledTonalButton(onClick = sources) {
                            Icon(WhispIcons.Outlined.CreateNewFolder, null)
                            Spacer(Modifier.width(10.dp))
                            Text(stringResource(R.string.action_add_works))
                        }
                    }
                }
            tab == "系列" && series == null ->
                if (filteredSeries.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        WhispEmptyState(
                            icon = WhispIcons.Outlined.FolderOpen,
                            title = "暂无系列分类",
                            subtitle = "带有系列信息的作品会自动归类到这里",
                        )
                    }
                } else {
                    LazyColumn(
                        Modifier.fillMaxSize(),
                        state = seriesListState,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(filteredSeries, key = { it.series }) { item ->
                            SeriesSummaryCard(summary = item, onClick = { series = item.series })
                        }
                    }
                }
            // Wait for initial paging snapshot before mounting LazyGrid/LazyColumn so restored
            // scroll state is never clamped back to 0 during an empty first frame.
            pagedWorks.itemCount == 0 && pagedWorks.loadState.refresh is LoadState.Loading ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (visibleCount > 0) {
                        CircularProgressIndicator(color = Rose)
                    }
                }
            pagedWorks.itemCount == 0 && pagedWorks.loadState.refresh is LoadState.NotLoading ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        query.isNotBlank() || hasAdvancedFilter ->
                            WhispEmptyState(
                                icon = WhispIcons.Outlined.Search,
                                title = "没有找到匹配的作品",
                                subtitle = "尝试调整筛选条件或更换关键词、声优、标签与编号",
                            ) {
                                if (hasAdvancedFilter) {
                                    FilledTonalButton(
                                        onClick = {
                                            filterSourceId = null
                                            filterListen = ListenFilter.ALL
                                            filterSubtitlesOnly = false
                                            filterArtist = ""
                                            filterTag = ""
                                        },
                                    ) {
                                        Text("清除筛选")
                                    }
                                }
                            }
                        tab == "收藏" ->
                            WhispEmptyState(
                                icon = WhispIcons.Outlined.FavoriteBorder,
                                title = "暂无收藏作品",
                                subtitle = "在作品页或播放器点击爱心即可收藏",
                            )
                        tab == "离线" ->
                            WhispEmptyState(
                                icon = WhispIcons.Outlined.DownloadDone,
                                title = "暂无已离线作品",
                                subtitle = "在作品详情页点击下载按钮即可离线保存",
                            )
                        else ->
                            WhispEmptyState(
                                icon = WhispIcons.Outlined.Headphones,
                                title = "暂无作品",
                            )
                    }
                }
            settings.libraryLayout == LibraryLayout.LIST ->
                PagedWorkList(
                    items = pagedWorks,
                    imageOf = { it.coverId?.let { id -> WhispImage.Asset(id) } },
                    onClick = { open(it.id) },
                    state = activeWorksList,
                    tag = "library-list",
                    progressOf = { work -> progressSummaries[work.id]?.fraction() },
                    offlineOf = { it.offlineAttachments },
                    header =
                        latestResume?.let { (work, progress) ->
                            {
                                item(key = "continue-listening") {
                                    ContinueListeningBanner(
                                        work = work,
                                        progress = progress,
                                        onOpenDetail = { open(work.id) },
                                        onResumePlay = { resumePlay(work.id) },
                                    )
                                }
                            }
                        },
                )
            else ->
                PagedWorkGrid(
                    items = pagedWorks,
                    imageOf = { it.coverId?.let { id -> WhispImage.Asset(id) } },
                    onClick = { open(it.id) },
                    state = activeWorksGrid,
                    tag = "library-grid",
                    compact = settings.libraryLayout == LibraryLayout.COMPACT_GRID,
                    progressOf = { work -> progressSummaries[work.id]?.fraction() },
                    offlineOf = { it.offlineAttachments },
                    header =
                        latestResume?.let { (work, progress) ->
                            {
                                item(
                                    key = "continue-listening",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    ContinueListeningBanner(
                                        work = work,
                                        progress = progress,
                                        onOpenDetail = { open(work.id) },
                                        onResumePlay = { resumePlay(work.id) },
                                    )
                                }
                            }
                        },
                )
        }
    }

    if (creatingPlaylist) {
        AlertDialog(
            onDismissRequest = { creatingPlaylist = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("新建歌单", color = Cream) },
            text = {
                OutlinedTextField(
                    value = newPlaylistName,
                    onValueChange = { newPlaylistName = it.take(80) },
                    label = { Text("歌单名称（如：睡前助眠）") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newPlaylistName.isNotBlank(),
                    onClick = {
                        val name = newPlaylistName.trim()
                        creatingPlaylist = false
                        scope.launch {
                            runCatching { graph.library.createPlaylist(name) }
                                .onFailure { graph.messages.tryEmit(it.message ?: "创建失败") }
                        }
                    },
                ) {
                    Text("创建", color = Rose)
                }
            },
            dismissButton = {
                TextButton(onClick = { creatingPlaylist = false }) { Text("取消") }
            },
        )
    }

    playlists
        .firstOrNull { it.id == activePlaylistId }
        ?.let { pl ->
            PlaylistDetailSheet(
                graph = graph,
                playlist = pl,
                onPlay = openPlayer,
                onDismiss = { activePlaylistId = null },
            )
        }

    if (filterSheet) {
        WhispSheet(onDismissRequest = { filterSheet = false }) { dismiss ->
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
                        color = Cream,
                        modifier = Modifier.weight(1f),
                    )
                    if (hasAdvancedFilter) {
                        TextButton(
                            onClick = {
                                filterSourceId = null
                                filterListen = ListenFilter.ALL
                                filterSubtitlesOnly = false
                                filterArtist = ""
                                filterTag = ""
                            },
                        ) {
                            Text("重置")
                        }
                    }
                    TextButton(onClick = dismiss) { Text("完成", fontWeight = FontWeight.SemiBold) }
                }
                Text("收听状态", style = MaterialTheme.typography.labelLarge, color = Muted)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listenFilterOptions, key = { it.first }) { (key, label) ->
                        FilterChip(
                            selected = filterListen == key,
                            onClick = {
                                haptics.tick()
                                filterListen = key
                            },
                            label = { Text(label) },
                        )
                    }
                }
                if (sourceList.isNotEmpty()) {
                    Text("按来源筛选", style = MaterialTheme.typography.labelLarge, color = Muted)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = "src-all") {
                            FilterChip(
                                selected = filterSourceId == null,
                                onClick = {
                                    haptics.tick()
                                    filterSourceId = null
                                },
                                label = { Text("全部来源") },
                            )
                        }
                        items(sourceList, key = { it.id }) { src ->
                            FilterChip(
                                selected = filterSourceId == src.id,
                                onClick = {
                                    haptics.tick()
                                    filterSourceId = if (filterSourceId == src.id) null else src.id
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
                    onCheckedChange = { filterSubtitlesOnly = it },
                )
                OutlinedTextField(
                    value = filterArtist,
                    onValueChange = { filterArtist = it.take(80) },
                    label = { Text("声优 / 社团关键词") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
                OutlinedTextField(
                    value = filterTag,
                    onValueChange = { filterTag = it.take(80) },
                    label = { Text("标签关键词（官方标签或个人标签）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (layoutSheet) {
        LibraryLayoutSheet(
            selected = settings.libraryLayout,
            onSelect = { nextLayout ->
                val previousLayout = settings.libraryLayout
                val anchorIndex =
                    if (previousLayout == LibraryLayout.LIST) activeWorksList.firstVisibleItemIndex
                    else activeWorksGrid.firstVisibleItemIndex
                scope.launch {
                    if (nextLayout == LibraryLayout.LIST && previousLayout != LibraryLayout.LIST) {
                        activeWorksList.scrollToItem(anchorIndex)
                    } else if (
                        nextLayout != LibraryLayout.LIST && previousLayout == LibraryLayout.LIST
                    ) {
                        activeWorksGrid.scrollToItem(anchorIndex)
                    }
                    graph.settings.update { it.copy(libraryLayout = nextLayout) }
                }
            },
            onDismiss = { layoutSheet = false },
        )
    }

    if (sortSheet) {
        WhispSheet(onDismissRequest = { sortSheet = false }) { dismiss ->
            Text(
                "排序方式",
                style = MaterialTheme.typography.headlineSmall,
                color = Cream,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                librarySortOptions.forEach { (key, label) ->
                    val selected = settings.librarySort == key
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                haptics.tick()
                                scope.launch {
                                    graph.settings.update { it.copy(librarySort = key) }
                                }
                                dismiss()
                            }
                            .padding(horizontal = 24.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (selected) Rose else Cream,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(
                                WhispIcons.Outlined.Check,
                                null,
                                tint = Rose,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun PlaylistTabContent(
    playlists: List<PlaylistSummary>,
    state: LazyListState,
    onCreate: () -> Unit,
    onOpen: (PlaylistSummary) -> Unit,
    onPlay: (PlaylistSummary) -> Unit,
) {
    if (playlists.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            WhispEmptyState(
                icon = WhispIcons.AutoMirrored.Outlined.QueueMusic,
                title = "暂无自定义歌单",
                subtitle = "将不同作品的助眠音轨或循环片段编排在一起连续播放",
            ) {
                FilledTonalButton(onClick = onCreate) {
                    Icon(WhispIcons.Outlined.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text("新建歌单")
                }
            }
        }
        return
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = state,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "create-playlist-btn") {
            OutlinedButton(
                onClick = onCreate,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(WhispIcons.Outlined.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("新建跨作品歌单")
            }
        }
        items(playlists, key = { it.id }) { pl ->
            val shape = RoundedCornerShape(18.dp)
            Row(
                Modifier.fillMaxWidth()
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                    .clickable { onOpen(pl) }
                    .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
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
                        color = Cream,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${pl.itemCount} 条曲目/片段",
                        style = MaterialTheme.typography.bodySmall.merge(TabularNumeralStyle),
                        color = Muted,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (pl.itemCount > 0) {
                    IconAction(
                        WhispIcons.Filled.PlayArrow,
                        "播放歌单",
                        Rose,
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
private fun ContinueListeningBanner(
    work: WorkEntity,
    progress: ProgressEntity,
    onOpenDetail: () -> Unit,
    onResumePlay: () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    val haptics = rememberWhispHaptics()
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.5.dp, Rose.copy(alpha = 0.24f), shape)
            .clickable(onClick = onOpenDetail)
            .padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(
            image = work.coverId?.let { WhispImage.Asset(it) },
            // Keep null so onNodeWithContentDescription(work.title) uniquely targets the grid card.
            description = null,
            modifier = Modifier.size(width = 72.dp, height = 56.dp).clip(RoundedCornerShape(12.dp)),
        )
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "继续收听",
                    style = MaterialTheme.typography.labelSmall,
                    color = Rose,
                    fontWeight = FontWeight.SemiBold,
                )
                if (progress.positionMs > 0L) {
                    Text(
                        " · ${clock(progress.positionMs)}",
                        style = MaterialTheme.typography.labelSmall.merge(TabularNumeralStyle),
                        color = Muted,
                    )
                }
            }
            Text(
                shortTitle(work.title).ifBlank { work.title },
                style = MaterialTheme.typography.titleMedium,
                color = Cream,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (work.artist.isNotBlank()) {
                Text(
                    work.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(Rose.copy(alpha = 0.18f)).clickable {
                haptics.confirm()
                onResumePlay()
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                WhispIcons.Filled.PlayArrow,
                "立即继续收听",
                tint = Rose,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun SeriesSummaryCard(summary: SeriesSummary, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
                color = Cream,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${summary.workCount} 部作品",
                style = MaterialTheme.typography.bodySmall.merge(TabularNumeralStyle),
                color = Muted,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Icon(WhispIcons.Outlined.ChevronRight, null, tint = Muted)
    }
}
