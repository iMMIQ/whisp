// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AsmrReviewSheet(
    graph: AppGraph,
    sourceId: String,
    workId: Long,
    rjCode: String,
    workTitle: String,
    initialReview: AsmrReviewState? = null,
    activePlaylistId: String? = null,
    activePlaylistName: String? = null,
    onUpdated: (AsmrReviewState?) -> Unit = {},
    onRemovedFromPlaylist: (() -> Unit)? = null,
    onRequestLogin: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    var loadingRemote by remember(sourceId, workId) { mutableStateOf(initialReview == null) }
    var serverBaseline by remember(sourceId, workId) { mutableStateOf(initialReview) }
    var progress by
        rememberSaveable(sourceId, workId) {
            mutableStateOf(
                if (initialReview?.hasAny == true) initialReview.progress.orEmpty()
                else AsmrReviewProgress.MARKED,
            )
        }
    var rating by rememberSaveable(sourceId, workId) { mutableStateOf(initialReview?.rating) }
    var reviewText by
        rememberSaveable(sourceId, workId) { mutableStateOf(initialReview?.reviewText.orEmpty()) }
    var editedProgress by rememberSaveable(sourceId, workId) { mutableStateOf(false) }
    var editedRating by rememberSaveable(sourceId, workId) { mutableStateOf(false) }
    var editedText by rememberSaveable(sourceId, workId) { mutableStateOf(false) }
    var playlists by remember(sourceId) { mutableStateOf<List<AsmrPlaylist>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }
    var authRequired by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()

    fun runSave(
        fallbackError: String,
        resetAuth: Boolean = false,
        handleAuth: Boolean = false,
        block: suspend () -> Unit,
    ) {
        errorMessage = null
        if (resetAuth) authRequired = false
        scope.launchGuarded(
            onBusy = { saving = it },
            onError = { e ->
                if (handleAuth && e is AsmrAuthRequiredException) {
                    authRequired = true
                    errorMessage = "登录已过期，请重新登录"
                } else {
                    errorMessage = e.message ?: fallbackError
                }
            },
            block = block,
        )
    }

    LaunchedEffect(sourceId, workId) {
        if (initialReview == null) {
            loadingRemote = true
            try {
                val fetched = graph.sync.asmrWorkReviewState(sourceId, workId)
                serverBaseline = fetched.takeIf { it.hasAny }
                if (fetched.hasAny) {
                    if (!editedProgress) progress = fetched.progress ?: ""
                    if (!editedRating) rating = fetched.rating
                    if (!editedText) reviewText = fetched.reviewText
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: AsmrAuthRequiredException) {
                authRequired = true
                errorMessage = "登录已过期或尚未登录，请先登录账号"
            } catch (_: Exception) {
                // Non-fatal: allow user to submit fresh review state even if prefill failed.
            } finally {
                loadingRemote = false
            }
        }
        runCatching { graph.sync.asmrPlaylists(sourceId) }
            .onSuccess { all -> playlists = all.filter { !it.isSystem } }
    }

    val hadExistingReview = serverBaseline?.hasAny == true
    val inputsEnabled = !saving && !loadingRemote
    val canSubmit =
        inputsEnabled && (progress.isNotBlank() || rating != null || reviewText.isNotBlank())

    val ext = whispColors
    WhispSheet(onDismissRequest = { if (!saving) onDismiss() }, dismissible = !saving) { close ->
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
                    "在线列表与评价",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (rjCode.isNotBlank()) {
                    Text(
                        rjCode,
                        style = MaterialTheme.typography.labelLarge.tnum,
                        color = ext.textSecondary,
                    )
                }
            }
            Text(
                workTitle,
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (loadingRemote) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth(),
                    color = ext.accent,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                )
            }

            Text("收听标记", style = MaterialTheme.typography.labelLarge, color = ext.textSecondary)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AsmrReviewProgress.STATUS_OPTIONS.forEach { (key, label) ->
                    val selected = progress == key
                    FilterChip(
                        selected = selected,
                        enabled = inputsEnabled,
                        onClick = {
                            haptics.tick()
                            editedProgress = true
                            progress = if (selected) "" else key
                        },
                        label = { Text(label) },
                        modifier = Modifier.testTag("asmr-progress-$key"),
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "我的评分",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                if (rating != null) {
                    TextButton(
                        enabled = inputsEnabled,
                        onClick = {
                            editedRating = true
                            rating = null
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("清除评分", fontSize = 13.sp)
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (star in 1..5) {
                    val active = (rating ?: 0) >= star
                    IconAction(
                        icon =
                            if (active) WhispIcons.Filled.Star else WhispIcons.Outlined.StarBorder,
                        label = "${star}星",
                        tint = if (active) ext.accent else ext.textSecondary,
                        enabled = inputsEnabled,
                        haptic = HapticKind.Tick,
                    ) {
                        editedRating = true
                        rating = if (rating == star) null else star
                    }
                }
                rating?.let { score ->
                    Text(
                        "$score / 5",
                        style = MaterialTheme.typography.labelMedium.tnum,
                        color = ext.accent,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            WhispTextField(
                value = reviewText,
                onValueChange = {
                    editedText = true
                    reviewText = it.take(500)
                },
                label = "评价备注（可选）",
                enabled = inputsEnabled,
                singleLine = false,
                minLines = 2,
                maxLines = 4,
            )

            if (playlists.isNotEmpty() && rjCode.isNotBlank()) {
                Text(
                    "加入云端歌单",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(playlists, key = { it.id }) { pl ->
                        AssistChip(
                            enabled = !saving,
                            onClick = {
                                runSave("加入云端歌单失败", handleAuth = true) {
                                    graph.sync.addWorkToAsmrPlaylist(sourceId, pl.id, rjCode)
                                    graph.messages.tryEmit("已加入云端歌单「${pl.displayName}」")
                                }
                            },
                            leadingIcon = {
                                Icon(WhispIcons.Outlined.Add, null, Modifier.size(16.dp))
                            },
                            label = { Text(pl.displayName, maxLines = 1) },
                        )
                    }
                }
            }

            if (activePlaylistId != null && onRemovedFromPlaylist != null) {
                OutlinedButton(
                    enabled = !saving,
                    onClick = {
                        runSave("移出云端歌单失败", handleAuth = true) {
                            graph.sync.removeWorkFromAsmrPlaylist(
                                sourceId,
                                activePlaylistId,
                                workId,
                            )
                            graph.messages.tryEmit("已从「${activePlaylistName ?: "云端歌单"}」移除")
                            onRemovedFromPlaylist()
                            close()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("从当前云端歌单移除", color = MaterialTheme.colorScheme.error)
                }
            }

            errorMessage?.let { msg ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (authRequired) {
                        TextButton(
                            onClick = {
                                close()
                                onRequestLogin()
                            },
                        ) {
                            Text("去登录")
                        }
                    }
                }
            }

            if (hadExistingReview) {
                OutlinedButton(
                    enabled = !saving,
                    onClick = {
                        runSave("移除失败", handleAuth = true) {
                            graph.sync.deleteAsmrReview(sourceId, workId)
                            onUpdated(null)
                            graph.messages.tryEmit("已从 ASMR.ONE 个人列表移除")
                            close()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("移出我的列表", color = MaterialTheme.colorScheme.error)
                }
            }

            WhispSheetFooter(
                confirmLabel = if (saving) "保存中" else "保存更新",
                busy = saving,
                confirmEnabled = canSubmit,
                confirmTag = "asmr-review-save",
                onCancel = close,
                onConfirm = {
                    runSave("保存失败", resetAuth = true, handleAuth = true) {
                        val updated =
                            graph.sync.submitAsmrReview(
                                sourceId = sourceId,
                                workId = workId,
                                progress = progress.ifBlank { null },
                                rating = rating,
                                reviewText = reviewText,
                                previousRating = serverBaseline?.rating,
                                previousReviewText = serverBaseline?.reviewText,
                            )
                        onUpdated(updated.takeIf { it.hasAny })
                        val label = updated.progressLabel
                        graph.messages.tryEmit(if (label != null) "已更新为「$label」" else "已保存评价更新")
                        close()
                    }
                },
            )
        }
    }
}

@Composable
internal fun AsmrPlaylistPickerSheet(
    graph: AppGraph,
    sourceId: String,
    selectedPlaylistId: String,
    onSelect: (AsmrPlaylist) -> Unit,
    onRequestLogin: () -> Unit,
    onDismiss: () -> Unit,
) {
    var playlists by remember(sourceId) { mutableStateOf<List<AsmrPlaylist>>(emptyList()) }
    var loading by remember(sourceId) { mutableStateOf(true) }
    var authRequired by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(sourceId) {
        loading = true
        error = null
        try {
            playlists = graph.sync.asmrPlaylists(sourceId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: AsmrAuthRequiredException) {
            authRequired = true
            error = "请先登录 ASMR.ONE 账号"
        } catch (e: Exception) {
            error = e.message ?: "读取云端歌单失败"
        } finally {
            loading = false
        }
    }

    val ext = whispColors
    WhispSheet(onDismissRequest = onDismiss) { close ->
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("云端歌单", style = MaterialTheme.typography.headlineSmall, color = ext.textPrimary)
            when {
                loading ->
                    Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), Alignment.Center) {
                        CircularProgressIndicator(color = ext.accent)
                    }
                error != null ->
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(error!!, color = MaterialTheme.colorScheme.error)
                        if (authRequired) {
                            FilledTonalButton(
                                onClick = {
                                    close()
                                    onRequestLogin()
                                },
                            ) {
                                Text("登录账号")
                            }
                        }
                    }
                playlists.isEmpty() ->
                    Text(
                        "当前账号暂无云端歌单",
                        color = ext.textSecondary,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                else ->
                    LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(playlists, key = { it.id }) { pl ->
                            val isSelected = pl.id == selectedPlaylistId
                            WhispCardRow(
                                radius = 14.dp,
                                color =
                                    if (isSelected) ext.accent.copy(alpha = 0.14f)
                                    else MaterialTheme.colorScheme.surface,
                                border =
                                    if (isSelected) ext.accent.copy(alpha = 0.35f)
                                    else MaterialTheme.colorScheme.outlineVariant,
                                padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                onClick = {
                                    onSelect(pl)
                                    close()
                                },
                            ) {
                                Icon(
                                    WhispIcons.AutoMirrored.Outlined.QueueMusic,
                                    null,
                                    tint = if (isSelected) ext.accent else ext.textSecondary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(
                                        pl.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (isSelected) ext.accent else ext.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${pl.worksCount} 部作品",
                                        style = MaterialTheme.typography.bodySmall.tnum,
                                        color = ext.textSecondary,
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        WhispIcons.Outlined.Check,
                                        null,
                                        tint = ext.accent,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
