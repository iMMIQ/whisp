// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

sealed interface WorkDetailTarget {
    data class Library(val workId: String) : WorkDetailTarget

    data class AsmrPreview(val sourceId: String, val asmrId: Long) : WorkDetailTarget

    data class DlsiteOwned(val sourceId: String, val workno: String) : WorkDetailTarget
}

/**
 * Unified detail screen handling library works, ASMR.ONE previews, and non-blocking DLsite loads,
 * with continuous parallax on phones and a sticky two-pane split on expanded tablet displays.
 */
@OptIn(ExperimentalFoundationApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun WorkDetailScreen(
    graph: AppGraph,
    target: WorkDetailTarget,
    back: () -> Unit,
    player: () -> Unit,
    filter: ((AsmrFacet) -> Unit)? = null,
    openAsmrFacet: ((sourceId: String, facet: AsmrFacet) -> Unit)? = null,
    openWork: ((String) -> Unit)? = null,
) {
    val bg = MaterialTheme.colorScheme.background
    val haptics = rememberWhispHaptics()
    val isPreview = target is WorkDetailTarget.AsmrPreview
    val isDlsiteOwned = target is WorkDetailTarget.DlsiteOwned
    val libraryWorkId =
        when (target) {
            is WorkDetailTarget.Library -> target.workId
            is WorkDetailTarget.AsmrPreview -> asmrWorkId(target.sourceId, target.asmrId)
            is WorkDetailTarget.DlsiteOwned ->
                stableId("dlsite|${target.sourceId}|${target.workno}")
        }
    val storedDetailState by
        remember(libraryWorkId) {
                graph.library.observeDetails(libraryWorkId).map { true to it }
            }
            .collectAsStateWithLifecycle(initialValue = false to null)
    val storedLoaded = storedDetailState.first
    val storedDetail = storedDetailState.second
    val sourceListState by graph.library.sourceListState.collectAsStateWithLifecycle()
    val sourceList = sourceListState.orEmpty()

    var preview by remember(target) { mutableStateOf<AsmrPreview?>(null) }
    var importedDlsiteDetail by remember(target) { mutableStateOf<WorkDetails?>(null) }
    var previewLoading by remember(target) { mutableStateOf(isPreview || isDlsiteOwned) }
    var previewError by remember(target) { mutableStateOf<String?>(null) }
    var previewAuthRequired by remember(target) { mutableStateOf(false) }
    var showPreviewServerSheet by rememberSaveable(libraryWorkId) { mutableStateOf(false) }
    var showReviewServerSheet by rememberSaveable(libraryWorkId) { mutableStateOf(false) }
    var serverSheetSourceId by rememberSaveable(libraryWorkId) { mutableStateOf<String?>(null) }
    var officialPlayerWorkno by remember(target) { mutableStateOf<String?>(null) }
    var savingPreview by remember(target) { mutableStateOf(false) }
    var previewReload by remember(target) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(storedDetail != null) {
        if (storedDetail != null) importedDlsiteDetail = null
    }

    LaunchedEffect(target, previewReload) {
        when (target) {
            is WorkDetailTarget.AsmrPreview -> {
                previewLoading = true
                previewError = null
                previewAuthRequired = false
                try {
                    preview = graph.sync.previewAsmrWork(target.sourceId, target.asmrId)
                    showPreviewServerSheet = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    previewAuthRequired = e is AsmrAuthRequiredException
                    previewError = e.message ?: "读取作品失败"
                } finally {
                    previewLoading = false
                }
            }
            is WorkDetailTarget.DlsiteOwned -> {
                previewLoading = true
                previewError = null
                try {
                    importedDlsiteDetail =
                        graph.sync.importDlsiteWork(target.sourceId, target.workno)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: DlsiteNoPlayableAudioException) {
                    officialPlayerWorkno = target.workno
                } catch (e: Exception) {
                    previewError = e.message ?: "作品读取失败"
                } finally {
                    previewLoading = false
                }
            }
            is WorkDetailTarget.Library -> Unit
        }
    }

    val effectiveDetail: WorkDetails? =
        storedDetail
            ?: importedDlsiteDetail
            ?: preview?.let {
                WorkDetails(
                    it.indexed.works.single(),
                    it.indexed.tracks,
                    it.indexed.attachments,
                )
            }

    if (effectiveDetail == null) {
        DetailLoadingState(
            graph = graph,
            target = target,
            sourceList = sourceList,
            officialPlayerWorkno = officialPlayerWorkno,
            previewLoading =
                previewLoading || (target is WorkDetailTarget.Library && !storedLoaded),
            previewError = previewError,
            previewAuthRequired = previewAuthRequired,
            showPreviewServerSheet = showPreviewServerSheet,
            onRetry = { previewReload++ },
            onOpenServerSheet = { showPreviewServerSheet = true },
            onDismissServerSheet = {
                showPreviewServerSheet = false
                serverSheetSourceId = null
            },
            back = back,
        )
        return
    }

    val detail = effectiveDetail
    val inLibrary = storedDetail != null || importedDlsiteDetail != null
    var tab by rememberSaveable(detail.work.id) { mutableStateOf(WorkDetailTab.TRACKS) }
    var information by rememberSaveable(detail.work.id) { mutableStateOf(false) }
    var downloadManage by rememberSaveable(detail.work.id) { mutableStateOf(false) }
    var downloadSectionPicker by rememberSaveable(detail.work.id) { mutableStateOf(false) }
    var confirmRemoveOffline by rememberSaveable(detail.work.id) { mutableStateOf(false) }
    var showCoverLightbox by remember(detail.work.id) { mutableStateOf(false) }
    var selectedAttachmentId by rememberSaveable(detail.work.id) { mutableStateOf<String?>(null) }
    val attachment =
        remember(detail.attachments, selectedAttachmentId) {
            selectedAttachmentId?.let { id -> detail.attachments.firstOrNull { it.id == id } }
        }
    var trackMenuTarget by remember { mutableStateOf<TrackEntity?>(null) }
    var playlistAddTarget by remember { mutableStateOf<PlaylistAddRequest?>(null) }
    val settings by graph.settings.settings.collectAsStateWithLifecycle()

    LaunchedEffect(inLibrary) {
        if (!inLibrary) {
            information = false
            downloadManage = false
            downloadSectionPicker = false
            confirmRemoveOffline = false
        }
    }

    val asmrSourceForReview =
        remember(target, detail.work.sourceId, sourceList) {
            when (target) {
                is WorkDetailTarget.AsmrPreview ->
                    sourceList.firstOrNull {
                        it.id == target.sourceId && it.kindType == SourceKind.ASMRONE
                    }
                else ->
                    sourceList.firstOrNull {
                        it.id == detail.work.sourceId &&
                            it.kindType == SourceKind.ASMRONE &&
                            it.secret.isNotBlank()
                    }
                        ?: sourceList.firstOrNull {
                            it.kindType == SourceKind.ASMRONE && it.secret.isNotBlank()
                        }
                        ?: sourceList.firstOrNull {
                            it.id == detail.work.sourceId && it.kindType == SourceKind.ASMRONE
                        }
                        ?: sourceList.firstOrNull { it.kindType == SourceKind.ASMRONE }
            }
        }
    val facetSourceId =
        remember(target, detail.work.sourceId, sourceList) {
            val previewSourceId = (target as? WorkDetailTarget.AsmrPreview)?.sourceId
            if (
                previewSourceId != null &&
                    sourceList.any {
                        it.id == previewSourceId && it.kindType == SourceKind.ASMRONE
                    }
            ) {
                previewSourceId
            } else {
                sourceList
                    .firstOrNull {
                        it.id == detail.work.sourceId && it.kindType == SourceKind.ASMRONE
                    }
                    ?.id ?: sourceList.firstOrNull { it.kindType == SourceKind.ASMRONE }?.id
            }
        }
    val effectiveFilter: ((AsmrFacet) -> Unit)? =
        remember(openAsmrFacet, facetSourceId, filter) {
            when {
                openAsmrFacet != null && facetSourceId != null -> { facet ->
                    openAsmrFacet(facetSourceId, facet)
                }
                else -> filter
            }
        }
    val serverSheetSource =
        remember(serverSheetSourceId, asmrSourceForReview, sourceList) {
            val pinnedId = serverSheetSourceId
            if (pinnedId != null) {
                sourceList.firstOrNull { it.id == pinnedId && it.kindType == SourceKind.ASMRONE }
            } else {
                asmrSourceForReview
            }
        }
    LaunchedEffect(showReviewServerSheet, sourceListState, serverSheetSource) {
        if (showReviewServerSheet && sourceListState != null && serverSheetSource == null) {
            showReviewServerSheet = false
            serverSheetSourceId = null
        }
    }
    val asmrNumericWorkId =
        remember(target, detail.work.rj) {
            when (target) {
                is WorkDetailTarget.AsmrPreview -> target.asmrId
                else -> detail.work.rj?.let(::asmrWorkNumber)
            }
        }
    var asmrReviewState by
        remember(detail.work.id) { mutableStateOf(preview?.work?.review?.takeIf { it.hasAny }) }
    var showAsmrReviewSheet by rememberSaveable(detail.work.id) { mutableStateOf(false) }
    LaunchedEffect(asmrSourceForReview?.id, asmrSourceForReview?.secret, asmrNumericWorkId) {
        val src = asmrSourceForReview
        val wid = asmrNumericWorkId
        if (src != null && src.secret.isNotBlank() && wid != null) {
            runCatching { graph.sync.asmrWorkReviewState(src.id, wid) }
                .onSuccess { fetched -> asmrReviewState = fetched.takeIf { it.hasAny } }
        } else {
            asmrReviewState = null
        }
    }
    val siblingWorks by
        remember(detail.work.rj, detail.work.id) {
                detail.work.rj?.let { rj ->
                    graph.library.observeWorksByRj(rj).map { list ->
                        list.filter { it.id != detail.work.id }
                    }
                } ?: flowOf(emptyList())
            }
            .collectAsStateWithLifecycle(initialValue = emptyList())

    val seedDetails = preview?.metadata
    val official by
        remember(detail.work.id, seedDetails) {
                graph.dlsiteLoader.states
                    .map { it[detail.work.id] ?: DlsiteUiState(seedDetails) }
                    .distinctUntilChanged()
            }
            .collectAsStateWithLifecycle(initialValue = DlsiteUiState(seedDetails))
    val storedDlsite by
        remember(detail.work.id) { graph.library.dlsiteDetails(detail.work.id) }
            .collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(detail.work.id, storedDlsite) {
        storedDlsite?.let { graph.dlsiteLoader.accept(detail.work.id, it) }
    }
    LaunchedEffect(detail.work.id, detail.work.rj, seedDetails) {
        detail.work.rj?.let { rj ->
            graph.dlsiteLoader.load(detail.work.id, rj, seed = seedDetails)
        }
    }
    LaunchedEffect(detail.work.id, detail.work.rj, tab, seedDetails) {
        val rj = detail.work.rj ?: return@LaunchedEffect
        if (tab == WorkDetailTab.DESCRIPTION) {
            graph.dlsiteLoader.load(detail.work.id, rj, "description", seedDetails)
        }
        if (tab == WorkDetailTab.INFO) {
            graph.dlsiteLoader.load(detail.work.id, rj, "statistics", seedDetails)
        }
    }

    val playbackTriple by
        remember(graph) {
                graph.playback.state
                    .map { Triple(it.trackId, it.ended, it.playing) }
                    .distinctUntilChanged()
            }
            .collectAsStateWithLifecycle(initialValue = Triple(null, false, false))
    val activeTrackId = playbackTriple.first
    val activeEnded = playbackTriple.second
    val activePlaying = playbackTriple.third
    val remembered by
        remember(detail.work.id) { graph.library.observeProgress(detail.work.id) }
            .collectAsStateWithLifecycle(initialValue = null)
    val downloadSummary by
        remember(
                detail.work.id,
                detail.work.sourceId,
                detail.work.offlineAttachments,
                detail.tracks,
            ) {
                val attachmentsReady =
                    detail.work.offlineAttachments || detail.work.sourceId == null
                val attachmentInfosFlow =
                    if (attachmentsReady) {
                        flowOf<List<WorkInfo>?>(emptyList())
                    } else {
                        runCatching {
                            WorkManager.getInstance(graph.context)
                                .getWorkInfosForUniqueWorkFlow("attachments-${detail.work.id}")
                                .map<List<WorkInfo>, List<WorkInfo>?> { it }
                                .onStart { emit(null) }
                        }
                            .getOrElse { flowOf<List<WorkInfo>?>(null) }
                    }
                combine(graph.media.downloads, attachmentInfosFlow) { allDownloads, attachmentInfos
                        ->
                        val tracked = detail.tracks.mapNotNull { allDownloads[it.id] }
                        val trackedCount = tracked.size
                        val completedCount = tracked.count { it.state == Download.STATE_COMPLETED }
                        val audioFailed = tracked.any { it.state == Download.STATE_FAILED }
                        val activeAudio = tracked.any {
                            it.state == Download.STATE_DOWNLOADING ||
                                it.state == Download.STATE_QUEUED
                        }
                        val allTrackedDone = trackedCount > 0 && completedCount == trackedCount
                        val completeAll =
                            attachmentsReady && allTrackedDone && trackedCount == detail.tracks.size
                        val partialOffline =
                            attachmentsReady && allTrackedDone && trackedCount < detail.tracks.size
                        val attachmentsPending = allTrackedDone && !attachmentsReady
                        val attachmentWorkActive =
                            attachmentInfos == null ||
                                attachmentInfos.any {
                                    it.state == WorkInfo.State.ENQUEUED ||
                                        it.state == WorkInfo.State.RUNNING ||
                                        it.state == WorkInfo.State.BLOCKED
                                }
                        val finalizingAttachments = attachmentsPending && attachmentWorkActive
                        val attachmentsFailed = attachmentsPending && !attachmentWorkActive
                        val active = activeAudio || finalizingAttachments
                        val failed = audioFailed || attachmentsFailed
                        val paused =
                            !completeAll &&
                                !partialOffline &&
                                !active &&
                                !failed &&
                                tracked.any { it.state == Download.STATE_STOPPED }
                        val pct =
                            if (trackedCount == 0) 0f
                            else {
                                val raw =
                                    tracked
                                        .map {
                                            if (it.state == Download.STATE_COMPLETED) 100f
                                            else it.percentDownloaded.takeIf { v -> v >= 0f } ?: 0f
                                        }
                                        .sum() / (trackedCount * 100f)
                                ((raw.coerceIn(0f, 1f) * 100f).toInt()) / 100f
                            }
                        WorkDownloadSummary(
                            offline = completeAll,
                            partialOffline = partialOffline,
                            downloading = active,
                            paused = paused,
                            failed = failed,
                            attachmentsFailed = attachmentsFailed,
                            progress = pct,
                            completedCount = completedCount,
                            trackedCount = trackedCount,
                            totalCount = detail.tracks.size,
                        )
                    }
                    .distinctUntilChanged()
            }
            .collectAsStateWithLifecycle(initialValue = WorkDownloadSummary())

    val sections =
        remember(detail.tracks, settings.editionPreference) {
            TrackSections.groups(detail.tracks, settings.editionPreference)
        }
    val totalDurationMs =
        remember(detail.tracks) { detail.tracks.sumOf { it.durationMs.coerceAtLeast(0L) } }
    val resume = inLibrary && remembered != null
    val finished =
        remember(
            detail.tracks,
            activeTrackId,
            activeEnded,
            remembered,
            settings.editionPreference,
        ) {
            if (detail.tracks.any { it.id == activeTrackId }) activeEnded
            else
                PlaybackQueue.finished(
                    TrackSections.queue(
                        detail.tracks,
                        remembered?.trackId,
                        settings.editionPreference,
                    ),
                    remembered,
                )
        }
    val scripts =
        remember(detail.attachments) {
            detail.attachments.filter { it.kind == "script" }.sortedBy { it.relativePath }
        }
    val extras =
        remember(detail.attachments) {
            detail.attachments
                .filter { it.kind !in setOf("script", "subtitle", "cover") }
                .sortedBy { it.relativePath }
        }

    val coverImage: WhispImage? =
        remember(
            detail.work.coverId,
            detail.work.coverUrl,
            preview?.work?.coverUrl,
            detail.attachments,
            target,
            inLibrary,
        ) {
            val coverId = detail.work.coverId ?: return@remember null
            if (!inLibrary && target is WorkDetailTarget.AsmrPreview) {
                val officialUrl = detail.work.coverUrl
                val catalogUrl =
                    preview?.work?.coverUrl
                        ?: detail.attachments.firstOrNull { it.id == coverId }?.uri
                when {
                    officialUrl != null -> WhispImage.Official(coverId, officialUrl)
                    catalogUrl != null -> WhispImage.Catalog(coverId, catalogUrl, target.sourceId)
                    else -> WhispImage.Asset(coverId)
                }
            } else {
                WhispImage.Asset(coverId)
            }
        }

    fun commitPreview(playAfter: Boolean = false, trackId: String? = null) {
        val currentPreview = preview ?: return
        if (savingPreview) return
        scope.launchGuarded(
            onBusy = { savingPreview = it },
            onError = { graph.messages.tryEmit(it.message ?: "保存作品失败") },
        ) {
            val mergedMetadata =
                official.details?.preserving(currentPreview.metadata) ?: currentPreview.metadata
            val savedId = graph.sync.addAsmrPreview(currentPreview.copy(metadata = mergedMetadata))
            if (playAfter) {
                graph.library.workDetails(savedId)?.let { saved ->
                    graph.playback.playWork(saved, trackId)
                    player()
                }
            }
        }
    }

    fun runMessageAction(
        successMessage: String? = null,
        fallbackError: String,
        block: suspend () -> Unit,
    ) {
        graph.mainScope.launchGuarded(
            onError = { graph.messages.tryEmit(it.message ?: fallbackError) },
        ) {
            block()
            successMessage?.let(graph.messages::tryEmit)
        }
    }

    val linkingSiblings = remember(detail.work.id) { mutableSetOf<String>() }

    fun linkSiblingSubtitles(siblingId: String, srcName: String) {
        if (!linkingSiblings.add(siblingId)) return
        graph.mainScope.launchGuarded(
            onBusy = { busy -> if (!busy) linkingSiblings.remove(siblingId) },
            onError = { graph.messages.tryEmit(it.message ?: "关联字幕失败") },
        ) {
            val count = graph.offline.linkSiblingSubtitles(detail.work.id, siblingId)
            graph.messages.tryEmit(
                if (count > 0) "已从 $srcName 关联 $count 条字幕" else "$srcName 暂无可关联字幕",
            )
        }
    }

    val onRefreshTab: (() -> Unit)? =
        if (tab != WorkDetailTab.TRACKS && detail.work.rj != null) {
            {
                val rj = detail.work.rj
                val part = if (tab == WorkDetailTab.DESCRIPTION) "description" else "statistics"
                graph.dlsiteLoader.load(detail.work.id, rj, "product", seedDetails, true)
                graph.dlsiteLoader.load(detail.work.id, rj, part, seedDetails, true)
            }
        } else null

    val onDownloadClick: () -> Unit = {
        if (downloadSummary.hasAnyDownload) {
            downloadManage = true
        } else if (sections.size > 1) {
            downloadSectionPicker = true
        } else {
            runMessageAction("已开始离线下载", "下载失败") {
                graph.offline.downloadWork(detail.work.id)
            }
        }
    }

    val onPlayNextTrack: ((TrackEntity) -> Unit)? =
        if (inLibrary) {
            { track -> graph.playback.appendToQueue(detail.work, listOf(track), playNext = true) }
        } else null

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val isTwoPane = maxWidth >= 840.dp
        if (isTwoPane) {
            // Expanded tablet two-pane layout: sticky cover & CTA pane on left, tabbed content on
            // right.
            Row(
                Modifier.fillMaxSize()
                    .then(if (isPreview) Modifier.testTag("asmr-preview") else Modifier),
            ) {
                Column(
                    Modifier.weight(0.42f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 24.dp + LocalBottomChromePadding.current),
                ) {
                    DetailHeader(
                        detail = detail,
                        target = target,
                        inLibrary = inLibrary,
                        coverImage = coverImage,
                        downloadSummary = downloadSummary,
                        totalDurationMs = totalDurationMs,
                        official = official,
                        asmrSourceForReview = asmrSourceForReview,
                        asmrNumericWorkId = asmrNumericWorkId,
                        asmrReviewState = asmrReviewState,
                        siblingWorks = siblingWorks,
                        sourceList = sourceList,
                        resume = resume,
                        finished = finished,
                        savingPreview = savingPreview,
                        back = back,
                        onCoverClick =
                            if (coverImage != null) {
                                { showCoverLightbox = true }
                            } else null,
                        onToggleFavorite = {
                            scope.launch { graph.library.toggleFavorite(detail.work.id) }
                        },
                        onDownloadClick = onDownloadClick,
                        onOpenInfo = { information = true },
                        onOpenAsmrReview = { showAsmrReviewSheet = true },
                        onOpenPreviewServerSheet = {
                            serverSheetSourceId = asmrSourceForReview?.id
                            showReviewServerSheet = true
                        },
                        onOpenWork = openWork,
                        onLinkSiblingSubtitles = ::linkSiblingSubtitles,
                        onPlayPrimary = {
                            graph.playback.playWork(detail, restart = finished)
                            player()
                        },
                        onShufflePlay = {
                            graph.playback.playWork(detail, shuffle = true)
                            player()
                        },
                        onCommitPreview = { playAfter -> commitPreview(playAfter = playAfter) },
                        filter = effectiveFilter,
                    )
                }
                VerticalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                Column(Modifier.weight(0.58f).fillMaxHeight().statusBarsPadding()) {
                    WorkContentTabs(
                        tab = tab,
                        select = {
                            haptics.tick()
                            tab = it
                        },
                        onRefresh = onRefreshTab,
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        when (tab) {
                            WorkDetailTab.TRACKS ->
                                detailTracksSection(
                                    sections = sections,
                                    inLibrary = inLibrary,
                                    activeTrackId = activeTrackId,
                                    activePlaying = activePlaying,
                                    onAddSectionToPlaylist = { section ->
                                        playlistAddTarget =
                                            PlaylistAddRequest(
                                                workId = detail.work.id,
                                                trackIds = section.tracks.map { it.id },
                                            )
                                    },
                                    onPlaySection = { section ->
                                        if (inLibrary) {
                                            graph.playback.playWork(
                                                detail,
                                                section.tracks.first().id,
                                                startPosition = 0,
                                            )
                                            player()
                                        } else {
                                            commitPreview(
                                                playAfter = true,
                                                trackId = section.tracks.first().id,
                                            )
                                        }
                                    },
                                    onPlayTrack = { track ->
                                        if (inLibrary) {
                                            graph.playback.playWork(detail, track.id)
                                            player()
                                        } else {
                                            commitPreview(playAfter = true, trackId = track.id)
                                        }
                                    },
                                    onPlayNextTrack = onPlayNextTrack,
                                    onTrackMenu = { trackMenuTarget = it },
                                )
                            else -> {
                                dlsiteContent(
                                    tab = tab,
                                    state = official,
                                    rj = detail.work.rj,
                                    onLoad = { part, force ->
                                        detail.work.rj?.let { rj ->
                                            graph.dlsiteLoader.load(
                                                detail.work.id,
                                                rj,
                                                part,
                                                seedDetails,
                                                force,
                                            )
                                        }
                                    },
                                    seed = seedDetails,
                                    filter = effectiveFilter,
                                )
                                if (tab == WorkDetailTab.INFO && inLibrary) {
                                    detailAttachmentsSection(
                                        scripts = scripts,
                                        extras = extras,
                                        onOpenAttachment = { selectedAttachmentId = it.id },
                                    )
                                }
                            }
                        }
                        item(key = "detail-footer") {
                            Spacer(Modifier.height(28.dp + LocalBottomChromePadding.current))
                        }
                    }
                }
            }
        } else {
            // Single-column continuous parallax layout for phones & compact screens.
            val listState = rememberLazyListState()
            val density = LocalDensity.current
            val collapseRangePx = with(density) { 210.dp.toPx() }
            val collapseStartPx = with(density) { 80.dp.toPx() }
            val collapseFractionState =
                remember(collapseRangePx, collapseStartPx) {
                    derivedStateOf {
                        if (listState.firstVisibleItemIndex >= 1) 1f
                        else
                            ((listState.firstVisibleItemScrollOffset - collapseStartPx) /
                                    (collapseRangePx - collapseStartPx).coerceAtLeast(1f))
                                .coerceIn(0f, 1f)
                    }
                }
            val tabsPinned by
                remember(listState) { derivedStateOf { listState.firstVisibleItemIndex >= 1 } }
            val collapseFractionProvider: () -> Float =
                remember(collapseFractionState) { { collapseFractionState.value } }
            val scrollOffsetPxProvider: () -> Float =
                remember(listState) {
                    {
                        if (listState.firstVisibleItemIndex == 0)
                            listState.firstVisibleItemScrollOffset.toFloat()
                        else 10_000f
                    }
                }

            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier.widthIn(max = 760.dp)
                            .fillMaxSize()
                            .then(if (isPreview) Modifier.testTag("asmr-preview") else Modifier),
                ) {
                    item(key = "detail-header", contentType = "header") {
                        DetailHeader(
                            detail = detail,
                            target = target,
                            inLibrary = inLibrary,
                            coverImage = coverImage,
                            downloadSummary = downloadSummary,
                            totalDurationMs = totalDurationMs,
                            official = official,
                            asmrSourceForReview = asmrSourceForReview,
                            asmrNumericWorkId = asmrNumericWorkId,
                            asmrReviewState = asmrReviewState,
                            siblingWorks = siblingWorks,
                            sourceList = sourceList,
                            resume = resume,
                            finished = finished,
                            savingPreview = savingPreview,
                            back = back,
                            scrollOffsetPxProvider = scrollOffsetPxProvider,
                            onCoverClick =
                                if (coverImage != null) {
                                    { showCoverLightbox = true }
                                } else null,
                            onToggleFavorite = {
                                scope.launch { graph.library.toggleFavorite(detail.work.id) }
                            },
                            onDownloadClick = onDownloadClick,
                            onOpenInfo = { information = true },
                            onOpenAsmrReview = { showAsmrReviewSheet = true },
                            onOpenPreviewServerSheet = {
                                serverSheetSourceId = asmrSourceForReview?.id
                                showReviewServerSheet = true
                            },
                            onOpenWork = openWork,
                            onLinkSiblingSubtitles = ::linkSiblingSubtitles,
                            onPlayPrimary = {
                                graph.playback.playWork(detail, restart = finished)
                                player()
                            },
                            onShufflePlay = {
                                graph.playback.playWork(detail, shuffle = true)
                                player()
                            },
                            onCommitPreview = { playAfter -> commitPreview(playAfter = playAfter) },
                            filter = effectiveFilter,
                        )
                    }
                    stickyHeader(key = "detail-tabs", contentType = "tabs") {
                        val reduced = LocalReducedMotion.current
                        val statusBarTop =
                            WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                        val stickyClearance by
                            animateDpAsState(
                                targetValue = if (tabsPinned) statusBarTop + 52.dp else 0.dp,
                                animationSpec = tween(if (reduced) 0 else 140),
                                label = "detail-tabs-clearance",
                            )
                        Column(
                            Modifier.fillMaxWidth().background(bg).padding(top = stickyClearance),
                        ) {
                            WorkContentTabs(
                                tab = tab,
                                select = {
                                    haptics.tick()
                                    tab = it
                                },
                                onRefresh = onRefreshTab,
                            )
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                    }
                    when (tab) {
                        WorkDetailTab.TRACKS ->
                            detailTracksSection(
                                sections = sections,
                                inLibrary = inLibrary,
                                activeTrackId = activeTrackId,
                                activePlaying = activePlaying,
                                onAddSectionToPlaylist = { section ->
                                    playlistAddTarget =
                                        PlaylistAddRequest(
                                            workId = detail.work.id,
                                            trackIds = section.tracks.map { it.id },
                                        )
                                },
                                onPlaySection = { section ->
                                    if (inLibrary) {
                                        graph.playback.playWork(
                                            detail,
                                            section.tracks.first().id,
                                            startPosition = 0,
                                        )
                                        player()
                                    } else {
                                        commitPreview(
                                            playAfter = true,
                                            trackId = section.tracks.first().id,
                                        )
                                    }
                                },
                                onPlayTrack = { track ->
                                    if (inLibrary) {
                                        graph.playback.playWork(detail, track.id)
                                        player()
                                    } else {
                                        commitPreview(playAfter = true, trackId = track.id)
                                    }
                                },
                                onPlayNextTrack = onPlayNextTrack,
                                onTrackMenu = { trackMenuTarget = it },
                            )
                        else -> {
                            dlsiteContent(
                                tab = tab,
                                state = official,
                                rj = detail.work.rj,
                                onLoad = { part, force ->
                                    detail.work.rj?.let { rj ->
                                        graph.dlsiteLoader.load(
                                            detail.work.id,
                                            rj,
                                            part,
                                            seedDetails,
                                            force,
                                        )
                                    }
                                },
                                seed = seedDetails,
                                filter = effectiveFilter,
                            )
                            if (tab == WorkDetailTab.INFO && inLibrary) {
                                detailAttachmentsSection(
                                    scripts = scripts,
                                    extras = extras,
                                    onOpenAttachment = { selectedAttachmentId = it.id },
                                )
                            }
                        }
                    }
                    item(key = "detail-footer") {
                        Spacer(Modifier.height(28.dp + LocalBottomChromePadding.current))
                    }
                }
                // Continuously morphing glass top bar driven by scroll parallax fraction in
                // graphicsLayer so scrolling never recomposes WorkDetailScreen or
                // DetailPinnedTopBar.
                DetailPinnedTopBar(
                    collapseFractionProvider = collapseFractionProvider,
                    title = detail.work.title,
                    isPreview = isPreview,
                    back = back,
                    onPlay = {
                        if (inLibrary) {
                            graph.playback.playWork(detail, restart = finished)
                            player()
                        } else {
                            commitPreview(playAfter = true)
                        }
                    },
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }
    }

    if (showCoverLightbox && coverImage != null) {
        WhispImageLightbox(
            image = coverImage,
            title = shortTitle(detail.work.title).ifBlank { detail.work.title },
            onDismiss = { showCoverLightbox = false },
        )
    }

    DetailSheetsHost(
        graph = graph,
        detail = detail,
        inLibrary = inLibrary,
        sections = sections,
        downloadSummary = downloadSummary,
        downloadSectionPicker = downloadSectionPicker,
        onDismissDownloadSectionPicker = { downloadSectionPicker = false },
        trackMenuTarget = trackMenuTarget,
        onDismissTrackMenu = { trackMenuTarget = null },
        playlistAddTarget = playlistAddTarget,
        onSetPlaylistAddTarget = { playlistAddTarget = it },
        downloadManage = downloadManage,
        onDismissDownloadManage = { downloadManage = false },
        onOpenDownloadMore = {
            downloadManage = false
            if (sections.size > 1) {
                downloadSectionPicker = true
            } else {
                runMessageAction("已开始离线下载", "下载失败") {
                    graph.offline.downloadWork(detail.work.id)
                }
            }
        },
        onRetryFailedDownloads = {
            val allDownloads = graph.media.downloads.value
            val failedIds =
                detail.tracks
                    .mapNotNull { allDownloads[it.id] }
                    .filter { it.state == Download.STATE_FAILED }
                    .map { it.request.id }
            if (failedIds.isNotEmpty()) {
                runMessageAction("已重新加入下载队列", "重试下载失败") {
                    graph.offline.downloadTracks(detail.work.id, failedIds)
                }
            } else if (!detail.work.offlineAttachments && detail.work.sourceId != null) {
                runMessageAction("已重新加入附件与封面下载", "重试下载失败") {
                    graph.offline.retryAttachments(detail.work.id)
                }
            } else if (detail.work.sourceId != null) {
                val trackedIds = detail.tracks.mapNotNull { allDownloads[it.id]?.request?.id }
                if (trackedIds.isNotEmpty()) {
                    runMessageAction("已重新加入下载队列", "重试下载失败") {
                        graph.offline.downloadTracks(detail.work.id, trackedIds)
                    }
                }
            }
        },
        confirmRemoveOffline = confirmRemoveOffline,
        onSetConfirmRemoveOffline = { confirmRemoveOffline = it },
        information = information,
        onDismissInformation = { information = false },
        showAsmrReviewSheet = showAsmrReviewSheet,
        onDismissAsmrReviewSheet = { showAsmrReviewSheet = false },
        showPreviewServerSheet = showReviewServerSheet,
        onOpenPreviewServerSheet = {
            serverSheetSourceId = asmrSourceForReview?.id
            showReviewServerSheet = true
        },
        onDismissPreviewServerSheet = {
            showReviewServerSheet = false
            serverSheetSourceId = null
        },
        asmrSourceForReview = asmrSourceForReview,
        serverSheetSource = serverSheetSource,
        asmrNumericWorkId = asmrNumericWorkId,
        asmrReviewState = asmrReviewState,
        onAsmrReviewUpdated = { asmrReviewState = it },
        attachment = attachment,
        onDismissAttachment = { selectedAttachmentId = null },
        onRunMessageAction = ::runMessageAction,
        back = back,
    )
}
