// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import java.util.Locale

internal data class WorkDownloadSummary(
    val offline: Boolean,
    val downloading: Boolean,
    val paused: Boolean,
    val progress: Float,
)

@Composable
internal fun DetailLoadingState(
    graph: AppGraph,
    target: WorkDetailTarget,
    sourceList: List<SourceEntity>,
    officialPlayerWorkno: String?,
    previewLoading: Boolean,
    previewError: String?,
    previewAuthRequired: Boolean,
    showPreviewServerSheet: Boolean,
    onRetry: () -> Unit,
    onOpenServerSheet: () -> Unit,
    onDismissServerSheet: () -> Unit,
    back: () -> Unit,
) {
    val isPreview = target is WorkDetailTarget.AsmrPreview
    val isDlsiteOwned = target is WorkDetailTarget.DlsiteOwned
    Box(
        Modifier.fillMaxSize()
            .statusBarsPadding()
            .then(if (isPreview) Modifier.testTag("asmr-preview") else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.align(Alignment.TopStart).padding(8.dp)) {
            IconAction(
                WhispIcons.AutoMirrored.Outlined.ArrowBack,
                if (isPreview) "返回检索" else stringResource(R.string.action_back_library),
                action = back,
            )
        }
        when {
            officialPlayerWorkno != null ->
                WhispEmptyState(
                    icon = WhispIcons.AutoMirrored.Outlined.OpenInNew,
                    title = "使用官方播放器",
                    subtitle = "该作品可在 DLsite Play 中播放。",
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (graph.playback.state.value.playWhenReady) {
                                graph.playback.togglePlay()
                            }
                            runCatching {
                                graph.context.startActivity(
                                    Intent(
                                            Intent.ACTION_VIEW,
                                            "https://play.dlsite.com/work/$officialPlayerWorkno"
                                                .toUri(),
                                        )
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                                .onFailure { graph.messages.tryEmit("未找到可打开链接的应用") }
                        },
                    ) {
                        Text("打开 DLsite Play")
                    }
                }
            previewLoading -> DetailLoadingSkeleton(isDlsiteOwned = isDlsiteOwned)
            previewError != null ->
                WhispEmptyState(
                    icon =
                        if (previewAuthRequired) WhispIcons.Outlined.AccountCircle
                        else WhispIcons.Outlined.CloudOff,
                    title = if (previewAuthRequired) "需要重新登录" else "加载失败",
                    subtitle = previewError,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(onClick = onRetry) { Text("重试") }
                        if (target is WorkDetailTarget.AsmrPreview) {
                            OutlinedButton(onClick = onOpenServerSheet) {
                                Text(if (previewAuthRequired) "重新登录" else "切换节点")
                            }
                        }
                    }
                }
            else ->
                WhispEmptyState(
                    icon = WhispIcons.Outlined.Headphones,
                    title = "作品不存在或已移除",
                    subtitle = "该作品可能已被删除或对应来源已移除",
                ) {
                    FilledTonalButton(onClick = back) { Text("返回") }
                }
        }
    }
    if (showPreviewServerSheet && target is WorkDetailTarget.AsmrPreview) {
        val previewSource = sourceList.firstOrNull { it.id == target.sourceId }
        AsmrServerSheet(
            graph = graph,
            existing = previewSource,
            onChanged = { onRetry() },
            onSaved = { onDismissServerSheet() },
            onDismiss = onDismissServerSheet,
        )
    }
}

@Composable
private fun DetailLoadingSkeleton(isDlsiteOwned: Boolean) {
    val breathing by rememberBreathingAlpha()
    val bone = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = breathing)
    Column(
        Modifier.fillMaxSize().padding(top = 56.dp, start = 20.dp, end = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(22.dp)).background(bone),
        )
        Box(
            Modifier.fillMaxWidth(0.78f)
                .height(24.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(bone),
        )
        Box(
            Modifier.fillMaxWidth(0.46f)
                .height(15.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(bone.copy(alpha = breathing * 0.72f)),
        )
        Box(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(16.dp)).background(bone))
        Text(
            if (isDlsiteOwned) "正在读取曲目目录…" else "正在加载作品…",
            style = MaterialTheme.typography.bodySmall,
            color = Muted,
            modifier = Modifier.padding(top = 2.dp),
        )
        repeat(4) { idx ->
            Box(
                Modifier.fillMaxWidth(if (idx % 2 == 0) 1f else 0.9f)
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(bone.copy(alpha = breathing * 0.6f)),
            )
        }
    }
}

@Composable
internal fun DetailHeader(
    detail: WorkDetails,
    target: WorkDetailTarget,
    inLibrary: Boolean,
    coverImage: WhispImage?,
    downloadSummary: WorkDownloadSummary,
    totalDurationMs: Long,
    official: DlsiteUiState,
    asmrSourceForReview: SourceEntity?,
    asmrNumericWorkId: Long?,
    asmrReviewState: AsmrReviewState?,
    siblingWorks: List<WorkEntity>,
    sourceList: List<SourceEntity>,
    resume: Boolean,
    finished: Boolean,
    savingPreview: Boolean,
    back: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDownloadClick: () -> Unit,
    onOpenInfo: () -> Unit,
    onOpenAsmrReview: () -> Unit,
    onOpenPreviewServerSheet: () -> Unit,
    onOpenWork: ((String) -> Unit)?,
    onLinkSiblingSubtitles: (siblingId: String, srcName: String) -> Unit,
    onPlayPrimary: () -> Unit,
    onShufflePlay: () -> Unit,
    onCommitPreview: (playAfter: Boolean) -> Unit,
    filter: ((AsmrFacet) -> Unit)?,
) {
    val bg = MaterialTheme.colorScheme.background
    val haptics = rememberWhispHaptics()
    val reduced = LocalReducedMotion.current
    val amoled = LocalAmoledBlack.current
    val isPreview = target is WorkDetailTarget.AsmrPreview
    val (offline, downloading, downloadPaused, downloadProgress) = downloadSummary
    var headerAmbient by
        remember(detail.work.coverId) {
            mutableStateOf(cachedAmbientPalette(coverImage?.diskKey)?.primary ?: RoseContainer)
        }
    val animatedAmbient by
        animateColorAsState(
            targetValue = headerAmbient,
            animationSpec = tween(if (reduced) 0 else 400),
            label = "detail-ambient",
        )

    Column(
        Modifier.fillMaxWidth().drawBehind {
            drawRect(
                brush =
                    Brush.radialGradient(
                        colors =
                            listOf(
                                animatedAmbient.copy(alpha = if (amoled) 0.14f else 0.28f),
                                Color.Transparent,
                            ),
                        center = Offset(size.width * 0.5f, size.height * 0.45f),
                        radius = size.width * 0.95f,
                    ),
            )
        },
    ) {
        Box(
            Modifier.fillMaxWidth()
                .heightIn(min = 260.dp, max = 420.dp)
                .aspectRatio(1.16f)
                .background(MaterialTheme.colorScheme.surface),
        ) {
            Artwork(
                image = coverImage,
                description = detail.work.title,
                modifier = Modifier.matchParentSize(),
                sharedKey = detail.work.id,
                onAmbientPalette = { headerAmbient = it.primary },
            )
            Box(
                Modifier.matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to bg.copy(alpha = .50f),
                            0.28f to Color.Transparent,
                            0.54f to bg.copy(alpha = .52f),
                            0.84f to bg.copy(alpha = .94f),
                            1.0f to bg,
                        ),
                    ),
            )
            CompositionLocalProvider(LocalCoverControls provides true) {
                Row(
                    Modifier.fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    IconAction(
                        WhispIcons.AutoMirrored.Outlined.ArrowBack,
                        if (isPreview) "返回检索" else stringResource(R.string.action_back_library),
                        action = back,
                    )
                    if (inLibrary) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            IconAction(
                                if (detail.work.favorite) WhispIcons.Filled.Favorite
                                else WhispIcons.Outlined.FavoriteBorder,
                                if (detail.work.favorite) "取消收藏"
                                else stringResource(R.string.action_favorite),
                                if (detail.work.favorite) Rose else Cream,
                                enabled = true,
                                feedback = true,
                                action = onToggleFavorite,
                            )
                            Box(contentAlignment = Alignment.Center) {
                                IconAction(
                                    when {
                                        offline -> WhispIcons.Outlined.DownloadDone
                                        downloadPaused -> WhispIcons.Outlined.PauseCircleOutline
                                        else -> WhispIcons.Outlined.Download
                                    },
                                    when {
                                        offline -> "已离线，管理下载"
                                        downloading -> "正在下载，点击管理"
                                        downloadPaused -> "下载已暂停，点击继续"
                                        else -> stringResource(R.string.action_download)
                                    },
                                    when {
                                        offline -> Sage
                                        downloading || downloadPaused -> Rose
                                        else -> Cream
                                    },
                                    haptic = HapticKind.Tick,
                                    action = onDownloadClick,
                                )
                                if (downloading) {
                                    CircularProgressIndicator(
                                        progress = { downloadProgress.coerceAtLeast(0.08f) },
                                        modifier = Modifier.size(34.dp),
                                        color = Rose,
                                        trackColor = Rose.copy(alpha = 0.22f),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                            IconAction(
                                WhispIcons.Outlined.MoreHoriz,
                                stringResource(R.string.action_work_info),
                                haptic = HapticKind.Tick,
                                action = onOpenInfo,
                            )
                        }
                    }
                }
            }
            Column(
                Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Text(
                    detail.work.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = Cream,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.work.artist.isNotBlank()) {
                    Text(
                        detail.work.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Cream.copy(alpha = 0.80f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
        val metaParts =
            remember(detail.tracks.size, totalDurationMs, detail.work.rj, official.details) {
                buildList {
                    if (detail.tracks.isNotEmpty()) add("${detail.tracks.size} 曲")
                    if (totalDurationMs > 0L) add(clock(totalDurationMs))
                    detail.work.rj?.let { add(it) }
                    official.details?.statistics?.rating?.let {
                        add("★ " + String.format(Locale.ROOT, "%.2f", it))
                    }
                }
            }
        if (metaParts.isNotEmpty()) {
            Text(
                metaParts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall.tnum,
                color = Muted,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
            )
        }
        // Primary playback CTA sits right below core title/metadata so tags never push it
        // off-screen.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (inLibrary) {
                Button(
                    onClick = {
                        haptics.confirm()
                        onPlayPrimary()
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(WhispIcons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            finished -> stringResource(R.string.action_replay_work)
                            resume -> stringResource(R.string.action_resume_work)
                            else -> stringResource(R.string.action_play_work)
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Box(
                    Modifier.size(52.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(
                            0.5.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(16.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    IconAction(
                        WhispIcons.Outlined.Shuffle,
                        stringResource(R.string.action_shuffle),
                        Cream,
                        haptic = HapticKind.Tick,
                        action = onShufflePlay,
                    )
                }
            } else {
                Button(
                    onClick = {
                        haptics.confirm()
                        onCommitPreview(true)
                    },
                    enabled = !savingPreview && detail.tracks.isNotEmpty(),
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(WhispIcons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (savingPreview) "准备中" else "立即试听",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                FilledTonalButton(
                    onClick = {
                        haptics.confirm()
                        onCommitPreview(false)
                    },
                    enabled = !savingPreview,
                    modifier = Modifier.heightIn(min = 52.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(WhispIcons.Outlined.Add, null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (savingPreview) "加入中" else "加入作品库",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        OfficialCircle(official.details, filter)
        if (asmrSourceForReview != null && asmrNumericWorkId != null) {
            val asmrLoggedIn = asmrSourceForReview.secret.isNotBlank()
            val reviewSummary =
                remember(asmrReviewState) {
                    asmrReviewState
                        ?.let { rev ->
                            buildList {
                                    rev.progressLabel?.let(::add)
                                    rev.rating?.let { add("${it}星") }
                                }
                                .joinToString(" · ")
                                .ifBlank { if (rev.reviewText.isNotBlank()) "已写评价" else "" }
                        }
                        .orEmpty()
                }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (asmrLoggedIn) {
                    FilterChip(
                        selected = reviewSummary.isNotBlank(),
                        onClick = onOpenAsmrReview,
                        leadingIcon = {
                            Icon(WhispIcons.Outlined.Bookmarks, null, Modifier.size(16.dp))
                        },
                        label = {
                            Text(
                                if (reviewSummary.isNotBlank()) "ASMR.ONE · $reviewSummary"
                                else "标记到 ASMR.ONE 列表",
                            )
                        },
                    )
                } else if (target is WorkDetailTarget.AsmrPreview) {
                    AssistChip(
                        onClick = onOpenPreviewServerSheet,
                        leadingIcon = {
                            Icon(WhispIcons.Outlined.AccountCircle, null, Modifier.size(16.dp))
                        },
                        label = { Text("登录同步 ASMR.ONE 列表") },
                    )
                }
            }
        }
        val userTagList = remember(detail.work.userTags) { parseUserTags(detail.work.userTags) }
        if (userTagList.isNotEmpty()) {
            LazyRow(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(userTagList, key = { it }) { tag ->
                    SuggestionChip(onClick = onOpenInfo, label = { Text("#$tag") })
                }
            }
        }
        if (inLibrary && siblingWorks.isNotEmpty()) {
            LazyRow(
                Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp),
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(siblingWorks, key = { it.id }, contentType = { "sibling" }) { sibling ->
                    val srcName =
                        sourceList.firstOrNull { it.id == sibling.sourceId }?.name
                            ?: sibling.origin.uppercase()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip(
                            onClick = {
                                if (onOpenWork != null) onOpenWork(sibling.id)
                                else onLinkSiblingSubtitles(sibling.id, srcName)
                            },
                            label = { Text("同号来源：$srcName") },
                            leadingIcon = {
                                Icon(WhispIcons.Outlined.Lan, null, Modifier.size(16.dp))
                            },
                        )
                        AssistChip(
                            onClick = { onLinkSiblingSubtitles(sibling.id, srcName) },
                            label = { Text("复用 $srcName 字幕") },
                            leadingIcon = {
                                Icon(WhispIcons.Outlined.Subtitles, null, Modifier.size(16.dp))
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DetailPinnedTopBar(
    visible: Boolean,
    title: String,
    isPreview: Boolean,
    back: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = MaterialTheme.colorScheme.background
    WhispFadeVisibility(
        visible = visible,
        modifier = modifier,
        enterMs = 160,
        exitMs = 120,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .background(bg.copy(alpha = 0.96f))
                .statusBarsPadding()
                .heightIn(min = 52.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                WhispIcons.AutoMirrored.Outlined.ArrowBack,
                if (isPreview) "返回检索" else stringResource(R.string.action_back_library),
                action = back,
            )
            Text(
                shortTitle(title).ifBlank { title },
                style = MaterialTheme.typography.titleMedium,
                color = Cream,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            IconAction(
                WhispIcons.Filled.PlayArrow,
                stringResource(R.string.action_play_work),
                Rose,
                haptic = HapticKind.Confirm,
                action = onPlay,
            )
        }
    }
}

internal fun LazyListScope.detailTracksSection(
    sections: List<TrackSection>,
    inLibrary: Boolean,
    activeTrackId: String?,
    onAddSectionToPlaylist: (TrackSection) -> Unit,
    onPlaySection: (TrackSection) -> Unit,
    onPlayTrack: (TrackEntity) -> Unit,
    onTrackMenu: (TrackEntity) -> Unit,
) {
    sections.forEach { section ->
        if (sections.size > 1) {
            item(key = "section:${section.key}") {
                val sectionDuration =
                    remember(section.tracks) {
                        section.tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
                    }
                Row(
                    Modifier.fillMaxWidth()
                        .padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            section.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = Cream,
                        )
                        val sub =
                            if (sectionDuration > 0L)
                                "${section.tracks.size} 曲 · ${clock(sectionDuration)}"
                            else "${section.tracks.size} 曲"
                        Text(sub, style = MaterialTheme.typography.bodySmall.tnum, color = Muted)
                    }
                    if (inLibrary) {
                        IconAction(
                            WhispIcons.AutoMirrored.Outlined.QueueMusic,
                            "将${section.title}加入歌单",
                            Muted,
                            haptic = HapticKind.Tick,
                        ) {
                            onAddSectionToPlaylist(section)
                        }
                    }
                    IconAction(
                        WhispIcons.Outlined.PlayArrow,
                        "播放${section.title}",
                        Rose,
                        haptic = HapticKind.Confirm,
                    ) {
                        onPlaySection(section)
                    }
                }
            }
        }
        items(section.tracks, key = { it.id }) { track ->
            val haptics = rememberWhispHaptics()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    TrackRow(track, activeTrackId == track.id) {
                        haptics.tick()
                        onPlayTrack(track)
                    }
                }
                if (inLibrary) {
                    IconAction(
                        WhispIcons.Outlined.MoreVert,
                        "曲目操作",
                        Muted,
                        haptic = HapticKind.Tick,
                    ) {
                        onTrackMenu(track)
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.detailAttachmentsSection(
    scripts: List<AttachmentEntity>,
    extras: List<AttachmentEntity>,
    onOpenAttachment: (AttachmentEntity) -> Unit,
) {
    if (scripts.isNotEmpty()) {
        item(key = "header-scripts") {
            Text(
                "台本",
                style = MaterialTheme.typography.titleLarge,
                color = Cream,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp),
            )
        }
    }
    items(scripts, key = { it.id }) {
        ResourceRow(it.title, WhispIcons.Outlined.Description) { onOpenAttachment(it) }
    }
    if (extras.isNotEmpty()) {
        item(key = "header-extras") {
            Text(
                "附赠",
                style = MaterialTheme.typography.titleLarge,
                color = Cream,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp),
            )
        }
    }
    items(extras, key = { it.id }) {
        ResourceRow(
            it.title,
            if (it.kind == "image") WhispIcons.Outlined.Image
            else WhispIcons.AutoMirrored.Outlined.InsertDriveFile,
        ) {
            onOpenAttachment(it)
        }
    }
}
