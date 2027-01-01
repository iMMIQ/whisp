// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import app.whisp.AppGraph
import app.whisp.data.*
import app.whisp.system.ExternalLaunchAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Per-tab navigation back-stack controller and system-back fallback coordinator. */
@Stable
internal class WhispNavigator(
    val tabStacks: List<NavBackStack<NavKey>>,
    private val activeTabState: MutableIntState,
    private val tabReselectStates: List<MutableIntState>,
    private val backFallback: OnBackPressedCallback,
) {
    fun reselectTick(index: Int): Int = tabReselectStates[index].intValue

    var activeTabIndex: Int
        get() = activeTabState.intValue
        set(value) {
            activeTabState.intValue = value
        }

    val stack: NavBackStack<NavKey>
        get() = tabStacks[activeTabIndex]

    val route: WhispRoute
        get() = (stack.lastOrNull() as? WhispRoute) ?: WhispRoute.Library

    fun push(next: WhispRoute, from: WhispRoute? = null) {
        if (from != null && stack.lastOrNull() != from) return
        if (stack.lastOrNull() == next) return
        backFallback.isEnabled = true
        val existingIndex = stack.indexOf(next)
        if (existingIndex >= 0) {
            if (existingIndex == 0) {
                while (stack.size > 1) stack.removeAt(stack.lastIndex)
            } else {
                stack.removeAt(existingIndex)
                stack.add(next)
            }
        } else {
            stack.add(next)
        }
    }

    fun pushToTab(tabIndex: Int, next: WhispRoute) {
        activeTabIndex = tabIndex
        val targetStack = tabStacks[tabIndex]
        if (targetStack.lastOrNull() == next) return
        backFallback.isEnabled = true
        val existingIndex = targetStack.indexOf(next)
        if (existingIndex >= 0) {
            if (existingIndex == 0) {
                while (targetStack.size > 1) targetStack.removeAt(targetStack.lastIndex)
            } else {
                targetStack.removeAt(existingIndex)
                targetStack.add(next)
            }
        } else {
            targetStack.add(next)
        }
    }

    fun pop(expected: WhispRoute) {
        if (stack.size > 1 && stack.lastOrNull() == expected) stack.removeAt(stack.lastIndex)
    }

    fun popBack() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        else if (activeTabIndex != 0) activeTabIndex = 0
    }

    fun openDetailFromPlayer(workId: String) {
        if (workId.startsWith("external|")) return
        if (stack.lastOrNull() is WhispRoute.Player && stack.size > 1) {
            stack.removeAt(stack.lastIndex)
        }
        push(WhispRoute.Detail(workId))
    }

    fun selectTab(index: Int) {
        if (index == activeTabIndex) {
            if (stack.size > 1) {
                while (stack.size > 1) stack.removeAt(stack.lastIndex)
            } else {
                tabReselectStates[index].intValue = tabReselectStates[index].intValue + 1
            }
        } else {
            activeTabIndex = index
        }
    }
}

@Composable
internal fun rememberWhispNavigator(): WhispNavigator {
    // Independent saved back stacks per top-level tab preserve navigation & scroll state.
    val tabStacks =
        listOf(
            rememberNavBackStack(WhispRoute.Library),
            rememberNavBackStack(WhispRoute.Sources),
            rememberNavBackStack(WhispRoute.Settings),
        )
    val activeTabState = rememberSaveable { mutableIntStateOf(0) }
    val tabReselect0 = rememberSaveable { mutableIntStateOf(0) }
    val tabReselect1 = rememberSaveable { mutableIntStateOf(0) }
    val tabReselect2 = rememberSaveable { mutableIntStateOf(0) }
    val tabReselects =
        remember(tabReselect0, tabReselect1, tabReselect2) {
            listOf(tabReselect0, tabReselect1, tabReselect2)
        }
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val lifecycleOwner = LocalLifecycleOwner.current
    // Register before NavDisplay so its gesture handler takes precedence. Enable this
    // fallback synchronously with push: the system can send Back before recomposition.
    val backFallback =
        remember(dispatcher, tabStacks) {
            object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    val active = tabStacks[activeTabState.intValue]
                    if (active.size > 1) active.removeAt(active.lastIndex)
                    else if (activeTabState.intValue != 0) activeTabState.intValue = 0
                }
            }
        }
    DisposableEffect(dispatcher, lifecycleOwner, backFallback) {
        dispatcher.addCallback(lifecycleOwner, backFallback)
        onDispose { backFallback.remove() }
    }
    val nav =
        remember(tabStacks, backFallback) {
            WhispNavigator(tabStacks, activeTabState, tabReselects, backFallback)
        }
    SideEffect { backFallback.isEnabled = nav.stack.size > 1 || nav.activeTabIndex != 0 }
    return nav
}

/**
 * Observes only the single active/resumable work; ignores periodic positionMs ticks when already
 * playing a track so Room observeDetails() is never torn down every 15 seconds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberActivePlaybackSession(
    graph: AppGraph,
): State<Pair<WorkDetails, TrackEntity>?> =
    remember(graph) {
            val latestIdentity =
                graph.library
                    .observeLatestProgress()
                    .map { it?.let { p -> p.workId to p.trackId } }
                    .distinctUntilChanged()
            combine(
                    graph.playback.openingTrackId,
                    graph.playback.state.map { it.trackId }.distinctUntilChanged(),
                    graph.playback.queueTracks,
                    latestIdentity,
                ) { openId, playingId, queued, latest ->
                    val displayedId = openId ?: playingId
                    val resolvedTrack = displayedId?.let { id ->
                        queued.firstOrNull { it.id == id }
                    }
                    val fallback = if (displayedId == null) latest else null
                    Triple(displayedId, resolvedTrack, fallback)
                }
                .distinctUntilChanged()
                .flatMapLatest { (displayedId, queuedTrack, fallback) ->
                    flow {
                        val resolvedTrack =
                            queuedTrack
                                ?: if (displayedId != null) {
                                    withContext(Dispatchers.IO) { graph.library.track(displayedId) }
                                } else null
                        if (displayedId?.startsWith("external|") == true) {
                            val track =
                                resolvedTrack
                                    ?: TrackEntity(
                                        id = displayedId,
                                        workId = "",
                                        title = "外部媒体",
                                        fileName = displayedId.substringAfterLast('/'),
                                        relativePath = displayedId.substringAfter("external|"),
                                        uri = displayedId.removePrefix("external|"),
                                        order = 1,
                                    )
                            val ephemeralWork =
                                WorkEntity(
                                    id = displayedId,
                                    rj = null,
                                    title = track.title.ifBlank { "外部媒体" },
                                    originalTitle = track.title.ifBlank { "外部媒体" },
                                    artist = "外部文件",
                                    origin = SourceKind.LOCAL.raw,
                                )
                            emit(WorkDetails(ephemeralWork, listOf(track), emptyList()) to track)
                        } else {
                            val workId =
                                resolvedTrack?.workId?.takeIf(String::isNotBlank) ?: fallback?.first
                            if (workId == null) {
                                emit(null)
                            } else {
                                emitAll(
                                    graph.library.observeDetails(workId).map { detail ->
                                        if (detail == null) null
                                        else {
                                            val track =
                                                detail.tracks.firstOrNull {
                                                    it.id == resolvedTrack?.id
                                                }
                                                    ?: resolvedTrack
                                                    ?: detail.tracks.firstOrNull {
                                                        it.id == fallback?.second
                                                    }
                                                    ?: detail.tracks.firstOrNull()
                                            if (track != null) detail to track else null
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
        }
        .collectAsStateWithLifecycle(initialValue = null)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun WhispRootSideEffects(
    graph: AppGraph,
    navigator: WhispNavigator,
    sources: List<SourceEntity>,
    current: WorkDetails?,
    isPlayerRoute: Boolean,
    playerRequest: Int,
    launchCounter: Int,
    launchAction: ExternalLaunchAction?,
    snackbar: SnackbarHostState,
    requestNotifications: () -> Unit,
    onLaunchActionConsumed: (Int) -> Unit = {},
) {
    val playWhenReady by
        remember(graph) { graph.playback.state.map { it.playWhenReady }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = false)
    val openingId by graph.playback.openingTrackId.collectAsStateWithLifecycle()
    val speakerGuardPrompt by graph.playback.speakerGuardPrompt.collectAsStateWithLifecycle()
    val hasActiveDownloads by
        remember(graph) {
                graph.media.downloads
                    .map { map ->
                        map.values.any {
                            it.state == Download.STATE_DOWNLOADING ||
                                it.state == Download.STATE_QUEUED
                        }
                    }
                    .distinctUntilChanged()
            }
            .collectAsStateWithLifecycle(initialValue = false)

    // Defer notification permission request until playback or downloads actually begin.
    LaunchedEffect(playWhenReady, openingId, hasActiveDownloads) {
        if (playWhenReady || openingId != null || hasActiveDownloads) {
            requestNotifications()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(graph, lifecycleOwner, isPlayerRoute) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            graph.playback.refreshPlayer()
            if (isPlayerRoute) graph.playback.observeTimeline() else awaitCancellation()
        }
    }

    var handledPlayerRequest by rememberSaveable { mutableIntStateOf(0) }
    var handledLaunchCounter by rememberSaveable { mutableIntStateOf(0) }
    val actionScope = rememberCoroutineScope()
    var activeLaunchJob by remember { mutableStateOf<Job?>(null) }
    suspend fun ensureAsmrSourceId(): String? {
        val existing =
            withContext(Dispatchers.IO) {
                graph.library.dao.sources().firstOrNull { it.kindType == SourceKind.ASMRONE }?.id
            }
        return existing
            ?: try {
                graph.library.ensureDefaultAsmrOne()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
    }

    LaunchedEffect(playerRequest, current?.work?.id) {
        if (playerRequest > handledPlayerRequest && current != null) {
            handledPlayerRequest = playerRequest
            navigator.push(WhispRoute.Player)
        }
    }
    LaunchedEffect(launchCounter, launchAction, current?.work?.id) {
        val action = launchAction ?: return@LaunchedEffect
        if (launchCounter <= handledLaunchCounter) return@LaunchedEffect
        fun markConsumed() {
            handledLaunchCounter = launchCounter
            onLaunchActionConsumed(launchCounter)
        }
        when (action) {
            ExternalLaunchAction.OpenPlayer -> {
                if (current != null) {
                    markConsumed()
                    navigator.push(WhispRoute.Player)
                } else {
                    val hasAnyResume =
                        graph.playback.state.value.trackId != null ||
                            withContext(Dispatchers.IO) {
                                graph.library.dao.latestProgress() != null
                            }
                    if (!hasAnyResume) {
                        markConsumed()
                        graph.messages.tryEmit("暂无可继续收听的作品")
                    }
                }
            }
            ExternalLaunchAction.ResumePlayback -> {
                if (current != null) {
                    markConsumed()
                    if (!graph.playback.state.value.playWhenReady) {
                        graph.playback.togglePlay()
                    }
                    navigator.push(WhispRoute.Player)
                } else {
                    val hasAnyResume =
                        graph.playback.state.value.trackId != null ||
                            withContext(Dispatchers.IO) {
                                graph.library.dao.latestProgress() != null
                            }
                    if (!hasAnyResume) {
                        markConsumed()
                        graph.messages.tryEmit("暂无可继续收听的作品")
                    }
                }
            }
            ExternalLaunchAction.OpenStorage -> {
                markConsumed()
                navigator.pushToTab(2, WhispRoute.Storage)
            }
            is ExternalLaunchAction.StartSleepTimer -> {
                markConsumed()
                graph.playback.startSleepTimerFromSystem(action.minutes)
                graph.messages.tryEmit("已开启 ${action.minutes} 分钟助眠定时")
            }
            is ExternalLaunchAction.OpenWorkCode -> {
                markConsumed()
                activeLaunchJob?.cancel()
                activeLaunchJob = actionScope.launch {
                    val existing =
                        withContext(Dispatchers.IO) { graph.library.dao.workByRj(action.code) }
                    if (existing != null) {
                        navigator.pushToTab(0, WhispRoute.Detail(existing.id))
                    } else if (action.asmrId != null) {
                        val sourceId = ensureAsmrSourceId()
                        if (sourceId != null) {
                            navigator.pushToTab(
                                1,
                                WhispRoute.AsmrPreview(sourceId, action.asmrId),
                            )
                        } else {
                            graph.messages.tryEmit("未找到 ${action.code}")
                        }
                    } else {
                        graph.messages.tryEmit("作品库中未找到 ${action.code}")
                    }
                }
            }
            is ExternalLaunchAction.SearchQuery -> {
                markConsumed()
                activeLaunchJob?.cancel()
                activeLaunchJob = actionScope.launch {
                    val matches =
                        withContext(Dispatchers.IO) { graph.library.searchWorkIds(action.query) }
                    if (matches.size == 1) {
                        navigator.pushToTab(0, WhispRoute.Detail(matches.first()))
                    } else {
                        val sourceId = ensureAsmrSourceId()
                        if (sourceId != null) {
                            graph.asmrCatalog.submit(
                                AsmrQuery(sourceId = sourceId, text = action.query),
                            )
                            navigator.pushToTab(1, WhispRoute.AsmrOne(sourceId))
                        } else {
                            graph.messages.tryEmit("已收到关键词：${action.query}")
                        }
                    }
                }
            }
            is ExternalLaunchAction.PlayExternalMedia -> {
                markConsumed()
                graph.playback.playExternalUri(action.uri, action.mimeType)
                navigator.push(WhispRoute.Player)
            }
        }
    }

    LaunchedEffect(graph) { graph.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(graph) {
        graph.playback.error.filterNotNull().collect { msg ->
            graph.playback.error.compareAndSet(msg, null)
            snackbar.showSnackbar(msg)
        }
    }
    speakerGuardPrompt?.let { promptMessage ->
        WhispConfirmDialog(
            title = "外放提醒",
            message = promptMessage,
            confirmLabel = "继续外放",
            destructive = false,
            onConfirm = graph.playback::confirmSpeakerPlayback,
            onDismiss = graph.playback::dismissSpeakerGuard,
        )
    }
}
