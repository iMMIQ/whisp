// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.launch

internal data class WorkDownloadSummary(
    val offline: Boolean = false,
    val partialOffline: Boolean = false,
    val downloading: Boolean = false,
    val paused: Boolean = false,
    val failed: Boolean = false,
    val attachmentsFailed: Boolean = false,
    val progress: Float = 0f,
    val completedCount: Int = 0,
    val trackedCount: Int = 0,
    val totalCount: Int = 0,
) {
    val hasAnyDownload: Boolean
        get() = offline || partialOffline || downloading || paused || failed
}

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
    val ext = whispColors
    val shimmerPhase = rememberShimmerPhase()
    Column(
        Modifier.fillMaxSize().padding(top = 56.dp, start = 20.dp, end = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(22.dp))
                .whispShimmer(shimmerPhase),
        )
        Box(
            Modifier.fillMaxWidth(0.78f)
                .height(24.dp)
                .clip(RoundedCornerShape(8.dp))
                .whispShimmer(shimmerPhase),
        )
        Box(
            Modifier.fillMaxWidth(0.46f)
                .height(15.dp)
                .clip(RoundedCornerShape(6.dp))
                .whispShimmer(shimmerPhase),
        )
        Box(
            Modifier.fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(16.dp))
                .whispShimmer(shimmerPhase),
        )
        Text(
            if (isDlsiteOwned) "正在读取曲目目录…" else "正在加载作品…",
            style = MaterialTheme.typography.bodySmall,
            color = ext.textSecondary,
            modifier = Modifier.padding(top = 2.dp),
        )
        repeat(4) { idx ->
            Box(
                Modifier.fillMaxWidth(if (idx % 2 == 0) 1f else 0.9f)
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .whispShimmer(shimmerPhase),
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
    scrollOffsetPxProvider: (() -> Float)? = null,
    onCoverClick: (() -> Unit)? = null,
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
    val ext = whispColors
    val bg = MaterialTheme.colorScheme.background
    val haptics = rememberWhispHaptics()
    val reduced = LocalReducedMotion.current
    val amoled = LocalAmoledBlack.current
    val isPreview = target is WorkDetailTarget.AsmrPreview
    val offline = downloadSummary.offline
    val partialOffline = downloadSummary.partialOffline
    val downloading = downloadSummary.downloading
    val downloadPaused = downloadSummary.paused
    val downloadFailed = downloadSummary.failed
    val downloadProgress = downloadSummary.progress
    val cacheEpoch = LocalImageCacheEpoch.current
    var headerAmbient by
        remember(detail.work.coverId, cacheEpoch) {
            mutableStateOf(
                cachedAmbientPalette(coverImage?.diskKey, cacheEpoch)?.primary ?: RoseContainer,
            )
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
                                animatedAmbient.copy(
                                    alpha =
                                        when {
                                            amoled -> 0.14f
                                            ext.isDark -> 0.30f
                                            else -> 0.18f
                                        },
                                ),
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
                .clipToBounds()
                .background(MaterialTheme.colorScheme.surface)
                .then(
                    if (onCoverClick != null) {
                        Modifier.clickable(onClickLabel = "查看大图封面", onClick = onCoverClick)
                    } else Modifier,
                ),
        ) {
            Artwork(
                image = coverImage,
                description = detail.work.title,
                modifier =
                    Modifier.matchParentSize().graphicsLayer {
                        if (!reduced && scrollOffsetPxProvider != null) {
                            val offset = scrollOffsetPxProvider().coerceIn(0f, size.height)
                            translationY = offset * 0.38f
                            val scale = 1f + (offset / size.height.coerceAtLeast(1f)) * 0.06f
                            scaleX = scale
                            scaleY = scale
                        }
                    },
                sharedKey = detail.work.id,
                onAmbientPalette = { headerAmbient = it.primary },
            )
            Box(
                Modifier.matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to ScrimDark.copy(alpha = .52f),
                            0.28f to Color.Transparent,
                            0.52f to ScrimDark.copy(alpha = .48f),
                            0.84f to bg.copy(alpha = .92f),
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
                                        offline || partialOffline ->
                                            WhispIcons.Outlined.DownloadDone
                                        downloadFailed -> WhispIcons.Outlined.ErrorOutline
                                        downloadPaused -> WhispIcons.Outlined.PauseCircleOutline
                                        else -> WhispIcons.Outlined.Download
                                    },
                                    when {
                                        offline -> "已离线，管理下载"
                                        partialOffline -> "已离线保存部分曲目，管理下载"
                                        downloadFailed -> "下载失败，点击管理"
                                        downloading -> "正在下载，点击管理"
                                        downloadPaused -> "下载已暂停，点击继续"
                                        else -> stringResource(R.string.action_download)
                                    },
                                    when {
                                        offline || partialOffline -> Sage
                                        downloadFailed -> MaterialTheme.colorScheme.error
                                        downloading || downloadPaused -> Rose
                                        else -> Cream
                                    },
                                    haptic = HapticKind.Tick,
                                    action = onDownloadClick,
                                )
                                if (downloading && !downloadFailed) {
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
                    color = ext.textPrimary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.work.artist.isNotBlank()) {
                    Text(
                        detail.work.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ext.textPrimary.copy(alpha = 0.80f),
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
                color = ext.textSecondary,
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
                        ext.textPrimary,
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
            if (asmrLoggedIn || target is WorkDetailTarget.AsmrPreview) {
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
                    } else {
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
    collapseFractionProvider: () -> Float,
    title: String,
    isPreview: Boolean,
    back: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val visible by
        remember(collapseFractionProvider) { derivedStateOf { collapseFractionProvider() > 0.02f } }
    if (!visible) return
    val ext = whispColors
    val bg = MaterialTheme.colorScheme.background
    val displayTitle = remember(title) { shortTitle(title).ifBlank { title } }
    Row(
        modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = collapseFractionProvider() }
            .background(bg.copy(alpha = 0.94f))
            .statusBarsPadding()
            .heightIn(min = 52.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(
            WhispIcons.AutoMirrored.Outlined.ArrowBack,
            if (isPreview) "返回检索" else stringResource(R.string.action_back_library),
            ext.textPrimary,
            action = back,
        )
        Text(
            displayTitle,
            style = MaterialTheme.typography.titleMedium,
            color = ext.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.weight(1f).padding(horizontal = 8.dp).graphicsLayer {
                    translationY = (1f - collapseFractionProvider()) * 10f
                },
        )
        IconAction(
            WhispIcons.Filled.PlayArrow,
            stringResource(R.string.action_play_work),
            ext.accent,
            haptic = HapticKind.Confirm,
            action = onPlay,
        )
    }
}

@Composable
private fun SwipeableDetailTrackRow(
    track: TrackEntity,
    active: Boolean,
    playing: Boolean,
    inLibrary: Boolean,
    onPlayTrack: () -> Unit,
    onPlayNext: (() -> Unit)?,
    onTrackMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val haptics = rememberWhispHaptics()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val thresholdPx = with(density) { 68.dp.toPx() }
    val maxDragPx = with(density) { 96.dp.toPx() }
    var dragX by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val settleX = remember { Animatable(0f) }
    val currentPlayNext by rememberUpdatedState(onPlayNext)

    Box(modifier.fillMaxWidth()) {
        if (onPlayNext != null) {
            val offset = if (dragging) dragX else settleX.value
            val fraction = (offset / thresholdPx).coerceIn(0f, 1f)
            if (fraction > 0.05f) {
                Row(
                    Modifier.align(Alignment.CenterStart)
                        .padding(start = 22.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ext.accent.copy(alpha = (fraction * 0.22f).coerceAtMost(0.24f)))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .graphicsLayer { alpha = fraction },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        WhispIcons.AutoMirrored.Outlined.QueueMusic,
                        contentDescription = null,
                        tint = ext.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text("下一首", style = MaterialTheme.typography.labelSmall, color = ext.accent)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth()
                .then(
                    if (onPlayNext != null) {
                        Modifier.pointerInput(track.id, thresholdPx, reduced) {
                            var crossed = false
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    dragging = true
                                    crossed = false
                                },
                                onDragCancel = {
                                    val start = dragX
                                    scope.launch {
                                        settleX.snapTo(start)
                                        dragging = false
                                        dragX = 0f
                                        settleX.animateTo(
                                            0f,
                                            if (reduced) snap()
                                            else
                                                spring(
                                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                                    stiffness = Spring.StiffnessMedium,
                                                ),
                                        )
                                    }
                                },
                                onDragEnd = {
                                    val finalX = dragX
                                    scope.launch {
                                        settleX.snapTo(finalX)
                                        dragging = false
                                        dragX = 0f
                                        settleX.animateTo(
                                            0f,
                                            if (reduced) snap()
                                            else
                                                spring(
                                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                                    stiffness = Spring.StiffnessMedium,
                                                ),
                                        )
                                    }
                                    if (finalX >= thresholdPx) {
                                        haptics.confirm()
                                        currentPlayNext?.invoke()
                                    }
                                },
                                onHorizontalDrag = { change, amount ->
                                    val next = (dragX + amount).coerceIn(0f, maxDragPx)
                                    if (next > 0f || dragX > 0f) {
                                        change.consume()
                                        dragX = next
                                        val nowCrossed = next >= thresholdPx
                                        if (nowCrossed && !crossed) {
                                            crossed = true
                                            haptics.tick()
                                        } else if (!nowCrossed) {
                                            crossed = false
                                        }
                                    }
                                },
                            )
                        }
                    } else Modifier,
                )
                .graphicsLayer { translationX = if (dragging) dragX else settleX.value },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                TrackRow(track = track, active = active, playing = playing) {
                    haptics.tick()
                    onPlayTrack()
                }
            }
            if (inLibrary) {
                IconAction(
                    WhispIcons.Outlined.MoreVert,
                    "曲目操作",
                    ext.textSecondary,
                    haptic = HapticKind.Tick,
                    action = onTrackMenu,
                )
            }
        }
    }
}

internal fun LazyListScope.detailTracksSection(
    sections: List<TrackSection>,
    inLibrary: Boolean,
    activeTrackId: String?,
    activePlaying: Boolean = true,
    onAddSectionToPlaylist: (TrackSection) -> Unit,
    onPlaySection: (TrackSection) -> Unit,
    onPlayTrack: (TrackEntity) -> Unit,
    onPlayNextTrack: ((TrackEntity) -> Unit)? = null,
    onTrackMenu: (TrackEntity) -> Unit,
) {
    sections.forEach { section ->
        if (sections.size > 1) {
            item(key = "section:${section.key}") {
                val ext = whispColors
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
                            color = ext.textPrimary,
                        )
                        val sub =
                            if (sectionDuration > 0L)
                                "${section.tracks.size} 曲 · ${clock(sectionDuration)}"
                            else "${section.tracks.size} 曲"
                        Text(
                            sub,
                            style = MaterialTheme.typography.bodySmall.tnum,
                            color = ext.textSecondary,
                        )
                    }
                    if (inLibrary) {
                        IconAction(
                            WhispIcons.AutoMirrored.Outlined.QueueMusic,
                            "将${section.title}加入歌单",
                            ext.textSecondary,
                            haptic = HapticKind.Tick,
                        ) {
                            onAddSectionToPlaylist(section)
                        }
                    }
                    IconAction(
                        WhispIcons.Outlined.PlayArrow,
                        "播放${section.title}",
                        ext.accent,
                        haptic = HapticKind.Confirm,
                    ) {
                        onPlaySection(section)
                    }
                }
            }
        }
        items(section.tracks, key = { it.id }) { track ->
            val isActive = activeTrackId == track.id
            SwipeableDetailTrackRow(
                track = track,
                active = isActive,
                playing = isActive && activePlaying,
                inLibrary = inLibrary,
                onPlayTrack = { onPlayTrack(track) },
                onPlayNext = onPlayNextTrack?.let { cb -> { cb(track) } },
                onTrackMenu = { onTrackMenu(track) },
            )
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
                color = whispColors.textPrimary,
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
                color = whispColors.textPrimary,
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
