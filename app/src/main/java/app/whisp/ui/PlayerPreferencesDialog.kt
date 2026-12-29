// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.whisp.R
import app.whisp.data.*
import app.whisp.playback.AudioDspTelemetry
import app.whisp.playback.PlaybackCoordinator
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val NightStrengthOptions = listOf(1 to "轻柔", 2 to "标准", 3 to "强力")

internal enum class AudioComfortPreset(val label: String) {
    NATURAL("原声双耳"),
    NIGHT_SLEEP("深夜助眠"),
    SIDE_SLEEP("侧睡单耳"),
    CLEAR_VOICE("人声清晰");

    fun matches(s: Settings): Boolean =
        when (this) {
            NATURAL ->
                !s.nightDynamics &&
                    !s.highPassFilter &&
                    !s.monoAudio &&
                    !s.swapChannels &&
                    abs(s.stereoBalance) < 0.02f &&
                    s.volumeGain >= 0.99f
            NIGHT_SLEEP ->
                s.nightDynamics && s.highPassFilter && !s.monoAudio && s.volumeGain <= 0.86f
            SIDE_SLEEP -> s.monoAudio && s.nightDynamics
            CLEAR_VOICE ->
                s.highPassFilter &&
                    !s.monoAudio &&
                    s.nightDynamics &&
                    s.nightDynamicsStrength == 1 &&
                    s.volumeGain >= 0.95f
        }

    fun apply(s: Settings): Settings =
        when (this) {
            NATURAL ->
                s.copy(
                    swapChannels = false,
                    monoAudio = false,
                    nightDynamics = false,
                    nightDynamicsStrength = 2,
                    stereoBalance = 0f,
                    highPassFilter = false,
                    volumeGain = 1f,
                )
            NIGHT_SLEEP ->
                s.copy(
                    nightDynamics = true,
                    nightDynamicsStrength = 2,
                    highPassFilter = true,
                    monoAudio = false,
                    volumeGain = 0.78f,
                )
            SIDE_SLEEP ->
                s.copy(
                    monoAudio = true,
                    nightDynamics = true,
                    nightDynamicsStrength = 2,
                    highPassFilter = true,
                )
            CLEAR_VOICE ->
                s.copy(
                    nightDynamics = true,
                    nightDynamicsStrength = 1,
                    highPassFilter = true,
                    monoAudio = false,
                    volumeGain = 1f,
                )
        }
}

@Composable
internal fun AudioDspVisualizerCard(
    settings: Settings,
    workVolumeDb: Float = 0f,
    playback: PlaybackCoordinator? = null,
) {
    val ext = whispColors
    val reduced = LocalReducedMotion.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // Keep live telemetry inside a State holder read only by draw-phase meter canvases & the
    // quantized gain-reduction label so 16Hz updates cause 0 AudioDspVisualizerCard recompositions.
    val telemetryState = remember { mutableStateOf(AudioDspTelemetry()) }
    val dspActive = settings.hasDspEffects || abs(workVolumeDb) > 0.25f
    val isPlaying by
        remember(playback) {
                playback?.state?.map { it.playing }?.distinctUntilChanged() ?: flowOf(false)
            }
            .collectAsStateWithLifecycle(initialValue = false)

    // Only sample PCM peak telemetry on the audio thread when the sheet is resumed, DSP effects
    // are active, and audio is playing.
    LifecycleResumeEffect(playback, dspActive, isPlaying) {
        playback?.setDspTelemetryEnabled(dspActive && isPlaying)
        onPauseOrDispose { playback?.setDspTelemetryEnabled(false) }
    }
    LaunchedEffect(playback, dspActive, isPlaying, reduced, lifecycleOwner) {
        if (playback == null || !dspActive || !isPlaying) {
            telemetryState.value = AudioDspTelemetry()
            return@LaunchedEffect
        }
        val pollMs = if (reduced) 200L else 60L
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                telemetryState.value = playback.currentDspTelemetry()
                delay(pollMs)
            }
        }
    }

    val activeBadges =
        remember(settings, workVolumeDb) {
            buildList {
                if (settings.highPassFilter) add("80Hz 低切")
                if (settings.nightDynamics) {
                    val tier =
                        when (settings.nightDynamicsStrength) {
                            1 -> "轻柔"
                            3 -> "强力"
                            else -> "标准"
                        }
                    add("防炸耳·$tier")
                }
                if (settings.monoAudio) add("单声道")
                if (settings.swapChannels) add("L/R 互换")
                if (abs(settings.stereoBalance) > 0.02f) {
                    val p = (settings.stereoBalance * 100f).roundToInt()
                    add(if (p < 0) "偏左 ${-p}%" else "偏右 ${p}%")
                }
                if (abs(workVolumeDb) > 0.25f) {
                    val db = workVolumeDb.roundToInt()
                    add(if (db > 0) "+${db}dB" else "${db}dB")
                }
            }
        }

    val trackBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val staticLeft =
        ((1f - settings.stereoBalance).coerceIn(0f, 1f) * settings.volumeGain).coerceIn(0.06f, 1f)
    val staticRight =
        ((1f + settings.stereoBalance).coerceIn(0f, 1f) * settings.volumeGain).coerceIn(0.06f, 1f)
    WhispCard(
        radius = 16.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        padding = PaddingValues(14.dp),
        spacing = 8.dp,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(8.dp)
                        .clip(CircleShape)
                        .background(if (dspActive) ext.accent else ext.positive),
                )
                Text(
                    if (dspActive) "实时音声 DSP 引擎" else "硬件直通 (Audio Offload)",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textPrimary,
                )
            }
            DspStatusBadgeText(
                telemetryState = telemetryState,
                nightDynamics = settings.nightDynamics,
                dspActive = dspActive,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DspMeterBar(
                label = "L",
                fractionProvider = {
                    val t = telemetryState.value
                    if (t.active) t.leftLevel.coerceIn(0.04f, 1f) else staticLeft
                },
                barColorProvider = {
                    if (telemetryState.value.active) ext.accent else ext.positive
                },
                trackColor = trackBg,
            )
            DspMeterBar(
                label = "R",
                fractionProvider = {
                    val t = telemetryState.value
                    if (t.active) t.rightLevel.coerceIn(0.04f, 1f) else staticRight
                },
                barColorProvider = {
                    if (telemetryState.value.active) ext.secondaryAccent else ext.positive
                },
                trackColor = trackBg,
            )
            if (settings.nightDynamics) {
                DspMeterBar(
                    label = "柔",
                    fractionProvider = {
                        (telemetryState.value.gainReductionDb / 14f).coerceIn(0f, 1f)
                    },
                    barColorProvider = { ext.warm },
                    trackColor = trackBg,
                )
            }
        }

        if (activeBadges.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                activeBadges.forEach { badge ->
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall.tnum,
                        color = ext.accent,
                        modifier =
                            Modifier.clip(RoundedCornerShape(8.dp))
                                .background(ext.accent.copy(alpha = 0.13f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DspStatusBadgeText(
    telemetryState: State<AudioDspTelemetry>,
    nightDynamics: Boolean,
    dspActive: Boolean,
) {
    val ext = whispColors
    val quantizedGr by
        remember(telemetryState, nightDynamics) {
            derivedStateOf {
                val t = telemetryState.value
                if (nightDynamics && t.active) (t.gainReductionDb * 10f).roundToInt() else -1
            }
        }
    if (quantizedGr >= 0) {
        Text(
            "压限 −${"%.1f".format(quantizedGr / 10f)} dB",
            style = MaterialTheme.typography.labelSmall.tnum,
            color = if (quantizedGr > 5) ext.warm else ext.textSecondary,
        )
    } else {
        Text(
            if (dspActive) "低延迟 PCM" else "零耗电直出",
            style = MaterialTheme.typography.labelSmall,
            color = if (dspActive) ext.accent else ext.positive,
        )
    }
}

@Composable
private fun DspMeterBar(
    label: String,
    fractionProvider: () -> Float,
    barColorProvider: () -> Color,
    trackColor: Color,
) {
    val ext = whispColors
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.tnum,
            color = ext.textSecondary,
            modifier = Modifier.width(16.dp),
        )
        Canvas(Modifier.weight(1f).height(6.dp)) {
            val fraction = fractionProvider()
            val r = size.height / 2f
            drawRoundRect(color = trackColor, cornerRadius = CornerRadius(r, r))
            val w = (size.width * fraction.coerceIn(0f, 1f)).coerceAtLeast(size.height)
            if (fraction > 0.005f) {
                drawRoundRect(
                    color = barColorProvider(),
                    topLeft = Offset.Zero,
                    size = Size(w, size.height),
                    cornerRadius = CornerRadius(r, r),
                )
            }
        }
    }
}

@Composable
internal fun AudioComfortPresetRow(
    settings: Settings,
    onApply: (AudioComfortPreset) -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    Text("快捷听感预设", style = MaterialTheme.typography.labelLarge, color = ext.textSecondary)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(AudioComfortPreset.entries, key = { it.name }) { preset ->
            val selected = preset.matches(settings)
            FilterChip(
                selected = selected,
                onClick = {
                    haptics.tick()
                    onApply(preset)
                },
                label = { Text(preset.label, style = MaterialTheme.typography.labelMedium) },
            )
        }
    }
}

@Composable
internal fun PlaybackSpeedChips(currentSpeed: Float, onSelect: (Float) -> Unit) {
    val haptics = rememberWhispHaptics()
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(playbackSpeeds, key = { it }) { speed ->
            FilterChip(
                selected = abs(currentSpeed - speed) < 0.01f,
                onClick = {
                    haptics.tick()
                    onSelect(speed)
                },
                label = {
                    Text(
                        formatSpeedLabel(speed),
                        style = MaterialTheme.typography.labelMedium.tnum,
                    )
                },
            )
        }
    }
}

@Composable
internal fun SkipSecondsSelector(selected: Int, onSelect: (Int) -> Unit) {
    WhispSegmentedRow(
        options = SupportedSkipSeconds,
        selected = selected,
        onSelect = onSelect,
        label = { "${it}秒" },
        tnum = true,
    )
}

@Composable
internal fun SubtitleSizeSlider(sizeSp: Int, onChange: (Int) -> Unit) {
    val ext = whispColors
    var previewSp by remember(sizeSp) { mutableIntStateOf(sizeSp) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "字幕字号",
            style = MaterialTheme.typography.labelLarge,
            color = ext.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(
            "样例 · ${previewSp}sp",
            color = ext.textPrimary,
            fontSize = previewSp.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    SyncedSlider(
        value = sizeSp.toFloat(),
        range = 16f..30f,
        steps = 13,
        onPreview = { previewSp = it.roundToInt() },
    ) {
        onChange(it.roundToInt())
    }
}

@Composable
internal fun WorkVolumeOffsetSlider(volumeDb: Float, onChange: (Float) -> Unit) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    var previewDb by remember(volumeDb) { mutableFloatStateOf(volumeDb) }
    val dbInt = previewDb.roundToInt()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "本作品音量补偿",
            style = MaterialTheme.typography.labelLarge,
            color = ext.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (dbInt > 0) "+${dbInt} dB" else "${dbInt} dB",
            style = MaterialTheme.typography.labelMedium.tnum,
            color = if (dbInt != 0) ext.accent else ext.textSecondary,
        )
        if (abs(previewDb) > 0.25f) {
            TextButton(
                onClick = {
                    haptics.tick()
                    previewDb = 0f
                    onChange(0f)
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text("归零")
            }
        }
    }
    SyncedSlider(
        value = volumeDb,
        range = -12f..12f,
        steps = 23,
        onPreview = { previewDb = it.roundToInt().toFloat() },
    ) {
        onChange(it.roundToInt().toFloat())
    }
}

@Composable
internal fun SubtitleOffsetStepper(
    offsetMs: Long,
    onChange: (Long) -> Unit,
    label: String = "本曲字幕偏移",
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = ext.textSecondary)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (offsetMs > 0L) "+${offsetMs} ms" else "$offsetMs ms",
                    style = MaterialTheme.typography.labelLarge.tnum,
                    color = if (offsetMs != 0L) ext.accent else ext.textSecondary,
                )
                if (offsetMs != 0L) {
                    TextButton(
                        onClick = {
                            haptics.tick()
                            onChange(0L)
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("归零")
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(-1000L to "−1s", -250L to "−250", 250L to "+250", 1000L to "+1s").forEach {
                (delta, text) ->
                OutlinedButton(
                    onClick = {
                        haptics.tick()
                        onChange(offsetMs + delta)
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text(text, style = MaterialTheme.typography.labelMedium.tnum, maxLines = 1)
                }
            }
        }
    }
}

@Composable
internal fun AudioComfortControls(
    settings: Settings,
    tagPrefix: String,
    monoTag: String,
    speakerOutputLabel: String? = null,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    extraAfterBalance: (@Composable () -> Unit)? = null,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    AudioComfortPresetRow(settings = settings) { preset ->
        onUpdateSettings { preset.apply(it) }
    }
    WhispToggleRow(
        label = "左右声道互换",
        subtitle = "修正双耳声道录反或睡眠耳机反戴",
        checked = settings.swapChannels,
        tag = "${tagPrefix}swap-channels",
        onCheckedChange = { v -> onUpdateSettings { it.copy(swapChannels = v) } },
    )
    WhispToggleRow(
        label = "夜间防炸耳柔化",
        subtitle = "压缩突发高音峰值并轻度提亮轻声耳语",
        checked = settings.nightDynamics,
        tag = "${tagPrefix}night-dynamics",
        onCheckedChange = { v -> onUpdateSettings { it.copy(nightDynamics = v) } },
    )
    if (settings.nightDynamics) {
        WhispSegmentedRow(
            options = NightStrengthOptions,
            selected =
                NightStrengthOptions.firstOrNull { it.first == settings.nightDynamicsStrength }
                    ?: NightStrengthOptions[1],
            onSelect = { (level, _) ->
                onUpdateSettings { it.copy(nightDynamicsStrength = level) }
            },
            label = { it.second },
        )
    }
    WhispToggleRow(
        label = "低切降噪（80 Hz）",
        subtitle = "削减麦克风喷麦与低频环境底噪",
        checked = settings.highPassFilter,
        tag = "${tagPrefix}high-pass",
        onCheckedChange = { v -> onUpdateSettings { it.copy(highPassFilter = v) } },
    )
    WhispToggleRow(
        label = "单声道合并",
        subtitle = "侧睡单耳佩戴时听全双耳内容",
        checked = settings.monoAudio,
        tag = monoTag,
        onCheckedChange = { v -> onUpdateSettings { it.copy(monoAudio = v) } },
    )
    var previewBalance by
        remember(settings.stereoBalance) { mutableFloatStateOf(settings.stereoBalance) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "左右声道平衡",
            style = MaterialTheme.typography.labelLarge,
            color = ext.textSecondary,
            modifier = Modifier.weight(1f),
        )
        val balPct = (previewBalance * 100f).roundToInt()
        Text(
            when {
                balPct < -1 -> "左 +${-balPct}%"
                balPct > 1 -> "右 +${balPct}%"
                else -> "居中"
            },
            style = MaterialTheme.typography.labelMedium.tnum,
            color = if (abs(balPct) > 1) ext.accent else ext.textSecondary,
        )
        if (abs(previewBalance) > 0.02f) {
            TextButton(
                onClick = {
                    haptics.tick()
                    previewBalance = 0f
                    onUpdateSettings { it.copy(stereoBalance = 0f) }
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text("居中")
            }
        }
    }
    SyncedSlider(
        value = settings.stereoBalance,
        range = -1f..1f,
        onPreview = { value -> previewBalance = if (abs(value) < 0.04f) 0f else value },
    ) { value ->
        val snapped = if (abs(value) < 0.04f) 0f else value
        onUpdateSettings { it.copy(stereoBalance = snapped) }
    }
    extraAfterBalance?.invoke()
    var previewGain by remember(settings.volumeGain) { mutableFloatStateOf(settings.volumeGain) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "夜间精细音量",
            style = MaterialTheme.typography.labelLarge,
            color = ext.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(
            "${(previewGain * 100f).roundToInt()}%",
            style = MaterialTheme.typography.labelMedium.tnum,
            color = if (previewGain < 0.99f) ext.accent else ext.textSecondary,
        )
    }
    SyncedSlider(
        value = settings.volumeGain,
        range = 0.15f..1.0f,
        onPreview = { previewGain = it },
    ) { value ->
        onUpdateSettings { it.copy(volumeGain = value) }
    }
    WhispToggleRow(
        label = "连续音轨无缝衔接",
        subtitle = "减少章节切曲停顿，必要时自动回退软件拼接",
        checked = settings.gaplessPriority,
        tag = "${tagPrefix}gapless",
        onCheckedChange = { v -> onUpdateSettings { it.copy(gaplessPriority = v) } },
    )
    WhispToggleRow(
        label = "恢复播放微淡入",
        subtitle = "避免佩戴耳机恢复播放时的生硬切入",
        checked = settings.softFadePause,
        tag = "${tagPrefix}soft-fade",
        onCheckedChange = { v -> onUpdateSettings { it.copy(softFadePause = v) } },
    )
    WhispToggleRow(
        label = "长暂停后自动回退 3 秒",
        subtitle = "暂停超过 5 分钟再听时自动回溯衔接",
        checked = settings.smartResumeRewind,
        tag = "${tagPrefix}smart-rewind",
        onCheckedChange = { v -> onUpdateSettings { it.copy(smartResumeRewind = v) } },
    )
    WhispToggleRow(
        label = "提示音时压低音量而非暂停",
        subtitle = "导航或通知语音播报时自动降低背景声音",
        checked = settings.duckOnInterrupt,
        tag = "${tagPrefix}duck-interrupt",
        onCheckedChange = { v -> onUpdateSettings { it.copy(duckOnInterrupt = v) } },
    )
    if (Build.VERSION.SDK_INT >= 32) {
        WhispToggleRow(
            label = "保持双耳原声（禁用空间音频重混）",
            subtitle = "防止系统空间音频破坏 3Dio / 双耳音声方位感",
            checked = settings.preserveBinaural,
            tag = "${tagPrefix}preserve-binaural",
            onCheckedChange = { v -> onUpdateSettings { it.copy(preserveBinaural = v) } },
        )
    }
    WhispToggleRow(
        label = "外放防社死拦截",
        subtitle =
            if (speakerOutputLabel != null) "当前输出：$speakerOutputLabel · 未接耳机外放前二次确认"
            else "未接耳机使用手机外放前二次确认",
        checked = settings.speakerGuard,
        tag = "${tagPrefix}speaker-guard",
        onCheckedChange = { v -> onUpdateSettings { it.copy(speakerGuard = v) } },
    )
    WhispToggleRow(
        label = "按耳机自动切换听感",
        subtitle = "自动记忆每副耳机的声道、夜间柔化与精细音量",
        checked = settings.autoDeviceAudioProfile,
        tag = "${tagPrefix}device-profile",
        onCheckedChange = { v -> onUpdateSettings { it.copy(autoDeviceAudioProfile = v) } },
    )
}

@Composable
internal fun PlaybackPreferencesDialog(
    settings: Settings,
    currentSpeed: Float,
    trackOffsetMs: Long = 0L,
    workVolumeDb: Float = 0f,
    playback: PlaybackCoordinator? = null,
    onWorkVolumeDbChange: ((Float) -> Unit)? = null,
    onTrackOffsetChange: ((Long) -> Unit)? = null,
    onSpeedChange: (Float) -> Unit,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    var playbackSectionY by remember { mutableIntStateOf(0) }
    var privacySectionY by remember { mutableIntStateOf(0) }

    val activeSection by
        remember(scrollState, playbackSectionY, privacySectionY) {
            derivedStateOf {
                val y = scrollState.value + 96
                when {
                    privacySectionY > 0 && y >= privacySectionY -> 2
                    playbackSectionY > 0 && y >= playbackSectionY -> 1
                    else -> 0
                }
            }
        }

    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.label_playback_settings),
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = dismiss) { Text("完成", fontWeight = FontWeight.SemiBold) }
        }
        // Quick-jump anchor pills across the unified scrollable preferences sheet.
        Row(
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(0 to "听感音效", 1 to "播放与字幕", 2 to "外观与隐私").forEach { (idx, label) ->
                FilterChip(
                    selected = activeSection == idx,
                    onClick = {
                        haptics.tick()
                        val target =
                            when (idx) {
                                1 -> playbackSectionY
                                2 -> privacySectionY
                                else -> 0
                            }
                        scope.launch { scrollState.animateScrollTo(target) }
                    },
                    label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                )
            }
        }
        Column(
            Modifier.fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(scrollState)
                .padding(horizontal = 24.dp, vertical = 6.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Section 1: Audio DSP & Listening Comfort
            WhispCard(
                radius = 18.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                padding = PaddingValues(16.dp),
                spacing = 10.dp,
            ) {
                Text("音声与听感", style = MaterialTheme.typography.labelLarge, color = ext.accent)
                AudioDspVisualizerCard(
                    settings = settings,
                    workVolumeDb = workVolumeDb,
                    playback = playback,
                )
                AudioComfortControls(
                    settings = settings,
                    tagPrefix = "audio-",
                    monoTag = "audio-mono",
                    onUpdateSettings = onUpdateSettings,
                    extraAfterBalance =
                        onWorkVolumeDbChange?.let { onChange ->
                            { WorkVolumeOffsetSlider(workVolumeDb, onChange) }
                        },
                )
            }

            // Section 2: Playback & Subtitles
            WhispCard(
                modifier =
                    Modifier.onGloballyPositioned {
                        playbackSectionY = it.positionInParent().y.roundToInt()
                    },
                radius = 18.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                padding = PaddingValues(16.dp),
                spacing = 10.dp,
            ) {
                Text("播放与字幕", style = MaterialTheme.typography.labelLarge, color = ext.accent)
                Text(
                    stringResource(R.string.label_playback_speed),
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
                PlaybackSpeedChips(currentSpeed, onSpeedChange)
                Text(
                    "快进与后退步长",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
                SkipSecondsSelector(settings.skipSeconds) { sec ->
                    onUpdateSettings { it.copy(skipSeconds = sec) }
                }
                SubtitleSizeSlider(settings.subtitleSize) { size ->
                    onUpdateSettings { it.copy(subtitleSize = size) }
                }
                WhispToggleRow(
                    label = "沉浸左对齐字幕",
                    subtitle = "模拟歌词视图左对齐排布并突出当前语句",
                    checked = settings.subtitleAlignLeft,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(subtitleAlignLeft = v) } },
                )
                onTrackOffsetChange?.let { SubtitleOffsetStepper(trackOffsetMs, it) }
                Text(
                    stringResource(R.string.label_text_encoding),
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
                EncodingChips(
                    selected = settings.textEncoding,
                    onSelect = { encoding ->
                        haptics.tick()
                        onUpdateSettings { it.copy(textEncoding = encoding) }
                    },
                )
            }

            // Section 3: Appearance & Privacy
            WhispCard(
                modifier =
                    Modifier.onGloballyPositioned {
                        privacySectionY = it.positionInParent().y.roundToInt()
                    },
                radius = 18.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                padding = PaddingValues(16.dp),
                spacing = 8.dp,
            ) {
                Text("外观与隐私", style = MaterialTheme.typography.labelLarge, color = ext.accent)
                WhispToggleRow(
                    label = "播放器封面动态强调色",
                    subtitle = "播放按钮、波形进度条与高亮自动呼应当前封面色系",
                    checked = settings.artworkDynamicAccent,
                    onCheckedChange = { v ->
                        onUpdateSettings { it.copy(artworkDynamicAccent = v) }
                    },
                )
                WhispToggleRow(
                    label = "隐藏通知封面与标题",
                    checked = settings.hideArtwork,
                    tag = "notification-privacy",
                    onCheckedChange = { v -> onUpdateSettings { it.copy(hideArtwork = v) } },
                )
                if (Build.VERSION.SDK_INT >= 33) {
                    WhispToggleRow(
                        label = "隐藏最近任务预览",
                        checked = settings.hideRecents,
                        tag = "recents-privacy",
                        onCheckedChange = { v -> onUpdateSettings { it.copy(hideRecents = v) } },
                    )
                }
                WhispToggleRow(
                    label = "触觉反馈",
                    checked = settings.touchFeedback,
                    tag = "touch-feedback",
                    onCheckedChange = { v -> onUpdateSettings { it.copy(touchFeedback = v) } },
                )
                WhispToggleRow(
                    label = "减少动态效果",
                    checked = settings.reduceMotion,
                    tag = "reduce-motion",
                    onCheckedChange = { v -> onUpdateSettings { it.copy(reduceMotion = v) } },
                )
                WhispToggleRow(
                    label = "深夜纯黑背景",
                    checked = settings.amoledBlack,
                    tag = "amoled-black",
                    onCheckedChange = { v -> onUpdateSettings { it.copy(amoledBlack = v) } },
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
