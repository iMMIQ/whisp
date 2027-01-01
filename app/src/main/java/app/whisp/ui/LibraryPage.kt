// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val StringSetSaver =
    Saver<Set<String>, ArrayList<String>>(
        save = { ArrayList(it) },
        restore = { it.toSet() },
    )

internal enum class LibraryTab(@param:StringRes val labelRes: Int) {
    ALL(R.string.tab_library_all),
    FAVORITES(R.string.tab_library_favorites),
    SERIES(R.string.tab_library_series),
    PLAYLISTS(R.string.tab_library_playlists),
    OFFLINE(R.string.tab_library_offline),
}

@Composable
internal fun LibraryPage(
    graph: AppGraph,
    activeMiniWorkId: String? = null,
    isPlaying: Boolean = false,
    reselectTick: Int = 0,
    open: (String) -> Unit,
    resumePlay: (String) -> Unit = open,
    sources: () -> Unit,
    openPlayer: () -> Unit = {},
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val visibleCountState by graph.library.visibleWorkCountState.collectAsStateWithLifecycle()
    val visibleCount = visibleCountState ?: 0
    val seriesSummaries by graph.library.seriesSummaries.collectAsStateWithLifecycle()
    val playlists by graph.library.playlists.collectAsStateWithLifecycle()
    val sourceList by graph.library.sourceList.collectAsStateWithLifecycle()
    val recentProgressList by
        remember(graph) { graph.library.observeRecentProgress(limit = 2) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
    val progressSummariesState = graph.library.workProgressSummaries.collectAsStateWithLifecycle()
    val subtitleWorkIdsState = graph.library.subtitleWorkIds.collectAsStateWithLifecycle()
    val fullyOfflineWorkIdsState = graph.library.fullyOfflineWorkIds.collectAsStateWithLifecycle()
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(LibraryTab.ALL) }
    var series by rememberSaveable { mutableStateOf<String?>(null) }
    var lastSeries by rememberSaveable { mutableStateOf<String?>(series) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var debouncedQuery by rememberSaveable { mutableStateOf(query) }
    var playlistSearching by rememberSaveable { mutableStateOf(false) }
    var playlistQuery by rememberSaveable { mutableStateOf("") }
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
    var quickActionWork by remember { mutableStateOf<WorkEntity?>(null) }
    var selectionMode by rememberSaveable { mutableStateOf(false) }
    var selectedWorkIds by
        rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet()) }
    var batchPlaylistWorkIds by remember { mutableStateOf<List<String>?>(null) }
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
            tab == LibraryTab.FAVORITES -> favGridState
            tab == LibraryTab.OFFLINE -> offlineGridState
            else -> allGridState
        }
    val activeWorksList =
        when {
            series != null -> seriesWorksListState
            tab == LibraryTab.FAVORITES -> favListState
            tab == LibraryTab.OFFLINE -> offlineListState
            else -> allListState
        }
    val searchFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()

    val activeFilterCount =
        (if (filterSourceId != null) 1 else 0) +
            (if (filterListen != ListenFilter.ALL) 1 else 0) +
            (if (filterSubtitlesOnly) 1 else 0) +
            (if (filterArtist.isNotBlank()) 1 else 0) +
            (if (filterTag.isNotBlank()) 1 else 0)
    val hasAdvancedFilter = activeFilterCount > 0

    fun clearFilters() {
        filterSourceId = null
        filterListen = ListenFilter.ALL
        filterSubtitlesOnly = false
        filterArtist = ""
        filterTag = ""
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedWorkIds = emptySet()
    }

    fun toggleWorkSelected(workId: String) {
        haptics.tick()
        val next =
            if (workId in selectedWorkIds) selectedWorkIds - workId else selectedWorkIds + workId
        selectedWorkIds = next
        if (next.isEmpty()) selectionMode = false
    }

    fun isWorkOfflineComplete(work: WorkEntity): Boolean =
        work.id in fullyOfflineWorkIdsState.value &&
            (work.offlineAttachments || work.sourceId == null)

    val activeSearching = if (tab == LibraryTab.PLAYLISTS) playlistSearching else searching
    val activeQuery = if (tab == LibraryTab.PLAYLISTS) playlistQuery else query

    // Intercept system back for selection mode, series drilldown, and search bar expansion.
    BackHandler(enabled = selectionMode) { exitSelectionMode() }
    BackHandler(enabled = !selectionMode && series != null) { series = null }
    BackHandler(enabled = !selectionMode && activeSearching && series == null) {
        if (tab == LibraryTab.PLAYLISTS) {
            playlistSearching = false
            playlistQuery = ""
        } else {
            searching = false
            query = ""
        }
    }

    LaunchedEffect(series, settings.libraryLayout) {
        if (series != lastSeries) {
            if (series != null) {
                if (settings.libraryLayout == LibraryLayout.LIST) {
                    seriesWorksListState.scrollToItem(0)
                } else {
                    seriesWorksGridState.scrollToItem(0)
                }
            }
            lastSeries = series
        }
    }

    val worksQueryResetKey =
        "${filterSourceId.orEmpty()}|$filterListen|$filterSubtitlesOnly|$filterArtist|$filterTag|$debouncedQuery|${settings.librarySort}"
    var lastWorksQueryResetKey by rememberSaveable { mutableStateOf(worksQueryResetKey) }
    LaunchedEffect(worksQueryResetKey) {
        if (worksQueryResetKey != lastWorksQueryResetKey) {
            lastWorksQueryResetKey = worksQueryResetKey
            allGridState.scrollToItem(0)
            allListState.scrollToItem(0)
            favGridState.scrollToItem(0)
            favListState.scrollToItem(0)
            offlineGridState.scrollToItem(0)
            offlineListState.scrollToItem(0)
            seriesWorksGridState.scrollToItem(0)
            seriesWorksListState.scrollToItem(0)
        }
    }

    var lastSeriesQuery by rememberSaveable { mutableStateOf(debouncedQuery) }
    LaunchedEffect(debouncedQuery) {
        if (debouncedQuery != lastSeriesQuery) {
            lastSeriesQuery = debouncedQuery
            seriesListState.scrollToItem(0)
        }
    }

    var lastPlaylistQuery by rememberSaveable { mutableStateOf(playlistQuery) }
    LaunchedEffect(playlistQuery) {
        if (playlistQuery != lastPlaylistQuery) {
            lastPlaylistQuery = playlistQuery
            playlistListState.scrollToItem(0)
        }
    }

    var handledReselectTick by rememberSaveable { mutableIntStateOf(reselectTick) }
    LaunchedEffect(reselectTick) {
        if (reselectTick < handledReselectTick) {
            handledReselectTick = reselectTick
        } else if (reselectTick > handledReselectTick) {
            handledReselectTick = reselectTick
            exitSelectionMode()
            series = null
            when {
                tab == LibraryTab.PLAYLISTS -> playlistListState.animateScrollToItem(0)
                tab == LibraryTab.SERIES -> seriesListState.animateScrollToItem(0)
                settings.libraryLayout == LibraryLayout.LIST ->
                    activeWorksList.animateScrollToItem(0)
                else -> activeWorksGrid.animateScrollToItem(0)
            }
        }
    }

    LaunchedEffect(activeSearching) {
        if (activeSearching) {
            try {
                searchFocus.requestFocus()
            } catch (_: Exception) {}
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
                favoriteOnly = tab == LibraryTab.FAVORITES,
                offlineOnly = tab == LibraryTab.OFFLINE,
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

    val selectionContextKey = "${tab.name}|$activeFilter"
    var lastSelectionContextKey by rememberSaveable { mutableStateOf(selectionContextKey) }
    LaunchedEffect(selectionContextKey) {
        if (selectionContextKey != lastSelectionContextKey) {
            lastSelectionContextKey = selectionContextKey
            exitSelectionMode()
        }
    }
    LaunchedEffect(
        selectionMode,
        visibleCountState,
        pagedWorks.itemCount,
        pagedWorks.loadState.refresh,
    ) {
        if (
            selectionMode &&
                ((visibleCountState != null && visibleCountState == 0) ||
                    (pagedWorks.itemCount == 0 &&
                        pagedWorks.loadState.refresh is LoadState.NotLoading))
        ) {
            exitSelectionMode()
        }
    }
    LaunchedEffect(selectionMode) {
        if (!selectionMode) batchPlaylistWorkIds = null
    }
    val selectionWatchIds =
        remember(selectionMode, selectedWorkIds) {
            if (selectionMode) selectedWorkIds.sorted() else emptyList()
        }
    LaunchedEffect(selectionWatchIds, tab, series) {
        if (selectionWatchIds.isEmpty()) return@LaunchedEffect
        combine(
                graph.library.observeWorksByIds(selectionWatchIds),
                graph.library.orphanOfflineWorkIdsState.filterNotNull(),
            ) { liveWorks, orphanIds ->
                liveWorks
                    .asSequence()
                    .filter { w ->
                        val visible =
                            w.sourceId != null || w.offlineAttachments || w.id in orphanIds
                        val matchesTab =
                            when (tab) {
                                LibraryTab.FAVORITES -> w.favorite
                                LibraryTab.OFFLINE -> w.offlineAttachments || w.id in orphanIds
                                else -> true
                            }
                        val matchesSeries = series == null || w.series == series
                        visible && matchesTab && matchesSeries
                    }
                    .mapTo(HashSet()) { it.id }
            }
            .collect { validIds ->
                val removedIds = selectionWatchIds.filterTo(HashSet()) { it !in validIds }
                if (removedIds.isNotEmpty()) {
                    val next = selectedWorkIds - removedIds
                    selectedWorkIds = next
                    if (next.isEmpty()) selectionMode = false
                }
            }
    }

    val filteredSeries =
        remember(seriesSummaries, debouncedQuery) {
            val trimmed = debouncedQuery.trim().lowercase()
            if (trimmed.isEmpty()) seriesSummaries
            else seriesSummaries.filter { it.series.lowercase().contains(trimmed) }
        }
    val filteredPlaylists =
        remember(playlists, playlistQuery) {
            val trimmed = playlistQuery.trim().lowercase()
            if (trimmed.isEmpty()) playlists
            else playlists.filter { it.name.lowercase().contains(trimmed) }
        }

    // Resolve only the single continue-listening banner work instead of loading all works in RAM.
    val latestResumeCandidate =
        remember(
            recentProgressList,
            tab,
            series,
            debouncedQuery,
            hasAdvancedFilter,
            activeMiniWorkId,
        ) {
            if (
                tab != LibraryTab.ALL ||
                    series != null ||
                    debouncedQuery.isNotBlank() ||
                    hasAdvancedFilter
            )
                null
            else
                recentProgressList.firstOrNull { it.workId != activeMiniWorkId }
                    ?: recentProgressList.firstOrNull()?.takeIf { activeMiniWorkId == null }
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

    val showWorkListControls =
        tab != LibraryTab.PLAYLISTS && (tab != LibraryTab.SERIES || series != null)
    val bottomChrome = LocalBottomChromePadding.current
    val chromeScroll = LocalChromeScrollState.current
    LaunchedEffect(
        chromeScroll,
        tab,
        series,
        searching,
        debouncedQuery,
        hasAdvancedFilter,
        selectionMode,
        pagedWorks.itemCount == 0,
        filteredSeries.isEmpty(),
        playlists.isEmpty(),
    ) {
        chromeScroll?.show()
    }

    Box(Modifier.fillMaxSize().statusBarsPadding()) {
        Column(Modifier.fillMaxSize()) {
            if (selectionMode) {
                Row(
                    Modifier.fillMaxWidth()
                        .padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconAction(
                        WhispIcons.Outlined.Close,
                        "退出多选",
                        ext.textPrimary,
                        haptic = HapticKind.Tick,
                        action = ::exitSelectionMode,
                    )
                    Text(
                        "已选 ${selectedWorkIds.size} 部",
                        style = MaterialTheme.typography.titleLarge.tnum,
                        color = ext.textPrimary,
                        modifier = Modifier.weight(1f).padding(start = 4.dp),
                    )
                    TextButton(
                        onClick = {
                            haptics.tick()
                            val loadedIds =
                                (0 until pagedWorks.itemCount)
                                    .mapNotNull { pagedWorks.peek(it)?.id }
                                    .toSet()
                            selectedWorkIds =
                                if (loadedIds.isEmpty() || selectedWorkIds.containsAll(loadedIds))
                                    emptySet()
                                else selectedWorkIds + loadedIds
                            if (selectedWorkIds.isEmpty()) selectionMode = false
                        },
                    ) {
                        Text("全选")
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth()
                        .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            series ?: stringResource(R.string.title_library),
                            style = MaterialTheme.typography.headlineLarge,
                            color = ext.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    if (showWorkListControls && visibleCount > 0) {
                        IconAction(
                            WhispIcons.Outlined.Checklist,
                            "批量管理",
                            tint = ext.textSecondary,
                            haptic = HapticKind.Tick,
                        ) {
                            selectionMode = true
                            selectedWorkIds = emptySet()
                        }
                    }
                    IconAction(
                        WhispIcons.Outlined.Search,
                        stringResource(R.string.action_search_works),
                        tint =
                            if (activeSearching || activeQuery.isNotBlank()) ext.accent
                            else ext.textPrimary,
                        haptic = HapticKind.Tick,
                    ) {
                        if (tab == LibraryTab.PLAYLISTS) {
                            playlistSearching = !playlistSearching
                            if (!playlistSearching) playlistQuery = ""
                        } else {
                            searching = !searching
                            if (!searching) query = ""
                        }
                    }
                }
            }
            WhispExpandVisibility(visible = activeSearching && !selectionMode) {
                WhispSearchBar(
                    value = activeQuery,
                    onValueChange = {
                        if (tab == LibraryTab.PLAYLISTS) playlistQuery = it else query = it
                    },
                    placeholder =
                        when {
                            tab == LibraryTab.PLAYLISTS -> "搜索歌单名称"
                            tab == LibraryTab.SERIES && series == null -> "搜索系列名称"
                            else -> "作品、声优、社团、标签、RJ/VJ"
                        },
                    modifier =
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                            .focusRequester(searchFocus),
                )
            }
            val tabAllLabel = stringResource(LibraryTab.ALL.labelRes)
            val tabFavLabel = stringResource(LibraryTab.FAVORITES.labelRes)
            val tabSeriesLabel = stringResource(LibraryTab.SERIES.labelRes)
            val tabOfflineLabel = stringResource(LibraryTab.OFFLINE.labelRes)
            val tabPlaylistsLabel = stringResource(LibraryTab.PLAYLISTS.labelRes)
            val libraryTabOptions =
                remember(
                    tabAllLabel,
                    tabFavLabel,
                    tabSeriesLabel,
                    tabOfflineLabel,
                    tabPlaylistsLabel,
                ) {
                    listOf(
                        LibraryTab.ALL to tabAllLabel,
                        LibraryTab.FAVORITES to tabFavLabel,
                        LibraryTab.SERIES to tabSeriesLabel,
                        LibraryTab.OFFLINE to tabOfflineLabel,
                        LibraryTab.PLAYLISTS to tabPlaylistsLabel,
                    )
                }
            WhispTabBar(
                options = libraryTabOptions,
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
                                ext.textSecondary,
                                haptic = HapticKind.Tick,
                            ) {
                                series = null
                            }
                        }
                    } else null,
            )
            WhispExpandVisibility(visible = hasAdvancedFilter && tab != LibraryTab.PLAYLISTS) {
                val activeChips = buildList {
                    filterSourceId?.let { srcId ->
                        val label = sourceList.firstOrNull { it.id == srcId }?.name ?: "指定来源"
                        add(Triple("chip-src", label) { filterSourceId = null })
                    }
                    if (filterListen != ListenFilter.ALL) {
                        val label =
                            listenFilterOptions.firstOrNull { it.first == filterListen }?.second
                                ?: filterListen
                        add(Triple("chip-listen", label) { filterListen = ListenFilter.ALL })
                    }
                    if (filterSubtitlesOnly)
                        add(Triple("chip-sub", "有字幕") { filterSubtitlesOnly = false })
                    if (filterArtist.isNotBlank())
                        add(Triple("chip-artist", "声优：$filterArtist") { filterArtist = "" })
                    if (filterTag.isNotBlank())
                        add(Triple("chip-tag", "标签：$filterTag") { filterTag = "" })
                }
                LazyRow(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(activeChips, key = { it.first }) { (_, label, clear) ->
                        RemovableFilterChip(label = label, onRemove = clear)
                    }
                }
            }
            when {
                tab == LibraryTab.PLAYLISTS ->
                    PlaylistTabContent(
                        playlists = filteredPlaylists,
                        state = playlistListState,
                        modifier = Modifier.whispChromeScroll(),
                        searching = playlistQuery.isNotBlank(),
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
                tab == LibraryTab.SERIES && series == null ->
                    if (filteredSeries.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            WhispEmptyState(
                                icon = WhispIcons.Outlined.FolderOpen,
                                title = if (query.isNotBlank()) "未找到匹配的系列" else "暂无系列分类",
                                subtitle =
                                    if (query.isNotBlank()) "试试其他关键词或清空搜索" else "带有系列信息的作品会自动归类到这里",
                            )
                        }
                    } else {
                        LazyColumn(
                            Modifier.fillMaxSize().whispChromeScroll(),
                            state = seriesListState,
                            contentPadding =
                                PaddingValues(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = 10.dp,
                                    bottom = 10.dp + bottomChrome,
                                ),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(filteredSeries, key = { it.series }) { item ->
                                SeriesSummaryCard(
                                    summary = item,
                                    onClick = {
                                        series = item.series
                                        if (
                                            query.isNotBlank() ||
                                                debouncedQuery.isNotBlank() ||
                                                searching
                                        ) {
                                            query = ""
                                            debouncedQuery = ""
                                            searching = false
                                        }
                                    },
                                )
                            }
                        }
                    }
                // Wait for initial paging snapshot before mounting LazyGrid/LazyColumn so restored
                // scroll state is never clamped back to 0 during an empty first frame.
                pagedWorks.itemCount == 0 && pagedWorks.loadState.refresh is LoadState.Loading ->
                    if (visibleCount > 0) {
                        if (settings.libraryLayout == LibraryLayout.LIST) {
                            WorkListSkeleton()
                        } else {
                            WorkGridSkeleton(
                                compact = settings.libraryLayout == LibraryLayout.COMPACT_GRID,
                            )
                        }
                    }
                pagedWorks.itemCount == 0 && pagedWorks.loadState.refresh is LoadState.NotLoading ->
                    Column(Modifier.fillMaxSize()) {
                        if (showWorkListControls && visibleCount > 0) {
                            LibraryViewStatusBar(
                                sortKey = settings.librarySort,
                                layout = settings.libraryLayout,
                                activeFilterCount = activeFilterCount,
                                onOpenSort = { sortSheet = true },
                                onOpenFilter = { filterSheet = true },
                                onOpenLayout = { layoutSheet = true },
                            )
                        }
                        Box(
                            Modifier.weight(1f).fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                query.isNotBlank() || hasAdvancedFilter ->
                                    WhispEmptyState(
                                        icon = WhispIcons.Outlined.Search,
                                        title = "没有找到匹配的作品",
                                        subtitle = "尝试调整筛选条件或更换关键词、声优、标签与编号",
                                    ) {
                                        if (hasAdvancedFilter) {
                                            FilledTonalButton(onClick = ::clearFilters) {
                                                Text("清除筛选")
                                            }
                                        }
                                    }
                                tab == LibraryTab.FAVORITES ->
                                    WhispEmptyState(
                                        icon = WhispIcons.Outlined.FavoriteBorder,
                                        title = "暂无收藏作品",
                                        subtitle = "在作品页或播放器点击爱心即可收藏",
                                    )
                                tab == LibraryTab.OFFLINE ->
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
                    }
                pagedWorks.itemCount == 0 && pagedWorks.loadState.refresh is LoadState.Error ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        WhispEmptyState(
                            icon = WhispIcons.Outlined.ErrorOutline,
                            title = "作品列表加载失败",
                            subtitle =
                                (pagedWorks.loadState.refresh as? LoadState.Error)
                                    ?.error
                                    ?.message
                                    ?.takeIf { it.isNotBlank() } ?: "请点击重试刷新列表",
                        ) {
                            FilledTonalButton(onClick = { pagedWorks.retry() }) {
                                Icon(WhispIcons.Outlined.Refresh, null)
                                Spacer(Modifier.width(8.dp))
                                Text("重试")
                            }
                        }
                    }
                settings.libraryLayout == LibraryLayout.LIST ->
                    PagedWorkList(
                        items = pagedWorks,
                        imageOf = { it.coverId?.let { id -> WhispImage.Asset(id) } },
                        onClick = { work ->
                            if (selectionMode) toggleWorkSelected(work.id) else open(work.id)
                        },
                        modifier = Modifier.whispChromeScroll(enabled = !selectionMode),
                        state = activeWorksList,
                        tag = "library-list",
                        progressOf = { work -> progressSummariesState.value[work.id]?.fraction() },
                        offlineOf = ::isWorkOfflineComplete,
                        hasSubtitlesOf = { it.id in subtitleWorkIdsState.value },
                        activeWorkId = activeMiniWorkId,
                        isPlaying = isPlaying,
                        selectionMode = selectionMode,
                        selectedIds = selectedWorkIds,
                        onLongClick = { work ->
                            if (selectionMode) toggleWorkSelected(work.id)
                            else quickActionWork = work
                        },
                        header = {
                            if (showWorkListControls && visibleCount > 0 && !selectionMode) {
                                item(key = "library-status-bar") {
                                    LibraryViewStatusBar(
                                        sortKey = settings.librarySort,
                                        layout = settings.libraryLayout,
                                        activeFilterCount = activeFilterCount,
                                        horizontalPadding = 0.dp,
                                        onOpenSort = { sortSheet = true },
                                        onOpenFilter = { filterSheet = true },
                                        onOpenLayout = { layoutSheet = true },
                                    )
                                }
                            }
                            latestResume?.let { (work, progress) ->
                                item(key = "continue-listening") {
                                    ContinueListeningBanner(
                                        work = work,
                                        progress = progress,
                                        progressFraction =
                                            progressSummariesState.value[work.id]?.fraction(),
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
                        onClick = { work ->
                            if (selectionMode) toggleWorkSelected(work.id) else open(work.id)
                        },
                        modifier = Modifier.whispChromeScroll(enabled = !selectionMode),
                        state = activeWorksGrid,
                        tag = "library-grid",
                        compact = settings.libraryLayout == LibraryLayout.COMPACT_GRID,
                        progressOf = { work -> progressSummariesState.value[work.id]?.fraction() },
                        offlineOf = ::isWorkOfflineComplete,
                        hasSubtitlesOf = { it.id in subtitleWorkIdsState.value },
                        activeWorkId = activeMiniWorkId,
                        isPlaying = isPlaying,
                        selectionMode = selectionMode,
                        selectedIds = selectedWorkIds,
                        onLongClick = { work ->
                            if (selectionMode) toggleWorkSelected(work.id)
                            else quickActionWork = work
                        },
                        header = {
                            if (showWorkListControls && visibleCount > 0 && !selectionMode) {
                                item(
                                    key = "library-status-bar",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    LibraryViewStatusBar(
                                        sortKey = settings.librarySort,
                                        layout = settings.libraryLayout,
                                        activeFilterCount = activeFilterCount,
                                        horizontalPadding = 0.dp,
                                        onOpenSort = { sortSheet = true },
                                        onOpenFilter = { filterSheet = true },
                                        onOpenLayout = { layoutSheet = true },
                                    )
                                }
                            }
                            latestResume?.let { (work, progress) ->
                                item(
                                    key = "continue-listening",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    ContinueListeningBanner(
                                        work = work,
                                        progress = progress,
                                        progressFraction =
                                            progressSummariesState.value[work.id]?.fraction(),
                                        onOpenDetail = { open(work.id) },
                                        onResumePlay = { resumePlay(work.id) },
                                    )
                                }
                            }
                        },
                    )
            }
        }

        // Floating glass contextual batch action bar during multi-select mode.
        AnimatedVisibility(
            visible = selectionMode && selectedWorkIds.isNotEmpty(),
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = bottomChrome + 10.dp, start = 16.dp, end = 16.dp),
            enter =
                fadeIn(tween(if (reduced) 0 else 160)) +
                    slideInVertically(tween(if (reduced) 0 else 180)) { it / 2 },
            exit =
                fadeOut(tween(if (reduced) 0 else 120)) +
                    slideOutVertically(tween(if (reduced) 0 else 150)) { it / 2 },
        ) {
            Row(
                Modifier.widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .whispGlassSurface(
                        shape = RoundedCornerShape(24.dp),
                        borderColor = ext.accent.copy(alpha = 0.36f),
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BatchBarAction(
                    icon = WhispIcons.Outlined.FavoriteBorder,
                    label = "收藏",
                    onClick = {
                        val ids = selectedWorkIds.toList()
                        haptics.confirm()
                        graph.scope.launch {
                            try {
                                val updated =
                                    withContext(NonCancellable) {
                                        graph.library.toggleFavoriteBatch(ids)
                                    }
                                if (updated > 0) {
                                    graph.messages.tryEmit("已切换 $updated 部作品的收藏状态")
                                } else {
                                    graph.messages.tryEmit("所选作品已移除")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                graph.messages.tryEmit(e.message ?: "切换收藏失败")
                            }
                        }
                        exitSelectionMode()
                    },
                )
                BatchBarAction(
                    icon = WhispIcons.Outlined.Download,
                    label = "离线下载",
                    onClick = {
                        val ids = selectedWorkIds.toList()
                        haptics.confirm()
                        graph.scope.launch {
                            var succeeded = 0
                            var failed = 0
                            for (id in ids) {
                                try {
                                    graph.offline.downloadWork(id)
                                    succeeded++
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    failed++
                                }
                            }
                            val msg =
                                when {
                                    failed == 0 -> "已加入 $succeeded 部作品离线下载"
                                    succeeded > 0 -> "已加入 $succeeded 部作品离线下载，$failed 部失败"
                                    else -> "批量离线下载失败"
                                }
                            graph.messages.tryEmit(msg)
                        }
                        exitSelectionMode()
                    },
                )
                BatchBarAction(
                    icon = WhispIcons.AutoMirrored.Outlined.QueueMusic,
                    label = "加入歌单",
                    onClick = {
                        haptics.tick()
                        batchPlaylistWorkIds = selectedWorkIds.toList()
                    },
                )
            }
        }
    }

    batchPlaylistWorkIds?.let { workIds ->
        BatchAddWorksToPlaylistSheet(
            graph = graph,
            workIds = workIds,
            onDone = {
                batchPlaylistWorkIds = null
                exitSelectionMode()
            },
            onDismiss = { batchPlaylistWorkIds = null },
        )
    }

    if (creatingPlaylist) {
        WhispTextInputDialog(
            title = "新建歌单",
            value = newPlaylistName,
            onValueChange = { newPlaylistName = it },
            confirmLabel = "创建",
            label = "歌单名称（如：睡前助眠）",
            onConfirm = { name ->
                creatingPlaylist = false
                graph.scope.launch {
                    try {
                        withContext(NonCancellable) { graph.library.createPlaylist(name) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        graph.messages.tryEmit(e.message ?: "创建失败")
                    }
                }
            },
            onDismiss = { creatingPlaylist = false },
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
        LibraryFilterSheet(
            sourceList = sourceList,
            filterSourceId = filterSourceId,
            filterListen = filterListen,
            filterSubtitlesOnly = filterSubtitlesOnly,
            filterArtist = filterArtist,
            filterTag = filterTag,
            hasAdvancedFilter = hasAdvancedFilter,
            onSourceChange = { filterSourceId = it },
            onListenChange = { filterListen = it },
            onSubtitlesOnlyChange = { filterSubtitlesOnly = it },
            onArtistChange = { filterArtist = it },
            onTagChange = { filterTag = it },
            onClearAll = ::clearFilters,
            onDismiss = { filterSheet = false },
        )
    }

    if (layoutSheet) {
        LibraryLayoutSheet(
            selected = settings.libraryLayout,
            onSelect = { nextLayout ->
                scope.switchLayoutPreservingScroll(
                    graph,
                    settings.libraryLayout,
                    nextLayout,
                    activeWorksList,
                    activeWorksGrid,
                )
            },
            onDismiss = { layoutSheet = false },
        )
    }

    quickActionWork?.let { targetWork ->
        WorkQuickActionsSheet(
            work = targetWork,
            onPlay = { resumePlay(targetWork.id) },
            onToggleFavorite = {
                graph.scope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        graph.library.toggleFavorite(targetWork.id)
                    }
                }
            },
            onDownload = {
                val targetId = targetWork.id
                graph.scope.launchGuarded(
                    onError = { graph.messages.tryEmit(it.message ?: "下载失败") },
                ) {
                    graph.offline.downloadWork(targetId)
                    graph.messages.tryEmit("已开始离线下载")
                }
            },
            canDownload = targetWork.sourceId != null && !isWorkOfflineComplete(targetWork),
            onOpenDetail = { open(targetWork.id) },
            onStartMultiSelect = {
                selectionMode = true
                selectedWorkIds = setOf(targetWork.id)
            },
            onDismiss = { quickActionWork = null },
        )
    }

    if (sortSheet) {
        LibrarySortSheet(
            selected = settings.librarySort,
            onSelect = { key ->
                scope.launch { graph.settings.update { it.copy(librarySort = key) } }
            },
            onDismiss = { sortSheet = false },
        )
    }
}

@Composable
private fun BatchBarAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    val ext = whispColors
    Row(
        Modifier.heightIn(min = 44.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = ext.accent, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = ext.textPrimary)
    }
}
