// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkManager
import app.whisp.AppGraph
import app.whisp.DlsiteLoginActivity
import app.whisp.R
import app.whisp.data.DlsiteOwnedWork
import app.whisp.data.LibraryLayout
import app.whisp.data.WhispImage
import app.whisp.data.WorkEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DlsiteGridItem(
    val owned: DlsiteOwnedWork,
    val entity: WorkEntity,
    val image: WhispImage?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DlsiteLibraryPage(
    graph: AppGraph,
    sourceId: String,
    back: () -> Unit,
    openOwned: (String) -> Unit,
) {
    val ext = whispColors
    val purchasesFlow = remember(sourceId) { graph.library.dlsitePurchasesState(sourceId) }
    val loadedWorks by purchasesFlow.collectAsStateWithLifecycle()
    val works = loadedWorks.orEmpty()
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    val sources by graph.library.sourceList.collectAsStateWithLifecycle()
    val busy by graph.sync.busy.collectAsStateWithLifecycle()
    val source = sources.firstOrNull { it.id == sourceId }
    val scanWorkActive by
        remember(sourceId, graph.context) {
                runCatching {
                        WorkManager.getInstance(graph.context)
                            .getWorkInfosForUniqueWorkFlow("scan-$sourceId")
                            .map { infos -> infos.any { !it.state.isFinished } }
                    }
                    .getOrDefault(flowOf(false))
            }
            .collectAsStateWithLifecycle(initialValue = false)
    val synchronizing = sourceId in busy || scanWorkActive
    var query by rememberSaveable(sourceId) { mutableStateOf("") }
    var sortByTitle by rememberSaveable(sourceId) { mutableStateOf(false) }
    var actionsSheet by rememberSaveable(sourceId) { mutableStateOf(false) }
    var layoutSheet by rememberSaveable(sourceId) { mutableStateOf(false) }
    var confirmingLogout by rememberSaveable(sourceId) { mutableStateOf(false) }
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val login =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            if (result.resultCode == Activity.RESULT_OK) graph.sync.scheduleScan(sourceId)
        }
    fun launchLogin() =
        login.launch(
            Intent(graph.context, DlsiteLoginActivity::class.java)
                .putExtra(DlsiteLoginActivity.SOURCE, sourceId),
        )
    val visible =
        remember(works, query, sortByTitle) {
            val text = query.trim()
            val filtered = works.filter {
                text.isBlank() ||
                    listOf(it.title, it.artist, it.circle, it.workno).any { field ->
                        field.contains(text, true)
                    }
            }
            if (sortByTitle) filtered.sortedBy { it.title } else filtered
        }
    val gridItems =
        remember(visible, sourceId) {
            visible.map { work ->
                val entity = work.entity(sourceId)
                val coverId = entity.coverId
                val coverUrl = work.coverUrl
                val image =
                    if (coverId != null && coverUrl != null)
                        WhispImage.Catalog(coverId, coverUrl, sourceId)
                    else null
                DlsiteGridItem(work, entity, image)
            }
        }
    Column(Modifier.fillMaxSize().statusBarsPadding().testTag("dlsite-library")) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                WhispIcons.AutoMirrored.Outlined.ArrowBack,
                stringResource(R.string.action_back_sources),
                action = back,
            )
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(
                    "已购作品",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.semantics { heading() },
                )
                if (works.isNotEmpty()) {
                    Text(
                        "${works.size} 部 · ${if (sortByTitle) "按作品名" else "按购买时间"}",
                        style = MaterialTheme.typography.labelSmall.tnum,
                        color = ext.textSecondary,
                    )
                }
            }
            IconAction(
                libraryLayoutIcon(settings.libraryLayout),
                stringResource(R.string.action_switch_layout),
                tint =
                    if (settings.libraryLayout != LibraryLayout.GRID) ext.accent
                    else ext.textPrimary,
                haptic = HapticKind.Tick,
            ) {
                layoutSheet = true
            }
            IconAction(
                WhispIcons.Outlined.MoreVert,
                "管理 DLsite 账号",
                ext.textPrimary,
                haptic = HapticKind.Tick,
            ) {
                actionsSheet = true
            }
        }
        WhispSearchBar(
            value = query,
            onValueChange = { query = it },
            placeholder = "搜索作品、声优、社团或编号",
            modifier =
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("dlsite-search"),
        )
        if (synchronizing && works.isEmpty()) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                color = ext.accent,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
        source?.error?.let { message ->
            val loginPrompt = remember { app.whisp.data.DlsiteLoginRequired().message.orEmpty() }
            val needLogin = message == loginPrompt || message.contains("登录")
            WhispErrorBanner(
                message = message,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                TextButton(
                    onClick = {
                        if (needLogin) launchLogin() else graph.sync.scheduleScan(sourceId)
                    },
                ) {
                    Text(if (needLogin) "登录" else "重试")
                }
            }
        }
        PullToRefreshBox(
            isRefreshing = synchronizing && works.isNotEmpty(),
            onRefresh = { graph.sync.scheduleScan(sourceId) },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            when {
                loadedWorks == null ->
                    if (settings.libraryLayout == LibraryLayout.LIST) WorkListSkeleton()
                    else
                        WorkGridSkeleton(
                            compact = settings.libraryLayout == LibraryLayout.COMPACT_GRID,
                        )
                visible.isEmpty() && !synchronizing ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        WhispEmptyState(
                            icon =
                                if (query.isBlank()) WhispIcons.Outlined.AccountCircle
                                else WhispIcons.Outlined.Search,
                            title = if (query.isBlank()) "暂无已购音声" else "没有匹配的作品",
                            subtitle =
                                if (
                                    query.isBlank() &&
                                        source?.lastScan == 0L &&
                                        source.error == null
                                )
                                    "尚未完成同步，点击下方按钮立即同步"
                                else null,
                        ) {
                            if (query.isBlank() && source?.error == null) {
                                FilledTonalButton(onClick = { graph.sync.scheduleScan(sourceId) }) {
                                    Icon(WhispIcons.Outlined.Refresh, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("立即同步")
                                }
                            }
                        }
                    }
                settings.libraryLayout == LibraryLayout.LIST ->
                    WorkList(
                        items = gridItems,
                        key = { it.owned.workno },
                        workOf = { it.entity },
                        imageOf = { it.image },
                        onClick = { item -> openOwned(item.owned.workno) },
                        state = listState,
                    )
                else ->
                    WorkGrid(
                        items = gridItems,
                        key = { it.owned.workno },
                        workOf = { it.entity },
                        imageOf = { it.image },
                        onClick = { item -> openOwned(item.owned.workno) },
                        state = gridState,
                        compact = settings.libraryLayout == LibraryLayout.COMPACT_GRID,
                    )
            }
        }
    }
    if (actionsSheet) {
        WhispSheet(onDismissRequest = { actionsSheet = false }) { dismiss ->
            Text(
                "管理 DLsite 账号",
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.Refresh,
                title = "同步",
            ) {
                dismiss()
                graph.sync.scheduleScan(sourceId)
            }
            WhispSheetRow(
                icon = WhispIcons.Outlined.SwapVert,
                title = if (sortByTitle) "按购买时间" else "按作品名",
            ) {
                dismiss()
                sortByTitle = !sortByTitle
            }
            WhispSheetRow(
                icon = WhispIcons.AutoMirrored.Outlined.Login,
                title = "重新登录",
            ) {
                dismiss()
                launchLogin()
            }
            WhispSheetRow(
                icon = WhispIcons.Outlined.Description,
                title = "导出诊断",
            ) {
                dismiss()
                scope.launch {
                    try {
                        val share =
                            withContext(Dispatchers.IO) { graph.dlsiteDiagnostics.shareIntent() }
                        graph.context.startActivity(
                            Intent.createChooser(share, "导出诊断")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        graph.messages.tryEmit(e.message ?: "导出失败")
                    }
                }
            }
            WhispSheetRow(
                icon = WhispIcons.Outlined.DeleteOutline,
                title = "退出账号",
                subtitle = "清理已购索引，已离线文件会保留",
                tint = MaterialTheme.colorScheme.error,
            ) {
                dismiss()
                confirmingLogout = true
            }
            Spacer(Modifier.navigationBarsPadding().height(8.dp))
        }
    }
    if (layoutSheet) {
        LibraryLayoutSheet(
            selected = settings.libraryLayout,
            onSelect = { nextLayout ->
                scope.switchLayoutPreservingScroll(
                    graph,
                    settings.libraryLayout,
                    nextLayout,
                    listState,
                    gridState,
                )
            },
            onDismiss = { layoutSheet = false },
        )
    }
    if (confirmingLogout) {
        WhispConfirmDialog(
            title = "退出 DLsite 账号",
            message = "退出账号并清理已购作品索引？已离线保存的本地副本会保留。",
            confirmLabel = "确认退出",
            onConfirm = {
                confirmingLogout = false
                graph.scope.launch {
                    runCatching { graph.sync.removeSource(sourceId) }
                        .onFailure { graph.messages.tryEmit(it.message ?: "退出 DLsite 账号失败") }
                }
                back()
            },
            onDismiss = { confirmingLogout = false },
        )
    }
}
