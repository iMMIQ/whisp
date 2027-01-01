// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.graphics.Rect
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEvent
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import app.whisp.system.ExternalLaunchAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class RouteRef(var value: WhispRoute)

@Stable
private class RootEntryHostState {
    var bottomPadding by mutableStateOf(0.dp)
    var activeRoute by mutableStateOf<WhispRoute>(WhispRoute.Library)
    var sharedTransitionActive by mutableStateOf(false)
    var miniTransition by mutableStateOf(false)
    var useNavRail by mutableStateOf(false)
    var background by mutableStateOf(Color.Black)
    var currentWork by mutableStateOf<WorkDetails?>(null)
    var currentTrack by mutableStateOf<TrackEntity?>(null)
    var isPlaying by mutableStateOf(false)
}

private const val RouteTransitionMetadataKey = "whisp.routeTransition"

private enum class RouteTransitionKind {
    Standard,
    Player,
    Detail,
    Drill,
}

private val PlayerRouteMetadata = mapOf(RouteTransitionMetadataKey to RouteTransitionKind.Player)
private val DetailRouteMetadata = mapOf(RouteTransitionMetadataKey to RouteTransitionKind.Detail)
private val DrillRouteMetadata = mapOf(RouteTransitionMetadataKey to RouteTransitionKind.Drill)

private fun Scene<NavKey>.routeTransitionKind(): RouteTransitionKind =
    entries.lastOrNull()?.metadata?.get(RouteTransitionMetadataKey) as? RouteTransitionKind
        ?: RouteTransitionKind.Standard

@Composable
private fun WhispRouteFrame(
    destination: WhispRoute,
    host: RootEntryHostState,
    content: @Composable () -> Unit,
) {
    val liveBottom =
        if (
            destination == host.activeRoute &&
                destination !is WhispRoute.Player &&
                !host.sharedTransitionActive
        ) {
            host.bottomPadding
        } else null
    val lastBottomRef = remember {
        object {
            var value = liveBottom ?: 0.dp
        }
    }
    if (liveBottom != null) lastBottomRef.value = liveBottom
    val bottom = liveBottom ?: lastBottomRef.value
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val effectiveBottomChrome =
        when {
            destination is WhispRoute.Player -> 0.dp
            bottom > 0.dp -> bottom
            else -> navBarBottom
        }
    CompositionLocalProvider(
        LocalArtworkVisibility provides LocalNavAnimatedContentScope.current,
        LocalShareArtwork provides (!host.miniTransition || destination is WhispRoute.Player),
        LocalBottomChromePadding provides effectiveBottomChrome,
    ) {
        val cutoutModifier =
            if (destination !is WhispRoute.Player) {
                Modifier.windowInsetsPadding(
                    WindowInsets.displayCutout.only(
                        if (host.useNavRail) WindowInsetsSides.End
                        else WindowInsetsSides.Horizontal,
                    ),
                )
            } else Modifier
        Box(
            Modifier.fillMaxSize().background(host.background).then(cutoutModifier),
        ) {
            content()
        }
    }
}

@Composable
private fun WhispDetailFrame(
    graph: AppGraph,
    navigator: WhispNavigator,
    host: RootEntryHostState,
    destination: WhispRoute,
    target: WorkDetailTarget,
    openWork: ((String) -> Unit)? = null,
) {
    val openAsmrFacet: (String, AsmrFacet) -> Unit =
        remember(navigator) {
            { sourceId: String, facet: AsmrFacet ->
                navigator.push(WhispRoute.AsmrOne(sourceId, facet.kind, facet.name))
            }
        }
    WhispRouteFrame(destination, host) {
        WorkDetailScreen(
            graph = graph,
            target = target,
            back = { navigator.pop(destination) },
            player = { navigator.push(WhispRoute.Player, destination) },
            openAsmrFacet = openAsmrFacet,
            openWork = openWork,
        )
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun WhispRoot(
    graph: AppGraph,
    playerRequest: Int = 0,
    launchCounter: Int = 0,
    launchAction: ExternalLaunchAction? = null,
    inPipMode: Boolean = false,
    appLocked: Boolean = false,
    requestNotifications: () -> Unit = {},
    onVideoBoundsChanged: (Rect?) -> Unit = {},
    onLaunchActionConsumed: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    var systemReducedMotion by
        remember(context) { mutableStateOf(systemPrefersReducedMotion(context)) }
    androidx.lifecycle.compose.LifecycleResumeEffect(context) {
        systemReducedMotion = systemPrefersReducedMotion(context)
        onPauseOrDispose {}
    }
    val effectiveReduceMotion = settings.reduceMotion || systemReducedMotion
    WhispTheme(
        reduceMotion = effectiveReduceMotion,
        amoledBlack = settings.amoledBlack,
        themeMode = settings.themeMode,
        dynamicColor = settings.dynamicColor,
    ) {
        val bg = MaterialTheme.colorScheme.background
        val sources by graph.library.sourceList.collectAsStateWithLifecycle()
        val cacheEpoch by graph.images.cacheEpoch.collectAsStateWithLifecycle()
        SideEffect { syncAmbientPaletteEpoch(cacheEpoch) }
        val activeSession by rememberActivePlaybackSession(graph)
        val audioOnly by graph.playback.audioOnly.collectAsStateWithLifecycle()
        val hasVideo by
            remember(graph) { graph.playback.state.map { it.hasVideo }.distinctUntilChanged() }
                .collectAsStateWithLifecycle(initialValue = false)
        val isPlaying by
            remember(graph) { graph.playback.state.map { it.playing }.distinctUntilChanged() }
                .collectAsStateWithLifecycle(initialValue = false)
        val current = activeSession?.first
        val currentTrack = activeSession?.second
        val pipVideoActive = inPipMode && currentTrack != null && hasVideo && !audioOnly

        val navigator = rememberWhispNavigator()
        val route = navigator.route
        val isPlayerRoute = route is WhispRoute.Player
        val showBottomNav = route.isTopLevelTab
        val previousRouteRef = remember { RouteRef(route) }
        val miniTransition =
            remember(route) {
                val prev = previousRouteRef.value
                (route is WhispRoute.Player && prev.isTopLevelTab) ||
                    (prev is WhispRoute.Player && route.isTopLevelTab)
            }
        SideEffect { previousRouteRef.value = route }
        val snackbar = remember { SnackbarHostState() }
        val chromeScroll = remember { ChromeScrollState() }
        val miniExpandProgress = remember { mutableFloatStateOf(0f) }
        val scope = rememberCoroutineScope()

        LaunchedEffect(navigator.activeTabIndex, route) { chromeScroll.show() }
        LaunchedEffect(isPlayerRoute) { if (isPlayerRoute) miniExpandProgress.floatValue = 0f }

        WhispRootSideEffects(
            graph = graph,
            navigator = navigator,
            sources = sources,
            current = current,
            isPlayerRoute = isPlayerRoute,
            playerRequest = playerRequest,
            launchCounter = launchCounter,
            launchAction = launchAction,
            snackbar = snackbar,
            requestNotifications = requestNotifications,
            onLaunchActionConsumed = onLaunchActionConsumed,
        )

        val showMini = !isPlayerRoute && current != null && currentTrack != null
        val containerWidthDp =
            with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
        // Use Material 3 Medium (600dp) for NavRail and Expanded (840dp) for wide drawer rail.
        val useNavRail = containerWidthDp >= 600.dp && !isPlayerRoute
        val expandedNavRail = containerWidthDp >= 840.dp
        val showBottomNavBar = showBottomNav && !useNavRail && chromeScroll.bottomBarVisible
        val showAnyBottom = showMini || (showBottomNav && !useNavRail)

        SharedTransitionLayout(Modifier.fillMaxSize()) {
            val shared = this
            CompositionLocalProvider(
                LocalArtworkTransition provides shared,
                LocalTouchFeedback provides settings.touchFeedback,
                LocalImageCacheEpoch provides cacheEpoch,
                LocalSnackbarHost provides snackbar,
                LocalVideoBoundsReporter provides onVideoBoundsChanged,
                LocalPipMode provides pipVideoActive,
                LocalAppLocked provides appLocked,
                LocalChromeScrollState provides chromeScroll,
            ) {
                Box(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxSize().background(bg)) {
                        AnimatedVisibility(
                            visible = useNavRail,
                            enter =
                                if (effectiveReduceMotion) EnterTransition.None
                                else expandHorizontally(expandFrom = Alignment.Start) + fadeIn(),
                            exit =
                                if (effectiveReduceMotion) ExitTransition.None
                                else
                                    shrinkHorizontally(shrinkTowards = Alignment.Start) + fadeOut(),
                        ) {
                            WhispNavRail(
                                activeTabIndex = navigator.activeTabIndex,
                                expanded = expandedNavRail,
                                onSelect = navigator::selectTab,
                            )
                        }
                        Scaffold(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            containerColor = bg,
                            contentWindowInsets = WindowInsets(0, 0, 0, 0),
                            snackbarHost = {
                                SnackbarHost(
                                    hostState = snackbar,
                                    modifier =
                                        if (!showAnyBottom) Modifier.navigationBarsPadding()
                                        else Modifier,
                                ) { data ->
                                    Snackbar(
                                        snackbarData = data,
                                        containerColor = MaterialTheme.colorScheme.inverseSurface,
                                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                                        actionColor = MaterialTheme.colorScheme.inversePrimary,
                                        shape = RoundedCornerShape(16.dp),
                                    )
                                }
                            },
                            bottomBar = {
                                WhispFadeVisibility(
                                    visible = showAnyBottom,
                                    enterMs = 200,
                                    exitMs = 160,
                                    reducedMs = 100,
                                ) {
                                    CompositionLocalProvider(LocalArtworkVisibility provides this) {
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .background(
                                                    Brush.verticalGradient(
                                                        0.0f to Color.Transparent,
                                                        0.48f to bg.copy(alpha = 0.56f),
                                                        1.0f to bg.copy(alpha = 0.90f),
                                                    ),
                                                )
                                                .navigationBarsPadding()
                                                .padding(bottom = 2.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                        ) {
                                            if (current != null && currentTrack != null) {
                                                MiniPlayerSlot(
                                                    graph = graph,
                                                    detail = current,
                                                    track = currentTrack,
                                                    shareCover = miniTransition,
                                                    artworkDynamicAccent =
                                                        settings.artworkDynamicAccent,
                                                    onExpandProgress = {
                                                        miniExpandProgress.floatValue = it
                                                    },
                                                    onClick = { navigator.push(WhispRoute.Player) },
                                                )
                                            }
                                            AnimatedVisibility(
                                                visible = showBottomNavBar,
                                                enter =
                                                    if (effectiveReduceMotion) EnterTransition.None
                                                    else
                                                        fadeIn(tween(180)) +
                                                            expandVertically(
                                                                expandFrom = Alignment.Bottom,
                                                            ) +
                                                            slideInVertically(
                                                                spring(
                                                                    dampingRatio =
                                                                        Spring.DampingRatioNoBouncy,
                                                                    stiffness =
                                                                        Spring.StiffnessMedium,
                                                                ),
                                                            ) {
                                                                it / 2
                                                            },
                                                exit =
                                                    if (effectiveReduceMotion) ExitTransition.None
                                                    else
                                                        fadeOut(tween(130)) +
                                                            shrinkVertically(
                                                                shrinkTowards = Alignment.Bottom,
                                                            ) +
                                                            slideOutVertically(tween(140)) {
                                                                it / 2
                                                            },
                                            ) {
                                                Box(
                                                    Modifier.fillMaxWidth(),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    WhispBottomNav(
                                                        activeTabIndex = navigator.activeTabIndex,
                                                        onSelect = navigator::selectTab,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                        ) { padding ->
                            val entryHost = remember { RootEntryHostState() }
                            entryHost.bottomPadding = padding.calculateBottomPadding()
                            entryHost.activeRoute = route
                            entryHost.sharedTransitionActive = shared.isTransitionActive
                            entryHost.miniTransition = miniTransition
                            entryHost.useNavRail = useNavRail
                            entryHost.background = bg
                            entryHost.currentWork = current
                            entryHost.currentTrack = currentTrack
                            entryHost.isPlaying = isPlaying
                            val navEntryProvider =
                                remember(graph, navigator, scope, entryHost) {
                                    entryProvider<NavKey> {
                                        entry<WhispRoute.Library> { destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                LibraryPage(
                                                    graph = graph,
                                                    activeMiniWorkId =
                                                        entryHost.currentWork?.work?.id,
                                                    isPlaying = entryHost.isPlaying,
                                                    reselectTick = navigator.reselectTick(0),
                                                    open = {
                                                        navigator.push(
                                                            WhispRoute.Detail(it),
                                                            destination,
                                                        )
                                                    },
                                                    resumePlay = { workId ->
                                                        scope.launch {
                                                            val details =
                                                                withContext(Dispatchers.IO) {
                                                                    graph.library.workDetails(
                                                                        workId,
                                                                    )
                                                                }
                                                            if (details != null) {
                                                                graph.playback.playWork(details)
                                                                navigator.push(
                                                                    WhispRoute.Player,
                                                                    destination,
                                                                )
                                                            } else {
                                                                navigator.push(
                                                                    WhispRoute.Detail(workId),
                                                                    destination,
                                                                )
                                                            }
                                                        }
                                                    },
                                                    sources = { navigator.activeTabIndex = 1 },
                                                    openPlayer = {
                                                        navigator.push(
                                                            WhispRoute.Player,
                                                            destination,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                        entry<WhispRoute.Detail>(metadata = DetailRouteMetadata) {
                                            destination ->
                                            WhispDetailFrame(
                                                graph = graph,
                                                navigator = navigator,
                                                host = entryHost,
                                                destination = destination,
                                                target =
                                                    WorkDetailTarget.Library(destination.workId),
                                            ) {
                                                navigator.push(WhispRoute.Detail(it), destination)
                                            }
                                        }
                                        entry<WhispRoute.Player>(metadata = PlayerRouteMetadata) {
                                            destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                PlayerPage(
                                                    detail = entryHost.currentWork,
                                                    track = entryHost.currentTrack,
                                                    graph = graph,
                                                    back = { navigator.pop(destination) },
                                                    openDetail = navigator::openDetailFromPlayer,
                                                )
                                            }
                                        }
                                        entry<WhispRoute.Sources> { destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                SourcesPage(
                                                    graph = graph,
                                                    reselectTick = navigator.reselectTick(1),
                                                    online = {
                                                        navigator.push(
                                                            WhispRoute.AsmrOne(it),
                                                            destination,
                                                        )
                                                    },
                                                    dlsite = {
                                                        navigator.push(
                                                            WhispRoute.Dlsite(it),
                                                            destination,
                                                        )
                                                    },
                                                    storage = {
                                                        navigator.push(
                                                            WhispRoute.Storage,
                                                            destination,
                                                        )
                                                    },
                                                    openWork = {
                                                        navigator.push(
                                                            WhispRoute.Detail(it),
                                                            destination,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                        entry<WhispRoute.Settings> { destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                SettingsPage(
                                                    graph = graph,
                                                    openStorage = {
                                                        navigator.push(
                                                            WhispRoute.Storage,
                                                            destination,
                                                        )
                                                    },
                                                    reselectTick = navigator.reselectTick(2),
                                                )
                                            }
                                        }
                                        entry<WhispRoute.Dlsite>(metadata = DrillRouteMetadata) {
                                            destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                DlsiteLibraryPage(
                                                    graph = graph,
                                                    sourceId = destination.sourceId,
                                                    back = { navigator.pop(destination) },
                                                    openOwned = { workno ->
                                                        navigator.push(
                                                            WhispRoute.DlsiteWork(
                                                                destination.sourceId,
                                                                workno,
                                                            ),
                                                            destination,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                        entry<WhispRoute.DlsiteWork>(
                                            metadata = DetailRouteMetadata,
                                        ) { destination ->
                                            WhispDetailFrame(
                                                graph = graph,
                                                navigator = navigator,
                                                host = entryHost,
                                                destination = destination,
                                                target =
                                                    WorkDetailTarget.DlsiteOwned(
                                                        destination.sourceId,
                                                        destination.workno,
                                                    ),
                                                openWork = {
                                                    navigator.push(
                                                        WhispRoute.Detail(it),
                                                        destination,
                                                    )
                                                },
                                            )
                                        }
                                        entry<WhispRoute.AsmrOne>(metadata = DrillRouteMetadata) {
                                            destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                val initialFacet =
                                                    if (
                                                        destination.facetKind != null &&
                                                            destination.facetName != null
                                                    )
                                                        AsmrFacet(
                                                            destination.facetKind,
                                                            destination.facetName,
                                                        )
                                                    else null
                                                val scopeKey = initialFacet?.let {
                                                    "${destination.sourceId}|${it.kind}|${it.name}"
                                                }
                                                AsmrOnePage(
                                                    graph = graph,
                                                    sourceId = destination.sourceId,
                                                    initialFacet = initialFacet,
                                                    catalogScopeKey = scopeKey,
                                                    back = { navigator.pop(destination) },
                                                    open = { work ->
                                                        navigator.push(
                                                            WhispRoute.AsmrPreview(
                                                                destination.sourceId,
                                                                work.id,
                                                            ),
                                                            destination,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                        entry<WhispRoute.AsmrPreview>(
                                            metadata = DetailRouteMetadata,
                                        ) { destination ->
                                            WhispDetailFrame(
                                                graph = graph,
                                                navigator = navigator,
                                                host = entryHost,
                                                destination = destination,
                                                target =
                                                    WorkDetailTarget.AsmrPreview(
                                                        destination.sourceId,
                                                        destination.workId,
                                                    ),
                                                openWork = {
                                                    navigator.push(
                                                        WhispRoute.Detail(it),
                                                        destination,
                                                    )
                                                },
                                            )
                                        }
                                        entry<WhispRoute.Storage>(metadata = DrillRouteMetadata) {
                                            destination ->
                                            WhispRouteFrame(destination, entryHost) {
                                                StoragePage(
                                                    graph = graph,
                                                    backLabel =
                                                        if (navigator.activeTabIndex == 2)
                                                            stringResource(
                                                                R.string.action_back_settings,
                                                            )
                                                        else
                                                            stringResource(
                                                                R.string.action_back_sources,
                                                            ),
                                                    back = { navigator.pop(destination) },
                                                )
                                            }
                                        }
                                    }
                                }
                            // Keep one SaveableStateHolder decorator per top-level tab stack so
                            // switching tabs preserves each tab's rememberSaveable scroll/filter
                            // state.
                            val activeEntries =
                                navigator.tabStacks
                                    .map { tabStack ->
                                        val decorator =
                                            rememberSaveableStateHolderNavEntryDecorator<NavKey>()
                                        val decorators = remember(decorator) { listOf(decorator) }
                                        rememberDecoratedNavEntries(
                                            backStack = tabStack,
                                            entryDecorators = decorators,
                                            entryProvider = navEntryProvider,
                                        )
                                    }[navigator.activeTabIndex]
                            val reducedFade = fadeIn(tween(100)) togetherWith fadeOut(tween(100))
                            Box(Modifier.fillMaxSize()) {
                                NavDisplay(
                                    entries = activeEntries,
                                    onBack = navigator::popBack,
                                    modifier =
                                        Modifier.fillMaxSize().graphicsLayer {
                                            val progress = miniExpandProgress.floatValue
                                            if (!effectiveReduceMotion && progress > 0f) {
                                                val s = 1f - progress * 0.022f
                                                scaleX = s
                                                scaleY = s
                                            }
                                        },
                                    transitionSpec = {
                                        when {
                                            effectiveReduceMotion -> reducedFade
                                            targetState.routeTransitionKind() ==
                                                RouteTransitionKind.Player ->
                                                (fadeIn(tween(240)) +
                                                    scaleIn(
                                                        tween(240, easing = FastOutSlowInEasing),
                                                        initialScale = 0.96f,
                                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                                    ) +
                                                    slideInVertically(
                                                        spring(
                                                            dampingRatio =
                                                                Spring.DampingRatioNoBouncy,
                                                            stiffness = Spring.StiffnessMediumLow,
                                                        ),
                                                    ) {
                                                        it / 5
                                                    }) togetherWith
                                                    (fadeOut(tween(160)) +
                                                        scaleOut(
                                                            tween(180),
                                                            targetScale = 0.97f,
                                                        ))
                                            targetState.routeTransitionKind() ==
                                                RouteTransitionKind.Detail ->
                                                (fadeIn(tween(220)) +
                                                    scaleIn(
                                                        tween(220, easing = FastOutSlowInEasing),
                                                        initialScale = 0.95f,
                                                    )) togetherWith
                                                    (fadeOut(tween(150)) +
                                                        scaleOut(
                                                            tween(150),
                                                            targetScale = 1.02f,
                                                        ))
                                            targetState.routeTransitionKind() ==
                                                RouteTransitionKind.Drill ->
                                                (fadeIn(tween(210)) +
                                                    slideInHorizontally(
                                                        spring(
                                                            dampingRatio =
                                                                Spring.DampingRatioNoBouncy,
                                                            stiffness = Spring.StiffnessMedium,
                                                        ),
                                                    ) {
                                                        it / 8
                                                    }) togetherWith
                                                    (fadeOut(tween(140)) +
                                                        slideOutHorizontally(tween(180)) {
                                                            -it / 14
                                                        })
                                            else ->
                                                fadeIn(tween(190)) togetherWith fadeOut(tween(130))
                                        }
                                    },
                                    popTransitionSpec = {
                                        when {
                                            effectiveReduceMotion -> reducedFade
                                            initialState.routeTransitionKind() ==
                                                RouteTransitionKind.Player ->
                                                (fadeIn(tween(190, delayMillis = 30)) +
                                                    scaleIn(
                                                        tween(220),
                                                        initialScale = 0.97f,
                                                    )) togetherWith
                                                    (fadeOut(tween(150)) +
                                                        scaleOut(
                                                            tween(180),
                                                            targetScale = 0.95f,
                                                            transformOrigin =
                                                                TransformOrigin(0.5f, 1f),
                                                        ) +
                                                        slideOutVertically(
                                                            spring(
                                                                dampingRatio =
                                                                    Spring.DampingRatioNoBouncy,
                                                                stiffness = Spring.StiffnessMedium,
                                                            ),
                                                        ) {
                                                            it / 5
                                                        })
                                            initialState.routeTransitionKind() ==
                                                RouteTransitionKind.Detail ->
                                                (fadeIn(tween(190, delayMillis = 40)) +
                                                    scaleIn(
                                                        tween(200),
                                                        initialScale = 1.02f,
                                                    )) togetherWith
                                                    (fadeOut(tween(130)) +
                                                        scaleOut(
                                                            tween(150),
                                                            targetScale = 0.95f,
                                                        ))
                                            initialState.routeTransitionKind() ==
                                                RouteTransitionKind.Drill ->
                                                (fadeIn(tween(190, delayMillis = 30)) +
                                                    slideInHorizontally(tween(200)) {
                                                        -it / 14
                                                    }) togetherWith
                                                    (fadeOut(tween(140)) +
                                                        slideOutHorizontally(tween(180)) {
                                                            it / 8
                                                        })
                                            else ->
                                                fadeIn(tween(180, delayMillis = 40)) togetherWith
                                                    fadeOut(tween(100))
                                        }
                                    },
                                    predictivePopTransitionSpec = { edge ->
                                        when {
                                            effectiveReduceMotion -> reducedFade
                                            initialState.routeTransitionKind() ==
                                                RouteTransitionKind.Player ->
                                                (fadeIn(tween(240), initialAlpha = .72f) +
                                                    scaleIn(
                                                        tween(240),
                                                        initialScale = .98f,
                                                    )) togetherWith
                                                    (slideOutVertically(tween(240)) { it / 5 } +
                                                        scaleOut(
                                                            tween(240),
                                                            targetScale = .94f,
                                                            transformOrigin =
                                                                TransformOrigin(0.5f, 1f),
                                                        ) +
                                                        fadeOut(tween(180)))
                                            else -> {
                                                val direction =
                                                    if (edge == NavigationEvent.EDGE_RIGHT) -1
                                                    else 1
                                                (fadeIn(tween(260), initialAlpha = .72f) +
                                                    scaleIn(
                                                        tween(260),
                                                        initialScale = .99f,
                                                    )) togetherWith
                                                    (slideOutHorizontally(tween(260)) {
                                                        direction * it / 6
                                                    } +
                                                        scaleOut(
                                                            tween(260),
                                                            targetScale = .94f,
                                                            transformOrigin =
                                                                TransformOrigin(
                                                                    if (direction > 0) 0f else 1f,
                                                                    .5f,
                                                                ),
                                                        ) +
                                                        fadeOut(tween(180)))
                                            }
                                        }
                                    },
                                )
                                // Continuous veil responding to upward MiniPlayer drag-to-expand
                                // in draw phase only so WhispRoot never recomposes during drags.
                                if (!isPlayerRoute) {
                                    MiniExpandDimVeil(miniExpandProgress)
                                }
                            }
                        }
                    }
                    if (pipVideoActive) {
                        PipVideoOverlay(graph = graph, trackId = currentTrack.id)
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniExpandDimVeil(progressState: FloatState) {
    Box(
        Modifier.fillMaxSize().drawBehind {
            val progress = progressState.floatValue
            if (progress > 0.005f) {
                drawRect(Color.Black.copy(alpha = progress * 0.36f))
            }
        },
    )
}

@Composable
private fun MiniPlayerSlot(
    graph: AppGraph,
    detail: WorkDetails,
    track: TrackEntity,
    shareCover: Boolean,
    artworkDynamicAccent: Boolean,
    onExpandProgress: (Float) -> Unit,
    onClick: () -> Unit,
) {
    val state by graph.playback.state.collectAsStateWithLifecycle()
    val workProgress by
        remember(detail.work.id) { graph.library.observeProgress(detail.work.id) }
            .collectAsStateWithLifecycle(initialValue = null)
    val fallbackPosition =
        remember(workProgress, track.id) {
            workProgress?.takeIf { it.trackId == track.id }?.positionMs ?: 0L
        }
    MiniPlayer(
        detail = detail,
        track = track,
        state = state,
        fallbackPosition = fallbackPosition,
        playback = graph.playback,
        onToggle = graph.playback::togglePlay,
        shareCover = shareCover,
        artworkDynamicAccent = artworkDynamicAccent,
        onExpandProgress = onExpandProgress,
        onClick = onClick,
    )
}

@Composable
private fun PipVideoOverlay(graph: AppGraph, trackId: String) {
    val state by graph.playback.state.collectAsStateWithLifecycle()
    VideoOutput(
        playback = graph.playback,
        trackId = trackId,
        active = state.trackId == trackId,
        playing = state.playing,
        manageKeepScreenOn = false,
        modifier = Modifier.fillMaxSize(),
        pipOverlay = true,
    )
}
