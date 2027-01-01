// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import app.whisp.playback.PlaybackCoordinator
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Stable
internal class PlayerSheetState(
    queueState: MutableState<Boolean>,
    fragmentsState: MutableState<Boolean>,
    timerState: MutableState<Boolean>,
    preferencesState: MutableState<Boolean>,
    subtitleTuneState: MutableState<Boolean>,
    subtitlePickerState: MutableState<Boolean>,
    subtitleSearchState: MutableState<Boolean>,
    inlineAbBarState: MutableState<Boolean>,
    moreState: MutableState<Boolean>,
    preciseState: MutableState<Boolean>,
    bookmarkState: MutableState<BookmarkDraft?>,
    playlistRequestState: MutableState<PlaylistAddRequest?>,
    subtitleActionState: MutableState<Cue?>,
) {
    var queue by queueState
    var fragments by fragmentsState
    var timer by timerState
    var preferences by preferencesState
    var subtitleTune by subtitleTuneState
    var subtitlePicker by subtitlePickerState
    var subtitleSearch by subtitleSearchState
    var inlineAbBar by inlineAbBarState
    var more by moreState
    var precise by preciseState
    var bookmark by bookmarkState
    var playlistRequest by playlistRequestState
    var subtitleAction by subtitleActionState

    fun closeAll() {
        queue = false
        fragments = false
        timer = false
        preferences = false
        subtitleTune = false
        subtitlePicker = false
        subtitleSearch = false
        more = false
        precise = false
        bookmark = null
        playlistRequest = null
        subtitleAction = null
    }
}

@Composable
internal fun rememberPlayerSheetState(trackId: String?): PlayerSheetState {
    val queue = rememberSaveable { mutableStateOf(false) }
    val fragments = rememberSaveable { mutableStateOf(false) }
    val timer = rememberSaveable { mutableStateOf(false) }
    val preferences = rememberSaveable { mutableStateOf(false) }
    val subtitleTune = rememberSaveable { mutableStateOf(false) }
    val subtitlePicker = rememberSaveable { mutableStateOf(false) }
    val subtitleSearch = rememberSaveable { mutableStateOf(false) }
    val inlineAbBar = rememberSaveable { mutableStateOf(false) }
    val more = rememberSaveable { mutableStateOf(false) }
    val precise = rememberSaveable { mutableStateOf(false) }
    val bookmark = remember { mutableStateOf<BookmarkDraft?>(null) }
    val playlistRequest = remember { mutableStateOf<PlaylistAddRequest?>(null) }
    val subtitleAction = remember(trackId) { mutableStateOf<Cue?>(null) }
    return remember(trackId) {
        PlayerSheetState(
            queue,
            fragments,
            timer,
            preferences,
            subtitleTune,
            subtitlePicker,
            subtitleSearch,
            inlineAbBar,
            more,
            precise,
            bookmark,
            playlistRequest,
            subtitleAction,
        )
    }
}

@Composable
internal fun PlayerSheetsHost(
    graph: AppGraph,
    playback: PlaybackCoordinator,
    detail: WorkDetails,
    track: TrackEntity,
    state: PlaybackState,
    shownTrack: TrackEntity?,
    queueTracks: List<TrackEntity>,
    settings: Settings,
    cues: List<Cue>,
    displayCues: List<DisplayCue>,
    trackOffsetMs: Long,
    markA: Long,
    workBookmarks: List<BookmarkEntity>,
    subtitleCandidates: List<AttachmentEntity>,
    activePrimarySubId: String?,
    activeSecondarySubId: String?,
    hasSubtitleOverride: Boolean,
    hasAnySubtitles: Boolean,
    audioOutputLabel: String,
    sheets: PlayerSheetState,
    onFollowSignal: () -> Unit,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val context = LocalContext.current
    val snackbarHost = LocalSnackbarHost.current
    val haptics = rememberWhispHaptics()
    val scope = rememberCoroutineScope()
    val importSubtitleLauncher = rememberSubtitleImporter(graph, detail.work.id, track.id)
    val queueEntryKeys by playback.queueEntryKeys.collectAsStateWithLifecycle()
    val effectiveSpeed = if (shownTrack != null) state.speed else settings.playbackSpeed
    val isExternalWork = detail.work.id.startsWith("external|")
    val inPip = LocalPipMode.current
    LaunchedEffect(inPip) { if (inPip) sheets.closeAll() }

    if (sheets.queue) {
        PlayerQueueSheet(
            queueTracks = queueTracks,
            activeTrackId = state.trackId,
            queueEntryKeys = queueEntryKeys,
            activeQueueIndex = state.activeQueueIndex,
            playing = state.playing,
            shuffleEnabled = state.shuffleEnabled,
            onToggleShuffle = playback::toggleShuffle,
            onMoveTrack = playback::moveQueuedTrack,
            onRemoveTrack = playback::removeQueuedTrack,
            onSelect = playback::selectQueuedTrack,
            onMoveIndex = playback::moveQueuedItemAt,
            onRemoveIndex = playback::removeQueuedItemAt,
            onSelectIndex = playback::selectQueuedItemAt,
            onDismiss = { sheets.queue = false },
            detail = detail,
            onSwitchSectionTrack = { targetTrackId ->
                scope.launch {
                    val rawPos =
                        graph.library.loadSavedTrackPosition(targetTrackId).coerceAtLeast(0L)
                    val durationMs =
                        detail.tracks.firstOrNull { it.id == targetTrackId }?.durationMs ?: 0L
                    val startPos =
                        if (durationMs > 0L && rawPos >= durationMs - 500L) 0L else rawPos
                    playback.playWork(detail, targetTrackId, startPosition = startPos)
                }
            },
        )
    }
    if (sheets.fragments) {
        PlayerFragmentsSheet(
            detail = detail,
            track = track,
            state = state,
            markA = markA,
            shownTrack = shownTrack,
            cues = cues,
            trackOffsetMs = trackOffsetMs,
            bookmarks = workBookmarks,
            playback = playback,
            onDeleteBookmark = { item ->
                scope.launch {
                    graph.library.deleteBookmark(item.id)
                    val res =
                        snackbarHost?.showSnackbar(
                            message = "已删除片段",
                            actionLabel = "撤销",
                            duration = SnackbarDuration.Short,
                        )
                    if (res == SnackbarResult.ActionPerformed) graph.library.saveBookmark(item)
                }
            },
            onAddBookmarkToPlaylist = { item ->
                sheets.playlistRequest =
                    PlaylistAddRequest(
                        workId = item.workId,
                        trackIds = listOf(item.trackId),
                        startMs = item.positionMs,
                        endMs = item.endMs,
                        label = item.title,
                    )
            },
            haptics = haptics,
            onCreateBookmark = { sheets.bookmark = it },
            onOpenInlineAb = { sheets.inlineAbBar = true },
            onDismiss = { sheets.fragments = false },
        )
    }
    sheets.playlistRequest?.let { req ->
        AddToPlaylistSheet(
            graph = graph,
            request = req,
            onDismiss = { sheets.playlistRequest = null },
        )
    }
    if (sheets.timer) {
        SleepTimerDialog(
            timerEnd = state.timerEnd,
            stopAfterTrack = state.timerStopAfterTrack,
            sleepFadeSeconds = settings.sleepFadeSeconds,
            shakeExtendTimer = settings.shakeExtendTimer,
            bedsideDimMode = settings.bedsideDimMode,
            timerStartAnchor = state.timerStartAnchor,
            haptics = haptics,
            onSelectMinutes = playback::setTimer,
            onExtendMinutes = playback::extendTimer,
            onStopAfterTrack = playback::setStopAfterTrack,
            onSelectFadeSeconds = { sec -> onUpdateSettings { it.copy(sleepFadeSeconds = sec) } },
            onToggleShakeExtend = { enabled ->
                onUpdateSettings { it.copy(shakeExtendTimer = enabled) }
            },
            onToggleBedsideDim = { enabled ->
                playback.clearSleepAutoStopped()
                onUpdateSettings { it.copy(bedsideDimMode = enabled) }
            },
            onJumpToStartAnchor = playback::jumpToTimerStartAnchor,
            onDismiss = { sheets.timer = false },
        )
    }
    sheets.bookmark?.let { draft ->
        SaveBookmarkDialog(
            draft = draft,
            haptics = haptics,
            onSave = { title ->
                if (draft.workId.startsWith("external|")) {
                    graph.messages.tryEmit("外部文件不支持保存片段")
                    return@SaveBookmarkDialog
                }
                graph.scope.launch {
                    try {
                        withContext(NonCancellable) {
                            graph.library.saveBookmark(
                                BookmarkEntity(
                                    id = UUID.randomUUID().toString(),
                                    workId = draft.workId,
                                    trackId = draft.trackId,
                                    positionMs = draft.position,
                                    title = title.ifBlank { clock(draft.position) },
                                    endMs = draft.end,
                                ),
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        graph.messages.tryEmit("保存片段失败，作品可能已移除")
                    }
                }
            },
            onDismiss = { sheets.bookmark = null },
        )
    }
    sheets.subtitleAction?.let { cue ->
        val cueStart = (cue.startMs + trackOffsetMs).coerceAtLeast(0L)
        val cueEnd =
            cue.endMs
                .takeIf { it < Long.MAX_VALUE }
                ?.let { (it + trackOffsetMs).coerceAtLeast(0L) }
                ?.takeIf { it - cueStart >= 500L }
        val clipStart = state.clipStartMs.coerceAtLeast(0L)
        val relCueStart = (cueStart - clipStart).coerceAtLeast(0L)
        val clipDuration = state.durationMs.takeIf { it > 0L }
        val relCueEnd =
            cueEnd
                ?.let { rawEnd ->
                    val shifted = rawEnd - clipStart
                    if (clipDuration != null) shifted.coerceAtMost(clipDuration) else shifted
                }
                ?.takeIf { it - relCueStart >= 500L }
        SubtitleActionSheet(
            cue = cue,
            displayStartMs = cueStart,
            subtitleSize = settings.subtitleSize,
            canSeek = shownTrack != null,
            onPlayFromHere = {
                onFollowSignal()
                if (shownTrack != null) {
                    playback.seekAndPlay(relCueStart)
                } else {
                    playback.playWork(detail, track.id, startPosition = cueStart)
                }
            },
            onSaveCue = {
                if (isExternalWork) {
                    graph.messages.tryEmit("外部文件不支持保存片段")
                } else {
                    sheets.bookmark =
                        BookmarkDraft.fromCue(detail.work.id, track.id, cue, trackOffsetMs)
                }
            },
            onMarkLoopStart = {
                playback.setLoopDraftStart(relCueStart)
                sheets.inlineAbBar = true
                haptics.tick()
            },
            onLoopCue =
                relCueEnd?.let { end ->
                    {
                        playback.setLoop(relCueStart, end)
                        playback.seek(relCueStart)
                        sheets.inlineAbBar = true
                        haptics.confirm()
                    }
                },
            onCopyCue = {
                copyTextWithPrivacy(
                    context = context,
                    label = "subtitle",
                    text = cue.text,
                    sensitive =
                        settings.hideArtwork || settings.hideRecents || settings.appLockEnabled,
                )
                haptics.tick()
                graph.messages.tryEmit("已复制台词")
            },
            onDismiss = { sheets.subtitleAction = null },
        )
    }
    if (sheets.subtitlePicker) {
        SubtitlePickerSheet(
            candidates = subtitleCandidates,
            activePrimaryId = activePrimarySubId,
            activeSecondaryId = activeSecondarySubId,
            hasOverride = hasSubtitleOverride,
            onSelect = { primaryId, secondaryId ->
                scope.launch {
                    graph.library.setTrackSubtitleSelection(
                        track.id,
                        TrackSubtitleSelection(primaryId, secondaryId),
                    )
                }
            },
            onResetAuto = {
                scope.launch { graph.library.setTrackSubtitleSelection(track.id, null) }
            },
            onImportExternal = if (isExternalWork) null else importSubtitleLauncher,
            onDismiss = { sheets.subtitlePicker = false },
        )
    }
    val hasSearchableSubtitles =
        displayCues.isNotEmpty() ||
            subtitleCandidates.isNotEmpty() ||
            detail.attachments.any { it.kind == "subtitle" }
    val canSearchSubtitles = hasSearchableSubtitles
    LaunchedEffect(sheets.subtitleSearch, canSearchSubtitles) {
        if (sheets.subtitleSearch && !canSearchSubtitles) sheets.subtitleSearch = false
    }
    if (sheets.subtitleSearch && canSearchSubtitles) {
        SubtitleSearchSheet(
            cues = displayCues,
            offsetMs = trackOffsetMs,
            workId = detail.work.id,
            onJump = { cue ->
                val targetPos = (cue.startMs + trackOffsetMs).coerceAtLeast(0L)
                onFollowSignal()
                if (shownTrack != null) {
                    playback.seek((targetPos - state.clipStartMs).coerceAtLeast(0L))
                } else {
                    playback.playWork(detail, track.id, startPosition = targetPos)
                }
            },
            onSearchWork = { q -> playback.subtitles.searchWorkSubtitles(detail, q) },
            onJumpTrack = { targetTrack, cue ->
                scope.launch {
                    val offset = graph.library.loadSubtitleOffset(targetTrack.id)
                    onFollowSignal()
                    playback.playWork(
                        detail,
                        targetTrack.id,
                        startPosition = (cue.startMs + offset).coerceAtLeast(0L),
                    )
                }
            },
            onDismiss = { sheets.subtitleSearch = false },
        )
    }
    if (sheets.more) {
        PlayerMoreSheet(
            context = context,
            currentSpeed = effectiveSpeed,
            audioOutputLabel = audioOutputLabel,
            bedsideDimMode = settings.bedsideDimMode,
            nightDynamics = settings.nightDynamics,
            hasSubtitles = hasAnySubtitles,
            hasWorkSubtitles = hasSearchableSubtitles,
            onSpeedChange = playback::setPlaybackSpeed,
            onToggleBedsideDim = {
                playback.clearSleepAutoStopped()
                onUpdateSettings { it.copy(bedsideDimMode = !it.bedsideDimMode) }
            },
            onToggleNightDynamics = {
                onUpdateSettings { it.copy(nightDynamics = !it.nightDynamics) }
            },
            onOpenDetail = if (isExternalWork) null else ({ onOpenDetail(detail.work.id) }),
            onSubtitleTune = { sheets.subtitleTune = true },
            onSubtitlePicker = { sheets.subtitlePicker = true },
            onSubtitleSearch = { sheets.subtitleSearch = true },
            onPreciseSeek = { sheets.precise = true },
            onPreferences = { sheets.preferences = true },
            onRestart = {
                if (isExternalWork) playback.seekAndPlay(0L)
                else playback.playWork(detail, restart = true)
            },
            onDismiss = { sheets.more = false },
        )
    }
    if (sheets.precise) {
        PreciseSeekDialog(
            trackId = track.id,
            duration =
                if (shownTrack != null) state.durationMs.takeIf { it > 0 } ?: track.durationMs
                else track.durationMs,
            canSeek = shownTrack != null,
            initialPosition = { if (shownTrack != null) playback.currentPosition() else 0L },
            onSeek = playback::seek,
            onDismiss = { sheets.precise = false },
        )
    }
    if (sheets.preferences) {
        PlaybackPreferencesDialog(
            settings = settings,
            currentSpeed = effectiveSpeed,
            trackKey = track.id,
            trackOffsetMs = trackOffsetMs,
            workVolumeDb = detail.work.volumeOffsetDb,
            onWorkVolumeDbChange =
                if (isExternalWork) null
                else {
                    { nextDb ->
                        scope.launch {
                            graph.library.updateWorkVolumeOffset(detail.work.id, nextDb)
                        }
                    }
                },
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
            onSpeedChange = playback::setPlaybackSpeed,
            onUpdateSettings = onUpdateSettings,
            onDismiss = { sheets.preferences = false },
        )
    }
}
