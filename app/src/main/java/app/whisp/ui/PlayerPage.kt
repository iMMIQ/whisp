// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PlayerPage(
    detail: WorkDetails?,
    track: TrackEntity?,
    graph: AppGraph,
    back: () -> Unit,
    openDetail: (String) -> Unit = {},
) {
    val bg = MaterialTheme.colorScheme.background
    val amoled = LocalAmoledBlack.current
    val playback = graph.playback
    val state by playback.state.collectAsStateWithLifecycle()
    val rawCues by playback.subtitles.cues.collectAsStateWithLifecycle()
    val rawDisplayCues by playback.subtitles.displayCues.collectAsStateWithLifecycle()
    val rawActivePrimarySubId by playback.subtitles.activePrimaryId.collectAsStateWithLifecycle()
    val rawActiveSecondarySubId by
        playback.subtitles.activeSecondaryId.collectAsStateWithLifecycle()
    val rawLoading by playback.subtitles.loading.collectAsStateWithLifecycle()
    val rawSubtitleError by playback.subtitles.error.collectAsStateWithLifecycle()
    val loadedSubTrackId by playback.subtitles.loadedTrackId.collectAsStateWithLifecycle()
    val subsMatchTrack = track != null && loadedSubTrackId == track.id
    val cues = if (subsMatchTrack) rawCues else emptyList()
    val displayCues = if (subsMatchTrack) rawDisplayCues else emptyList()
    val activePrimarySubId = if (subsMatchTrack) rawActivePrimarySubId else null
    val activeSecondarySubId = if (subsMatchTrack) rawActiveSecondarySubId else null
    val loading = if (subsMatchTrack) rawLoading else false
    val subtitleError = if (subsMatchTrack) rawSubtitleError else null
    val queueTracks by playback.queueTracks.collectAsStateWithLifecycle()
    val opening by playback.openingTrackId.collectAsStateWithLifecycle()
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    // Project only subtitle offset & override flag so periodic track_state.positionMs checkpoints
    // never trigger full PlayerPage recompositions.
    val trackSubtitlePrefs by
        remember(track?.id) {
                track?.id?.let { id ->
                    graph.library
                        .observeTrackState(id)
                        .map {
                            (it?.subtitleOffsetMs ?: 0L) to (it?.subtitleSelectionOrNull() != null)
                        }
                        .distinctUntilChanged()
                } ?: flowOf(0L to false)
            }
            .collectAsStateWithLifecycle(initialValue = 0L to false)
    val audioOnly by playback.audioOnly.collectAsStateWithLifecycle()
    val sleepAutoStopped by playback.sleepAutoStopped.collectAsStateWithLifecycle()
    val embeddedSubtitle by playback.embeddedSubtitle.collectAsStateWithLifecycle()
    val markA by playback.loopDraftStart.collectAsStateWithLifecycle()
    val lastClearedLoop by playback.lastClearedLoop.collectAsStateWithLifecycle()
    val workProgress by
        remember(detail?.work?.id) {
                detail?.work?.id?.let { graph.library.observeProgress(it) } ?: flowOf(null)
            }
            .collectAsStateWithLifecycle(initialValue = null)
    val workBookmarks by
        remember(detail?.work?.id) {
                detail?.work?.id?.let { graph.library.observeBookmarks(it) } ?: flowOf(emptyList())
            }
            .collectAsStateWithLifecycle(initialValue = emptyList())

    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var fullscreenBrightness by remember { mutableStateOf<Float?>(null) }
    var preferredPortraitMode by
        rememberSaveable(detail?.work?.id) { mutableStateOf<PlayerViewMode?>(null) }
    var showScriptLandscape by rememberSaveable(detail?.work?.id) { mutableStateOf(false) }
    var refreshingSource by remember { mutableStateOf(false) }
    var followSignal by remember(track?.id) { mutableIntStateOf(0) }
    val sheets = rememberPlayerSheetState(track?.id)

    val activity = LocalActivity.current
    val view = LocalView.current
    val density = LocalDensity.current
    val haptics = rememberWhispHaptics()
    val scope = rememberCoroutineScope()
    val reduced = LocalReducedMotion.current
    val audioOutput by graph.audioDevices.output.collectAsStateWithLifecycle()

    LaunchedEffect(fullscreen) { if (!fullscreen) fullscreenBrightness = null }

    val shownTrack = track?.takeIf { it.id == state.trackId && opening == null }
    val liveQueueTrack =
        remember(state.trackId, queueTracks) {
            state.trackId?.let { id -> queueTracks.firstOrNull { it.id == id } }
        }
    val transitionPending = state.trackId != null && track != null && track.id != state.trackId
    val videoForWindow =
        when {
            state.trackId != null && state.tracksKnown -> state.hasVideo
            liveQueueTrack != null -> liveQueueTrack.isVideo
            track != null -> track.isVideo
            else -> false
        }
    val showVideoForWindow =
        videoForWindow && !audioOnly && (shownTrack != null || opening != null || transitionPending)
    val appLocked = LocalAppLocked.current
    val playerWindow =
        WindowExperiencePolicy.resolvePlayerWindow(
            WindowExperiencePolicy.PlayerWindowInput(
                bedsideDimMode = settings.bedsideDimMode,
                bedsideSleepStopped = sleepAutoStopped && !state.playWhenReady,
                fullscreen = fullscreen && showVideoForWindow,
                videoActive = showVideoForWindow && shownTrack != null,
                videoPlaying = state.playing,
                appLocked = appLocked,
                fullscreenBrightnessOverride = fullscreenBrightness,
            ),
        )
    // Capture original window brightness and keepScreenOn ONCE for PlayerPage's lifetime so
    // transitions across bedside dim mode, video playback, and fullscreen never clobber baselines.
    val originalBrightness = remember(activity) { activity?.window?.attributes?.screenBrightness }
    val originalKeepScreenOn = remember(view) { view.keepScreenOn }
    LaunchedEffect(activity, view, playerWindow, originalBrightness, originalKeepScreenOn) {
        val window = activity?.window
        if (window != null) {
            val targetBrightness = playerWindow.screenBrightness ?: originalBrightness
            if (targetBrightness != null) window.setScreenBrightness(targetBrightness)
        }
        view.keepScreenOn = playerWindow.keepScreenOn || originalKeepScreenOn
    }
    DisposableEffect(activity, view, originalBrightness, originalKeepScreenOn) {
        onDispose {
            val window = activity?.window
            if (window != null && originalBrightness != null) {
                window.setScreenBrightness(originalBrightness)
            }
            view.keepScreenOn = originalKeepScreenOn
        }
    }

    val fallbackPosition =
        remember(workProgress, track?.id) {
            workProgress?.takeIf { it.trackId == track?.id }?.positionMs ?: 0L
        }
    LaunchedEffect(track?.id, state.trackId) {
        val targetId = state.trackId ?: track?.id
        if (targetId != playback.subtitles.currentTrackId) {
            playback.subtitles.load(targetId)
        }
    }
    if (detail == null || track == null) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                IconAction(WhispIcons.AutoMirrored.Outlined.ArrowBack, "返回", action = back)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                WhispEmptyState(
                    icon = WhispIcons.Outlined.Headphones,
                    title = "当前没有正在播放的作品",
                    subtitle = "返回作品库选择一部作品开始收听",
                    action = {
                        androidx.compose.material3.FilledTonalButton(onClick = back) {
                            androidx.compose.material3.Text("返回作品库")
                        }
                    },
                )
            }
        }
        return
    }

    // Only keep Media3's embedded text renderer active while the player screen is visible and no
    // external subtitle file is bound; disabling it in background/screen-off unlocks audio offload.
    val subtitleOwner = remember { Any() }
    val wantsEmbeddedSubtitles = track.subtitleId == null && activePrimarySubId == null
    LifecycleResumeEffect(playback, subtitleOwner, wantsEmbeddedSubtitles) {
        playback.subtitleVisibility(subtitleOwner, wantsEmbeddedSubtitles)
        onPauseOrDispose { playback.subtitleVisibility(subtitleOwner, false) }
    }

    val trackOffsetMs = trackSubtitlePrefs.first
    val trackBookmarks =
        remember(workBookmarks, track.id) { workBookmarks.filter { it.trackId == track.id } }
    val subtitleCandidates =
        remember(track.id, detail.attachments) {
            LibraryIndexer.subtitleCandidates(track, detail.attachments)
        }
    val hasSubtitleOverride = trackSubtitlePrefs.second
    val scripts =
        remember(detail.attachments) {
            detail.attachments.filter { it.kind == "script" }.sortedBy { it.relativePath }
        }
    val preferredScriptId =
        remember(track.scriptId, scripts) {
            track.scriptId?.takeIf { id -> scripts.any { it.id == id } }
                ?: scripts.firstOrNull()?.id
        }

    fun updateSettings(transform: (Settings) -> Settings) {
        scope.launch { graph.settings.update(transform) }
    }

    val onRefreshOnlineWork: (() -> Unit)? =
        if (detail.work.originKind == SourceKind.ASMRONE && detail.work.sourceId != null) {
            {
                if (!refreshingSource) {
                    scope.launchGuarded(
                        onBusy = { refreshingSource = it },
                        onError = { graph.messages.tryEmit(it.message ?: "刷新作品地址失败") },
                    ) {
                        val asmrId = detail.work.rj?.let(::asmrWorkNumber)
                        if (asmrId != null) {
                            graph.sync.importAsmrWork(
                                detail.work.sourceId,
                                asmrId,
                                existingOnly = true,
                            )
                            val updated =
                                withContext(Dispatchers.IO) {
                                    graph.library.workDetails(detail.work.id)
                                }
                            if (updated != null) {
                                val currentState = playback.state.value
                                val resumePosition =
                                    if (currentState.trackId == track.id) {
                                        currentState.clipStartMs.coerceAtLeast(0L) +
                                            playback.currentPosition().coerceAtLeast(0L)
                                    } else {
                                        fallbackPosition
                                    }
                                playback.playWork(
                                    updated,
                                    track.id,
                                    startPosition = resumePosition,
                                )
                            }
                        } else {
                            playback.retryPlayback()
                        }
                    }
                }
            }
        } else null

    val cacheEpoch = LocalImageCacheEpoch.current
    val coverImage =
        remember(detail.work.coverId) { detail.work.coverId?.let { WhispImage.Asset(it) } }
    var ambientPaletteSeed by
        remember(detail.work.coverId, cacheEpoch) {
            mutableStateOf(
                cachedAmbientPalette(coverImage?.diskKey, cacheEpoch)
                    ?: AmbientPalette(RoseContainer, PlumContainer),
            )
        }

    WhispArtworkAccentOverride(
        ambientPrimary = ambientPaletteSeed.primary,
        enabled = settings.artworkDynamicAccent,
    ) {
        val ext = whispColors
        val ambientPrimaryState =
            animateColorAsState(
                ambientPaletteSeed.primary,
                tween(if (reduced) 0 else 480, easing = FastOutSlowInEasing),
                label = "player-ambient-primary",
            )
        val ambientSecondaryState =
            animateColorAsState(
                ambientPaletteSeed.secondary,
                tween(if (reduced) 0 else 560, easing = FastOutSlowInEasing),
                label = "player-ambient-secondary",
            )

        val video =
            when {
                state.trackId != null && state.tracksKnown -> state.hasVideo
                liveQueueTrack != null -> liveQueueTrack.isVideo
                else -> track.isVideo
            }
        val showVideo =
            video && !audioOnly && (shownTrack != null || opening != null || transitionPending)
        LaunchedEffect(showVideo) { if (!showVideo) fullscreen = false }
        BackHandler(fullscreen && showVideo) { fullscreen = false }
        BackHandler(sheets.subtitleTune) { sheets.subtitleTune = false }

        val isExternalWork = detail.work.id.startsWith("external|")
        var sawEmbeddedSubtitle by remember(track.id) { mutableStateOf(false) }
        LaunchedEffect(track.id, state.trackId, embeddedSubtitle) {
            if (state.trackId == track.id && embeddedSubtitle.isNotBlank()) {
                sawEmbeddedSubtitle = true
            }
        }
        val hasEmbeddedSubtitles =
            track.subtitleId == null &&
                activePrimarySubId == null &&
                state.trackId == track.id &&
                (state.hasEmbeddedTextTrack || embeddedSubtitle.isNotBlank() || sawEmbeddedSubtitle)
        val hasAnySubtitles =
            cues.isNotEmpty() || loading || subtitleError != null || hasEmbeddedSubtitles

        val portraitModes =
            remember(hasAnySubtitles, scripts.size) {
                buildList {
                    add(PlayerViewMode.COVER)
                    if (hasAnySubtitles) add(PlayerViewMode.SUBTITLES)
                    if (scripts.isNotEmpty()) add(PlayerViewMode.SCRIPT)
                }
            }
        val activePortraitMode =
            when {
                preferredPortraitMode == PlayerViewMode.SCRIPT && scripts.isNotEmpty() ->
                    PlayerViewMode.SCRIPT
                preferredPortraitMode == PlayerViewMode.COVER -> PlayerViewMode.COVER
                hasAnySubtitles -> PlayerViewMode.SUBTITLES
                else -> PlayerViewMode.COVER
            }

        // Continuous finger-following pull-down dismiss across ALL player modes.
        var dismissDragY by remember { mutableFloatStateOf(0f) }
        var dismissSettling by remember { mutableStateOf(false) }
        var dismissSettleJob by remember { mutableStateOf<Job?>(null) }
        val dismissAnimY = remember { Animatable(0f) }
        val dismissThresholdPx = with(density) { 88.dp.toPx() }
        LaunchedEffect(fullscreen, showVideo) {
            if (dismissDragY > 0f || dismissSettling) {
                dismissSettleJob?.cancel()
                dismissSettleJob = null
                dismissDragY = 0f
                dismissSettling = false
                dismissAnimY.snapTo(0f)
            }
        }
        val dismissDragModifier =
            Modifier.pointerInput(back, dismissThresholdPx, reduced, haptics) {
                val velocityTracker = VelocityTracker()
                var crossed = false
                var seededVelocity = false
                var dragActive = false
                fun settleDismiss() {
                    val start = dismissDragY
                    dismissSettleJob?.cancel()
                    var launched: Job? = null
                    launched = scope.launch {
                        dismissAnimY.snapTo(start)
                        dismissSettling = true
                        dismissDragY = 0f
                        dismissAnimY.animateTo(
                            0f,
                            if (reduced) snap()
                            else
                                spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMedium,
                                ),
                        )
                        if (dismissSettleJob === launched) {
                            dismissSettling = false
                            dismissSettleJob = null
                        }
                    }
                    dismissSettleJob = launched
                }
                try {
                    detectVerticalDragGestures(
                        onDragStart = {
                            dragActive = true
                            velocityTracker.resetTracking()
                            crossed = false
                            seededVelocity = false
                            dismissSettleJob?.cancel()
                            dismissSettleJob = null
                            if (dismissSettling) {
                                dismissDragY = dismissAnimY.value
                                dismissSettling = false
                            }
                        },
                        onDragEnd = {
                            dragActive = false
                            if (
                                dismissDragY >= dismissThresholdPx ||
                                    velocityTracker.calculateVelocity().y > 1100f
                            ) {
                                dismissDragY = 0f
                                back()
                            } else settleDismiss()
                        },
                        onDragCancel = {
                            dragActive = false
                            settleDismiss()
                        },
                        onVerticalDrag = { change, delta ->
                            val prev = dismissDragY
                            val next = (prev + delta).coerceAtLeast(0f)
                            if (next > 0f || prev > 0f) {
                                change.consume()
                                if (!seededVelocity) {
                                    seededVelocity = true
                                    velocityTracker.addPosition(
                                        change.previousUptimeMillis,
                                        Offset(0f, prev),
                                    )
                                }
                                velocityTracker.addPosition(change.uptimeMillis, Offset(0f, next))
                                dismissDragY = next
                                val nowCrossed = next >= dismissThresholdPx
                                if (nowCrossed && !crossed) {
                                    crossed = true
                                    haptics.tick()
                                } else if (!nowCrossed) crossed = false
                            }
                        },
                    )
                } finally {
                    if (dragActive) {
                        dragActive = false
                        if (dismissDragY > 0f) settleDismiss()
                    }
                }
            }

        Box(Modifier.fillMaxSize()) {
            if (fullscreen && showVideo) {
                FullscreenVideoHost(
                    playback = playback,
                    track = track,
                    state = state,
                    shownTrack = shownTrack,
                    markA = markA,
                    fallbackPosition = fallbackPosition,
                    cues = cues,
                    displayCues = displayCues,
                    trackBookmarks = trackBookmarks,
                    trackOffsetMs = trackOffsetMs,
                    embeddedSubtitle = embeddedSubtitle,
                    activePrimarySubId = activePrimarySubId,
                    subtitleSize = settings.subtitleSize,
                    skipSeconds = settings.skipSeconds,
                    hasQueue = queueTracks.isNotEmpty(),
                    onOpenQueue = { sheets.queue = true },
                    onOpenSubtitles = { sheets.subtitleTune = true },
                    onOpenTimer = { sheets.timer = true },
                    onBrightnessChange = { fullscreenBrightness = it },
                    exit = { fullscreen = false },
                )
            } else {
                val dismissRangePx = with(density) { 260.dp.toPx() }
                BoxWithConstraints(
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            val offsetY = if (dismissSettling) dismissAnimY.value else dismissDragY
                            val dragFraction = (offsetY / dismissRangePx).coerceIn(0f, 1f)
                            val dismissScale = 1f - dragFraction * 0.06f
                            translationY = offsetY
                            scaleX = dismissScale
                            scaleY = dismissScale
                            if (offsetY > 1f) {
                                val dismissCorner = (dragFraction * 28f).dp
                                shape =
                                    RoundedCornerShape(
                                        topStart = dismissCorner,
                                        topEnd = dismissCorner,
                                    )
                                clip = true
                            }
                        }
                        .background(bg)
                        .navigationBarsPadding()
                        .onKeyEvent { keyEvent ->
                            if (keyEvent.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (keyEvent.key) {
                                Key.Spacebar,
                                Key.MediaPlayPause -> {
                                    playback.togglePlay()
                                    true
                                }
                                Key.MediaRewind -> {
                                    if (shownTrack != null)
                                        playback.skip(-settings.skipSeconds * 1000L)
                                    shownTrack != null
                                }
                                Key.MediaFastForward -> {
                                    if (shownTrack != null)
                                        playback.skip(settings.skipSeconds * 1000L)
                                    shownTrack != null
                                }
                                Key.Escape -> {
                                    back()
                                    true
                                }
                                else -> false
                            }
                        },
                ) {
                    Box(
                        Modifier.matchParentSize().drawWithCache {
                            val pColor = ambientPrimaryState.value
                            val sColor = ambientSecondaryState.value
                            val pAlpha =
                                when {
                                    amoled -> 0.10f
                                    ext.isDark -> 0.34f
                                    else -> 0.16f
                                }
                            val sAlpha =
                                when {
                                    amoled -> 0.04f
                                    ext.isDark -> 0.18f
                                    else -> 0.08f
                                }
                            val wash =
                                Brush.verticalGradient(
                                    0.0f to pColor.copy(alpha = pAlpha),
                                    0.52f to sColor.copy(alpha = sAlpha),
                                    1.0f to Color.Transparent,
                                )
                            onDrawBehind { drawRect(brush = wash) }
                        },
                    )

                    val width = maxWidth
                    val height = maxHeight
                    val isLandscape = width > height
                    val currentDetail by rememberUpdatedState(detail)
                    val currentTrackOffsetMs by rememberUpdatedState(trackOffsetMs)
                    val currentShownTrack by rememberUpdatedState(shownTrack)
                    val currentState by rememberUpdatedState(state)
                    val currentCues by rememberUpdatedState(cues)
                    val currentHaptics by rememberUpdatedState(haptics)
                    val currentOnAmbientPalette by
                        rememberUpdatedState<(AmbientPalette) -> Unit> {
                            ambientPaletteSeed = it
                        }
                    val currentOpenDetail by rememberUpdatedState(openDetail)
                    val currentOnRefreshOnlineWork by rememberUpdatedState(onRefreshOnlineWork)
                    val isExternalWork = detail.work.id.startsWith("external|")
                    val canRefreshOnline =
                        detail.work.originKind == SourceKind.ASMRONE && detail.work.sourceId != null
                    val onOpenWorkDetail: (() -> Unit)? =
                        remember(detail.work.id, isExternalWork) {
                            if (isExternalWork) null else ({ currentOpenDetail(detail.work.id) })
                        }
                    val subtitleState =
                        PlayerSubtitleViewState(
                            cues = cues,
                            displayCues = displayCues,
                            trackOffsetMs = trackOffsetMs,
                            loading = loading,
                            error = subtitleError,
                            embeddedSubtitle = embeddedSubtitle,
                            hasEmbeddedSubtitles = hasEmbeddedSubtitles,
                            followSignal = followSignal,
                        )
                    val sheetActions =
                        remember(
                            detail.work.id,
                            track.id,
                            isExternalWork,
                            canRefreshOnline,
                            sheets,
                            playback,
                            graph,
                        ) {
                            PlayerSheetActions(
                                onToggleFavorite =
                                    if (isExternalWork) null
                                    else {
                                        {
                                            graph.scope.launch {
                                                withContext(NonCancellable) {
                                                    graph.library.toggleFavorite(detail.work.id)
                                                }
                                            }
                                        }
                                    },
                                onOpenWorkDetail = onOpenWorkDetail,
                                onAmbientPalette = { currentOnAmbientPalette(it) },
                                onToggleBedsideDim = {
                                    playback.clearSleepAutoStopped()
                                    updateSettings { it.copy(bedsideDimMode = !it.bedsideDimMode) }
                                },
                                onExtendTimerQuick = {
                                    currentHaptics.tick()
                                    playback.extendTimer(15)
                                },
                                onDirectSeekCue = { cue ->
                                    val rawTargetPos =
                                        (cue.startMs + currentTrackOffsetMs).coerceAtLeast(0L)
                                    currentHaptics.tick()
                                    followSignal++
                                    if (currentShownTrack != null) {
                                        playback.seek(
                                            (rawTargetPos - currentState.clipStartMs).coerceAtLeast(
                                                0L,
                                            ),
                                        )
                                    } else {
                                        playback.playWork(
                                            currentDetail,
                                            track.id,
                                            startPosition = rawTargetPos,
                                        )
                                    }
                                },
                                onLongPressSubtitle = { sheets.subtitleAction = it },
                                onSaveLoopAsBookmark =
                                    if (isExternalWork) null
                                    else {
                                        {
                                            sheets.bookmark =
                                                BookmarkDraft.forCurrentLoop(
                                                    detail.work.id,
                                                    track.id,
                                                    currentState,
                                                    currentCues,
                                                    currentTrackOffsetMs,
                                                )
                                        }
                                    },
                                onToggleInlineAb = { sheets.inlineAbBar = !sheets.inlineAbBar },
                                onCloseInlineAb = {
                                    sheets.inlineAbBar = false
                                    playback.dismissClearedLoop()
                                },
                                onOpenQueue = { sheets.queue = true },
                                onOpenFragments = { sheets.fragments = true },
                                onOpenTimer = { sheets.timer = true },
                                onOpenSubtitleTune = { sheets.subtitleTune = true },
                                onOpenSubtitleSearch = { sheets.subtitleSearch = true },
                                onOpenPreferences = { sheets.preferences = true },
                                onOpenMore = { sheets.more = true },
                                onFollowSubtitles = { followSignal++ },
                                onRefreshOnlineWork =
                                    if (canRefreshOnline) {
                                        { currentOnRefreshOnlineWork?.invoke() }
                                    } else null,
                            )
                        }
                    val toggleBedsideDim =
                        remember(scope, graph, playback) {
                            {
                                playback.clearSleepAutoStopped()
                                updateSettings { it.copy(bedsideDimMode = !it.bedsideDimMode) }
                            }
                        }
                    val controls: @Composable (Modifier, Boolean, Boolean, Boolean) -> Unit =
                        { mod, showTrackHeader, coverFocus, showScriptPane ->
                            PlayerControls(
                                detail = detail,
                                track = track,
                                coverImage = coverImage,
                                state = state,
                                shownTrack = shownTrack,
                                opening = opening,
                                subtitles = subtitleState,
                                trackBookmarks = trackBookmarks,
                                settings = settings,
                                markA = markA,
                                lastClearedLoop = lastClearedLoop,
                                inlineAbBar = sheets.inlineAbBar,
                                fallbackPosition = fallbackPosition,
                                hasQueue = queueTracks.isNotEmpty(),
                                coverFocusMode = coverFocus,
                                showTrackHeader = showTrackHeader,
                                showScript = showScriptPane && scripts.isNotEmpty(),
                                scripts = scripts,
                                preferredScriptId = preferredScriptId,
                                video = video,
                                refreshingSource = refreshingSource,
                                graph = graph,
                                playback = playback,
                                actions = sheetActions,
                                modifier = mod,
                                dismissDragModifier = dismissDragModifier,
                                hasAnySubtitles = hasAnySubtitles,
                                onSwitchToSubtitles = {
                                    preferredPortraitMode = PlayerViewMode.SUBTITLES
                                },
                            )
                        }

                    if (isLandscape) {
                        Row(Modifier.fillMaxSize().displayCutoutPadding()) {
                            if (showVideo) {
                                PlayerCover(
                                    detail = detail,
                                    coverImage = coverImage,
                                    track = track,
                                    state = state,
                                    shownTrack = shownTrack,
                                    video = video,
                                    showVideo = true,
                                    audioOnly = audioOnly,
                                    hasScripts = scripts.isNotEmpty(),
                                    showScript = showScriptLandscape,
                                    bedsideDimMode = settings.bedsideDimMode,
                                    playback = playback,
                                    dismissDragModifier = dismissDragModifier,
                                    onToggleScript = { showScriptLandscape = !showScriptLandscape },
                                    onToggleBedsideDim = toggleBedsideDim,
                                    onOpenWorkDetail = onOpenWorkDetail,
                                    onAmbientPalette = { ambientPaletteSeed = it },
                                    back = back,
                                    onFullscreen = { fullscreen = true },
                                    modifier = Modifier.fillMaxHeight().width(width * .55f),
                                )
                            } else {
                                LandscapeCoverPane(
                                    detail = detail,
                                    coverImage = coverImage,
                                    video = video,
                                    audioOnly = audioOnly,
                                    hasScripts = scripts.isNotEmpty(),
                                    showScript = showScriptLandscape,
                                    bedsideDimMode = settings.bedsideDimMode,
                                    playing = state.playing,
                                    hasNext = opening == null && state.hasNext,
                                    hasPrevious =
                                        opening == null &&
                                            (state.hasPrevious || shownTrack != null),
                                    playback = playback,
                                    dismissDragModifier = dismissDragModifier,
                                    onToggleScript = { showScriptLandscape = !showScriptLandscape },
                                    onToggleBedsideDim = toggleBedsideDim,
                                    onOpenWorkDetail = onOpenWorkDetail,
                                    onAmbientPalette = { ambientPaletteSeed = it },
                                    back = back,
                                    modifier = Modifier.fillMaxHeight().width(width * .40f),
                                )
                            }
                            controls(
                                Modifier.weight(1f).fillMaxHeight().statusBarsPadding(),
                                true,
                                false,
                                showScriptLandscape,
                            )
                        }
                    } else if (showVideo) {
                        Column(
                            Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            PlayerCover(
                                detail = detail,
                                coverImage = coverImage,
                                track = track,
                                state = state,
                                shownTrack = shownTrack,
                                video = video,
                                showVideo = true,
                                audioOnly = audioOnly,
                                hasScripts = scripts.isNotEmpty(),
                                showScript = activePortraitMode == PlayerViewMode.SCRIPT,
                                bedsideDimMode = settings.bedsideDimMode,
                                playback = playback,
                                dismissDragModifier = dismissDragModifier,
                                onToggleScript = {
                                    preferredPortraitMode =
                                        if (activePortraitMode == PlayerViewMode.SCRIPT)
                                            PlayerViewMode.SUBTITLES
                                        else PlayerViewMode.SCRIPT
                                },
                                onToggleBedsideDim = toggleBedsideDim,
                                onOpenWorkDetail = onOpenWorkDetail,
                                onAmbientPalette = { ambientPaletteSeed = it },
                                back = back,
                                onFullscreen = { fullscreen = true },
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(
                                            minOf(
                                                width / state.videoAspectRatio.coerceIn(.5f, 3f),
                                                height * .43f,
                                            ),
                                        ),
                            )
                            controls(
                                Modifier.weight(1f).widthIn(max = 600.dp).fillMaxWidth(),
                                true,
                                false,
                                activePortraitMode == PlayerViewMode.SCRIPT,
                            )
                        }
                    } else {
                        // Portrait audio player: unified glass mode switcher (Cover | Subtitles |
                        // Script)
                        Column(
                            Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            PlayerTopBar(
                                video = video,
                                audioOnly = audioOnly,
                                hasScripts = scripts.isNotEmpty(),
                                showScript = activePortraitMode == PlayerViewMode.SCRIPT,
                                bedsideDimMode = settings.bedsideDimMode,
                                onToggleAudioOnly = { playback.setAudioOnly(!audioOnly) },
                                onToggleScript = {
                                    preferredPortraitMode =
                                        if (activePortraitMode == PlayerViewMode.SCRIPT)
                                            PlayerViewMode.COVER
                                        else PlayerViewMode.SCRIPT
                                },
                                onToggleBedsideDim = toggleBedsideDim,
                                onOpenWorkDetail = onOpenWorkDetail,
                                back = back,
                                overlayBackdrop = false,
                                availableModes = portraitModes,
                                activeMode = activePortraitMode,
                                onSelectMode = { mode -> preferredPortraitMode = mode },
                                modifier = dismissDragModifier,
                            )
                            if (activePortraitMode != PlayerViewMode.COVER) {
                                CompactSubtitleCoverHeader(
                                    detail = detail,
                                    track = track,
                                    coverImage = coverImage,
                                    video = video,
                                    onExpandCover = {
                                        preferredPortraitMode = PlayerViewMode.COVER
                                    },
                                    onToggleFavorite = sheetActions.onToggleFavorite,
                                    onAmbientPalette = { ambientPaletteSeed = it },
                                    modifier =
                                        Modifier.widthIn(max = 600.dp).then(dismissDragModifier),
                                )
                            }
                            controls(
                                Modifier.weight(1f).widthIn(max = 600.dp).fillMaxWidth(),
                                false,
                                activePortraitMode == PlayerViewMode.COVER,
                                activePortraitMode == PlayerViewMode.SCRIPT,
                            )
                        }
                    }

                    if (playerWindow.bedsideDimOverlayVisible) {
                        Box(
                            Modifier.matchParentSize()
                                .background(Color(0xFF140B07).copy(alpha = 0.36f)),
                        )
                    }
                }
            }

            // Non-occluding live subtitle adjustment bar over bottom controls in both normal and
            // fullscreen video modes.
            AnimatedVisibility(
                visible = sheets.subtitleTune,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter =
                    fadeIn(tween(if (reduced) 0 else 150)) +
                        slideInVertically(tween(if (reduced) 0 else 180)) { it / 2 },
                exit =
                    fadeOut(tween(if (reduced) 0 else 120)) +
                        slideOutVertically(tween(if (reduced) 0 else 150)) { it / 2 },
            ) {
                val canSearchSubtitles =
                    displayCues.isNotEmpty() ||
                        subtitleCandidates.isNotEmpty() ||
                        hasAnySubtitles ||
                        detail.attachments.any { it.kind == "subtitle" }
                LiveSubtitleTuneOverlay(
                    settings = settings,
                    trackKey = track.id,
                    trackOffsetMs = trackOffsetMs,
                    onTrackOffsetChange =
                        if (isExternalWork) null
                        else {
                            { nextOffset ->
                                graph.scope.launch(
                                    start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED,
                                ) {
                                    withContext(NonCancellable) {
                                        graph.library.setTrackSubtitleOffset(track.id, nextOffset)
                                    }
                                }
                            }
                        },
                    onUpdateSettings = ::updateSettings,
                    hasCandidates = subtitleCandidates.isNotEmpty(),
                    canSearchSubtitles = canSearchSubtitles,
                    onOpenPicker = { sheets.subtitlePicker = true },
                    onOpenSearch = { sheets.subtitleSearch = true },
                    onClose = { sheets.subtitleTune = false },
                )
            }
        }

        PlayerSheetsHost(
            graph = graph,
            playback = playback,
            detail = detail,
            track = track,
            state = state,
            shownTrack = shownTrack,
            queueTracks = queueTracks,
            settings = settings,
            cues = cues,
            displayCues = displayCues,
            trackOffsetMs = trackOffsetMs,
            markA = markA,
            workBookmarks = workBookmarks,
            subtitleCandidates = subtitleCandidates,
            activePrimarySubId = activePrimarySubId,
            activeSecondarySubId = activeSecondarySubId,
            hasSubtitleOverride = hasSubtitleOverride,
            hasAnySubtitles = hasAnySubtitles,
            audioOutputLabel = audioOutput.label,
            sheets = sheets,
            onFollowSignal = { followSignal++ },
            onUpdateSettings = ::updateSettings,
            onOpenDetail = openDetail,
        )
    }
}

@Composable
private fun FullscreenVideoHost(
    playback: app.whisp.playback.PlaybackCoordinator,
    track: TrackEntity,
    state: PlaybackState,
    shownTrack: TrackEntity?,
    markA: Long,
    fallbackPosition: Long,
    cues: List<Cue>,
    displayCues: List<DisplayCue>,
    trackBookmarks: List<BookmarkEntity>,
    trackOffsetMs: Long,
    embeddedSubtitle: String,
    activePrimarySubId: String?,
    subtitleSize: Int,
    skipSeconds: Int,
    hasQueue: Boolean,
    onOpenQueue: () -> Unit,
    onOpenSubtitles: () -> Unit,
    onOpenTimer: () -> Unit,
    onBrightnessChange: (Float?) -> Unit,
    exit: () -> Unit,
) {
    val timeline = playback.positionMs.collectAsStateWithLifecycle()
    val clipStartMs = if (state.trackId == track.id) state.clipStartMs else 0L
    val captionPair by
        remember(
            cues,
            displayCues,
            track.id,
            state.trackId,
            clipStartMs,
            fallbackPosition,
            trackOffsetMs,
            embeddedSubtitle,
            activePrimarySubId,
        ) {
            derivedStateOf {
                val pos =
                    if (state.trackId == track.id) timeline.value + clipStartMs
                    else fallbackPosition
                val current = SubtitleTimeline.current(cues, pos - trackOffsetMs)
                val matched = displayCues.getOrNull(current)
                if (matched != null) matched.text to matched.secondaryText
                else
                    (if (
                        state.trackId == track.id &&
                            track.subtitleId == null &&
                            activePrimarySubId == null
                    ) {
                        embeddedSubtitle
                    } else "") to null
            }
        }
    val fullscreenPreviewCaption =
        rememberScrubCaptionProvider(cues, trackBookmarks, trackOffsetMs, clipStartMs)
    FullScreenVideo(
        playback = playback,
        trackId = track.id,
        title = track.title,
        state = state,
        active = shownTrack != null,
        caption = captionPair.first,
        secondaryCaption = captionPair.second,
        subtitleSize = subtitleSize,
        skipSeconds = skipSeconds,
        hasQueue = hasQueue,
        previewCaptionProvider = fullscreenPreviewCaption,
        onOpenQueue = onOpenQueue,
        onOpenSubtitles = onOpenSubtitles,
        onOpenTimer = onOpenTimer,
        onBrightnessChange = onBrightnessChange,
        manageKeepScreenOn = false,
        exit = exit,
        timeline = { onScrubPreview, onScrubbingChange ->
            PlayerTimeline(
                track = track,
                state = state,
                shownTrack = shownTrack,
                markA = markA,
                fallbackPosition = fallbackPosition,
                playback = playback,
                cues = cues,
                bookmarks = trackBookmarks,
                subtitleOffsetMs = trackOffsetMs,
                onScrubPreview = onScrubPreview,
                onScrubbingChange = onScrubbingChange,
            )
        },
    )
}
