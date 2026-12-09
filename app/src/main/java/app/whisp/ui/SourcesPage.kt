// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import app.whisp.AppGraph
import app.whisp.DlsiteLoginActivity
import app.whisp.R
import app.whisp.data.*
import app.whisp.system.LanDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private fun sourceIcon(kind: SourceKind?): ImageVector =
    when (kind) {
        SourceKind.LOCAL -> WhispIcons.Outlined.FolderOpen
        SourceKind.SMB -> WhispIcons.Outlined.Dns
        SourceKind.NFS -> WhispIcons.Outlined.Lan
        SourceKind.WEBDAV -> WhispIcons.Outlined.CloudQueue
        SourceKind.ASMRONE -> WhispIcons.Outlined.Headphones
        SourceKind.DLSITE -> WhispIcons.Outlined.AccountCircle
        null -> WhispIcons.Outlined.CloudQueue
    }

private fun sourceLabel(kind: SourceKind?): String =
    when (kind) {
        SourceKind.LOCAL -> "本地目录"
        SourceKind.SMB -> "SMB 共享"
        SourceKind.NFS -> "NFS 网络文件"
        SourceKind.WEBDAV -> "WebDAV"
        SourceKind.ASMRONE -> "在线目录"
        SourceKind.DLSITE -> "官方已购"
        null -> "来源"
    }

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
    val downloads by graph.media.downloads.collectAsStateWithLifecycle()
    val works by graph.library.works.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var adding by rememberSaveable { mutableStateOf(false) }
    var remoteKind by rememberSaveable { mutableStateOf<String?>(null) }
    var asmrSheetOpen by rememberSaveable { mutableStateOf(false) }
    var editingAsmrSourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmingRemoveSource by remember { mutableStateOf<SourceEntity?>(null) }
    var confirmingRemoveOffline by remember { mutableStateOf<WorkEntity?>(null) }

    LaunchedEffect(reselectTick) {
        if (reselectTick > 0) listState.animateScrollToItem(0)
    }

    fun runAction(block: suspend () -> Unit) {
        scope.launchGuarded(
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
                runAction {
                    graph.context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                    val docId = DocumentsContract.getTreeDocumentId(uri)
                    val sourceId =
                        graph.library.addLocal(
                            uri.toString(),
                            docId.substringAfterLast('/').substringAfter(':').ifBlank { "本地作品" },
                        )
                    graph.sync.scheduleScan(sourceId, force = true)
                }
            }
        }

    val trackIdsByWork by
        produceState(emptyMap<String, List<String>>(), graph, downloads.keys) {
            val ids = downloads.keys.toList()
            value =
                if (ids.isEmpty()) emptyMap()
                else
                    withContext(Dispatchers.IO) {
                        val workIds =
                            chunkedQuery(ids) { graph.library.dao.tracksByIds(it) }
                                .mapTo(LinkedHashSet()) { it.workId }
                                .toList()
                        if (workIds.isEmpty()) emptyMap()
                        else
                            chunkedQuery(workIds) { graph.library.dao.tracksForWorks(it) }
                                .groupBy({ it.workId }, { it.id })
                    }
        }
    val workCountsBySource =
        remember(works) { works.mapNotNull { it.sourceId }.groupingBy { it }.eachCount() }
    val offlineWorks =
        remember(works, trackIdsByWork, downloads) {
            works.filter { work -> trackIdsByWork[work.id].orEmpty().any { it in downloads } }
        }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.title_sources),
                style = MaterialTheme.typography.headlineLarge,
                color = Cream,
                modifier = Modifier.weight(1f),
            )
            IconAction(
                WhispIcons.Outlined.Storage,
                "存储管理",
                Muted,
                haptic = HapticKind.Tick,
                action = storage,
            )
            IconAction(WhispIcons.Outlined.Add, "添加来源", Cream, haptic = HapticKind.Tick) {
                adding = true
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(sources, key = { it.id }) { source ->
                val count = workCountsBySource[source.id] ?: 0
                WhispCardRow(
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
                            .background(Rose.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            sourceIcon(source.kindType),
                            null,
                            tint = Rose,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(
                            source.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = Cream,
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
                                    val host = source.root.toHttpUrlOrNull()?.host ?: "ASMR.ONE"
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
                                else Muted,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (source.id in busy) {
                        CircularProgressIndicator(
                            Modifier.padding(end = 10.dp).size(22.dp),
                            color = Rose,
                            strokeWidth = 2.dp,
                        )
                    } else if (source.kindType in setOf(SourceKind.ASMRONE, SourceKind.DLSITE)) {
                        IconAction(WhispIcons.Outlined.MoreVert, "管理${source.name}", Muted) {
                            selectedId = source.id
                        }
                    } else {
                        IconAction(
                            WhispIcons.Outlined.Refresh,
                            "刷新${source.name}",
                            Muted,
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
                            Text("添加作品")
                        }
                    }
                }
            }
            if (offlineWorks.isNotEmpty()) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "离线",
                            style = MaterialTheme.typography.titleLarge,
                            color = Cream,
                            modifier = Modifier.weight(1f),
                        )
                        IconAction(
                            WhispIcons.Outlined.PlayArrow,
                            "继续下载",
                            Rose,
                            haptic = HapticKind.Tick,
                        ) {
                            graph.offline.resumeDownloads()
                        }
                        IconAction(
                            WhispIcons.Outlined.Pause,
                            "暂停下载",
                            Muted,
                            haptic = HapticKind.Tick,
                        ) {
                            graph.offline.pauseDownloads()
                        }
                    }
                }
            }
            items(offlineWorks, key = { it.id }) { work ->
                val trackIds = trackIdsByWork[work.id].orEmpty()
                val states = trackIds.mapNotNull { downloads[it] }
                val complete =
                    work.offlineAttachments &&
                        trackIds.all { downloads[it]?.state == Download.STATE_COMPLETED }
                val failed = states.any { it.state == Download.STATE_FAILED }
                val active = states.any {
                    it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED
                }
                val paused =
                    !complete && !active && states.any { it.state == Download.STATE_STOPPED }
                val percentage =
                    states.map { it.percentDownloaded.takeIf { value -> value >= 0 } ?: 0f }.sum() /
                        trackIds.size.coerceAtLeast(1)
                WhispCard(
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
                                Modifier.size(width = 50.dp, height = 40.dp)
                                    .clip(RoundedCornerShape(10.dp)),
                        )
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(
                                shortTitle(work.title).ifBlank { work.title },
                                style = MaterialTheme.typography.titleSmall,
                                color = Cream,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    complete -> "已离线保存"
                                    failed -> "下载失败"
                                    paused -> "已暂停 · ${percentage.toInt()}%"
                                    else -> "下载中 · ${percentage.toInt()}%"
                                },
                                style = MaterialTheme.typography.bodySmall.tnum,
                                color =
                                    when {
                                        failed -> MaterialTheme.colorScheme.error
                                        complete -> Rose.copy(alpha = 0.85f)
                                        else -> Muted
                                    },
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        IconAction(
                            if (complete) WhispIcons.Outlined.DeleteOutline
                            else WhispIcons.Outlined.Refresh,
                            if (complete) "移除离线副本" else "重试下载",
                            Muted,
                            haptic = HapticKind.Tick,
                        ) {
                            if (complete) confirmingRemoveOffline = work
                            else runAction { graph.offline.downloadWork(work.id) }
                        }
                    }
                    if (!complete) {
                        LinearProgressIndicator(
                            progress = { (percentage / 100).coerceIn(0f, 1f) },
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(top = 10.dp)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(999.dp)),
                            color = if (failed) MaterialTheme.colorScheme.error else Rose,
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                    }
                }
            }
        }
    }

    if (adding) {
        WhispSheet(onDismissRequest = { adding = false }) { dismiss ->
            Text(
                "添加来源",
                style = MaterialTheme.typography.headlineSmall,
                color = Cream,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.AccountCircle,
                    title = "DLsite",
                    subtitle = "登录 viviON ID 同步已购音声",
                    onClick = {
                        dismiss()
                        login.launch(Intent(graph.context, DlsiteLoginActivity::class.java))
                    },
                )
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Headphones,
                    title = "ASMR.ONE",
                    subtitle = "浏览公开作品目录与在线字幕",
                    onClick = {
                        dismiss()
                        runAction { online(graph.library.addAsmrOne()) }
                    },
                )
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Explore,
                    title = "自定义 Kikoeru / 镜像站",
                    subtitle = "连接 ASMR.ONE 镜像或自建 Kikoeru 服务器",
                    onClick = {
                        dismiss()
                        editingAsmrSourceId = null
                        asmrSheetOpen = true
                    },
                )
                WhispSheetRow(
                    icon = WhispIcons.Outlined.FolderOpen,
                    title = "本地目录",
                    subtitle = "授权扫描设备中的音频与视频文件夹",
                    onClick = {
                        dismiss()
                        folder.launch(null)
                    },
                )
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Dns,
                    title = "SMB",
                    subtitle = "连接局域网 SMB 2/3 文件共享",
                    onClick = {
                        dismiss()
                        remoteKind = SourceKind.SMB.raw
                    },
                )
                WhispSheetRow(
                    icon = WhispIcons.Outlined.CloudQueue,
                    title = "WebDAV",
                    subtitle = "通过 HTTPS 挂载远程媒体库",
                    onClick = {
                        dismiss()
                        remoteKind = SourceKind.WEBDAV.raw
                    },
                )
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Lan,
                    title = "NFS",
                    subtitle = "直连 NAS 导出目录（NFS 3 / 4.0 / 4.2）",
                    onClick = {
                        dismiss()
                        remoteKind = SourceKind.NFS.raw
                    },
                )
                Spacer(Modifier.height(10.dp))
            }
        }
    }

    sources
        .firstOrNull { it.id == selectedId }
        ?.let { source ->
            WhispSheet(onDismissRequest = { selectedId = null }) { dismiss ->
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(source.name, style = MaterialTheme.typography.headlineSmall, color = Cream)
                    if (source.kindType != SourceKind.DLSITE) {
                        Text(source.root, color = Muted, fontSize = 13.sp)
                    }
                    source.error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                val kind = source.kindType
                if (kind == SourceKind.ASMRONE || kind == SourceKind.DLSITE) {
                    WhispSheetRow(icon = WhispIcons.Outlined.Explore, title = "浏览") {
                        dismiss()
                        if (kind == SourceKind.ASMRONE) online(source.id) else dlsite(source.id)
                    }
                }
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Refresh,
                    title =
                        when (kind) {
                            SourceKind.ASMRONE -> "更新已加入作品"
                            SourceKind.DLSITE -> "同步已购作品"
                            else -> "刷新"
                        },
                    subtitle =
                        if (kind != SourceKind.ASMRONE && kind != SourceKind.DLSITE) "重新扫描此来源的音频与字幕"
                        else null,
                ) {
                    graph.sync.scheduleScan(source.id)
                    dismiss()
                }
                if (kind == SourceKind.ASMRONE) {
                    WhispSheetRow(
                        icon = WhispIcons.Outlined.Tune,
                        title = "节点切换与账号登录",
                        subtitle =
                            if (source.username.isNotBlank()) "${source.root} · ${source.username}"
                            else source.root,
                    ) {
                        dismiss()
                        editingAsmrSourceId = source.id
                        asmrSheetOpen = true
                    }
                } else if (kind == SourceKind.DLSITE) {
                    WhispSheetRow(icon = WhispIcons.AutoMirrored.Outlined.Login, title = "重新登录") {
                        dismiss()
                        login.launch(
                            Intent(graph.context, DlsiteLoginActivity::class.java)
                                .putExtra(DlsiteLoginActivity.SOURCE, source.id),
                        )
                    }
                }
                WhispSheetRow(
                    icon = WhispIcons.Outlined.DeleteOutline,
                    title = if (kind == SourceKind.DLSITE) "退出账号" else "移除来源",
                    tint = MaterialTheme.colorScheme.error,
                ) {
                    dismiss()
                    confirmingRemoveSource = source
                }
                Spacer(Modifier.navigationBarsPadding().height(8.dp))
            }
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
                runAction { graph.sync.removeSource(source.id) }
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
                runAction { graph.offline.removeOffline(work.id) }
            },
            onDismiss = { confirmingRemoveOffline = null },
        )
    }

    remoteKind?.let { raw ->
        SourceKind.of(raw)?.let { kind -> RemoteDialog(graph, kind) { remoteKind = null } }
    }

    if (asmrSheetOpen) {
        val editing = editingAsmrSourceId?.let { id ->
            sources.firstOrNull { it.id == id && it.kindType == SourceKind.ASMRONE }
        }
        if (editingAsmrSourceId == null || editing != null) {
            AsmrServerSheet(
                graph = graph,
                existing = editing,
                onChanged = { if (editing != null) graph.asmrCatalog.refresh(clearItems = false) },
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

private val NfsVersionOptions = listOf(3 to "NFS 3", 4 to "NFS 4.0", 42 to "NFS 4.2")

@Composable
private fun RemoteDialog(graph: AppGraph, kind: SourceKind, dismiss: () -> Unit) {
    var name by rememberSaveable(kind) { mutableStateOf("") }
    var address by rememberSaveable(kind) { mutableStateOf("") }
    var username by rememberSaveable(kind) { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var allowUnencryptedSmb by rememberSaveable(kind) { mutableStateOf(false) }
    var version by rememberSaveable(kind) { mutableIntStateOf(4) }
    var uid by rememberSaveable(kind) { mutableStateOf("65534") }
    var gid by rememberSaveable(kind) { mutableStateOf("65534") }
    var connecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val discoveredServices by
        remember(context, kind) { LanDiscovery.discover(context, kind) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
    val title =
        when (kind) {
            SourceKind.SMB -> "SMB"
            SourceKind.NFS -> "NFS"
            else -> "WebDAV"
        }
    WhispSheet(onDismissRequest = { if (!connecting) dismiss() }, dismissible = !connecting) { close
        ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = Cream)
            if (discoveredServices.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("发现的局域网设备", style = MaterialTheme.typography.labelLarge, color = Muted)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(discoveredServices, key = { "${it.name}|${it.host}:${it.port}" }) {
                            svc ->
                            AssistChip(
                                onClick = {
                                    if (name.isBlank()) name = svc.name
                                    address = svc.suggestedUrl()
                                },
                                label = { Text("${svc.name} (${svc.host})") },
                                leadingIcon = {
                                    Icon(WhispIcons.Outlined.Lan, null, Modifier.size(16.dp))
                                },
                            )
                        }
                    }
                }
            }
            WhispTextField(name, { name = it }, label = "名称")
            WhispTextField(
                value = address,
                onValueChange = { address = it },
                label = "地址",
                placeholder =
                    when (kind) {
                        SourceKind.SMB -> "smb://nas.example/media/Audio/"
                        SourceKind.NFS -> "nfs://nas.example/media/Audio"
                        else -> "https://nas.example/Audio/"
                    },
            )
            if (kind == SourceKind.NFS) {
                WhispSegmentedRow(
                    options = NfsVersionOptions,
                    selected =
                        NfsVersionOptions.firstOrNull { it.first == version }
                            ?: NfsVersionOptions[1],
                    onSelect = { (value, _) -> version = value },
                    label = { it.second },
                    enabled = !connecting,
                    tickHaptic = false,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WhispTextField(
                        uid,
                        { uid = it },
                        Modifier.weight(1f),
                        label = "UID",
                        keyboardType = KeyboardType.Number,
                    )
                    WhispTextField(
                        gid,
                        { gid = it },
                        Modifier.weight(1f),
                        label = "GID",
                        keyboardType = KeyboardType.Number,
                    )
                }
            } else {
                WhispTextField(username, { username = it }, label = "账号")
                WhispTextField(password, { password = it }, label = "密码", password = true)
                if (kind == SourceKind.SMB) {
                    WhispToggleRow(
                        label = stringResource(R.string.label_smb_compat),
                        checked = allowUnencryptedSmb,
                        enabled = !connecting,
                        onCheckedChange = { allowUnencryptedSmb = it },
                    )
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            WhispSheetFooter(
                confirmLabel = "连接",
                busy = connecting,
                confirmSpinner = true,
                onCancel = close,
                onConfirm = {
                    error = null
                    scope.launchGuarded(
                        onBusy = { connecting = it },
                        onError = { error = it.message ?: "连接失败" },
                    ) {
                        val id =
                            when (kind) {
                                SourceKind.SMB ->
                                    graph.library.addSmb(
                                        name,
                                        address,
                                        username,
                                        password,
                                        encrypt = if (allowUnencryptedSmb) false else null,
                                    )
                                SourceKind.NFS ->
                                    graph.library.addNfs(
                                        name,
                                        address,
                                        version,
                                        uid.trim().toIntOrNull() ?: error("UID 应为非负整数"),
                                        gid.trim().toIntOrNull() ?: error("GID 应为非负整数"),
                                    )
                                else -> graph.library.addWebDav(name, address, username, password)
                            }
                        graph.sync.scheduleScan(id, force = true)
                        close()
                    }
                },
            )
        }
    }
}
