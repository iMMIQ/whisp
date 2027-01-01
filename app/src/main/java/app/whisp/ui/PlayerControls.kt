// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import app.whisp.playback.LoopState
import app.whisp.playback.PlaybackCoordinator
import app.whisp.playback.PlaybackErrorInfo
import kotlin.math.abs
import kotlin.math.roundToInt

@Immutable
internal data class PlayerSubtitleViewState(
    val cues: List<Cue>,
    val displayCues: List<DisplayCue>,
    val trackOffsetMs: Long,
    val loading: Boolean,
    val error: String?,
    val embeddedSubtitle: String,
    val hasEmbeddedSubtitles: Boolean = false,
    val followSignal: Int,
)

@Stable
internal data class PlayerSheetActions(
    val onToggleFavorite: (() -> Unit)?,
    val onOpenWorkDetail: (() -> Unit)?,
    val onAmbientPalette: (AmbientPalette) -> Unit,
    val onToggleBedsideDim: () -> Unit,
    val onExtendTimerQuick: () -> Unit,
    val onDirectSeekCue: (Cue) -> Unit,
    val onLongPressSubtitle: (Cue) -> Unit,
    val onSaveLoopAsBookmark: (() -> Unit)?,
    val onToggleInlineAb: () -> Unit,
    val onCloseInlineAb: () -> Unit,
    val onOpenQueue: () -> Unit,
    val onOpenFragments: () -> Unit,
    val onOpenTimer: () -> Unit,
    val onOpenSubtitleTune: () -> Unit,
    val onOpenSubtitleSearch: () -> Unit,
    val onOpenPreferences: () -> Unit,
    val onOpenMore: () -> Unit,
    val onFollowSubtitles: () -> Unit = {},
    val onRefreshOnlineWork: (() -> Unit)?,
)

@Composable
internal fun rememberScrubCaptionProvider(
    cues: List<Cue>,
    bookmarks: List<BookmarkEntity>,
    subtitleOffsetMs: Long,
    clipStartMs: Long = 0L,
): ((Long) -> String?)? =
    remember(cues, bookmarks, subtitleOffsetMs, clipStartMs) {
        if (cues.isEmpty() && bookmarks.isEmpty()) null
        else
            { posMs ->
                val trackPosMs = posMs + clipStartMs
                val nearBookmark =
                    bookmarks
                        .minByOrNull { abs(it.positionMs - trackPosMs) }
                        ?.takeIf { abs(it.positionMs - trackPosMs) <= 2_500L }
                val adjusted = trackPosMs - subtitleOffsetMs
                val cueText =
                    if (cues.isNotEmpty())
                        cues.getOrNull(SubtitleTimeline.current(cues, adjusted))?.text
                    else null
                cueText ?: nearBookmark?.let { "★ ${it.title}" }
            }
    }

@Composable
internal fun SkipSecondsIcon(
    seconds: Int,
    forward: Boolean,
    tint: Color,
    contentDescription: String? = null,
) {
    when (seconds) {
        5 ->
            Icon(
                if (forward) WhispIcons.Outlined.Forward5 else WhispIcons.Outlined.Replay5,
                contentDescription,
                tint = tint,
            )
        10 ->
            Icon(
                if (forward) WhispIcons.Outlined.Forward10 else WhispIcons.Outlined.Replay10,
                contentDescription,
                tint = tint,
            )
        30 ->
            Icon(
                if (forward) WhispIcons.Outlined.Forward30 else WhispIcons.Outlined.Replay30,
                contentDescription,
                tint = tint,
            )
        else ->
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Icon(
                    WhispIcons.Outlined.Replay,
                    null,
                    tint = tint,
                    modifier = Modifier.size(24.dp).graphicsLayer { if (forward) scaleX = -1f },
                )
                val badgeFontSize = with(LocalDensity.current) { 8.5.dp.toSp() }
                Text(
                    seconds.toString(),
                    color = tint,
                    fontSize = badgeFontSize,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelSmall.tnum,
                    modifier = Modifier.offset(y = 1.dp),
                )
            }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SkipActionButton(
    seconds: Int,
    forward: Boolean,
    enabled: Boolean,
    size: Dp = 48.dp,
    contentDescription: String? = null,
    onClickLabel: String? = null,
    onLongClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    val baseTint = if (LocalCoverControls.current) Cream else ext.textPrimary
    Box(
        Modifier.size(size)
            .clip(CircleShape)
            .semantics(mergeDescendants = true) {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
            }
            .combinedClickable(
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button,
                onClickLabel = onClickLabel,
                onLongClickLabel = onLongClickLabel,
                onClick = {
                    haptics.tick()
                    onClick()
                },
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        SkipSecondsIcon(
            seconds = seconds,
            forward = forward,
            tint = if (enabled) baseTint else baseTint.copy(alpha = 0.35f),
            contentDescription = null,
        )
    }
}

@Composable
internal fun PlayerTimeline(
    track: TrackEntity,
    state: PlaybackState,
    shownTrack: TrackEntity?,
    markA: Long,
    fallbackPosition: Long,
    playback: PlaybackCoordinator,
    cues: List<Cue> = emptyList(),
    bookmarks: List<BookmarkEntity> = emptyList(),
    subtitleOffsetMs: Long = 0L,
    onScrubPreview: (Long?) -> Unit = {},
    onSeekCommitted: (() -> Unit)? = null,
    onScrubbingChange: ((Boolean) -> Unit)? = null,
    lowPowerMotion: Boolean = false,
) {
    val timeline = playback.positionMs.collectAsStateWithLifecycle()
    val buffered = playback.bufferedMs.collectAsStateWithLifecycle()
    val draggingState = remember(track.id) { mutableStateOf<Long?>(null) }
    var fineBounds by remember(track.id) { mutableStateOf<LongRange?>(null) }
    val duration =
        state.durationMs.takeIf { state.trackId == track.id && it > 0 } ?: track.durationMs
    val positionProvider: () -> Long =
        remember(state.trackId, track.id, fallbackPosition) {
            { if (state.trackId == track.id) timeline.value else fallbackPosition }
        }
    val bufferedProvider: () -> Long =
        remember(state.trackId, track.id) {
            { if (state.trackId == track.id) buffered.value else 0L }
        }
    val clipStartMs = if (state.trackId == track.id) state.clipStartMs else 0L
    val bookmarkPositions =
        remember(bookmarks, clipStartMs, duration) {
            bookmarks.mapNotNull { bookmark ->
                val rel =
                    if (clipStartMs <= 0L) bookmark.positionMs
                    else bookmark.positionMs - clipStartMs
                rel.takeIf { it >= 0L && (duration <= 0L || it <= duration) }
            }
        }
    val previewCaptionProvider =
        rememberScrubCaptionProvider(cues, bookmarks, subtitleOffsetMs, clipStartMs)
    Column(Modifier.padding(horizontal = 18.dp)) {
        key(track.id) {
            PrecisionSeekBar(
                positionProvider = positionProvider,
                duration = duration,
                enabled = shownTrack != null && duration > 0,
                loopStart = state.loopStart.takeIf { it >= 0 } ?: markA,
                loopEnd = state.loopEnd,
                onPreview = {
                    draggingState.value = it
                    onScrubPreview(it)
                },
                onSeek = { pos ->
                    playback.seek(pos)
                    onSeekCommitted?.invoke()
                },
                playing = state.playing && state.trackId == track.id,
                bufferedProvider = bufferedProvider,
                bookmarkPositions = bookmarkPositions,
                onFineBounds = { fineBounds = it },
                previewCaptionProvider = previewCaptionProvider,
                onScrubbingChange = onScrubbingChange,
                lowPowerMotion = lowPowerMotion,
            )
        }
        TimelineLabels(positionProvider, draggingState, fineBounds, duration)
    }
}

@Composable
private fun TimelineLabels(
    positionProvider: () -> Long,
    draggingState: State<Long?>,
    fineBounds: LongRange?,
    duration: Long,
) {
    val ext = whispColors
    val displaySeconds by
        remember(positionProvider, draggingState) {
            derivedStateOf { (draggingState.value ?: positionProvider()).coerceAtLeast(0L) / 1000L }
        }
    val color = if (fineBounds != null) ext.accent.copy(alpha = 0.85f) else ext.textSecondary
    val style = MaterialTheme.typography.bodySmall.tnum
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            fineBounds?.let { clock(it.first) } ?: clock(displaySeconds * 1000L),
            color = color,
            style = style,
        )
        Text(fineBounds?.let { clock(it.last) } ?: clock(duration), color = color, style = style)
    }
}

private data class StatusPillSpec(
    val key: String,
    val text: String,
    val accent: Color,
    val onClick: () -> Unit,
)

@Composable
internal fun ActiveModifiersRow(
    state: PlaybackState,
    settings: Settings,
    trackOffsetMs: Long,
    markA: Long,
    effectiveSpeed: Float = state.speed,
    workVolumeDb: Float = 0f,
    onToggleBedsideDim: () -> Unit = {},
    onExtendTimerQuick: () -> Unit = {},
    onOpenPreferences: () -> Unit,
    onOpenSubtitleTune: () -> Unit,
    onOpenTimer: () -> Unit,
    onToggleInlineAb: () -> Unit,
    onToggleShuffle: () -> Unit,
) {
    val ext = whispColors
    val remainingMin = rememberRemainingTimerMinutes(state.timerEnd)
    val pills =
        remember(
            ext,
            effectiveSpeed,
            state.shuffleEnabled,
            settings.bedsideDimMode,
            settings.swapChannels,
            settings.nightDynamics,
            settings.highPassFilter,
            settings.monoAudio,
            settings.stereoBalance,
            settings.volumeGain,
            workVolumeDb,
            trackOffsetMs,
            state.loopStart,
            state.loopEnd,
            markA,
            state.timerEnd,
            remainingMin,
            state.timerStopAfterTrack,
        ) {
            buildList {
                if (settings.bedsideDimMode) {
                    add(StatusPillSpec("mod-bedside", "床头微光", ext.warm, onToggleBedsideDim))
                    if (state.timerEnd > 0L && remainingMin > 0) {
                        add(
                            StatusPillSpec(
                                "mod-extend-15",
                                "+15分",
                                ext.warm,
                                onExtendTimerQuick,
                            ),
                        )
                    }
                }
                if (abs(effectiveSpeed - 1f) > 0.01f)
                    add(
                        StatusPillSpec(
                            "mod-speed",
                            formatSpeedLabel(effectiveSpeed),
                            ext.accent,
                            onOpenPreferences,
                        ),
                    )
                if (state.shuffleEnabled)
                    add(StatusPillSpec("mod-shuffle", "随机", ext.secondaryAccent, onToggleShuffle))
                if (
                    settings.hasDspEffects ||
                        settings.volumeGain < 0.99f ||
                        abs(workVolumeDb) > 0.25f
                ) {
                    val label = buildList {
                        if (settings.swapChannels) add("声道反转")
                        if (settings.nightDynamics) add("夜间柔化")
                        if (settings.highPassFilter) add("低切")
                        if (settings.monoAudio) add("单声道")
                        if (abs(settings.stereoBalance) > 0.02f) add("声道平衡")
                        if (abs(workVolumeDb) > 0.25f) {
                            val db = workVolumeDb.roundToInt()
                            add(if (db > 0) "+${db}dB" else "${db}dB")
                        }
                        if (settings.volumeGain < 0.99f)
                            add("音量${(settings.volumeGain * 100f).roundToInt()}%")
                    }
                        .joinToString("·")
                    add(StatusPillSpec("mod-audio", label, ext.accent, onOpenPreferences))
                }
                if (trackOffsetMs != 0L) {
                    val sign = if (trackOffsetMs > 0) "+" else ""
                    add(
                        StatusPillSpec(
                            "mod-offset",
                            "字幕 $sign${trackOffsetMs}ms",
                            ext.secondaryAccent,
                            onOpenSubtitleTune,
                        ),
                    )
                }
                if (state.loopStart >= 0L || markA >= 0L) {
                    val text =
                        if (state.loopStart >= 0L)
                            "A–B ${clock(state.loopStart)}–${clock(state.loopEnd)}"
                        else "A ${clock(markA)}"
                    add(StatusPillSpec("mod-loop", text, ext.accent, onToggleInlineAb))
                }
                when {
                    state.timerEnd > 0L && remainingMin > 0 ->
                        add(
                            StatusPillSpec(
                                "mod-timer",
                                "定时 ${remainingMin}分",
                                ext.secondaryAccent,
                                onOpenTimer,
                            ),
                        )
                    state.timerStopAfterTrack ->
                        add(
                            StatusPillSpec(
                                "mod-stop-track",
                                "播完本曲停",
                                ext.secondaryAccent,
                                onOpenTimer,
                            ),
                        )
                }
            }
        }
    if (pills.isEmpty()) return
    LazyRow(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(pills, key = { it.key }) { pill -> StatusPill(pill.text, pill.accent, pill.onClick) }
    }
}

@Composable
internal fun PlayerErrorBanner(
    errorInfo: PlaybackErrorInfo,
    refreshingSource: Boolean,
    onRetry: () -> Unit,
    onRefreshSource: (() -> Unit)?,
) {
    val ext = whispColors
    WhispCardRow(
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        radius = 16.dp,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f),
        border = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
        padding = PaddingValues(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Icon(
            WhispIcons.Outlined.ErrorOutline,
            null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            errorInfo.message,
            style = MaterialTheme.typography.bodySmall,
            color = ext.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (errorInfo.canRefreshSource && onRefreshSource != null) {
            TextButton(
                onClick = onRefreshSource,
                enabled = !refreshingSource,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(if (refreshingSource) "刷新中" else "刷新地址")
            }
        }
        if (errorInfo.canRetry) {
            TextButton(
                onClick = onRetry,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text("重试", color = ext.accent)
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, accent: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier.heightIn(min = 48.dp)
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.clip(shape)
                .background(accent.copy(alpha = 0.14f))
                .border(0.5.dp, accent.copy(alpha = 0.34f), shape)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Text(text, color = accent, style = MaterialTheme.typography.labelSmall.tnum)
        }
    }
}

@Composable
internal fun InlineAbLoopBar(
    state: PlaybackState,
    markA: Long,
    lastCleared: LoopState?,
    enabled: Boolean,
    playback: PlaybackCoordinator,
    onSaveLoop: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    if (state.loopStart < 0L && markA < 0L && lastCleared != null) {
        WhispCardRow(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            radius = 16.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            padding = PaddingValues(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Text(
                "已退出循环 ${clock(lastCleared.startMs)}–${clock(lastCleared.endMs)}",
                style = MaterialTheme.typography.labelMedium.tnum,
                color = ext.textSecondary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                enabled = enabled,
                onClick = {
                    haptics.confirm()
                    playback.restoreLastClearedLoop()
                },
            ) {
                Text("恢复")
            }
            IconAction(
                WhispIcons.Outlined.Close,
                "关闭提示",
                ext.textSecondary,
                action = onClose,
            )
        }
        return
    }
    WhispCard(
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        radius = 16.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = ext.accent.copy(alpha = 0.30f),
        padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        spacing = 6.dp,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                when {
                    state.loopStart >= 0L ->
                        "A–B ${clock(state.loopStart)} – ${clock(state.loopEnd)}"
                    markA >= 0L -> "起点 A ${clock(markA)}"
                    else -> "A–B 循环"
                },
                style = MaterialTheme.typography.labelLarge.tnum,
                color = ext.accent,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (enabled && state.loopStart >= 0L && onSaveLoop != null) {
                IconAction(
                    WhispIcons.Outlined.BookmarkAdd,
                    "存为循环片段",
                    ext.accent,
                    haptic = HapticKind.Tick,
                    action = onSaveLoop,
                )
            }
            IconAction(
                WhispIcons.Outlined.Close,
                "关闭 A–B 条",
                ext.textSecondary,
                haptic = HapticKind.Tick,
            ) {
                playback.clearLoop()
                onClose()
            }
        }
        if (state.loopStart >= 0L) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SmallStepButton("A−0.5s", enabled = enabled) {
                    haptics.tick()
                    playback.adjustLoop(deltaStartMs = -500L, preview = true)
                }
                SmallStepButton("A+0.5s", enabled = enabled) {
                    haptics.tick()
                    playback.adjustLoop(deltaStartMs = 500L, preview = true)
                }
                SmallStepButton("B−0.5s", enabled = enabled) {
                    haptics.tick()
                    playback.adjustLoop(deltaEndMs = -500L, preview = true)
                }
                SmallStepButton("B+0.5s", enabled = enabled) {
                    haptics.tick()
                    playback.adjustLoop(deltaEndMs = 500L, preview = true)
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        playback.markLoopStart()
                        haptics.tick()
                    },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(if (markA >= 0L) "重设 A" else "设起点 A", fontSize = 13.sp)
                }
                Button(
                    onClick = { if (playback.markLoopEnd()) haptics.confirm() },
                    enabled = enabled && markA >= 0L,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("设终点 B", fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun SmallStepButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val ext = whispColors
    Box(
        Modifier.heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(ext.accent.copy(alpha = if (enabled) 0.14f else 0.06f))
            .clickable(
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.tnum,
            color = if (enabled) ext.textPrimary else ext.textSecondary.copy(alpha = 0.5f),
        )
    }
}

@Composable
private fun UtilityActionSlot(
    badgeText: String? = null,
    showDot: Boolean = false,
    content: @Composable () -> Unit,
) {
    val ext = whispColors
    Box(contentAlignment = Alignment.Center) {
        content()
        if (badgeText != null) {
            Text(
                badgeText,
                style = MaterialTheme.typography.labelSmall.tnum,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                color = ext.onAccent,
                modifier =
                    Modifier.align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = 4.dp)
                        .clip(CircleShape)
                        .background(ext.accent)
                        .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        } else if (showDot) {
            Box(
                Modifier.align(Alignment.TopEnd)
                    .offset(x = (-8).dp, y = 10.dp)
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(ext.accent),
            )
        }
    }
}

@Composable
private fun LiveSubtitleTeaserPill(
    playback: PlaybackCoordinator,
    subtitles: PlayerSubtitleViewState,
    isActiveTrack: Boolean,
    allowEmbeddedSubtitle: Boolean,
    fallbackPosition: Long = 0L,
    clipStartMs: Long = 0L,
    onOpenSubtitles: () -> Unit,
) {
    // Isolate 10Hz positionMs collection inside this leaf pill so cover-focus mode never
    // recomposes PlayerControls or SwipeableCoverArtwork on timeline ticks.
    val timeline = playback.positionMs.collectAsStateWithLifecycle()
    val teaserText by
        remember(
            subtitles.cues,
            subtitles.trackOffsetMs,
            subtitles.embeddedSubtitle,
            isActiveTrack,
            allowEmbeddedSubtitle,
            fallbackPosition,
            clipStartMs,
        ) {
            derivedStateOf {
                if (subtitles.cues.isNotEmpty()) {
                    val pos = if (isActiveTrack) timeline.value + clipStartMs else fallbackPosition
                    val idx =
                        SubtitleTimeline.current(
                            subtitles.cues,
                            pos - subtitles.trackOffsetMs,
                        )
                    subtitles.cues.getOrNull(idx)?.text
                } else if (isActiveTrack && allowEmbeddedSubtitle) {
                    subtitles.embeddedSubtitle.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }
    SubtitleTeaserPillSurface(text = teaserText, onClick = onOpenSubtitles)
}

@Composable
internal fun PlayerControls(
    detail: WorkDetails,
    track: TrackEntity,
    coverImage: WhispImage?,
    state: PlaybackState,
    shownTrack: TrackEntity?,
    opening: String?,
    subtitles: PlayerSubtitleViewState,
    trackBookmarks: List<BookmarkEntity>,
    settings: Settings,
    markA: Long,
    lastClearedLoop: LoopState?,
    inlineAbBar: Boolean,
    fallbackPosition: Long,
    hasQueue: Boolean,
    coverFocusMode: Boolean,
    showTrackHeader: Boolean,
    showScript: Boolean,
    scripts: List<AttachmentEntity>,
    preferredScriptId: String?,
    video: Boolean,
    refreshingSource: Boolean,
    graph: AppGraph,
    playback: PlaybackCoordinator,
    actions: PlayerSheetActions,
    modifier: Modifier,
    dismissDragModifier: Modifier,
    hasAnySubtitles: Boolean = false,
    onSwitchToSubtitles: (() -> Unit)? = null,
) {
    val ext = whispColors
    val repeatIcon =
        if (state.repeatMode == Player.REPEAT_MODE_ONE) WhispIcons.Outlined.RepeatOne
        else WhispIcons.Outlined.Repeat
    val repeatLabel =
        when (state.repeatMode) {
            Player.REPEAT_MODE_ALL -> stringResource(R.string.action_repeat_all)
            Player.REPEAT_MODE_ONE -> stringResource(R.string.action_repeat_one)
            else -> stringResource(R.string.action_repeat_off)
        }
    val reduced = LocalReducedMotion.current
    val amoled = LocalAmoledBlack.current
    val haptics = rememberWhispHaptics()
    val remainingTimerMin = rememberRemainingTimerMinutes(state.timerEnd)
    // Store scrub preview in a MutableState box passed down without reading .value here,
    // preventing 60-120Hz recomposition of the entire PlayerControls tree during seeks.
    val scrubPreviewState = remember(track.id) { mutableStateOf<Long?>(null) }

    val clipStartMs = if (state.trackId == track.id) state.clipStartMs else 0L
    val effectiveSpeed = if (shownTrack != null) state.speed else settings.playbackSpeed

    fun jumpCue(delta: Int) {
        if (subtitles.cues.isEmpty() || shownTrack == null) return
        val adjusted = playback.currentPosition() + clipStartMs - subtitles.trackOffsetMs
        val targetIndex =
            if (delta > 0 && adjusted < subtitles.cues.first().startMs) {
                0
            } else {
                val current = SubtitleTimeline.anchor(subtitles.cues, adjusted.coerceAtLeast(0L))
                (current + delta).coerceIn(0, subtitles.cues.lastIndex)
            }
        actions.onDirectSeekCue(subtitles.cues[targetIndex])
    }

    Column(modifier) {
        if (showTrackHeader) {
            Row(
                Modifier.fillMaxWidth()
                    .then(dismissDragModifier)
                    .padding(start = 24.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    (if (track.order < 9999) "%02d · ".format(track.order) else "") + track.title,
                    style = MaterialTheme.typography.titleMedium.tnum,
                    color = ext.textPrimary.copy(alpha = 0.92f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                actions.onToggleFavorite?.let { onToggleFavorite ->
                    IconAction(
                        if (detail.work.favorite) WhispIcons.Filled.Favorite
                        else WhispIcons.Outlined.FavoriteBorder,
                        if (detail.work.favorite) "取消收藏"
                        else stringResource(R.string.action_favorite),
                        if (detail.work.favorite) ext.accent else ext.textSecondary,
                        feedback = true,
                        action = onToggleFavorite,
                    )
                }
            }
        }
        when {
            showScript && scripts.isNotEmpty() ->
                EmbeddedScriptPane(
                    scripts = scripts,
                    preferredId = preferredScriptId,
                    graph = graph,
                    encoding = settings.textEncoding,
                    fontSizeSp = settings.subtitleSize,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            coverFocusMode -> {
                CoverFocusPane(
                    detail = detail,
                    track = track,
                    coverImage = coverImage,
                    video = video,
                    playing = state.playing,
                    hasNext = opening == null && state.hasNext,
                    hasPrevious = opening == null && (state.hasPrevious || shownTrack != null),
                    onSkipNext = playback::next,
                    onSkipPrevious = playback::previous,
                    dismissDragModifier = dismissDragModifier,
                    onToggleFavorite = actions.onToggleFavorite,
                    onOpenWorkDetail = actions.onOpenWorkDetail,
                    onAmbientPalette = actions.onAmbientPalette,
                    onOpenSubtitles = if (hasAnySubtitles) onSwitchToSubtitles else null,
                    subtitleTeaserContent =
                        if (hasAnySubtitles && onSwitchToSubtitles != null) {
                            {
                                LiveSubtitleTeaserPill(
                                    playback = playback,
                                    subtitles = subtitles,
                                    isActiveTrack = shownTrack != null,
                                    allowEmbeddedSubtitle = track.subtitleId == null,
                                    fallbackPosition = fallbackPosition,
                                    clipStartMs = clipStartMs,
                                    onOpenSubtitles = onSwitchToSubtitles,
                                )
                            }
                        } else null,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            else ->
                PlayerSubtitles(
                    track = track,
                    activeTrackId = state.trackId,
                    subtitles = subtitles,
                    subtitleSize = settings.subtitleSize,
                    fallbackPosition = fallbackPosition,
                    scrubPreviewState = scrubPreviewState,
                    playback = playback,
                    onDirectSeek = actions.onDirectSeekCue,
                    onLongPress = actions.onLongPressSubtitle,
                    alignLeft = settings.subtitleAlignLeft,
                    clipStartMs = clipStartMs,
                    onOpenSearch = actions.onOpenSubtitleSearch,
                    onOpenTune = actions.onOpenSubtitleTune,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
        }
        Column(
            Modifier.fillMaxWidth()
                .animateContentSize(
                    if (reduced) snap()
                    else
                        spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                ),
        ) {
            if (state.failed) {
                PlayerErrorBanner(
                    errorInfo = state.errorInfo ?: PlaybackErrorInfo("播放失败，请检查文件授权或网络连接"),
                    refreshingSource = refreshingSource,
                    onRetry = playback::retryPlayback,
                    onRefreshSource = actions.onRefreshOnlineWork,
                )
            }
            if (inlineAbBar || lastClearedLoop != null) {
                InlineAbLoopBar(
                    state = state,
                    markA = markA,
                    lastCleared = lastClearedLoop,
                    enabled = shownTrack != null,
                    playback = playback,
                    onSaveLoop = actions.onSaveLoopAsBookmark,
                    onClose = actions.onCloseInlineAb,
                )
            } else {
                ActiveModifiersRow(
                    state = state,
                    settings = settings,
                    trackOffsetMs = subtitles.trackOffsetMs,
                    markA = markA,
                    effectiveSpeed = effectiveSpeed,
                    workVolumeDb = detail.work.volumeOffsetDb,
                    onToggleBedsideDim = actions.onToggleBedsideDim,
                    onExtendTimerQuick = actions.onExtendTimerQuick,
                    onOpenPreferences = actions.onOpenPreferences,
                    onOpenSubtitleTune = actions.onOpenSubtitleTune,
                    onOpenTimer = actions.onOpenTimer,
                    onToggleInlineAb = actions.onToggleInlineAb,
                    onToggleShuffle = playback::toggleShuffle,
                )
            }
        }
        PlayerTimeline(
            track = track,
            state = state,
            shownTrack = shownTrack,
            markA = markA,
            fallbackPosition = fallbackPosition,
            playback = playback,
            cues = subtitles.cues,
            bookmarks = trackBookmarks,
            subtitleOffsetMs = subtitles.trackOffsetMs,
            onScrubPreview = { scrubPreviewState.value = it },
            onSeekCommitted = actions.onFollowSubtitles,
            lowPowerMotion = settings.bedsideDimMode,
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            IconAction(
                WhispIcons.Outlined.SkipPrevious,
                stringResource(R.string.action_previous_track),
                enabled = opening == null && (state.hasPrevious || shownTrack != null),
                haptic = HapticKind.Tick,
                action = playback::previous,
            )
            val rewindLabel = stringResource(R.string.action_rewind_seconds, settings.skipSeconds)
            SkipActionButton(
                seconds = settings.skipSeconds,
                forward = false,
                enabled = shownTrack != null,
                contentDescription = rewindLabel,
                onClickLabel = rewindLabel,
                onLongClickLabel = if (subtitles.cues.isNotEmpty()) "上一句字幕" else null,
                onLongClick = if (subtitles.cues.isNotEmpty()) ({ jumpCue(-1) }) else null,
                onClick = { playback.skip(-settings.skipSeconds * 1000L) },
            )
            Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val scaleState =
                    animateFloatAsState(
                        if (pressed && !reduced) .92f else 1f,
                        if (reduced) snap()
                        else
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessHigh,
                            ),
                        label = "play-press",
                    )
                val playCornerRadius by
                    animateDpAsState(
                        targetValue = if (state.playWhenReady) 20.dp else 32.dp,
                        animationSpec =
                            if (reduced) snap()
                            else
                                spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium,
                                ),
                        label = "play-shape-morph",
                    )
                FilledIconButton(
                    onClick = {
                        haptics.confirm()
                        playback.togglePlay()
                    },
                    modifier =
                        Modifier.size(64.dp).graphicsLayer {
                            val s = scaleState.value
                            scaleX = s
                            scaleY = s
                        },
                    shape = RoundedCornerShape(playCornerRadius),
                    interactionSource = interaction,
                    colors =
                        if (amoled)
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = ext.accentContainer,
                                contentColor = ext.accent,
                            )
                        else
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = ext.accent,
                                contentColor = ext.onAccent,
                            ),
                ) {
                    AnimatedContent(
                        targetState = state.playWhenReady,
                        transitionSpec = {
                            if (reduced) fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                            else fadeIn(tween(120)) togetherWith fadeOut(tween(90))
                        },
                        label = "play-pause-icon",
                    ) { playing ->
                        Icon(
                            if (playing) WhispIcons.Filled.Pause else WhispIcons.Filled.PlayArrow,
                            playControlLabel(state),
                            Modifier.size(32.dp),
                        )
                    }
                }
                if (state.buffering || opening != null) {
                    CircularProgressIndicator(
                        Modifier.size(72.dp),
                        color = ext.accent,
                        trackColor = ext.accent.copy(alpha = 0.18f),
                        strokeWidth = 2.5.dp,
                    )
                }
            }
            val forwardLabel = stringResource(R.string.action_forward_seconds, settings.skipSeconds)
            SkipActionButton(
                seconds = settings.skipSeconds,
                forward = true,
                enabled = shownTrack != null,
                contentDescription = forwardLabel,
                onClickLabel = forwardLabel,
                onLongClickLabel = if (subtitles.cues.isNotEmpty()) "下一句字幕" else null,
                onLongClick = if (subtitles.cues.isNotEmpty()) ({ jumpCue(1) }) else null,
                onClick = { playback.skip(settings.skipSeconds * 1000L) },
            )
            IconAction(
                WhispIcons.Outlined.SkipNext,
                stringResource(R.string.action_next_track),
                enabled = opening == null && state.hasNext,
                haptic = HapticKind.Tick,
                action = playback::next,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UtilityActionSlot(showDot = state.shuffleEnabled) {
                IconAction(
                    WhispIcons.AutoMirrored.Outlined.QueueMusic,
                    stringResource(R.string.action_queue),
                    if (state.shuffleEnabled) ext.accent else ext.textSecondary,
                    enabled = opening == null && hasQueue,
                    haptic = HapticKind.Tick,
                    stateDescription = if (state.shuffleEnabled) "随机播放已开启" else null,
                    action = actions.onOpenQueue,
                )
            }
            UtilityActionSlot(showDot = state.repeatMode != Player.REPEAT_MODE_OFF) {
                IconAction(
                    repeatIcon,
                    repeatLabel,
                    if (state.repeatMode != Player.REPEAT_MODE_OFF) ext.accent
                    else ext.textSecondary,
                    enabled = shownTrack != null,
                    haptic = HapticKind.Tick,
                    action = playback::cycleRepeatMode,
                )
            }
            UtilityActionSlot(showDot = state.loopStart >= 0 || markA >= 0) {
                IconAction(
                    WhispIcons.Outlined.Bookmarks,
                    stringResource(R.string.action_fragments),
                    if (state.loopStart >= 0 || markA >= 0) ext.accent else ext.textSecondary,
                    haptic = HapticKind.Tick,
                    stateDescription =
                        when {
                            state.loopStart >= 0 -> "片段循环已开启"
                            markA >= 0 -> "已标记起点"
                            else -> null
                        },
                    action = actions.onOpenFragments,
                )
            }
            UtilityActionSlot(
                badgeText =
                    when {
                        state.timerEnd > 0L && remainingTimerMin > 0 -> "${remainingTimerMin}m"
                        state.timerStopAfterTrack -> "曲末"
                        else -> null
                    },
            ) {
                IconAction(
                    WhispIcons.Outlined.Bedtime,
                    stringResource(R.string.action_sleep_timer),
                    if (state.timerEnd > 0 || state.timerStopAfterTrack) ext.accent
                    else ext.textSecondary,
                    haptic = HapticKind.Tick,
                    stateDescription =
                        if (state.timerEnd > 0 || state.timerStopAfterTrack) "定时停止已开启" else null,
                    action = actions.onOpenTimer,
                )
            }
            val speedActive = abs(effectiveSpeed - 1f) > 0.01f
            UtilityActionSlot(
                badgeText = if (speedActive) formatSpeedLabel(effectiveSpeed) else null,
                showDot = !speedActive && settings.hasDspEffects,
            ) {
                IconAction(
                    WhispIcons.Outlined.MoreHoriz,
                    stringResource(R.string.action_more_playback),
                    if (speedActive || settings.hasDspEffects) ext.accent else ext.textSecondary,
                    haptic = HapticKind.Tick,
                    stateDescription =
                        if (speedActive || settings.hasDspEffects) "已启用倍速或音效调节" else null,
                    action = actions.onOpenMore,
                )
            }
        }
    }
}
