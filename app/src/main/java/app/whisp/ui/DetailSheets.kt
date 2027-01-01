// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun DetailDownloadSectionPickerSheet(
    detail: WorkDetails,
    sections: List<TrackSection>,
    onDownloadSection: (TrackSection) -> Unit,
    onDownloadAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding(),
        ) {
            Text(
                "选择离线下载版本",
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
            )
            Text(
                "多版本作品可只下载指定格式以节省存储空间",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
            )
            sections.forEach { section ->
                val sizeLabel =
                    formatBytesCompact(section.totalBytes).takeIf { section.totalBytes > 0L }
                val sub =
                    if (sizeLabel != null) "${section.tracks.size} 曲 · $sizeLabel"
                    else "${section.tracks.size} 曲"
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Download,
                    title = section.title,
                    subtitle = sub,
                    onClick = {
                        dismiss()
                        onDownloadSection(section)
                    },
                )
            }
            val totalTrackBytes = detail.tracks.sumOf { it.size.coerceAtLeast(0L) }
            val allSize = formatBytesCompact(totalTrackBytes).takeIf { totalTrackBytes > 0L }
            WhispSheetRow(
                icon = WhispIcons.Outlined.FileDownload,
                title = "下载全部版本",
                subtitle =
                    if (allSize != null) "${detail.tracks.size} 曲 · $allSize"
                    else "${detail.tracks.size} 曲",
                onClick = {
                    dismiss()
                    onDownloadAll()
                },
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun DetailTrackMenuSheet(
    targetTrack: TrackEntity,
    isTrackOffline: Boolean,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onRemoveOffline: () -> Unit,
    onDownloadTrack: () -> Unit,
    onDismiss: () -> Unit,
) {
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding(),
        ) {
            Text(
                targetTrack.title,
                style = MaterialTheme.typography.titleMedium,
                color = whispColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.PlayArrow,
                title = "下一首播放",
                subtitle = "插入到当前播放曲目之后",
                onClick = {
                    dismiss()
                    onPlayNext()
                },
            )
            WhispSheetRow(
                icon = WhispIcons.AutoMirrored.Outlined.QueueMusic,
                title = "加入播放队列末尾",
                onClick = {
                    dismiss()
                    onAddToQueue()
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.BookmarkAdd,
                title = "加入自定义歌单",
                onClick = {
                    dismiss()
                    onAddToPlaylist()
                },
            )
            if (isTrackOffline) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.DeleteOutline,
                    title = "移除此曲离线副本",
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        dismiss()
                        onRemoveOffline()
                    },
                )
            } else {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Download,
                    title = "仅离线下载此曲",
                    subtitle =
                        formatBytesCompact(targetTrack.size).takeIf { targetTrack.size > 0L },
                    onClick = {
                        dismiss()
                        onDownloadTrack()
                    },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun DetailDownloadManageSheet(
    summary: WorkDownloadSummary,
    hasMultipleEditions: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetryFailed: () -> Unit,
    onDownloadMore: () -> Unit,
    onRequestRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val offline = summary.offline
    val partialOffline = summary.partialOffline
    val downloading = summary.downloading
    val downloadPaused = summary.paused
    val downloadFailed = summary.failed
    val downloadProgress = summary.progress
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding(),
        ) {
            Text(
                when {
                    offline -> "已离线保存"
                    partialOffline ->
                        "已离线保存部分曲目 · ${summary.completedCount}/${summary.totalCount} 曲"
                    downloadFailed ->
                        if (
                            summary.attachmentsFailed &&
                                summary.completedCount == summary.trackedCount
                        )
                            "附件下载失败"
                        else "下载失败 · ${(downloadProgress * 100).toInt()}%"
                    downloadPaused -> "下载已暂停 · ${(downloadProgress * 100).toInt()}%"
                    else -> "离线下载中 · ${(downloadProgress * 100).toInt()}%"
                },
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
            )
            if (downloading || downloadPaused || downloadFailed) {
                LinearProgressIndicator(
                    progress = { downloadProgress },
                    modifier =
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 4.dp)
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                    color = if (downloadFailed) MaterialTheme.colorScheme.error else ext.accent,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                )
            }
            if (downloadFailed) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Refresh,
                    title =
                        if (
                            summary.attachmentsFailed &&
                                summary.completedCount == summary.trackedCount
                        )
                            "重试下载附件与封面"
                        else "重试失败曲目",
                    onClick = {
                        onRetryFailed()
                        dismiss()
                    },
                )
            }
            if (downloading) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Pause,
                    title = "暂停下载",
                    onClick = {
                        onPause()
                        dismiss()
                    },
                )
            } else if (downloadPaused) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.PlayArrow,
                    title = "继续下载",
                    onClick = {
                        onResume()
                        dismiss()
                    },
                )
            }
            if (partialOffline || (!offline && summary.trackedCount < summary.totalCount)) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Download,
                    title = if (hasMultipleEditions) "下载更多版本" else "下载剩余曲目",
                    onClick = {
                        dismiss()
                        onDownloadMore()
                    },
                )
            }
            WhispSheetRow(
                icon = WhispIcons.Outlined.DeleteOutline,
                title = "移除离线副本",
                subtitle = "清理此作品已下载的本地音频与附件",
                tint = MaterialTheme.colorScheme.error,
                onClick = {
                    dismiss()
                    onRequestRemove()
                },
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun DetailSheetsHost(
    graph: AppGraph,
    detail: WorkDetails,
    inLibrary: Boolean,
    sections: List<TrackSection>,
    downloadSummary: WorkDownloadSummary,
    downloadSectionPicker: Boolean,
    onDismissDownloadSectionPicker: () -> Unit,
    trackMenuTarget: TrackEntity?,
    onDismissTrackMenu: () -> Unit,
    playlistAddTarget: PlaylistAddRequest?,
    onSetPlaylistAddTarget: (PlaylistAddRequest?) -> Unit,
    downloadManage: Boolean,
    onDismissDownloadManage: () -> Unit,
    onOpenDownloadMore: () -> Unit,
    onRetryFailedDownloads: () -> Unit,
    confirmRemoveOffline: Boolean,
    onSetConfirmRemoveOffline: (Boolean) -> Unit,
    information: Boolean,
    onDismissInformation: () -> Unit,
    showAsmrReviewSheet: Boolean,
    onDismissAsmrReviewSheet: () -> Unit,
    showPreviewServerSheet: Boolean,
    onOpenPreviewServerSheet: () -> Unit,
    onDismissPreviewServerSheet: () -> Unit,
    asmrSourceForReview: SourceEntity?,
    serverSheetSource: SourceEntity?,
    asmrNumericWorkId: Long?,
    asmrReviewState: AsmrReviewState?,
    onAsmrReviewUpdated: (AsmrReviewState?) -> Unit,
    attachment: AttachmentEntity?,
    onDismissAttachment: () -> Unit,
    onRunMessageAction:
        (successMessage: String?, fallbackError: String, suspend () -> Unit) -> Unit,
    back: () -> Unit,
) {
    if (downloadSectionPicker && inLibrary) {
        DetailDownloadSectionPickerSheet(
            detail = detail,
            sections = sections,
            onDownloadSection = { section ->
                onRunMessageAction("已开始下载「${section.title}」", "下载失败") {
                    graph.offline.downloadTracks(detail.work.id, section.tracks.map { it.id })
                }
            },
            onDownloadAll = {
                onRunMessageAction("已开始离线下载", "下载失败") {
                    graph.offline.downloadWork(detail.work.id)
                }
            },
            onDismiss = onDismissDownloadSectionPicker,
        )
    }
    trackMenuTarget?.let { targetTrack ->
        val isTrackOffline by
            remember(targetTrack.id) {
                    graph.media.completedDownloads
                        .map { targetTrack.id in it }
                        .distinctUntilChanged()
                }
                .collectAsStateWithLifecycle(initialValue = false)
        DetailTrackMenuSheet(
            targetTrack = targetTrack,
            isTrackOffline = isTrackOffline,
            onPlayNext = {
                graph.playback.appendToQueue(detail.work, listOf(targetTrack), playNext = true)
            },
            onAddToQueue = {
                graph.playback.appendToQueue(detail.work, listOf(targetTrack), playNext = false)
            },
            onAddToPlaylist = {
                onSetPlaylistAddTarget(
                    PlaylistAddRequest(workId = detail.work.id, trackIds = listOf(targetTrack.id)),
                )
            },
            onRemoveOffline = {
                onRunMessageAction("已移除此曲离线副本", "移除失败") {
                    graph.offline.removeTrackOffline(detail.work.id, targetTrack.id)
                }
            },
            onDownloadTrack = {
                onRunMessageAction("已开始离线下载此曲", "下载失败") {
                    graph.offline.downloadTracks(detail.work.id, listOf(targetTrack.id))
                }
            },
            onDismiss = onDismissTrackMenu,
        )
    }
    playlistAddTarget?.let { req ->
        AddToPlaylistSheet(
            graph = graph,
            request = req,
            onDismiss = { onSetPlaylistAddTarget(null) },
        )
    }
    if (downloadManage && inLibrary) {
        DetailDownloadManageSheet(
            summary = downloadSummary,
            hasMultipleEditions = sections.size > 1,
            onPause = graph.offline::pauseDownloads,
            onResume = graph.offline::resumeDownloads,
            onRetryFailed = onRetryFailedDownloads,
            onDownloadMore = onOpenDownloadMore,
            onRequestRemove = { onSetConfirmRemoveOffline(true) },
            onDismiss = onDismissDownloadManage,
        )
    }
    if (confirmRemoveOffline) {
        WhispConfirmDialog(
            title = "移除离线副本",
            message = "移除「${shortTitle(detail.work.title).ifBlank { detail.work.title }}」的本地离线文件？",
            confirmLabel = "移除",
            onConfirm = {
                onSetConfirmRemoveOffline(false)
                onRunMessageAction(null, "移除失败") { graph.offline.removeOffline(detail.work.id) }
            },
            onDismiss = { onSetConfirmRemoveOffline(false) },
        )
    }
    if (information && inLibrary) {
        InfoDialog(detail, graph, onRemoved = back, dismiss = onDismissInformation)
    }
    if (showAsmrReviewSheet && asmrSourceForReview != null && asmrNumericWorkId != null) {
        AsmrReviewSheet(
            graph = graph,
            sourceId = asmrSourceForReview.id,
            workId = asmrNumericWorkId,
            rjCode = detail.work.rj.orEmpty(),
            workTitle = detail.work.title,
            initialReview = asmrReviewState,
            onUpdated = { updated ->
                onAsmrReviewUpdated(updated)
                graph.updateAsmrWorkReview(asmrSourceForReview.id, asmrNumericWorkId, updated)
            },
            onRequestLogin = onOpenPreviewServerSheet,
            onDismiss = onDismissAsmrReviewSheet,
        )
    }
    if (showPreviewServerSheet && serverSheetSource != null) {
        AsmrServerSheet(
            graph = graph,
            existing = serverSheetSource,
            onSaved = { onDismissPreviewServerSheet() },
            onDismiss = onDismissPreviewServerSheet,
        )
    }
    attachment?.let { item ->
        when {
            item.kind == "image" ->
                WhispImageLightbox(
                    image = WhispImage.Asset(item.id),
                    title = item.title,
                    onDismiss = onDismissAttachment,
                )
            item.kind == "document" || item.fileName.endsWith(".pdf", ignoreCase = true) ->
                PdfViewerDialog(item, graph, onDismissAttachment)
            else -> AttachmentDialog(item, graph, onDismissAttachment)
        }
    }
}
