// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import kotlinx.coroutines.*

internal data class DecodedAssetText(
    val chunks: List<String>? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

@Composable
internal fun rememberDecodedAssetText(
    assetId: String,
    encoding: String,
    graph: AppGraph,
    fallbackError: String,
    onError: ((String) -> Unit)? = null,
): DecodedAssetText {
    val currentOnError by rememberUpdatedState(onError)
    var rawBytes by remember(assetId) { mutableStateOf<ByteArray?>(null) }
    var chunks by remember(assetId) { mutableStateOf<List<String>?>(null) }
    var loading by remember(assetId) { mutableStateOf(true) }
    var error by remember(assetId) { mutableStateOf<String?>(null) }

    LaunchedEffect(assetId) {
        loading = true
        error = null
        chunks = null
        try {
            rawBytes = graph.library.readAsset(assetId, 64 * 1024 * 1024)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: fallbackError
            error = msg
            currentOnError?.invoke(msg)
        } finally {
            loading = false
        }
    }
    LaunchedEffect(rawBytes, encoding) {
        val bytes = rawBytes ?: return@LaunchedEffect
        chunks =
            withContext(Dispatchers.Default) { chunkLongText(TextEncoding.decode(bytes, encoding)) }
    }
    return DecodedAssetText(chunks, loading, error)
}

@Composable
internal fun rememberSubtitleImporter(
    graph: AppGraph,
    workId: String,
    trackId: String?,
    onBusyChange: ((Boolean) -> Unit)? = null,
): () -> Unit {
    val context = LocalContext.current
    val latestWorkId by rememberUpdatedState(workId)
    val latestTrackId by rememberUpdatedState(trackId)
    val latestOnBusyChange by rememberUpdatedState(onBusyChange)
    var pendingWorkId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingTrackId by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val targetWorkId = pendingWorkId ?: latestWorkId
            val targetTrackId = if (pendingWorkId != null) pendingTrackId else latestTrackId
            pendingWorkId = null
            pendingTrackId = null
            if (uri == null) return@rememberLauncherForActivityResult
            graph.mainScope.launchGuarded(
                onBusy = { busy -> latestOnBusyChange?.invoke(busy) },
                onError = { graph.messages.tryEmit(it.message ?: "导入字幕失败") },
            ) {
                val fileName =
                    withContext(Dispatchers.IO) {
                        context.contentResolver
                            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "external.vtt"
                val added =
                    graph.offline.importExternalSubtitle(
                        workId = targetWorkId,
                        trackId = targetTrackId,
                        uri = uri,
                        displayName = fileName,
                    )
                graph.messages.tryEmit("已导入外挂字幕：${added.fileName}")
            }
        }
    return {
        pendingWorkId = latestWorkId
        pendingTrackId = latestTrackId
        try {
            launcher.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            pendingWorkId = null
            pendingTrackId = null
            graph.messages.tryEmit(e.message ?: "无法打开文件选择器")
        }
    }
}

@Composable
internal fun ResourceRow(title: String, icon: ImageVector, click: () -> Unit) {
    val ext = whispColors
    WhispCardRow(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
        radius = 14.dp,
        padding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        onClick = click,
    ) {
        Icon(icon, null, tint = ext.accent.copy(alpha = 0.85f), modifier = Modifier.size(20.dp))
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            color = ext.textPrimary,
            fontSize = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 14.dp),
        )
        Icon(
            WhispIcons.Outlined.ChevronRight,
            null,
            tint = ext.textSecondary,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
internal fun AttachmentDialog(
    attachment: AttachmentEntity,
    graph: AppGraph,
    dismiss: () -> Unit,
) {
    val ext = whispColors
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    var encoding by remember(attachment.id) { mutableStateOf(settings.textEncoding) }
    val decoded =
        rememberDecodedAssetText(
            assetId = attachment.id,
            encoding = encoding,
            graph = graph,
            fallbackError = "附件不可读",
            onError = { msg ->
                graph.messages.tryEmit(msg)
                dismiss()
            },
        )
    WhispSheet(onDismissRequest = dismiss) { _ ->
        Text(
            attachment.title,
            style = MaterialTheme.typography.titleLarge,
            color = ext.textPrimary,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        if (decoded.chunks != null) {
            EncodingChips(
                selected = encoding,
                onSelect = { encoding = it },
                horizontalPadding = 24.dp,
            )
        }
        if (decoded.loading) {
            Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = ext.accent)
            }
        }
        decoded.chunks?.let { parts ->
            SelectionContainer {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 550.dp),
                    contentPadding = PaddingValues(24.dp),
                ) {
                    itemsIndexed(parts, key = { idx, _ -> idx }) { _, chunk ->
                        Text(
                            chunk,
                            style = MaterialTheme.typography.bodyLarge,
                            color = ext.textPrimary,
                            lineHeight = 28.sp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.navigationBarsPadding())
    }
}

@Composable
internal fun InfoDialog(
    detail: WorkDetails,
    graph: AppGraph,
    onRemoved: () -> Unit,
    dismiss: () -> Unit,
) {
    var title by rememberSaveable(detail.work.id) { mutableStateOf(detail.work.title) }
    var artist by rememberSaveable(detail.work.id) { mutableStateOf(detail.work.artist) }
    var syncedTitle by remember(detail.work.id) { mutableStateOf(detail.work.title) }
    var syncedArtist by remember(detail.work.id) { mutableStateOf(detail.work.artist) }
    var userTags by rememberSaveable(detail.work.id) { mutableStateOf(detail.work.userTags) }
    var volumeDb by
        rememberSaveable(detail.work.id) { mutableFloatStateOf(detail.work.volumeOffsetDb) }
    var confirmingRemoval by remember(detail.work.id) { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val currentDismiss by rememberUpdatedState(dismiss)
    val currentOnRemoved by rememberUpdatedState(onRemoved)
    LaunchedEffect(detail.work.title, detail.work.artist) {
        if (detail.work.title != syncedTitle) {
            if (title == syncedTitle) title = detail.work.title
            syncedTitle = detail.work.title
        }
        if (detail.work.artist != syncedArtist) {
            if (artist == syncedArtist) artist = detail.work.artist
            syncedArtist = detail.work.artist
        }
    }
    val cover =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            uri?.let {
                val targetWork = detail.work
                graph.mainScope.launchGuarded(
                    onBusy = { loading = it },
                    onError = { e -> graph.messages.tryEmit(e.message ?: "更换封面失败") },
                ) {
                    graph.offline.setCover(targetWork, it)
                }
            }
        }
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    val defaultTrackId =
        remember(detail.tracks, settings.editionPreference) {
            TrackSections.queue(detail.tracks, null, settings.editionPreference).firstOrNull()?.id
                ?: detail.tracks.firstOrNull()?.id
        }
    val importSub = rememberSubtitleImporter(graph, detail.work.id, defaultTrackId) { loading = it }

    if (confirmingRemoval) {
        WhispConfirmDialog(
            title = "删除作品",
            message = "删除该作品及其下载、书签和播放进度。",
            confirmLabel = if (loading) "删除中" else "删除",
            busy = loading,
            onConfirm = {
                if (!loading) {
                    loading = true
                    val workId = detail.work.id
                    graph.scope.launch {
                        val result = runCatching { graph.sync.removeOnlineWork(workId) }
                        withContext(Dispatchers.Main.immediate) {
                            loading = false
                            result
                                .onSuccess {
                                    confirmingRemoval = false
                                    currentDismiss()
                                    currentOnRemoved()
                                }
                                .onFailure {
                                    graph.messages.tryEmit(it.message ?: "删除失败")
                                }
                        }
                    }
                }
            },
            onDismiss = { confirmingRemoval = false },
        )
        return
    }
    WhispSheet(onDismissRequest = { if (!loading) dismiss() }, dismissible = !loading) { close ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val ext = whispColors
                Text(
                    stringResource(R.string.action_work_info),
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                detail.work.rj?.let {
                    Text(
                        it,
                        color = ext.textSecondary,
                        style = MaterialTheme.typography.labelLarge.tnum,
                    )
                }
            }
            WhispTextField(title, { title = it }, label = "作品名", singleLine = false)
            WhispTextField(artist, { artist = it }, label = "声优", singleLine = false)
            WhispTextField(
                userTags,
                { userTags = it },
                label = "个人标签（逗号分隔，如：助眠, 掏耳）",
                singleLine = false,
            )
            WorkVolumeOffsetSlider(volumeDb) { volumeDb = it }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    enabled = !loading,
                    onClick = {
                        cover.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("更换封面")
                }
                OutlinedButton(
                    enabled = !loading,
                    onClick = importSub,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("导入字幕")
                }
            }
            if (detail.work.rj != null) {
                OutlinedButton(
                    enabled = !loading,
                    onClick = {
                        scope.launchGuarded(
                            onBusy = { loading = it },
                            onError = { graph.messages.tryEmit(it.message ?: "元数据更新失败") },
                        ) {
                            graph.sync.updateDlsiteMetadata(detail.work.id)
                            val refreshed =
                                withContext(Dispatchers.IO) {
                                    graph.library.workDetails(detail.work.id)?.work
                                }
                            if (refreshed != null) {
                                title = refreshed.title
                                artist = refreshed.artist
                                syncedTitle = refreshed.title
                                syncedArtist = refreshed.artist
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(if (loading) "读取中" else "更新 DLsite 元数据", maxLines = 1)
                }
            }
            if (detail.work.isRemovableOnline) {
                OutlinedButton(
                    enabled = !loading,
                    onClick = { confirmingRemoval = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("删除作品", color = MaterialTheme.colorScheme.error)
                }
            }
            WhispSheetFooter(
                confirmLabel = "保存",
                busy = loading,
                onCancel = close,
                onConfirm = {
                    val nextTitle = title.ifBlank { detail.work.title }
                    val nextArtist = artist
                    val identityChanged =
                        nextTitle != detail.work.title || nextArtist != detail.work.artist
                    val nextTags = userTags
                    val nextDb = volumeDb
                    graph.scope.launch {
                        runCatching {
                            if (identityChanged) {
                                graph.library.editWorkIdentity(
                                    detail.work.id,
                                    nextTitle,
                                    nextArtist,
                                )
                            }
                            graph.library.updateWorkTags(detail.work.id, nextTags)
                            graph.library.updateWorkVolumeOffset(detail.work.id, nextDb)
                        }
                            .onFailure {
                                graph.messages.tryEmit(it.message ?: "保存作品信息失败")
                            }
                    }
                    close()
                },
            )
        }
    }
}
