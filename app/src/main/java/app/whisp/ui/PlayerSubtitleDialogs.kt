// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.whisp.data.*
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private val SubtitleAlignOptions = listOf(true to "左对齐", false to "居中")

@Composable
internal fun SubtitleActionSheet(
    cue: Cue,
    displayStartMs: Long = cue.startMs,
    subtitleSize: Int,
    canSeek: Boolean,
    onPlayFromHere: () -> Unit,
    onSaveCue: () -> Unit,
    onMarkLoopStart: () -> Unit,
    onLoopCue: (() -> Unit)?,
    onCopyCue: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            WhispCard(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                radius = 18.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                padding = PaddingValues(16.dp),
                spacing = 6.dp,
            ) {
                Text(
                    clock(displayStartMs),
                    style = MaterialTheme.typography.labelMedium.tnum,
                    color = ext.accent,
                )
                Text(
                    cue.text,
                    color = ext.textPrimary,
                    fontSize = subtitleSize.sp,
                    lineHeight = (subtitleSize + 10).sp,
                    modifier =
                        Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                )
            }
            Spacer(Modifier.height(6.dp))
            @Composable
            fun row(
                icon: ImageVector,
                title: String,
                enabled: Boolean = true,
                action: () -> Unit,
            ) {
                WhispSheetRow(icon = icon, title = title, enabled = enabled) {
                    action()
                    dismiss()
                }
            }
            row(WhispIcons.Outlined.PlayArrow, "从这里播放", true, onPlayFromHere)
            row(WhispIcons.Outlined.BookmarkAdd, "保存这句", action = onSaveCue)
            row(WhispIcons.Outlined.Flag, "设为 A–B 起点", canSeek, onMarkLoopStart)
            onLoopCue?.let { row(WhispIcons.Outlined.RepeatOne, "单句循环", canSeek, it) }
            row(WhispIcons.Outlined.ContentCopy, "复制台词", action = onCopyCue)
            Spacer(Modifier.navigationBarsPadding().height(8.dp))
        }
    }
}

@Composable
internal fun LiveSubtitleTuneOverlay(
    settings: Settings,
    trackOffsetMs: Long,
    onTrackOffsetChange: ((Long) -> Unit)?,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    trackKey: Any? = Unit,
    hasCandidates: Boolean = false,
    canSearchSubtitles: Boolean = true,
    onOpenPicker: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    Column(
        modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = false) { isTraversalGroup = true }
            .pointerInput(Unit) {}
            .whispGlassSurface(
                shape = shape,
                tint =
                    if (ext.isDark)
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                borderColor = ext.accent.copy(alpha = 0.28f),
            )
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "字幕实时微调",
                style = MaterialTheme.typography.titleMedium,
                color = ext.textPrimary,
                modifier = Modifier.weight(1f),
            )
            if (canSearchSubtitles) {
                IconAction(
                    WhispIcons.Outlined.Search,
                    "搜索台词",
                    ext.textSecondary,
                    haptic = HapticKind.Tick,
                ) {
                    onClose()
                    onOpenSearch()
                }
            }
            if (hasCandidates) {
                IconAction(
                    WhispIcons.Outlined.Translate,
                    "切换字幕与双语",
                    ext.textSecondary,
                    haptic = HapticKind.Tick,
                ) {
                    onClose()
                    onOpenPicker()
                }
            }
            TextButton(onClick = onClose) { Text("完成", fontWeight = FontWeight.SemiBold) }
        }
        onTrackOffsetChange?.let {
            SubtitleOffsetStepper(trackOffsetMs, it, label = "本曲偏移", trackKey = trackKey)
        }
        var previewSubSize by
            remember(settings.subtitleSize) { mutableIntStateOf(settings.subtitleSize) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "字号",
                style = MaterialTheme.typography.labelLarge,
                color = ext.textSecondary,
                modifier = Modifier.width(44.dp),
            )
            Box(Modifier.weight(1f)) {
                SyncedSlider(
                    value = settings.subtitleSize.toFloat(),
                    range = 16f..30f,
                    steps = 13,
                    onPreview = { previewSubSize = it.roundToInt() },
                ) { value ->
                    onUpdateSettings { it.copy(subtitleSize = value.roundToInt()) }
                }
            }
            Text(
                "${previewSubSize}sp",
                style = MaterialTheme.typography.labelMedium.tnum,
                color = ext.accent,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "排版",
                style = MaterialTheme.typography.labelLarge,
                color = ext.textSecondary,
                modifier = Modifier.width(44.dp),
            )
            WhispSegmentedRow(
                options = SubtitleAlignOptions,
                selected = SubtitleAlignOptions.first { it.first == settings.subtitleAlignLeft },
                onSelect = { (alignLeft, _) ->
                    onUpdateSettings { it.copy(subtitleAlignLeft = alignLeft) }
                },
                label = { it.second },
                modifier = Modifier.weight(1f),
            )
        }
        EncodingChips(
            selected = settings.textEncoding,
            onSelect = { encoding ->
                haptics.tick()
                onUpdateSettings { it.copy(textEncoding = encoding) }
            },
        )
    }
}

@Composable
internal fun SubtitlePickerSheet(
    candidates: List<AttachmentEntity>,
    activePrimaryId: String?,
    activeSecondaryId: String?,
    hasOverride: Boolean,
    onSelect: (primaryId: String?, secondaryId: String?) -> Unit,
    onResetAuto: () -> Unit,
    onImportExternal: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    val haptics = rememberWhispHaptics()
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 6.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "字幕轨与双语",
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.weight(1f),
            )
            if (hasOverride) {
                TextButton(
                    onClick = {
                        haptics.tick()
                        onResetAuto()
                        dismiss()
                    },
                ) {
                    Text("恢复自动")
                }
            }
        }
        if (onImportExternal != null) {
            WhispSheetRow(
                icon = WhispIcons.Outlined.FileUpload,
                title = "从本地导入外挂字幕",
                subtitle = "支持 .vtt / .srt / .lrc / .ass，导入后永久绑定本作品",
                onClick = {
                    dismiss()
                    onImportExternal()
                },
            )
        }
        if (candidates.isEmpty()) {
            Text(
                "当前作品暂无内置字幕，可点击上方从本机导入",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            Spacer(Modifier.navigationBarsPadding().height(8.dp))
        } else {
            Text(
                "点选设为主字幕；点右侧「双语」可叠加第二语言对照",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp).navigationBarsPadding()) {
                items(candidates, key = { it.id }) { item ->
                    val isPrimary = item.id == activePrimaryId
                    val isSecondary = item.id == activeSecondaryId
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                haptics.tick()
                                val nextSecondary =
                                    if (activeSecondaryId == item.id) null else activeSecondaryId
                                onSelect(item.id, nextSecondary)
                            }
                            .padding(horizontal = 24.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                item.fileName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isPrimary) ext.accent else ext.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val folder = item.relativePath.substringBeforeLast('/', "")
                            if (folder.isNotBlank()) {
                                Text(
                                    folder,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (isPrimary) {
                            Text(
                                "主字幕",
                                style = MaterialTheme.typography.labelMedium,
                                color = ext.accent,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                        } else if (activePrimaryId != null) {
                            FilterChip(
                                selected = isSecondary,
                                onClick = {
                                    haptics.tick()
                                    onSelect(activePrimaryId, if (isSecondary) null else item.id)
                                },
                                label = {
                                    Text(
                                        if (isSecondary) "副字幕 ✓" else "双语",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private val SearchScopeOptions = listOf(false to "当前曲目", true to "整部作品")

@Composable
internal fun SubtitleSearchSheet(
    cues: List<DisplayCue>,
    offsetMs: Long,
    workId: String = "",
    onJump: (Cue) -> Unit,
    onSearchWork: (suspend (String) -> List<WorkSubtitleMatch>)? = null,
    onJumpTrack: ((TrackEntity, Cue) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val ext = whispColors
    var query by remember { mutableStateOf("") }
    var searchAllTracks by remember { mutableStateOf(false) }
    var workMatches by remember(workId) { mutableStateOf<List<WorkSubtitleMatch>>(emptyList()) }
    var workSearchError by remember(workId) { mutableStateOf<String?>(null) }
    var searchingWork by remember(workId) { mutableStateOf(false) }
    val haptics = rememberWhispHaptics()
    val matches =
        remember(cues, query) {
            val q = query.trim()
            if (q.isEmpty()) cues.take(50)
            else
                cues.filter { cue ->
                    cue.text.contains(q, ignoreCase = true) ||
                        cue.secondaryText?.contains(q, ignoreCase = true) == true
                }
        }
    val currentOnSearchWork by rememberUpdatedState(onSearchWork)
    val hasWorkSearch = onSearchWork != null
    LaunchedEffect(workId, searchAllTracks, query, hasWorkSearch) {
        val q = query.trim()
        val searchFn = currentOnSearchWork
        if (!searchAllTracks || searchFn == null || q.isEmpty()) {
            workMatches = emptyList()
            workSearchError = null
            searchingWork = false
            return@LaunchedEffect
        }
        searchingWork = true
        workSearchError = null
        delay(220L)
        try {
            workMatches = searchFn(q)
            workSearchError = null
            searchingWork = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            workMatches = emptyList()
            workSearchError = e.message?.takeIf(String::isNotBlank) ?: "跨曲检索失败，请检查来源连接"
            searchingWork = false
        }
    }
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Text(
                "搜索台词",
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            )
            if (onSearchWork != null && onJumpTrack != null) {
                WhispSegmentedRow(
                    options = SearchScopeOptions,
                    selected = SearchScopeOptions.first { it.first == searchAllTracks },
                    onSelect = { (all, _) -> searchAllTracks = all },
                    label = { it.second },
                    modifier = Modifier.padding(bottom = 6.dp),
                    tickHaptic = false,
                )
            }
            WhispSearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = if (searchAllTracks) "输入关键词搜索整部作品字幕" else "输入台词关键词",
                modifier = Modifier.padding(vertical = 6.dp),
            )
            @Composable
            fun EmptyMessage(text: String) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ext.textSecondary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 20.dp),
                )
            }
            if (searchAllTracks) {
                when {
                    query.isBlank() -> EmptyMessage("输入关键词即可跨曲检索整部作品的字幕")
                    searchingWork ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), Alignment.Center) {
                            CircularProgressIndicator(
                                Modifier.size(24.dp),
                                color = ext.accent,
                                strokeWidth = 2.dp,
                            )
                        }
                    workSearchError != null -> EmptyMessage(workSearchError!!)
                    workMatches.isEmpty() -> EmptyMessage("整部作品中未找到匹配台词")
                    else ->
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                            items(
                                workMatches.size,
                                key = {
                                    "${workMatches[it].track.id}_${workMatches[it].cue.startMs}_$it"
                                },
                            ) { idx ->
                                val hit = workMatches[idx]
                                SubtitleHitRow(
                                    timeMs = (hit.cue.startMs + hit.offsetMs).coerceAtLeast(0L),
                                    primaryText = hit.cue.text,
                                    eyebrow = hit.track.title,
                                ) {
                                    haptics.tick()
                                    onJumpTrack?.invoke(hit.track, hit.cue)
                                    dismiss()
                                }
                            }
                        }
                }
            } else if (matches.isEmpty()) {
                EmptyMessage("未找到匹配台词")
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    items(matches.size, key = { "${matches[it].startMs}_$it" }) { idx ->
                        val item = matches[idx]
                        SubtitleHitRow(
                            timeMs = (item.startMs + offsetMs).coerceAtLeast(0L),
                            primaryText = item.text,
                            secondaryText = item.secondaryText,
                        ) {
                            haptics.tick()
                            onJump(item.toCue())
                            dismiss()
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun SubtitleHitRow(
    timeMs: Long,
    primaryText: String,
    eyebrow: String? = null,
    secondaryText: String? = null,
    onClick: () -> Unit,
) {
    val ext = whispColors
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            clock(timeMs),
            style = MaterialTheme.typography.labelMedium.tnum,
            color = ext.accent,
            modifier = Modifier.width(58.dp).padding(top = 2.dp),
        )
        Column(Modifier.weight(1f)) {
            eyebrow?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                primaryText,
                style = MaterialTheme.typography.bodyMedium,
                color = ext.textPrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = if (eyebrow != null) Modifier.padding(top = 2.dp) else Modifier,
            )
            secondaryText?.let { sub ->
                Text(
                    sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
