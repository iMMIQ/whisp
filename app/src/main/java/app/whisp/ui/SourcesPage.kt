// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.whisp.AppGraph
import app.whisp.DlsiteLoginActivity
import app.whisp.R
import app.whisp.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun SourcesPage(
    graph: AppGraph,
    reselectTick: Int = 0,
    online: (String) -> Unit,
    dlsite: (String) -> Unit,
    storage: () -> Unit,
    openWork: (String) -> Unit = {},
) {
    val sources by graph.library.sourceList.collectAsStateWithLifecycle()
    val busy by graph.sync.busy.collectAsStateWithLifecycle()
    val downloadKeys by
        remember(graph) { graph.media.downloads.map { it.keys }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = emptySet())
    val workCountsBySource by graph.library.workCountsBySource.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var adding by rememberSaveable { mutableStateOf(false) }
    var remoteKind by rememberSaveable { mutableStateOf<String?>(null) }
    var asmrSheetOpen by rememberSaveable { mutableStateOf(false) }
    var editingAsmrSourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmingRemoveSource by remember { mutableStateOf<SourceEntity?>(null) }
    var confirmingRemoveOffline by remember { mutableStateOf<WorkEntity?>(null) }

    var handledReselectTick by rememberSaveable { mutableIntStateOf(reselectTick) }
    LaunchedEffect(reselectTick) {
        if (reselectTick < handledReselectTick) {
            handledReselectTick = reselectTick
        } else if (reselectTick > handledReselectTick) {
            handledReselectTick = reselectTick
            listState.animateScrollToItem(0)
        }
    }

    fun runAction(block: suspend () -> Unit) {
        scope.launchGuarded(
            onError = { graph.messages.tryEmit(it.message ?: "操作失败") },
            block = block,
        )
    }

    fun runAppAction(block: suspend () -> Unit) {
        graph.scope.launchGuarded(
            onError = { graph.messages.tryEmit(it.message ?: "操作失败") },
            block = block,
        )
    }

    val login =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            if (result.resultCode == android.app.Activity.RESULT_OK)
                result.data?.getStringExtra(DlsiteLoginActivity.SOURCE)?.let(dlsite)
        }
    val folder =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runAppAction {
                    val uriStr = uri.toString()
                    val hadSource =
                        graph.library.sourceList.value.any {
                            it.kindType == SourceKind.LOCAL && it.root == uriStr
                        }
                    graph.context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                    try {
                        val docId = DocumentsContract.getTreeDocumentId(uri)
                        val sourceId =
                            graph.library.addLocal(
                                uriStr,
                                docId.substringAfterLast('/').substringAfter(':').ifBlank {
                                    "本地作品"
                                },
                            )
                        graph.sync.scheduleScan(sourceId, force = true)
                    } catch (e: Throwable) {
                        if (!hadSource) {
                            try {
                                graph.context.contentResolver.releasePersistableUriPermission(
                                    uri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                                )
                            } catch (_: Exception) {}
                        }
                        throw e
                    }
                }
            }
        }

    val offlineTrackIndex by
        produceState(
            Triple(
                emptyList<String>(),
                emptyMap<String, List<String>>(),
                emptyMap<String, Int>(),
            ),
            graph,
            downloadKeys,
        ) {
            val ids = downloadKeys.toList()
            value =
                if (ids.isEmpty()) {
                    Triple(emptyList(), emptyMap(), emptyMap())
                } else {
                    withContext(Dispatchers.IO) {
                        val trackedTracks = chunkedQuery(ids) { graph.library.dao.tracksByIds(it) }
                        val trackedByWork = trackedTracks.groupBy({ it.workId }, { it.id })
                        val workIds = trackedByWork.keys.toList()
                        if (workIds.isEmpty()) {
                            Triple(emptyList(), emptyMap(), emptyMap())
                        } else {
                            val totalCounts =
                                chunkedQuery(workIds) { graph.library.dao.tracksForWorks(it) }
                                    .groupingBy { it.workId }
                                    .eachCount()
                            Triple(workIds, trackedByWork, totalCounts)
                        }
                    }
                }
        }
    val offlineWorkIds = offlineTrackIndex.first
    val trackedTrackIdsByWork = offlineTrackIndex.second
    val totalTrackCountByWork = offlineTrackIndex.third
    // Observe WorkEntity rows reactively so offlineAttachments flips immediately when
    // AttachmentsWorker finishes instead of freezing at "下载中 · 100%".
    val offlineWorks by
        remember(graph, offlineWorkIds) {
                if (offlineWorkIds.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    val chunks = offlineWorkIds.chunked(900)
                    if (chunks.size == 1) {
                        graph.library.dao.observeWorksByIds(chunks[0])
                    } else {
                        combine(chunks.map { graph.library.dao.observeWorksByIds(it) }) { arrays ->
                            arrays.asIterable().flatten().sortedByDescending { it.addedAt }
                        }
                    }
                }
            }
            .collectAsStateWithLifecycle(initialValue = emptyList())

    val ext = whispColors
    val reduced = LocalReducedMotion.current
    Column(
        Modifier.fillMaxSize().statusBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = 760.dp)
                .fillMaxWidth()
                .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.title_sources),
                style = MaterialTheme.typography.headlineLarge,
                color = ext.textPrimary,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            IconAction(
                WhispIcons.Outlined.Storage,
                "存储管理",
                ext.textSecondary,
                haptic = HapticKind.Tick,
                action = storage,
            )
            IconAction(
                WhispIcons.Outlined.Add,
                "添加来源",
                ext.textPrimary,
                haptic = HapticKind.Tick,
            ) {
                adding = true
            }
        }
        val bottomChrome = LocalBottomChromePadding.current
        LazyColumn(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize().whispChromeScroll(),
            state = listState,
            contentPadding =
                PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 12.dp + bottomChrome,
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(sources, key = { it.id }, contentType = { "source" }) { source ->
                val count = workCountsBySource[source.id] ?: 0
                WhispCardRow(
                    modifier = if (reduced) Modifier else Modifier.animateItem(),
                    padding = PaddingValues(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
                    onClick = {
                        when (source.kindType) {
                            SourceKind.ASMRONE -> online(source.id)
                            SourceKind.DLSITE -> dlsite(source.id)
                            else -> selectedId = source.id
                        }
                    },
                ) {
                    Box(
                        Modifier.size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ext.accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            sourceIcon(source.kindType),
                            null,
                            tint = ext.accent,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(
                            source.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = ext.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val statusText =
                            when {
                                source.id in busy ->
                                    if (source.kindType == SourceKind.DLSITE) "同步中" else "扫描中"
                                source.error != null ->
                                    if (source.kindType == SourceKind.DLSITE) "同步失败" else "扫描失败"
                                source.kindType == SourceKind.ASMRONE -> {
                                    val host =
                                        remember(source.root) {
                                            source.root.toHttpUrlOrNull()?.host ?: "ASMR.ONE"
                                        }
                                    val accountPart =
                                        when {
                                            source.username.isNotBlank() -> source.username
                                            source.secret.isNotBlank() -> "已配置令牌"
                                            else -> "未登录"
                                        }
                                    val countPart = if (count > 0) " · $count 部作品" else ""
                                    "$host · $accountPart$countPart"
                                }
                                count > 0 -> "${sourceLabel(source.kindType)} · $count 部作品"
                                else -> sourceLabel(source.kindType)
                            }
                        Text(
                            statusText,
                            style = MaterialTheme.typography.bodySmall.tnum,
                            color =
                                if (source.error != null && source.id !in busy)
                                    MaterialTheme.colorScheme.error
                                else ext.textSecondary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (source.id in busy) {
                        CircularProgressIndicator(
                            Modifier.padding(end = 10.dp).size(22.dp),
                            color = ext.accent,
                            strokeWidth = 2.dp,
                        )
                    } else if (source.kindType in setOf(SourceKind.ASMRONE, SourceKind.DLSITE)) {
                        IconAction(
                            WhispIcons.Outlined.MoreVert,
                            "管理${source.name}",
                            ext.textSecondary,
                        ) {
                            selectedId = source.id
                        }
                    } else {
                        IconAction(
                            WhispIcons.Outlined.Refresh,
                            "刷新${source.name}",
                            ext.textSecondary,
                            haptic = HapticKind.Tick,
                        ) {
                            graph.sync.scheduleScan(source.id)
                        }
                    }
                }
            }
            if (sources.isEmpty()) {
                item {
                    WhispEmptyState(
                        icon = WhispIcons.Outlined.CreateNewFolder,
                        title = "尚未配置媒体来源",
                        subtitle = "支持本地目录、SMB、NFS、WebDAV、ASMR.ONE 与 DLsite",
                        modifier = Modifier.padding(top = 36.dp),
                    ) {
                        FilledTonalButton(onClick = { adding = true }) {
                            Icon(WhispIcons.Outlined.CreateNewFolder, null)
                            Spacer(Modifier.width(10.dp))
                            Text(stringResource(R.string.action_add_works))
                        }
                    }
                }
            }
            if (offlineWorks.isNotEmpty()) {
                item(key = "offline-header", contentType = "header") {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "离线",
                            style = MaterialTheme.typography.titleLarge,
                            color = ext.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        IconAction(
                            WhispIcons.Outlined.PlayArrow,
                            "继续下载",
                            ext.accent,
                            haptic = HapticKind.Tick,
                        ) {
                            graph.offline.resumeDownloads()
                        }
                        IconAction(
                            WhispIcons.Outlined.Pause,
                            "暂停下载",
                            ext.textSecondary,
                            haptic = HapticKind.Tick,
                        ) {
                            graph.offline.pauseDownloads()
                        }
                    }
                }
            }
            items(offlineWorks, key = { it.id }, contentType = { "offline-work" }) { work ->
                val trackedTrackIds = trackedTrackIdsByWork[work.id].orEmpty()
                val totalTrackCount = totalTrackCountByWork[work.id] ?: trackedTrackIds.size
                OfflineWorkRow(
                    graph = graph,
                    work = work,
                    trackedTrackIds = trackedTrackIds,
                    totalTrackCount = totalTrackCount,
                    modifier = if (reduced) Modifier else Modifier.animateItem(),
                    openWork = openWork,
                    onRemove = { confirmingRemoveOffline = work },
                    onRetry = { retryIds ->
                        if (retryIds.isNotEmpty()) {
                            runAppAction { graph.offline.downloadTracks(work.id, retryIds) }
                        }
                    },
                    onRetryAttachments = {
                        runAppAction { graph.offline.retryAttachments(work.id) }
                    },
                )
            }
        }
    }

    if (adding) {
        AddSourceSheet(
            onDismiss = { adding = false },
            onAddDlsite = { login.launch(Intent(graph.context, DlsiteLoginActivity::class.java)) },
            onAddAsmrOne = { runAction { online(graph.library.ensureDefaultAsmrOne()) } },
            onAddCustomAsmr = {
                editingAsmrSourceId = null
                asmrSheetOpen = true
            },
            onAddLocal = { folder.launch(null) },
            onAddRemote = { remoteKind = it.raw },
        )
    }

    sources
        .firstOrNull { it.id == selectedId }
        ?.let { source ->
            SourceActionsSheet(
                source = source,
                onDismiss = { selectedId = null },
                onBrowseOnline = online,
                onBrowseDlsite = dlsite,
                onScan = graph.sync::scheduleScan,
                onEditAsmr = { id ->
                    editingAsmrSourceId = id
                    asmrSheetOpen = true
                },
                onReloginDlsite = { id ->
                    login.launch(
                        Intent(graph.context, DlsiteLoginActivity::class.java)
                            .putExtra(DlsiteLoginActivity.SOURCE, id),
                    )
                },
                onRequestRemove = { confirmingRemoveSource = it },
            )
        }

    confirmingRemoveSource?.let { source ->
        val isDlsite = source.kindType == SourceKind.DLSITE
        WhispConfirmDialog(
            title = if (isDlsite) "退出 DLsite 账号" else "移除来源",
            message =
                if (isDlsite) "退出账号「${source.name}」并清理已购索引？已离线保存的本地副本会保留。"
                else "移除来源「${source.name}」？未离线保存的作品索引将一并移除。",
            confirmLabel = if (isDlsite) "退出账号" else "移除",
            onConfirm = {
                confirmingRemoveSource = null
                runAppAction { graph.sync.removeSource(source.id) }
            },
            onDismiss = { confirmingRemoveSource = null },
        )
    }

    confirmingRemoveOffline?.let { work ->
        WhispConfirmDialog(
            title = "移除离线副本",
            message = "移除「${shortTitle(work.title).ifBlank { work.title }}」的离线文件？",
            confirmLabel = "移除",
            onConfirm = {
                confirmingRemoveOffline = null
                runAppAction { graph.offline.removeOffline(work.id) }
            },
            onDismiss = { confirmingRemoveOffline = null },
        )
    }

    remoteKind?.let { raw ->
        SourceKind.of(raw)?.let { kind -> RemoteSourceDialog(graph, kind) { remoteKind = null } }
    }

    if (asmrSheetOpen) {
        val editing = editingAsmrSourceId?.let { id ->
            sources.firstOrNull { it.id == id && it.kindType == SourceKind.ASMRONE }
        }
        if (editingAsmrSourceId == null || editing != null) {
            AsmrServerSheet(
                graph = graph,
                existing = editing,
                onChanged = { id -> graph.refreshAsmrCatalogs(id, clearItems = true) },
                onSaved = { id ->
                    asmrSheetOpen = false
                    editingAsmrSourceId = null
                    if (editing == null) online(id)
                },
                onDismiss = {
                    asmrSheetOpen = false
                    editingAsmrSourceId = null
                },
            )
        }
    }
}

private data class OfflineWorkUiState(
    val complete: Boolean = false,
    val partial: Boolean = false,
    val failed: Boolean = false,
    val attachmentsFailed: Boolean = false,
    val paused: Boolean = false,
    val percentage: Int = 0,
    val completedCount: Int = 0,
    val failedIds: List<String> = emptyList(),
)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun OfflineWorkRow(
    graph: AppGraph,
    work: WorkEntity,
    trackedTrackIds: List<String>,
    totalTrackCount: Int,
    modifier: Modifier = Modifier,
    openWork: (String) -> Unit,
    onRemove: () -> Unit,
    onRetry: (List<String>) -> Unit,
    onRetryAttachments: () -> Unit,
) {
    val ext = whispColors
    val uiState by
        remember(
                work.id,
                work.sourceId,
                work.offlineAttachments,
                trackedTrackIds,
                totalTrackCount,
            ) {
                val attachmentsReady = work.offlineAttachments || work.sourceId == null
                val attachmentInfosFlow =
                    if (attachmentsReady) {
                        flowOf<List<WorkInfo>?>(emptyList())
                    } else {
                        runCatching {
                            WorkManager.getInstance(graph.context)
                                .getWorkInfosForUniqueWorkFlow("attachments-${work.id}")
                                .map<List<WorkInfo>, List<WorkInfo>?> { it }
                                .onStart { emit(null) }
                        }
                            .getOrElse { flowOf<List<WorkInfo>?>(null) }
                    }
                combine(graph.media.downloads, attachmentInfosFlow) { downloads, attachmentInfos ->
                        val states = trackedTrackIds.mapNotNull { downloads[it] }
                        val completedCount = states.count { it.state == Download.STATE_COMPLETED }
                        val failedIds =
                            states
                                .filter { it.state == Download.STATE_FAILED }
                                .map { it.request.id }
                        val activeAudio = states.any {
                            it.state == Download.STATE_DOWNLOADING ||
                                it.state == Download.STATE_QUEUED
                        }
                        val allTrackedDone =
                            trackedTrackIds.isNotEmpty() &&
                                states.size == trackedTrackIds.size &&
                                completedCount == trackedTrackIds.size
                        val complete = attachmentsReady && allTrackedDone
                        val partial = complete && completedCount < totalTrackCount
                        val attachmentsPending = allTrackedDone && !attachmentsReady
                        val attachmentWorkActive =
                            attachmentInfos == null ||
                                attachmentInfos.any {
                                    it.state == WorkInfo.State.ENQUEUED ||
                                        it.state == WorkInfo.State.RUNNING ||
                                        it.state == WorkInfo.State.BLOCKED
                                }
                        val attachmentsFailed = attachmentsPending && !attachmentWorkActive
                        val active = activeAudio || (attachmentsPending && attachmentWorkActive)
                        val failed = failedIds.isNotEmpty() || attachmentsFailed
                        val paused =
                            !complete &&
                                !active &&
                                !failed &&
                                states.any { it.state == Download.STATE_STOPPED }
                        val pct =
                            if (trackedTrackIds.isEmpty()) 0
                            else {
                                val sum = states.sumOf {
                                    if (it.state == Download.STATE_COMPLETED) 100.0
                                    else
                                        (it.percentDownloaded.takeIf { v -> v >= 0f } ?: 0f)
                                            .toDouble()
                                }
                                (sum / trackedTrackIds.size).toInt().coerceIn(0, 100)
                            }
                        OfflineWorkUiState(
                            complete = complete,
                            partial = partial,
                            failed = failed,
                            attachmentsFailed = attachmentsFailed,
                            paused = paused,
                            percentage = pct,
                            completedCount = completedCount,
                            failedIds = failedIds,
                        )
                    }
                    .distinctUntilChanged()
            }
            .collectAsStateWithLifecycle(initialValue = OfflineWorkUiState())

    WhispCard(
        modifier = modifier,
        radius = 18.dp,
        padding = PaddingValues(12.dp),
        spacing = 0.dp,
        onClick = { openWork(work.id) },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Artwork(
                image = work.coverId?.let { WhispImage.Asset(it) },
                description = null,
                modifier =
                    Modifier.size(width = 50.dp, height = 40.dp).clip(RoundedCornerShape(10.dp)),
            )
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(
                    shortTitle(work.title).ifBlank { work.title },
                    style = MaterialTheme.typography.titleSmall,
                    color = ext.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        uiState.complete && uiState.partial ->
                            "已离线保存 · ${uiState.completedCount}/$totalTrackCount 曲"
                        uiState.complete -> "已离线保存"
                        uiState.failed &&
                            uiState.attachmentsFailed &&
                            uiState.failedIds.isEmpty() -> "附件下载失败"
                        uiState.failed -> "下载失败"
                        uiState.paused -> "已暂停 · ${uiState.percentage}%"
                        else -> "下载中 · ${uiState.percentage}%"
                    },
                    style = MaterialTheme.typography.bodySmall.tnum,
                    color =
                        when {
                            uiState.failed -> MaterialTheme.colorScheme.error
                            uiState.complete -> ext.positive
                            else -> ext.textSecondary
                        },
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (!uiState.complete && (work.sourceId != null || uiState.failedIds.isNotEmpty())) {
                IconAction(
                    WhispIcons.Outlined.Refresh,
                    "重试下载",
                    ext.textSecondary,
                    haptic = HapticKind.Tick,
                    action = {
                        if (uiState.attachmentsFailed && uiState.failedIds.isEmpty()) {
                            onRetryAttachments()
                        } else {
                            onRetry(uiState.failedIds.ifEmpty { trackedTrackIds })
                        }
                    },
                )
            }
            IconAction(
                WhispIcons.Outlined.DeleteOutline,
                if (uiState.complete) "移除离线副本" else "取消并移除下载",
                ext.textSecondary,
                haptic = HapticKind.Tick,
                action = onRemove,
            )
        }
        if (!uiState.complete) {
            LinearProgressIndicator(
                progress = { (uiState.percentage / 100f).coerceIn(0f, 1f) },
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(top = 10.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp)),
                color = if (uiState.failed) MaterialTheme.colorScheme.error else ext.accent,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
    }
}
