// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val AsmrPrimaryTabs =
    listOf(
        "create_date" to "最新",
        "dl_count" to "热门",
        AsmrQueryMode.REVIEWS to "我的列表",
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AsmrOnePage(
    graph: AppGraph,
    sourceId: String,
    initialFacet: AsmrFacet? = null,
    catalogScopeKey: String? = null,
    back: () -> Unit,
    open: (AsmrWork) -> Unit,
) {
    val catalog = remember(graph, catalogScopeKey) { graph.asmrCatalogFor(catalogScopeKey) }
    val active by catalog.query.collectAsStateWithLifecycle()
    val rawState by catalog.state.collectAsStateWithLifecycle()
    val sourceMatches = active?.sourceId == sourceId
    val query = active?.takeIf { it.sourceId == sourceId } ?: AsmrQuery(sourceId)
    val state = if (sourceMatches) rawState else AsmrCatalogState(refreshing = true)
    val sources by graph.library.sourceList.collectAsStateWithLifecycle()
    val source = remember(sources, sourceId) { sources.firstOrNull { it.id == sourceId } }
    val isLoggedIn = source?.secret?.isNotBlank() == true
    val hostLabel =
        remember(source?.root) { source?.root?.toHttpUrlOrNull()?.host ?: "api.asmr.one" }

    var text by rememberSaveable(sourceId, catalogScopeKey) { mutableStateOf(query.text) }
    var editing by remember { mutableStateOf(false) }
    var filters by rememberSaveable(sourceId, catalogScopeKey) { mutableStateOf(false) }
    var showServerSheet by rememberSaveable(sourceId) { mutableStateOf(false) }
    var showPlaylistPicker by rememberSaveable(sourceId) { mutableStateOf(false) }
    var reviewTarget by remember { mutableStateOf<AsmrWork?>(null) }
    var listViewOverride by
        rememberSaveable(sourceId, catalogScopeKey) { mutableStateOf<Boolean?>(null) }
    val useListView = listViewOverride ?: (query.searching || query.isReviews || query.isPlaylist)
    val history by graph.settings.asmrSearchHistory.collectAsStateWithLifecycle()
    val rawFacets by catalog.facets.collectAsStateWithLifecycle()
    val facets = if (sourceMatches) rawFacets else emptyList()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val haptics = rememberWhispHaptics()
    val grid = rememberLazyGridState()
    val list = rememberLazyListState()

    val requiresAuthForActiveTab = (query.isReviews || query.isPlaylist) && !isLoggedIn

    var scrollTopNonce by remember { mutableIntStateOf(0) }
    var handledScrollNonce by remember { mutableIntStateOf(0) }

    fun submit(next: AsmrQuery) {
        text = next.text
        focus.clearFocus()
        editing = false
        if ((next.isReviews || next.isPlaylist) && !isLoggedIn) {
            catalog.selectWithoutLoad(next)
        } else if (query == next) {
            catalog.refresh(clearItems = false)
        } else {
            catalog.submit(next)
        }
        scrollTopNonce++
    }

    var displayedQuery by
        rememberSaveable(sourceId, catalogScopeKey) { mutableStateOf(encodeAsmrQuery(query)) }
    LaunchedEffect(sourceId, initialFacet, catalog) {
        val saved = decodeAsmrQuery(displayedQuery)?.takeIf { it.sourceId == sourceId }
        if (catalog.query.value == null && saved != null && saved != AsmrQuery(sourceId)) {
            catalog.submit(saved)
        } else if (initialFacet != null && catalog.query.value == null) {
            catalog.submit(AsmrQuery(sourceId, facets = listOf(initialFacet)))
        } else if (catalog.query.value?.sourceId != sourceId) {
            catalog.submit(saved ?: AsmrQuery(sourceId))
        }
    }
    LaunchedEffect(active, useListView, requiresAuthForActiveTab, scrollTopNonce) {
        val matchedActive = active?.takeIf { it.sourceId == sourceId } ?: return@LaunchedEffect
        val encoded = encodeAsmrQuery(matchedActive)
        val queryChanged = displayedQuery != encoded
        val needsScroll = queryChanged || scrollTopNonce != handledScrollNonce
        if (queryChanged) {
            text = matchedActive.text
        }
        if (needsScroll && !requiresAuthForActiveTab) {
            if (useListView) list.scrollToItem(0) else grid.scrollToItem(0)
        }
        if (queryChanged) displayedQuery = encoded
        handledScrollNonce = scrollTopNonce
    }

    // Trigger next-page pagination when scrolling near the end of either list or grid.
    val nearEnd by
        remember(useListView) {
            derivedStateOf {
                val (last, total) =
                    if (useListView) {
                        val info = list.layoutInfo
                        (info.visibleItemsInfo.lastOrNull()?.index ?: 0) to info.totalItemsCount
                    } else {
                        val info = grid.layoutInfo
                        (info.visibleItemsInfo.lastOrNull()?.index ?: 0) to info.totalItemsCount
                    }
                total > 0 && last >= total - 4
            }
        }
    LaunchedEffect(
        nearEnd,
        state.items.size,
        state.hasMore,
        state.refreshing,
        state.appending,
        state.page,
    ) {
        if (
            nearEnd &&
                state.items.isNotEmpty() &&
                state.hasMore &&
                !state.refreshing &&
                !state.appending
        ) {
            catalog.loadNextPage()
        }
    }

    // Incrementally cache AsmrGridItem by work.id so appending pages is O(newItems) instead of
    // re-hashing stableId() across every previously loaded page.
    val gridItemCache = remember(sourceId) { HashMap<Long, Pair<AsmrWork, AsmrGridItem>>() }
    val gridItems =
        remember(state.items, sourceId) {
            val mapped = ArrayList<AsmrGridItem>(state.items.size)
            for (work in state.items) {
                val cached = gridItemCache[work.id]
                val item =
                    if (cached != null && cached.first == work) {
                        cached.second
                    } else {
                        val entity = work.entity(sourceId)
                        val coverId = entity.coverId
                        val coverUrl = work.coverUrl
                        val image =
                            if (coverId != null && coverUrl != null)
                                WhispImage.Catalog(coverId, coverUrl, sourceId)
                            else null
                        AsmrGridItem(work, entity, image).also {
                            gridItemCache[work.id] = work to it
                        }
                    }
                mapped.add(item)
            }
            if (gridItemCache.size > (state.items.size * 2).coerceAtLeast(256)) {
                val liveIds = state.items.mapTo(HashSet(state.items.size)) { it.id }
                gridItemCache.keys.retainAll(liveIds)
            }
            mapped
        }
    val suggestedHistory =
        remember(editing, history, text) {
            if (editing)
                history.filter { text.isBlank() || it.contains(text, ignoreCase = true) }.take(4)
            else emptyList()
        }
    val suggestedFacets =
        remember(editing, facets, text, query.facets) {
            if (editing && text.isNotBlank())
                facets.filter { it.name.contains(text, true) && it !in query.facets }.take(4)
            else emptyList()
        }
    val showSuggestions = editing && (suggestedHistory.isNotEmpty() || suggestedFacets.isNotEmpty())
    BackHandler(enabled = showSuggestions) {
        focus.clearFocus()
        editing = false
    }

    val ext = whispColors
    val reduced = LocalReducedMotion.current
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                WhispIcons.AutoMirrored.Outlined.ArrowBack,
                stringResource(app.whisp.R.string.action_back_sources),
                action = back,
            )
            Column(
                Modifier.weight(1f)
                    .padding(start = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        focus.clearFocus()
                        showServerSheet = true
                    }
                    .padding(vertical = 2.dp),
            ) {
                Text(
                    initialFacet?.name
                        ?: if (query.isPlaylist) query.playlistName.ifBlank { "ASMR.ONE" }
                        else "ASMR.ONE",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                val authSummary =
                    when {
                        source?.username?.isNotBlank() == true -> source.username
                        isLoggedIn -> "已配置令牌"
                        else -> "点击切换节点或登录"
                    }
                Text(
                    "$hostLabel · $authSummary",
                    style = MaterialTheme.typography.labelSmall.tnum,
                    color = if (isLoggedIn) ext.accent.copy(alpha = 0.9f) else ext.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconAction(
                WhispIcons.Outlined.Dns,
                "切换节点与账号",
                if (isLoggedIn) ext.accent else ext.textSecondary,
                haptic = HapticKind.Tick,
            ) {
                focus.clearFocus()
                showServerSheet = true
            }
            IconAction(
                WhispIcons.Outlined.Refresh,
                "刷新在线作品",
                ext.textSecondary,
                haptic = HapticKind.Tick,
            ) {
                if (!requiresAuthForActiveTab) catalog.refresh(clearItems = false)
            }
        }
        WhispSearchBar(
            value = text,
            onValueChange = { text = it.take(300) },
            placeholder = "作品、声优、RJ",
            modifier =
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("asmr-search")
                    .onFocusChanged { editing = it.isFocused },
            clearLabel = "清空检索",
            submitLabel = "提交在线搜索",
            onClear = {
                text = ""
                submit(query.forCatalog(text = ""))
            },
            onSubmit = { submit(query.forCatalog(text = text.trim())) },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
                WhispExpandVisibility(
                    visible =
                        query.mode == AsmrQueryMode.CATALOG &&
                            (query.facets.isNotEmpty() || query.subtitlesOnly),
                ) {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(query.facets, key = { "${it.kind}|${it.name}" }) { facet ->
                            RemovableFilterChip(
                                label = facet.name,
                                closeDescription = "移除${facet.name}",
                                iconSize = 16.dp,
                            ) {
                                haptics.tick()
                                submit(
                                    query.copy(text = text.trim(), facets = query.facets - facet),
                                )
                            }
                        }
                        if (query.subtitlesOnly) {
                            item {
                                RemovableFilterChip(
                                    label = "有字幕",
                                    closeDescription = "移除字幕筛选",
                                    iconSize = 16.dp,
                                ) {
                                    haptics.tick()
                                    submit(query.copy(text = text.trim(), subtitlesOnly = false))
                                }
                            }
                        }
                    }
                }
                val activePrimaryTab =
                    if (query.isReviews || query.isPlaylist) AsmrQueryMode.REVIEWS else query.order
                WhispTabBar(
                    options = AsmrPrimaryTabs,
                    selected = activePrimaryTab,
                    onSelect = { selectedTab ->
                        haptics.tick()
                        submit(
                            if (selectedTab == AsmrQueryMode.REVIEWS) query.forReviews()
                            else query.forCatalog(text = text.trim(), order = selectedTab),
                        )
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val activeFilterCount = query.facets.size + if (query.subtitlesOnly) 1 else 0
                    StatusStripChip(
                        icon = WhispIcons.Outlined.Tune,
                        label = if (activeFilterCount > 0) "筛选 · $activeFilterCount" else "筛选",
                        active = activeFilterCount > 0,
                        accent = ext.accent,
                        description = "筛选作品",
                    ) {
                        haptics.tick()
                        focus.clearFocus()
                        filters = true
                    }
                    Spacer(Modifier.weight(1f))
                    StatusStripChip(
                        icon =
                            if (useListView) WhispIcons.AutoMirrored.Outlined.ViewList
                            else WhispIcons.Outlined.GridView,
                        label = if (useListView) "列表" else "网格",
                        active = listViewOverride != null,
                        accent = ext.secondaryAccent,
                        description = if (useListView) "切换为网格视图" else "切换为列表视图",
                    ) {
                        haptics.tick()
                        listViewOverride = !useListView
                    }
                }
                WhispExpandVisibility(visible = query.isReviews || query.isPlaylist) {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(AsmrReviewProgress.ALL_FILTERS, key = { "rev_${it.first}" }) {
                            (filterKey, label) ->
                            FilterChip(
                                selected = query.isReviews && query.reviewFilter == filterKey,
                                onClick = {
                                    haptics.tick()
                                    submit(query.forReviews(filter = filterKey))
                                },
                                label = { Text(label, fontSize = 13.sp) },
                            )
                        }
                        item(key = "cloud_playlists") {
                            FilterChip(
                                selected = query.isPlaylist,
                                onClick = {
                                    haptics.tick()
                                    if (!isLoggedIn) showServerSheet = true
                                    else showPlaylistPicker = true
                                },
                                leadingIcon = {
                                    Icon(
                                        WhispIcons.AutoMirrored.Outlined.QueueMusic,
                                        null,
                                        Modifier.size(16.dp),
                                    )
                                },
                                label = {
                                    Text(
                                        if (query.isPlaylist) query.playlistName.ifBlank { "云端歌单" }
                                        else "云端歌单",
                                        fontSize = 13.sp,
                                    )
                                },
                            )
                        }
                    }
                }
                if (
                    state.refreshError != null &&
                        state.items.isNotEmpty() &&
                        !requiresAuthForActiveTab
                ) {
                    WhispErrorBanner(
                        message = if (state.authRequired) state.refreshError else "刷新失败",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        if (state.authRequired) {
                            TextButton(onClick = { showServerSheet = true }) { Text("重新登录") }
                        } else {
                            TextButton(onClick = { showServerSheet = true }) { Text("切换节点") }
                            TextButton(onClick = { catalog.refresh(clearItems = false) }) {
                                Text("重试")
                            }
                        }
                    }
                }
                PullToRefreshBox(
                    isRefreshing = state.refreshing && state.items.isNotEmpty(),
                    onRefresh = {
                        if (!requiresAuthForActiveTab) catalog.refresh(clearItems = false)
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    if (!requiresAuthForActiveTab && useListView) {
                        val bottomChrome = LocalBottomChromePadding.current
                        LazyColumn(
                            Modifier.fillMaxSize().testTag("asmr-results"),
                            state = list,
                            contentPadding =
                                PaddingValues(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = 10.dp,
                                    bottom = 10.dp + bottomChrome,
                                ),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(gridItems, key = { it.entity.id }) { item ->
                                AsmrWorkListRow(
                                    item = item,
                                    modifier = if (reduced) Modifier else Modifier.animateItem(),
                                    onOpen = { open(item.work) },
                                    onReviewClick = {
                                        if (!isLoggedIn) showServerSheet = true
                                        else reviewTarget = item.work
                                    },
                                )
                            }
                            item {
                                CatalogAppend(state.appending, state.appendError) {
                                    catalog.retryAppend()
                                }
                            }
                        }
                    } else if (!requiresAuthForActiveTab) {
                        WorkGrid(
                            items = gridItems,
                            key = { it.entity.id },
                            workOf = { it.entity },
                            imageOf = { it.image },
                            onClick = { open(it.work) },
                            state = grid,
                            tag = "asmr-grid",
                            footer = {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    CatalogAppend(state.appending, state.appendError) {
                                        catalog.retryAppend()
                                    }
                                }
                            },
                        )
                    }
                    if (requiresAuthForActiveTab) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            WhispEmptyState(
                                icon = WhispIcons.Outlined.AccountCircle,
                                title = "请先登录 ASMR.ONE",
                                subtitle = "登录后可同步想听、在听、听过等个人列表并随时更新状态",
                            ) {
                                Button(onClick = { showServerSheet = true }) {
                                    Text("登录账号")
                                }
                            }
                        }
                    } else if (state.items.isEmpty()) {
                        if (state.refreshing) {
                            if (useListView) WorkListSkeleton() else WorkGridSkeleton()
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                when {
                                    state.refreshError != null ->
                                        WhispEmptyState(
                                            icon =
                                                if (state.authRequired)
                                                    WhispIcons.Outlined.AccountCircle
                                                else WhispIcons.Outlined.CloudOff,
                                            title = if (state.authRequired) "需要重新登录" else "无法加载目录",
                                            subtitle = state.refreshError,
                                        ) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                if (state.authRequired) {
                                                    Button(onClick = { showServerSheet = true }) {
                                                        Text("重新登录")
                                                    }
                                                } else {
                                                    FilledTonalButton(
                                                        onClick = {
                                                            catalog.refresh(clearItems = true)
                                                        },
                                                    ) {
                                                        Text("重试")
                                                    }
                                                    OutlinedButton(
                                                        onClick = { showServerSheet = true },
                                                    ) {
                                                        Text("切换节点")
                                                    }
                                                }
                                            }
                                        }
                                    else ->
                                        WhispEmptyState(
                                            icon =
                                                when {
                                                    query.searching -> WhispIcons.Outlined.Search
                                                    query.isReviews || query.isPlaylist ->
                                                        WhispIcons.Outlined.Bookmarks
                                                    else -> WhispIcons.Outlined.Headphones
                                                },
                                            title =
                                                when {
                                                    query.searching -> "没有匹配的作品"
                                                    query.isReviews -> "该分类下暂无标记作品"
                                                    query.isPlaylist -> "该云端歌单暂无作品"
                                                    else -> "暂无作品"
                                                },
                                        )
                                }
                            }
                        }
                    }
                }
            }
            AsmrSuggestionsOverlay(
                visible = showSuggestions,
                suggestedHistory = suggestedHistory,
                suggestedFacets = suggestedFacets,
                onDismiss = {
                    focus.clearFocus()
                    editing = false
                },
                onSelectHistory = { value -> submit(query.forCatalog(text = value)) },
                onSelectFacet = { facet ->
                    submit(
                        query.forCatalog(text = "", facets = (query.facets + facet).distinct()),
                    )
                },
                onClearHistory = { scope.launch { graph.settings.clearAsmrSearchHistory() } },
            )
        }
    }
    if (filters) {
        AsmrFilters(query, facets, { filters = false }) { next ->
            submit(next.forCatalog(text = text.trim()))
        }
    }
    if (showServerSheet) {
        AsmrServerSheet(
            graph = graph,
            existing = source,
            onSaved = { showServerSheet = false },
            onDismiss = { showServerSheet = false },
        )
    }
    if (showPlaylistPicker) {
        AsmrPlaylistPickerSheet(
            graph = graph,
            sourceId = sourceId,
            selectedPlaylistId = query.playlistId,
            onSelect = { pl ->
                submit(
                    query.copy(
                        mode = AsmrQueryMode.PLAYLIST,
                        playlistId = pl.id,
                        playlistName = pl.displayName,
                    ),
                )
            },
            onRequestLogin = { showServerSheet = true },
            onDismiss = { showPlaylistPicker = false },
        )
    }
    reviewTarget?.let { targetWork ->
        AsmrReviewSheet(
            graph = graph,
            sourceId = sourceId,
            workId = targetWork.id,
            rjCode = targetWork.rj,
            workTitle = targetWork.title,
            initialReview = targetWork.review?.takeIf { it.hasAny },
            activePlaylistId = query.playlistId.takeIf { query.isPlaylist },
            activePlaylistName = query.playlistName.takeIf { query.isPlaylist },
            onUpdated = { updated ->
                graph.updateAsmrWorkReview(sourceId, targetWork.id, updated)
            },
            onRemovedFromPlaylist =
                if (query.isPlaylist) {
                    { catalog.removeWork(targetWork.id) }
                } else null,
            onRequestLogin = { showServerSheet = true },
            onDismiss = { reviewTarget = null },
        )
    }
}
