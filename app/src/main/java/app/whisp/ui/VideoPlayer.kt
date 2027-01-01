// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.provider.Settings
import android.view.Window
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.modifiers.resizeWithContentScale
import app.whisp.playback.PlaybackCoordinator
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun VideoOutput(
    playback: PlaybackCoordinator,
    trackId: String,
    active: Boolean,
    playing: Boolean,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    manageKeepScreenOn: Boolean = true,
    pipOverlay: Boolean = false,
) {
    val player by playback.playerFlow.collectAsStateWithLifecycle()
    val videoAspectRatio by
        remember(playback) { playback.state.map { it.videoAspectRatio }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = 16f / 9f)
    val view = LocalView.current
    val reportBounds = LocalVideoBoundsReporter.current
    val suppressedByPip = LocalPipMode.current && !pipOverlay
    val currentSuppressedByPip by rememberUpdatedState(suppressedByPip)
    val currentPipOverlay by rememberUpdatedState(pipOverlay)
    val effectiveActive = active && !suppressedByPip && !LocalAppLocked.current
    var started by remember { mutableStateOf(false) }
    var lastBounds by remember { mutableStateOf<android.graphics.Rect?>(null) }
    val owner = remember { Any() }
    val attached = if (effectiveActive) player else null
    LifecycleStartEffect(playback, attached) {
        started = true
        playback.videoVisibility(owner, attached != null)
        onStopOrDispose {
            started = false
            playback.videoVisibility(owner, false)
            if (!currentPipOverlay && !currentSuppressedByPip) reportBounds(null)
        }
    }
    LaunchedEffect(
        started,
        effectiveActive,
        pipOverlay,
        suppressedByPip,
        lastBounds,
        reportBounds,
    ) {
        if (started && effectiveActive && !pipOverlay) {
            lastBounds?.let(reportBounds)
        } else if (!pipOverlay && !suppressedByPip) {
            reportBounds(null)
        }
    }
    if (manageKeepScreenOn) {
        DisposableEffect(view, started, effectiveActive, playing) {
            val previous = view.keepScreenOn
            view.keepScreenOn = started && effectiveActive && playing
            onDispose { view.keepScreenOn = previous }
        }
    }
    Box(
        modifier
            .background(Color.Black)
            .onGloballyPositioned { coords ->
                val b = coords.boundsInWindow()
                if (b.width > 1f && b.height > 1f) {
                    val rect =
                        android.graphics.Rect(
                            b.left.roundToInt(),
                            b.top.roundToInt(),
                            b.right.roundToInt(),
                            b.bottom.roundToInt(),
                        )
                    if (lastBounds != rect) lastBounds = rect
                    if (started && effectiveActive && !pipOverlay) {
                        reportBounds(rect)
                    }
                }
            }
            .testTag("video-output")
            .semantics { contentDescription = "视频画面" },
    ) {
        key(trackId) {
            PlayerSurface(
                attached,
                Modifier.matchParentSize()
                    .resizeWithContentScale(contentScale, Size(videoAspectRatio, 1f)),
            )
        }
    }
}

@android.annotation.SuppressLint("DiscouragedApi")
private fun readMaxSystemBrightness(): Float = runCatching {
    val sysRes = android.content.res.Resources.getSystem()
    val resId = sysRes.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
    if (resId != 0) sysRes.getInteger(resId) else 255
}
    .getOrDefault(255)
    .coerceAtLeast(255)
    .toFloat()

internal fun Window.setScreenBrightness(value: Float) {
    val lp = attributes
    if (lp.screenBrightness != value) {
        lp.screenBrightness = value
        attributes = lp
    }
}

private enum class FullscreenDragMode {
    None,
    Seek,
    Brightness,
    Volume,
    Speed2x,
}

private data class FullscreenHudData(val text: String, val subText: String? = null)

@Composable
internal fun FullScreenVideo(
    playback: PlaybackCoordinator,
    trackId: String,
    title: String,
    state: PlaybackState,
    active: Boolean,
    caption: String,
    secondaryCaption: String? = null,
    subtitleSize: Int,
    skipSeconds: Int,
    hasQueue: Boolean = false,
    previewCaptionProvider: ((Long) -> String?)? = null,
    onOpenQueue: (() -> Unit)? = null,
    onOpenSubtitles: (() -> Unit)? = null,
    onOpenTimer: (() -> Unit)? = null,
    onBrightnessChange: ((Float?) -> Unit)? = null,
    manageKeepScreenOn: Boolean = true,
    exit: () -> Unit,
    timeline:
        @Composable
        (onScrubPreview: (Long?) -> Unit, onScrubbingChange: (Boolean) -> Unit) -> Unit,
) {
    val activity = LocalActivity.current
    val context = LocalContext.current
    val haptics = rememberWhispHaptics()
    val currentHaptics by rememberUpdatedState(haptics)
    val scope = rememberCoroutineScope()
    val originalOrientation = rememberSaveable {
        activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    val isLargeScreen = LocalConfiguration.current.smallestScreenWidthDp >= 600
    val inPip = LocalPipMode.current
    var manualPortraitOverride by rememberSaveable(trackId) { mutableStateOf<Boolean?>(null) }
    val wantLandscape = manualPortraitOverride?.let { !it } ?: (state.videoAspectRatio >= 1f)
    LaunchedEffect(activity, wantLandscape, isLargeScreen, inPip) {
        if (inPip) return@LaunchedEffect
        if (!isLargeScreen) {
            activity?.requestedOrientation =
                if (wantLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            activity?.requestedOrientation = originalOrientation
        }
    }
    val latestOnBrightnessChange by rememberUpdatedState(onBrightnessChange)
    DisposableEffect(activity) {
        val window = activity?.window
        val originalBrightness =
            if (latestOnBrightnessChange == null) window?.attributes?.screenBrightness else null
        val bars = activity?.let {
            WindowCompat.getInsetsController(it.window, it.window.decorView)
        }
        val oldBehavior = bars?.systemBarsBehavior
        bars?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            val callback = latestOnBrightnessChange
            if (callback != null) {
                callback(null)
            } else if (window != null && originalBrightness != null) {
                window.setScreenBrightness(originalBrightness)
            }
            bars?.show(WindowInsetsCompat.Type.systemBars())
            if (oldBehavior != null) bars.systemBarsBehavior = oldBehavior
            if (activity?.isChangingConfigurations == false)
                activity.requestedOrientation = originalOrientation
        }
    }
    var controls by rememberSaveable(trackId) { mutableStateOf(true) }
    var locked by rememberSaveable(trackId) { mutableStateOf(false) }
    var fillScreen by rememberSaveable { mutableStateOf(false) }
    var showUnlockHint by remember { mutableStateOf(false) }
    BackHandler(enabled = locked) {
        showUnlockHint = true
        controls = false
    }
    var scrubbing by remember(trackId) { mutableStateOf(false) }
    // Keep high-frequency scrub/HUD state in unread State boxes so 60–120Hz drags only recompose
    // leaf caption/HUD composables instead of the entire FullScreenVideo tree.
    val scrubPreviewState = remember(trackId) { mutableStateOf<Long?>(null) }
    var draggingHud by remember { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    var foreground by remember { mutableStateOf(false) }
    val hudState = remember { mutableStateOf<FullscreenHudData?>(null) }
    var hudToken by remember { mutableIntStateOf(0) }
    val currentState by rememberUpdatedState(state)
    val latestPreviewCaption by rememberUpdatedState(previewCaptionProvider)
    val touchExplorationEnabled =
        remember(context, foreground) {
            context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled ==
                true
        }

    fun flashHud(text: String, sub: String? = null) {
        hudState.value = FullscreenHudData(text, sub)
        hudToken++
    }

    LaunchedEffect(hudToken, draggingHud) {
        if (!draggingHud && hudState.value != null) {
            delay(1100)
            hudState.value = null
        }
    }
    LaunchedEffect(showUnlockHint) {
        if (showUnlockHint) {
            delay(2500)
            showUnlockHint = false
        }
    }

    LifecycleResumeEffect(trackId, activity) {
        foreground = true
        controls = !locked
        interaction++
        activity?.let {
            WindowCompat.getInsetsController(it.window, it.window.decorView)
                .hide(WindowInsetsCompat.Type.systemBars())
        }
        onPauseOrDispose { foreground = false }
    }
    LaunchedEffect(
        controls,
        state.playing,
        interaction,
        foreground,
        scrubbing,
        locked,
        touchExplorationEnabled,
    ) {
        if (
            controls &&
                state.playing &&
                foreground &&
                !scrubbing &&
                !locked &&
                !touchExplorationEnabled
        ) {
            delay(3500)
            controls = false
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black).onKeyEvent { keyEvent ->
            if (keyEvent.type != KeyEventType.KeyDown || locked) return@onKeyEvent false
            when (keyEvent.key) {
                Key.Spacebar,
                Key.MediaPlayPause -> {
                    if (active) playback.togglePlay()
                    interaction++
                    true
                }
                Key.MediaRewind -> {
                    if (active) playback.skip(-skipSeconds * 1000L)
                    interaction++
                    active
                }
                Key.MediaFastForward -> {
                    if (active) playback.skip(skipSeconds * 1000L)
                    interaction++
                    active
                }
                Key.DirectionLeft -> {
                    if (!controls && active) {
                        playback.skip(-skipSeconds * 1000L)
                        interaction++
                        true
                    } else {
                        false
                    }
                }
                Key.DirectionRight -> {
                    if (!controls && active) {
                        playback.skip(skipSeconds * 1000L)
                        interaction++
                        true
                    } else {
                        false
                    }
                }
                Key.Escape -> {
                    exit()
                    true
                }
                else -> false
            }
        },
    ) {
        VideoOutput(
            playback = playback,
            trackId = trackId,
            active = active,
            playing = state.playing,
            contentScale = if (fillScreen) ContentScale.Crop else ContentScale.Fit,
            manageKeepScreenOn = manageKeepScreenOn,
            modifier = Modifier.matchParentSize(),
        )
        Box(
            Modifier.matchParentSize()
                // Compose dispatches PointerEventPass.Main inner-to-outer on a single node, so
                // detectTapGestures must sit OUTER (first) and drag/2x-hold INNER (second) in order
                // for consuming UP on 2x release to suppress onTap/onDoubleTap.
                .pointerInput(trackId, locked, active, skipSeconds) {
                    detectTapGestures(
                        onTap = {
                            if (locked) {
                                showUnlockHint = !showUnlockHint
                            } else {
                                controls = !controls
                                interaction++
                            }
                        },
                        onDoubleTap = { offset ->
                            if (locked || !active) return@detectTapGestures
                            val width = size.width.toFloat().coerceAtLeast(1f)
                            when {
                                offset.x < width * 0.34f -> {
                                    playback.skip(-skipSeconds * 1000L)
                                    currentHaptics.tick()
                                    flashHud("−${skipSeconds} 秒")
                                }
                                offset.x > width * 0.66f -> {
                                    playback.skip(skipSeconds * 1000L)
                                    currentHaptics.tick()
                                    flashHud("+${skipSeconds} 秒")
                                }
                                else -> {
                                    val wasPlaying = currentState.playWhenReady
                                    playback.togglePlay()
                                    currentHaptics.confirm()
                                    flashHud(if (wasPlaying) "已暂停" else "继续播放")
                                }
                            }
                            interaction++
                        },
                    )
                }
                .pointerInput(trackId, locked, active) {
                    if (locked) return@pointerInput
                    val slopPx = viewConfiguration.touchSlop
                    val audioManager =
                        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    val maxSystemBrightness = readMaxSystemBrightness()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var totalDx = 0f
                        var totalDy = 0f
                        var mode = FullscreenDragMode.None
                        val startPos = playback.currentPosition()
                        var seekTarget = startPos
                        val maxVol =
                            audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                        var floatVol =
                            audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat()
                                ?: 0f
                        var lastAppliedVol = floatVol.roundToInt()
                        val window = activity?.window
                        var floatBrightness =
                            window?.attributes?.screenBrightness?.takeIf { it >= 0f }
                                ?: runCatching {
                                        val raw =
                                            Settings.System.getInt(
                                                context.contentResolver,
                                                Settings.System.SCREEN_BRIGHTNESS,
                                            )
                                        val denom =
                                            if (raw > maxSystemBrightness) raw.toFloat()
                                            else maxSystemBrightness
                                        (raw / denom).coerceIn(0.02f, 1f)
                                    }
                                    .getOrDefault(0.5f)
                        // Hold anywhere for 420 ms without dragging to engage temporary 2x
                        // fast-forward.
                        val speedHoldJob =
                            if (active && currentState.playing) {
                                scope.launch {
                                    delay(420L)
                                    if (mode == FullscreenDragMode.None) {
                                        mode = FullscreenDragMode.Speed2x
                                        draggingHud = true
                                        playback.setTemporarySpeed(2.0f)
                                        currentHaptics.tick()
                                        hudState.value = FullscreenHudData("2.0x 倍速播放中", "松手恢复原速")
                                    }
                                }
                            } else null
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change =
                                    event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                if (!change.pressed) {
                                    if (mode != FullscreenDragMode.None) {
                                        val cancelled = change.isConsumed
                                        change.consume()
                                        if (
                                            !cancelled && mode == FullscreenDragMode.Seek && active
                                        ) {
                                            playback.seek(seekTarget)
                                        }
                                    }
                                    break
                                }
                                val delta = change.positionChange()
                                totalDx += delta.x
                                totalDy += delta.y
                                if (
                                    mode == FullscreenDragMode.None &&
                                        (abs(totalDx) > slopPx || abs(totalDy) > slopPx)
                                ) {
                                    speedHoldJob?.cancel()
                                }
                                val durationMs = currentState.durationMs
                                if (mode == FullscreenDragMode.None) {
                                    if (
                                        abs(totalDx) > slopPx && abs(totalDx) > abs(totalDy) * 1.2f
                                    ) {
                                        if (active && durationMs > 0L) {
                                            mode = FullscreenDragMode.Seek
                                            draggingHud = true
                                            currentHaptics.tick()
                                        }
                                    } else if (
                                        abs(totalDy) > slopPx && abs(totalDy) > abs(totalDx) * 1.2f
                                    ) {
                                        mode =
                                            if (down.position.x < size.width / 2f)
                                                FullscreenDragMode.Brightness
                                            else FullscreenDragMode.Volume
                                        draggingHud = true
                                    }
                                }
                                when (mode) {
                                    FullscreenDragMode.Seek -> {
                                        change.consume()
                                        val spanMs =
                                            minOf(durationMs, 180_000L).coerceAtLeast(30_000L)
                                        val shift =
                                            ((totalDx / size.width.toFloat().coerceAtLeast(1f)) *
                                                    spanMs)
                                                .toLong()
                                        seekTarget = (startPos + shift).coerceIn(0L, durationMs)
                                        val diffSec = ((seekTarget - startPos) / 1000L).toInt()
                                        val sign = if (diffSec >= 0) "+" else "−"
                                        hudState.value =
                                            FullscreenHudData(
                                                "${clock(seekTarget)} ($sign${abs(diffSec)}s)",
                                                latestPreviewCaption?.invoke(seekTarget)?.takeIf {
                                                    it.isNotBlank()
                                                },
                                            )
                                    }
                                    FullscreenDragMode.Brightness -> {
                                        change.consume()
                                        val step =
                                            -delta.y / (size.height * 0.65f).coerceAtLeast(1f)
                                        floatBrightness =
                                            (floatBrightness + step).coerceIn(0.02f, 1f)
                                        val callback = latestOnBrightnessChange
                                        if (callback != null) {
                                            callback(floatBrightness)
                                        } else {
                                            window?.setScreenBrightness(floatBrightness)
                                        }
                                        hudState.value =
                                            FullscreenHudData(
                                                "亮度 ${(floatBrightness * 100).roundToInt()}%",
                                            )
                                    }
                                    FullscreenDragMode.Volume -> {
                                        change.consume()
                                        val step =
                                            (-delta.y / (size.height * 0.65f).coerceAtLeast(1f)) *
                                                maxVol
                                        floatVol = (floatVol + step).coerceIn(0f, maxVol.toFloat())
                                        val nextVol = floatVol.roundToInt()
                                        if (nextVol != lastAppliedVol) {
                                            lastAppliedVol = nextVol
                                            try {
                                                audioManager?.setStreamVolume(
                                                    AudioManager.STREAM_MUSIC,
                                                    nextVol,
                                                    0,
                                                )
                                            } catch (_: SecurityException) {}
                                        }
                                        val pct = if (maxVol > 0) (nextVol * 100 / maxVol) else 0
                                        hudState.value = FullscreenHudData("音量 $pct%")
                                    }
                                    FullscreenDragMode.Speed2x -> change.consume()
                                    FullscreenDragMode.None -> Unit
                                }
                            }
                        } finally {
                            speedHoldJob?.cancel()
                            if (mode == FullscreenDragMode.Speed2x)
                                playback.restoreConfiguredSpeed()
                            if (draggingHud) {
                                draggingHud = false
                                hudToken++
                            }
                        }
                    }
                },
        )
        FullscreenGestureHud(
            hudState = hudState,
            modifier = Modifier.align(Alignment.Center),
        )
        val baseExt = whispColors
        val fullscreenColors =
            remember(baseExt) {
                if (baseExt.isDark) baseExt
                else
                    baseExt.copy(
                        textPrimary = Cream,
                        textSecondary = Muted,
                        accent = Rose,
                        onAccent = Ink,
                        accentContainer = RoseContainer,
                        secondaryAccent = Lavender,
                        glassFill = ScrimDark.copy(alpha = 0.88f),
                        glassBorder = Cream.copy(alpha = 0.12f),
                        isDark = true,
                    )
            }
        CompositionLocalProvider(LocalWhispColors provides fullscreenColors) {
            Box(Modifier.fillMaxSize()) {
                WhispFadeVisibility(
                    visible = locked && showUnlockHint,
                    modifier =
                        Modifier.align(Alignment.CenterStart).displayCutoutPadding().padding(20.dp),
                    enterMs = 140,
                    exitMs = 140,
                ) {
                    val pillShape = RoundedCornerShape(999.dp)
                    Row(
                        Modifier.heightIn(min = 48.dp)
                            .clip(pillShape)
                            .background(ScrimDark.copy(alpha = 0.78f))
                            .border(0.5.dp, Rose.copy(alpha = 0.45f), pillShape)
                            .clickable(role = Role.Button, onClickLabel = "解锁画面") {
                                locked = false
                                showUnlockHint = false
                                controls = true
                                interaction++
                                haptics.confirm()
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            WhispIcons.Outlined.Lock,
                            null,
                            tint = Rose,
                            modifier = Modifier.size(18.dp),
                        )
                        Text("点击解锁", style = MaterialTheme.typography.labelLarge, color = Cream)
                    }
                }
                WhispFadeVisibility(
                    visible = !locked && (controls || !state.playing),
                    modifier = Modifier.align(Alignment.TopCenter),
                    enterMs = 140,
                    exitMs = 140,
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        ScrimDark.copy(alpha = .78f),
                                        Color.Transparent,
                                    ),
                                ),
                            )
                            .displayCutoutPadding()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconAction(WhispIcons.Outlined.FullscreenExit, "退出全屏", action = exit)
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium,
                            color = Cream,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onOpenSubtitles != null) {
                            IconAction(
                                WhispIcons.Outlined.Subtitles,
                                "字幕调节",
                                haptic = HapticKind.Tick,
                            ) {
                                onOpenSubtitles()
                                interaction++
                            }
                        }
                        if (onOpenTimer != null) {
                            IconAction(
                                WhispIcons.Outlined.Bedtime,
                                "助眠定时",
                                tint =
                                    if (state.timerEnd > 0L || state.timerStopAfterTrack) Rose
                                    else Cream,
                                haptic = HapticKind.Tick,
                            ) {
                                onOpenTimer()
                                interaction++
                            }
                        }
                        if (!isLargeScreen) {
                            IconAction(
                                WhispIcons.Outlined.ScreenRotation,
                                if (wantLandscape) "切换竖屏" else "切换横屏",
                                haptic = HapticKind.Tick,
                            ) {
                                manualPortraitOverride = wantLandscape
                                interaction++
                            }
                        }
                        IconAction(
                            if (fillScreen) WhispIcons.Outlined.FitScreen
                            else WhispIcons.Outlined.AspectRatio,
                            if (fillScreen) "适应画面" else "填满屏幕",
                            tint = if (fillScreen) Rose else Cream,
                            haptic = HapticKind.Tick,
                        ) {
                            fillScreen = !fillScreen
                            flashHud(if (fillScreen) "画面：填满屏幕" else "画面：原始比例")
                            interaction++
                        }
                        IconAction(
                            WhispIcons.Outlined.LockOpen,
                            "锁定防误触",
                            haptic = HapticKind.Confirm,
                        ) {
                            locked = true
                            controls = false
                            showUnlockHint = true
                        }
                        IconAction(
                            WhispIcons.Outlined.Headphones,
                            "只听声音",
                            haptic = HapticKind.Tick,
                        ) {
                            playback.setAudioOnly(true)
                            exit()
                        }
                    }
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FullscreenCaptionOverlay(
                        scrubPreviewState = scrubPreviewState,
                        previewCaptionProvider = latestPreviewCaption,
                        caption = caption,
                        secondaryCaption = secondaryCaption,
                        subtitleSize = subtitleSize,
                    )
                    WhispFadeVisibility(
                        visible = !locked && (controls || !state.playing),
                        enterMs = 140,
                        exitMs = 140,
                    ) {
                        Column(
                            Modifier.fillMaxWidth()
                                .background(
                                    Brush.verticalGradient(
                                        listOf(
                                            Color.Transparent,
                                            ScrimDark.copy(alpha = .82f),
                                        ),
                                    ),
                                )
                                .displayCutoutPadding()
                                .navigationBarsPadding()
                                .padding(top = 6.dp, bottom = 10.dp),
                        ) {
                            timeline(
                                { preview -> scrubPreviewState.value = preview },
                                { isScrubbing ->
                                    scrubbing = isScrubbing
                                    interaction++
                                },
                            )
                            Row(
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val quickSpeeds = remember {
                                    listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
                                }
                                val speedShape = RoundedCornerShape(999.dp)
                                val speedLabel = formatSpeedLabel(state.speed)
                                Box(
                                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                        .clip(speedShape)
                                        .background(
                                            ScrimDark.copy(alpha = 0.55f),
                                        )
                                        .border(
                                            0.5.dp,
                                            if (abs(state.speed - 1f) > 0.01f)
                                                Rose.copy(alpha = 0.5f)
                                            else Cream.copy(alpha = 0.25f),
                                            speedShape,
                                        )
                                        .semantics {
                                            contentDescription = "播放速度 $speedLabel"
                                        }
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = "切换播放速度",
                                        ) {
                                            val idx = quickSpeeds.indexOfFirst {
                                                abs(it - state.speed) < 0.05f
                                            }
                                            val next = quickSpeeds[(idx + 1) % quickSpeeds.size]
                                            haptics.tick()
                                            playback.setPlaybackSpeed(next)
                                            flashHud("倍速 ${formatSpeedLabel(next)}")
                                            interaction++
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        speedLabel,
                                        style = MaterialTheme.typography.labelMedium.tnum,
                                        color = if (abs(state.speed - 1f) > 0.01f) Rose else Cream,
                                    )
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconAction(
                                        WhispIcons.Outlined.SkipPrevious,
                                        stringResource(app.whisp.R.string.action_previous_track),
                                        enabled =
                                            active && (state.hasPrevious || state.trackId != null),
                                        haptic = HapticKind.Tick,
                                    ) {
                                        playback.previous()
                                        interaction++
                                    }
                                    SkipActionButton(
                                        skipSeconds,
                                        forward = false,
                                        enabled = active,
                                        size = 48.dp,
                                        contentDescription =
                                            stringResource(
                                                app.whisp.R.string.action_rewind_seconds,
                                                skipSeconds,
                                            ),
                                    ) {
                                        playback.skip(-skipSeconds * 1000L)
                                        interaction++
                                    }
                                    FilledIconButton(
                                        onClick = {
                                            haptics.confirm()
                                            playback.togglePlay()
                                            interaction++
                                        },
                                        enabled = active,
                                        modifier = Modifier.size(48.dp),
                                        shape = CircleShape,
                                        colors =
                                            IconButtonDefaults.filledIconButtonColors(
                                                containerColor = Rose,
                                                contentColor = Ink,
                                            ),
                                    ) {
                                        Icon(
                                            if (state.playWhenReady) WhispIcons.Filled.Pause
                                            else WhispIcons.Filled.PlayArrow,
                                            if (state.playWhenReady) "暂停" else "播放",
                                            modifier = Modifier.size(26.dp),
                                        )
                                    }
                                    SkipActionButton(
                                        skipSeconds,
                                        forward = true,
                                        enabled = active,
                                        size = 48.dp,
                                        contentDescription =
                                            stringResource(
                                                app.whisp.R.string.action_forward_seconds,
                                                skipSeconds,
                                            ),
                                    ) {
                                        playback.skip(skipSeconds * 1000L)
                                        interaction++
                                    }
                                    IconAction(
                                        WhispIcons.Outlined.SkipNext,
                                        stringResource(app.whisp.R.string.action_next_track),
                                        enabled = active && state.hasNext,
                                        haptic = HapticKind.Tick,
                                    ) {
                                        playback.next()
                                        interaction++
                                    }
                                }
                                if (hasQueue && onOpenQueue != null) {
                                    IconAction(
                                        WhispIcons.AutoMirrored.Outlined.QueueMusic,
                                        stringResource(app.whisp.R.string.action_queue),
                                        Cream,
                                        haptic = HapticKind.Tick,
                                    ) {
                                        onOpenQueue()
                                        interaction++
                                    }
                                } else {
                                    Spacer(Modifier.size(44.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FullscreenGestureHud(
    hudState: State<FullscreenHudData?>,
    modifier: Modifier = Modifier,
) {
    val hud = hudState.value
    WhispFadeVisibility(
        visible = hud != null,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        enterMs = 100,
        exitMs = 150,
    ) {
        val ext = whispColors
        Column(
            Modifier.widthIn(max = 300.dp)
                .whispGlassSurface(
                    shape = RoundedCornerShape(16.dp),
                    tint = ScrimDark.copy(alpha = 0.78f),
                    borderColor = ext.accent.copy(alpha = 0.42f),
                )
                .padding(horizontal = 18.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                hud?.text.orEmpty(),
                style = MaterialTheme.typography.titleMedium.tnum,
                color = Cream,
                fontWeight = FontWeight.SemiBold,
            )
            hud?.subText
                ?.takeIf { it.isNotBlank() }
                ?.let { sub ->
                    Text(
                        sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = Cream.copy(alpha = 0.82f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
        }
    }
}

@Composable
private fun FullscreenCaptionOverlay(
    scrubPreviewState: State<Long?>,
    previewCaptionProvider: ((Long) -> String?)?,
    caption: String,
    secondaryCaption: String?,
    subtitleSize: Int,
) {
    val scrubPreviewMs = scrubPreviewState.value
    val effectiveCaption =
        scrubPreviewMs?.let { previewCaptionProvider?.invoke(it) }?.takeIf { it.isNotBlank() }
            ?: caption
    val effectiveSecondary = if (scrubPreviewMs != null) null else secondaryCaption
    if (effectiveCaption.isNotBlank()) {
        Column(
            Modifier.padding(horizontal = 24.dp, vertical = 10.dp)
                .whispGlassSurface(
                    shape = RoundedCornerShape(12.dp),
                    tint = ScrimDark.copy(alpha = 0.68f),
                    borderColor = Cream.copy(alpha = 0.14f),
                )
                .padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                effectiveCaption,
                color = Cream,
                fontSize = subtitleSize.sp,
                lineHeight = (subtitleSize + 8).sp,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (!effectiveSecondary.isNullOrBlank()) {
                Text(
                    effectiveSecondary,
                    color = Cream.copy(alpha = 0.78f),
                    fontSize = (subtitleSize - 3).coerceAtLeast(13).sp,
                    lineHeight = (subtitleSize + 3).sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
