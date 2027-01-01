// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.Manifest
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.whisp.system.AppLockAuthenticator
import app.whisp.system.ExternalIntentParser
import app.whisp.system.ExternalLaunchAction
import app.whisp.system.WhispShortcuts
import app.whisp.system.WhispWidgetProvider
import app.whisp.ui.WhispIcons
import app.whisp.ui.WhispRoot
import app.whisp.ui.WhispTheme
import app.whisp.ui.WindowExperiencePolicy
import app.whisp.ui.whispColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        const val OPEN_PLAYER = ExternalIntentParser.ACTION_OPEN_PLAYER
        private const val RELOCK_BACKGROUND_TIMEOUT_MS =
            WindowExperiencePolicy.RELOCK_BACKGROUND_TIMEOUT_MS
    }

    private var launchCounter by mutableIntStateOf(0)
    private var pendingLaunchAction by mutableStateOf<ExternalLaunchAction?>(null)
    private var inPipMode by mutableStateOf(false)
    private var hideRecents = true
    private var hideArtwork = false
    private var appLockEnabled = false
    private var appLockKnown = false
    private var appLocked by mutableStateOf(false)
    private var lockStateResolved by mutableStateOf(false)
    private var appLockError by mutableStateOf<String?>(null)
    private var activityResumed = false
    private var backgroundedAtElapsedMs = 0L
    private var pendingAutoUnlockPrompt = false
    private var authInFlight = false
    private var legacyAuthInFlight = false
    private var authSignal: CancellationSignal? = null
    private var videoBounds: Rect? = null

    private fun resolveActivityWindow(
        graph: AppGraph? = null,
    ): WindowExperiencePolicy.ActivityDecision {
        val playback = graph?.playbackOrNull()
        val st = playback?.state?.value
        return WindowExperiencePolicy.resolveActivity(
            WindowExperiencePolicy.ActivityInput(
                sdkInt = Build.VERSION.SDK_INT,
                activityResumed = activityResumed,
                appLockEnabled = appLockEnabled,
                appLocked = appLocked,
                hideRecents = hideRecents,
                hideArtwork = hideArtwork,
                hasVideo = st?.hasVideo == true,
                videoPlaying = st?.playing == true,
                audioOnly = playback?.audioOnly?.value == true,
                videoOutputActive = playback?.isVideoOutputActive() == true,
            ),
        )
    }

    private fun updateBackgroundProtection() {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val shouldSecure = resolveActivityWindow().flagSecure
        if (shouldSecure) window.addFlags(flag) else window.clearFlags(flag)
    }

    private var notificationRequested = false

    private val notifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private var authGeneration = 0

    private fun onUnlockSucceeded() {
        val graph = (application as WhispApp).graph
        authInFlight = false
        legacyAuthInFlight = false
        pendingAutoUnlockPrompt = false
        appLocked = false
        appLockError = null
        backgroundedAtElapsedMs = 0L
        graph.appBackgroundedAtElapsedMs = 0L
        graph.pendingAppRelock = false
        updateBackgroundProtection()
        syncAutoPip(graph)
    }

    private fun engageAppLock(graph: AppGraph, dismissPip: Boolean = false) {
        appLocked = true
        pendingAutoUnlockPrompt = true
        graph.secrets.clearCache()
        graph.sources.clearSensitiveCaches()
        if (dismissPip && isInPictureInPictureMode) {
            moveTaskToBack(true)
        }
    }

    private fun evaluateRelockIfNeeded(graph: AppGraph, clearBackgroundStamp: Boolean) {
        if (!lockStateResolved || !appLockKnown) return
        val effectiveBackgroundedAt =
            graph.appBackgroundedAtElapsedMs.takeIf { it > 0L } ?: backgroundedAtElapsedMs
        val deviceSecure = AppLockAuthenticator.isDeviceSecure(this)
        val forcedRelock = graph.pendingAppRelock && appLockEnabled && deviceSecure
        if (
            forcedRelock ||
                WindowExperiencePolicy.shouldRelockOnResume(
                    appLockEnabled = appLockEnabled,
                    appLocked = appLocked,
                    backgroundedAtElapsedMs = effectiveBackgroundedAt,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    deviceSecure = deviceSecure,
                    timeoutMs = RELOCK_BACKGROUND_TIMEOUT_MS,
                )
        ) {
            engageAppLock(graph, dismissPip = true)
        }
        if (!appLocked) {
            if (graph.pendingAppRelock) graph.pendingAppRelock = false
            if (clearBackgroundStamp) {
                backgroundedAtElapsedMs = 0L
                graph.appBackgroundedAtElapsedMs = 0L
            }
        }
    }

    private val legacyCredentialLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            authInFlight = false
            legacyAuthInFlight = false
            if (result.resultCode == Activity.RESULT_OK) onUnlockSucceeded()
            else appLockError = "身份验证未完成，请重试"
        }

    private fun triggerAppUnlock() {
        if (!appLocked) return
        val gen = ++authGeneration
        authSignal?.cancel()
        pendingAutoUnlockPrompt = false
        authInFlight = true
        legacyAuthInFlight = false
        appLockError = null
        authSignal =
            AppLockAuthenticator.authenticate(
                context = this,
                onSuccess = {
                    if (authGeneration == gen) onUnlockSucceeded()
                },
                onError = {
                    if (authGeneration == gen) {
                        authInFlight = false
                        legacyAuthInFlight = false
                        appLockError = it
                    }
                },
                onCancel = {
                    if (authGeneration == gen) {
                        authInFlight = false
                        legacyAuthInFlight = false
                    }
                },
                onLegacyCredentialIntent = { intent ->
                    legacyAuthInFlight = true
                    legacyCredentialLauncher.launch(intent)
                },
            )
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < 33 || notificationRequested) return
        notificationRequested = true
        val granted =
            androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun enqueueLaunchIntent(intent: Intent?) {
        val action = ExternalIntentParser.parse(intent) ?: return
        when (action) {
            ExternalLaunchAction.OpenPlayer,
            ExternalLaunchAction.ResumePlayback ->
                WhispShortcuts.reportUsed(this, WhispShortcuts.ID_RESUME)
            ExternalLaunchAction.OpenStorage ->
                WhispShortcuts.reportUsed(this, WhispShortcuts.ID_STORAGE)
            is ExternalLaunchAction.StartSleepTimer ->
                WhispShortcuts.reportUsed(this, WhispShortcuts.ID_SLEEP_30)
            else -> Unit
        }
        pendingLaunchAction = action
        launchCounter++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inPipMode = isInPictureInPictureMode
        val sameProcess =
            savedInstanceState != null &&
                savedInstanceState.getString("process-session") == WhispApp.processSessionId
        val priorLockResolved =
            sameProcess && savedInstanceState.getBoolean("lock-state-resolved", false)
        launchCounter = savedInstanceState?.getInt("launch-counter") ?: 0
        pendingLaunchAction =
            ExternalIntentParser.restoreFromBundle(savedInstanceState, "pending-launch")
        notificationRequested = savedInstanceState?.getBoolean("notification-requested") ?: false
        val graph = (application as WhispApp).graph
        val loadedSettings =
            if (graph.settings.hasLoadedSettings) graph.settings.settings.value else null
        backgroundedAtElapsedMs =
            if (priorLockResolved) savedInstanceState.getLong("backgrounded-at-elapsed", 0L) else 0L
        appLocked = if (priorLockResolved) savedInstanceState.getBoolean("app-locked") else false
        pendingAutoUnlockPrompt =
            if (priorLockResolved) savedInstanceState.getBoolean("pending-auto-unlock", false)
            else false
        val savedLockKnown =
            priorLockResolved && savedInstanceState.getBoolean("app-lock-known", false)
        appLockKnown = savedLockKnown || loadedSettings != null
        if (savedLockKnown) {
            appLockEnabled = savedInstanceState.getBoolean("app-lock-enabled", false)
        } else if (loadedSettings != null) {
            appLockEnabled = loadedSettings.appLockEnabled
        }
        if (loadedSettings != null) {
            hideRecents = loadedSettings.hideRecents
            hideArtwork = loadedSettings.hideArtwork
        }
        lockStateResolved = priorLockResolved && appLockKnown
        if (lockStateResolved) {
            evaluateRelockIfNeeded(graph, clearBackgroundStamp = false)
        }
        if (savedInstanceState == null) enqueueLaunchIntent(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= 33) {
            // Keep cold-start previews private until persisted preferences are available; once
            // settings are already loaded in memory, honor the resolved policy immediately so a
            // synchronous settingsUpdates emission is never overwritten back to false.
            setRecentsScreenshotEnabled(
                if (loadedSettings != null) resolveActivityWindow(graph).recentsScreenshotEnabled
                else false,
            )
        }
        updateBackgroundProtection()
        var initialLockChecked = lockStateResolved
        var firstSettingsEmission = true
        lifecycleScope.launch {
            graph.settings.settingsUpdates
                .map { Triple(it.hideRecents, it.hideArtwork, it.appLockEnabled) }
                .distinctUntilChanged()
                .collect { (recents, artwork, lockEnabled) ->
                    val isColdEmission = firstSettingsEmission
                    firstSettingsEmission = false
                    hideRecents = recents
                    hideArtwork = artwork
                    appLockEnabled = lockEnabled
                    appLockKnown = true
                    if (!initialLockChecked) {
                        initialLockChecked = true
                        val deviceSecure = AppLockAuthenticator.isDeviceSecure(this@MainActivity)
                        if (priorLockResolved) {
                            val effectiveBackgroundedAt =
                                graph.appBackgroundedAtElapsedMs.takeIf { it > 0L }
                                    ?: backgroundedAtElapsedMs
                            val forcedRelock = graph.pendingAppRelock && lockEnabled && deviceSecure
                            if (graph.pendingAppRelock) graph.pendingAppRelock = false
                            if (
                                forcedRelock ||
                                    WindowExperiencePolicy.shouldRelockOnResume(
                                        appLockEnabled = lockEnabled,
                                        appLocked = appLocked,
                                        backgroundedAtElapsedMs = effectiveBackgroundedAt,
                                        nowElapsedMs = SystemClock.elapsedRealtime(),
                                        deviceSecure = deviceSecure,
                                        timeoutMs = RELOCK_BACKGROUND_TIMEOUT_MS,
                                    )
                            ) {
                                engageAppLock(graph, dismissPip = true)
                            }
                            if (activityResumed) {
                                backgroundedAtElapsedMs = 0L
                                graph.appBackgroundedAtElapsedMs = 0L
                            }
                        } else if (lockEnabled && deviceSecure) {
                            engageAppLock(graph)
                        }
                        lockStateResolved = true
                        if (
                            appLocked && pendingAutoUnlockPrompt && activityResumed && !authInFlight
                        ) {
                            triggerAppUnlock()
                        }
                    } else if (!lockEnabled && appLocked) {
                        appLocked = false
                        pendingAutoUnlockPrompt = false
                        appLockError = null
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        setRecentsScreenshotEnabled(
                            resolveActivityWindow(graph).recentsScreenshotEnabled,
                        )
                    }
                    updateBackgroundProtection()
                    syncAutoPip(graph)
                    if (isColdEmission) {
                        // Defer launcher shortcuts & widget refresh off cold-start first frames.
                        graph.scope.launch {
                            delay(600L)
                            WhispShortcuts.refresh(applicationContext, graph)
                            WhispWidgetProvider.requestUpdate(applicationContext)
                        }
                    } else {
                        WhispShortcuts.refresh(this@MainActivity, graph)
                        WhispWidgetProvider.requestUpdate(this@MainActivity)
                    }
                }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            lifecycleScope.launch {
                // Keep PlaybackCoordinator lazily instantiated until playback actually starts.
                graph.playbackInitialized.first { it }
                val playback = graph.playback
                combine(
                        playback.state.map {
                            Triple(it.hasVideo, it.playing, it.videoAspectRatio)
                        },
                        playback.audioOnly,
                        playback.videoOutputActive,
                    ) { (hasVideo, playing, aspectRatio), audioOnly, videoOutputActive ->
                        Triple(
                            hasVideo && playing && !audioOnly && videoOutputActive,
                            aspectRatio,
                            videoOutputActive,
                        )
                    }
                    .distinctUntilChanged()
                    .collect { syncAutoPip(graph) }
            }
        }
        setContent {
            val saveableStateHolder = rememberSaveableStateHolder()
            var hasUnlockedOnce by
                remember(priorLockResolved) {
                    mutableStateOf(priorLockResolved && lockStateResolved && !appLocked)
                }
            if (lockStateResolved && !appLocked) hasUnlockedOnce = true
            val themePrefs by
                remember(graph) {
                        graph.settings.settings
                            .map { Triple(it.amoledBlack, it.themeMode, it.dynamicColor) }
                            .distinctUntilChanged()
                    }
                    .collectAsStateWithLifecycle(
                        initialValue = Triple(false, app.whisp.data.ThemeMode.DARK, false),
                    )
            val (amoled, themeMode, dynamicColor) = themePrefs
            Box(Modifier.fillMaxSize()) {
                if (!lockStateResolved) {
                    WhispTheme(
                        amoledBlack = amoled,
                        themeMode = themeMode,
                        dynamicColor = dynamicColor,
                    ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                    }
                }
                if (hasUnlockedOnce && !appLocked) {
                    saveableStateHolder.SaveableStateProvider("whisp-root") {
                        WhispRoot(
                            graph = graph,
                            launchCounter = launchCounter,
                            launchAction = pendingLaunchAction,
                            inPipMode = inPipMode,
                            appLocked = false,
                            requestNotifications = ::requestNotificationsIfNeeded,
                            onVideoBoundsChanged = { rect ->
                                if (videoBounds != rect) {
                                    videoBounds = rect
                                    syncAutoPip(graph)
                                }
                            },
                            onLaunchActionConsumed = { consumed ->
                                if (launchCounter == consumed) pendingLaunchAction = null
                            },
                        )
                    }
                }
                if (appLocked) {
                    WhispTheme(
                        amoledBlack = amoled,
                        themeMode = themeMode,
                        dynamicColor = dynamicColor,
                    ) {
                        AppLockScreen(
                            error = appLockError,
                            onUnlock = ::triggerAppUnlock,
                            onBack = { moveTaskToBack(true) },
                        )
                    }
                }
            }
        }
    }

    private fun syncAutoPip(graph: AppGraph) {
        if (Build.VERSION.SDK_INT < 31) return
        val st = graph.playbackOrNull()?.state?.value
        val decision = resolveActivityWindow(graph)
        try {
            setPictureInPictureParams(
                buildPipParams(
                    st?.videoAspectRatio ?: (16f / 9f),
                    decision.autoPipEligible,
                    decision.pipTitle,
                ),
            )
        } catch (_: Exception) {}
    }

    private fun buildPipParams(
        aspectRatio: Float,
        autoEnter: Boolean,
        title: String,
    ): PictureInPictureParams {
        val ratio = aspectRatio.coerceIn(0.45f, 2.35f)
        val numerator = (ratio * 1000f).toInt().coerceAtLeast(100)
        val rect =
            videoBounds?.takeIf { !it.isEmpty }
                ?: Rect().also { window.decorView.getGlobalVisibleRect(it) }
        val builder =
            PictureInPictureParams.Builder().setAspectRatio(Rational(numerator, 1000)).apply {
                if (!rect.isEmpty) setSourceRectHint(rect)
                if (Build.VERSION.SDK_INT >= 31) {
                    setAutoEnterEnabled(autoEnter)
                    setSeamlessResizeEnabled(true)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    setTitle(title)
                }
            }
        return builder.build()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= 31) return
        val graph = (application as WhispApp).graph
        val st = graph.playbackOrNull()?.state?.value ?: return
        val decision = resolveActivityWindow(graph)
        if (decision.autoPipEligible) {
            try {
                enterPictureInPictureMode(
                    buildPipParams(st.videoAspectRatio, autoEnter = false, decision.pipTitle),
                )
            } catch (_: Exception) {}
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode = isInPictureInPictureMode
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        enqueueLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val graph = (application as WhispApp).graph
        graph.markUiStarted()
        evaluateRelockIfNeeded(graph, clearBackgroundStamp = false)
        updateBackgroundProtection()
        syncAutoPip(graph)
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        val graph = (application as WhispApp).graph
        evaluateRelockIfNeeded(graph, clearBackgroundStamp = true)
        updateBackgroundProtection()
        syncAutoPip(graph)
        if (appLocked && pendingAutoUnlockPrompt && !authInFlight) triggerAppUnlock()
    }

    override fun onPause() {
        activityResumed = false
        updateBackgroundProtection()
        super.onPause()
    }

    override fun onStop() {
        val graph = (application as WhispApp).graph
        graph.markUiStopped(isChangingConfigurations)
        if (!isChangingConfigurations) {
            if (!graph.hasActiveUi() && appLockEnabled && !appLocked) {
                backgroundedAtElapsedMs =
                    graph.appBackgroundedAtElapsedMs.takeIf { it > 0L }
                        ?: SystemClock.elapsedRealtime()
            } else {
                backgroundedAtElapsedMs = 0L
            }
            // On API 28 KeyguardManager and API 29 BiometricPrompt.setDeviceCredentialAllowed(true)
            // launch a system ConfirmDeviceCredentialActivity that stops this Activity; do not
            // cancel the in-flight auth prompt during that transition.
            val keepAuthAcrossStop =
                legacyAuthInFlight || (Build.VERSION.SDK_INT == 29 && authInFlight)
            if (!keepAuthAcrossStop) {
                if (appLocked) pendingAutoUnlockPrompt = true
                authInFlight = false
                authSignal?.cancel()
                authSignal = null
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        authInFlight = false
        legacyAuthInFlight = false
        authSignal?.cancel()
        authSignal = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("process-session", WhispApp.processSessionId)
        outState.putInt("launch-counter", launchCounter)
        ExternalIntentParser.saveToBundle(pendingLaunchAction, outState, "pending-launch")
        outState.putBoolean("notification-requested", notificationRequested)
        val graph = (application as WhispApp).graph
        val savedBackgroundedAt =
            if (!graph.hasActiveUi()) {
                graph.appBackgroundedAtElapsedMs.takeIf { it > 0L } ?: backgroundedAtElapsedMs
            } else {
                0L
            }
        outState.putLong("backgrounded-at-elapsed", savedBackgroundedAt)
        outState.putBoolean("app-locked", appLocked)
        outState.putBoolean("lock-state-resolved", lockStateResolved)
        outState.putBoolean("app-lock-enabled", appLockEnabled)
        outState.putBoolean("app-lock-known", appLockKnown)
        outState.putBoolean("pending-auto-unlock", pendingAutoUnlockPrompt)
        super.onSaveInstanceState(outState)
    }
}

@Composable
internal fun AppLockScreen(
    error: String?,
    onUnlock: () -> Unit,
    onBack: () -> Unit = {},
) {
    BackHandler(enabled = true, onBack = onBack)
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // Intercepts background touches so underlying WhispRoot cannot be interacted with while
        // locked, without sitting in the parent pointer chain of the unlock button.
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
        )
        Column(
            modifier = Modifier.align(Alignment.Center).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val colors = whispColors
            Icon(
                WhispIcons.Outlined.Fingerprint,
                contentDescription = "应用已锁定",
                tint = colors.accent,
                modifier = Modifier.size(56.dp),
            )
            Text(
                "Whisp 已锁定",
                style = MaterialTheme.typography.headlineSmall,
                color = colors.textPrimary,
            )
            Text(
                error ?: "验证生物识别或设备锁屏密码以访问作品库",
                style = MaterialTheme.typography.bodyMedium,
                color =
                    if (error != null) MaterialTheme.colorScheme.error else colors.textSecondary,
            )
            FilledTonalButton(
                onClick = onUnlock,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp),
            ) {
                Text("验证解锁")
            }
        }
    }
}
