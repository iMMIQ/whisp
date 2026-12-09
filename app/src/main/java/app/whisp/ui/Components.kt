// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.LibraryLayout
import app.whisp.data.StorageUsage
import app.whisp.data.TextEncoding
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

@Composable
internal fun WhispSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onClear: (() -> Unit)? = null,
    onSubmit: (() -> Unit)? = null,
    clearLabel: String = "清空搜索",
    submitLabel: String = "搜索",
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Cream, fontSize = 15.sp),
        placeholder = { Text(placeholder, color = Muted.copy(alpha = 0.8f), fontSize = 15.sp) },
        leadingIcon = {
            Icon(WhispIcons.Outlined.Search, null, tint = Muted, modifier = Modifier.size(20.dp))
        },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (value.isNotEmpty()) {
                    IconAction(WhispIcons.Outlined.Close, clearLabel, Muted) {
                        if (onClear != null) onClear() else onValueChange("")
                    }
                }
                if (onSubmit != null) {
                    IconAction(WhispIcons.Outlined.Search, submitLabel, Rose, action = onSubmit)
                }
            }
        },
        colors =
            OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                focusedBorderColor = Rose.copy(alpha = 0.7f),
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                cursorColor = Rose,
            ),
        keyboardOptions =
            if (onSubmit != null) KeyboardOptions(imeAction = ImeAction.Search)
            else KeyboardOptions.Default,
        keyboardActions =
            if (onSubmit != null) KeyboardActions(onSearch = { onSubmit() })
            else KeyboardActions.Default,
    )
}

@Composable
internal fun <T> WhispTabBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val reduced = LocalReducedMotion.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (value, label) ->
                val isSelected = selected == value
                val bg by
                    animateColorAsState(
                        if (isSelected) Rose.copy(alpha = 0.16f) else Color.Transparent,
                        tween(if (reduced) 0 else 160),
                        label = "tab-bg",
                    )
                val fg by
                    animateColorAsState(
                        if (isSelected) Rose else Muted,
                        tween(if (reduced) 0 else 160),
                        label = "tab-fg",
                    )
                val border by
                    animateColorAsState(
                        if (isSelected) Rose.copy(alpha = 0.30f) else Color.Transparent,
                        tween(if (reduced) 0 else 160),
                        label = "tab-border",
                    )
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(bg)
                        .border(0.5.dp, border, RoundedCornerShape(999.dp))
                        .clickable { onSelect(value) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        color = fg,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
        trailing?.invoke()
    }
}

@Composable
internal fun WhispEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = Rose.copy(alpha = 0.85f), modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = Cream,
            textAlign = TextAlign.Center,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = Muted,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Spacer(Modifier.height(20.dp))
            action()
        }
    }
}

@Composable
internal fun WhispSheetRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    tint: Color = Rose,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(
                    if (enabled) tint.copy(alpha = 0.14f)
                    else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                null,
                tint = if (enabled) tint else Muted.copy(alpha = 0.4f),
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) Cream else Cream.copy(alpha = 0.4f),
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) Muted else Muted.copy(alpha = 0.4f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            WhispIcons.Outlined.ChevronRight,
            null,
            tint = if (enabled) Muted.copy(alpha = 0.7f) else Muted.copy(alpha = 0.25f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
internal fun WhispToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    tag: String? = null,
    enabled: Boolean = true,
) {
    val haptics = rememberWhispHaptics()
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { next ->
                    haptics.tick()
                    onCheckedChange(next)
                },
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) Cream else Cream.copy(alpha = 0.45f),
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun WhispConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    destructive: Boolean = true,
    busy: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title, color = Cream) },
        text = { Text(message, color = Muted) },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onConfirm) {
                Text(
                    confirmLabel,
                    color = if (destructive) MaterialTheme.colorScheme.error else Rose,
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
internal fun IconAction(
    icon: ImageVector,
    label: String,
    tint: Color = Cream,
    enabled: Boolean = true,
    feedback: Boolean = false,
    haptic: HapticKind = if (feedback) HapticKind.Confirm else HapticKind.None,
    action: () -> Unit,
) {
    val haptics = rememberWhispHaptics()
    val backdrop = LocalCoverControls.current
    IconButton(
        onClick = {
            when (haptic) {
                HapticKind.Confirm -> haptics.confirm()
                HapticKind.Tick -> haptics.tick()
                HapticKind.None -> Unit
            }
            action()
        },
        enabled = enabled,
        modifier =
            if (backdrop)
                Modifier.padding(2.dp)
                    .clip(CircleShape)
                    .background(Ink.copy(alpha = .46f))
                    .border(0.5.dp, Cream.copy(alpha = 0.12f), CircleShape)
            else Modifier,
    ) {
        Icon(icon, label, tint = if (enabled) tint else tint.copy(alpha = .35f))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhispSheet(
    onDismissRequest: () -> Unit,
    dismissible: Boolean = true,
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
) {
    val currentDismissible by rememberUpdatedState(dismissible)
    val sheet =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            confirmValueChange = { target -> target != SheetValue.Hidden || currentDismissible },
        )
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val dismiss = {
        if (!closing) {
            closing = true
            scope.launch {
                try {
                    sheet.hide()
                    if (!sheet.isVisible) onDismissRequest()
                } finally {
                    closing = false
                }
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = { if (currentDismissible) onDismissRequest() },
        sheetState = sheet,
        sheetGesturesEnabled = dismissible,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = Cream,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Muted.copy(alpha = 0.45f)) },
    ) {
        content(dismiss)
    }
}

@Composable
internal fun SyncedSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChange: (Float) -> Unit,
) {
    key(range.start, range.endInclusive, steps) {
        val sliderState = rememberSliderState(value = value, trackRange = range, steps = steps)
        sliderState.value = value.coerceIn(range.start, range.endInclusive)
        Slider(state = sliderState, onValueChange = onValueChange)
    }
}

@Composable
internal fun EncodingChips(
    selected: String,
    onSelect: (String) -> Unit,
    horizontalPadding: Dp = 0.dp,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(TextEncoding.supported, key = { it }) { candidate ->
            FilterChip(
                selected = selected == candidate,
                onClick = { onSelect(candidate) },
                label = {
                    Text(
                        if (candidate == TextEncoding.AUTO)
                            stringResource(R.string.label_encoding_auto)
                        else candidate,
                        fontSize = 13.sp,
                    )
                },
            )
        }
    }
}

internal fun clock(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    else String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
}

internal fun shortTitle(title: String): String {
    val trimmed = title.trim()
    val body =
        if ('～' in trimmed && !trimmed.startsWith('～')) trimmed.substringAfter('～') else trimmed
    return body.trim(' ', '～', '~', '【', '】', '「', '」', '『', '』')
}

/** Splits large script/attachment text into paragraph-aligned chunks for LazyColumn rendering. */
internal fun chunkLongText(text: String, maxChunkChars: Int = 1200): List<String> {
    if (text.isEmpty()) return emptyList()
    if (text.length <= maxChunkChars) return listOf(text)
    val chunks = mutableListOf<String>()
    val current = StringBuilder(minOf(text.length, maxChunkChars + 256))
    var start = 0
    while (start < text.length) {
        val nl = text.indexOf('\n', start)
        val end = if (nl < 0) text.length else nl
        val lineLen = end - start
        if (current.isNotEmpty() && current.length + 1 + lineLen > maxChunkChars) {
            chunks += current.toString()
            current.setLength(0)
        }
        if (lineLen > maxChunkChars) {
            // Hard-split pathologically long single lines so StaticLayout never stalls.
            var pos = start
            while (pos < end) {
                val sliceEnd = minOf(pos + maxChunkChars, end)
                if (current.isNotEmpty()) {
                    chunks += current.toString()
                    current.setLength(0)
                }
                chunks += text.substring(pos, sliceEnd)
                pos = sliceEnd
            }
        } else {
            if (current.isNotEmpty()) current.append('\n')
            current.append(text, start, end)
        }
        start = if (nl < 0) text.length else nl + 1
    }
    if (current.isNotEmpty()) chunks += current.toString()
    return chunks
}

internal fun formatBytesCompact(bytes: Long): String =
    when {
        bytes >= 1024L * 1024 * 1024 ->
            String.format(Locale.ROOT, "%.1f GiB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
        bytes > 0 -> "${(bytes + 1023) / 1024} KiB"
        else -> "0"
    }

@OptIn(FlowPreview::class)
@Composable
internal fun rememberStorageUsage(graph: AppGraph): MutableState<StorageUsage?> {
    val lifecycleOwner = LocalLifecycleOwner.current
    val usage = remember { mutableStateOf<StorageUsage?>(null) }
    LaunchedEffect(graph, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            merge(
                    flowOf(Unit),
                    graph.storageChanges,
                    graph.media.downloads.map { Unit },
                    graph.settings.streamingCacheMiBUpdates.map { Unit },
                )
                .debounce(300)
                .collect { usage.value = graph.images.storageUsage() }
        }
    }
    return usage
}

internal fun CoroutineScope.launchGuarded(
    onBusy: ((Boolean) -> Unit)? = null,
    onError: (Exception) -> Unit,
    block: suspend () -> Unit,
) {
    onBusy?.invoke(true)
    launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e)
        } finally {
            onBusy?.invoke(false)
        }
    }
}

internal fun CoroutineScope.switchLayoutPreservingScroll(
    graph: AppGraph,
    previousLayout: String,
    nextLayout: String,
    listState: LazyListState,
    gridState: LazyGridState,
) {
    val anchor =
        if (previousLayout == LibraryLayout.LIST) listState.firstVisibleItemIndex
        else gridState.firstVisibleItemIndex
    launch {
        if (nextLayout == LibraryLayout.LIST && previousLayout != LibraryLayout.LIST) {
            listState.scrollToItem(anchor)
        } else if (nextLayout != LibraryLayout.LIST && previousLayout == LibraryLayout.LIST) {
            gridState.scrollToItem(anchor)
        }
        graph.settings.update { it.copy(libraryLayout = nextLayout) }
    }
}

@Composable
internal fun WhispCard(
    modifier: Modifier = Modifier,
    radius: Dp = 20.dp,
    color: Color = MaterialTheme.colorScheme.surface,
    border: Color = MaterialTheme.colorScheme.outlineVariant,
    padding: PaddingValues = PaddingValues(18.dp),
    spacing: Dp = 10.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(color)
            .border(0.5.dp, border, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

@Composable
internal fun WhispCardRow(
    modifier: Modifier = Modifier,
    radius: Dp = 18.dp,
    color: Color = MaterialTheme.colorScheme.surface,
    border: Color = MaterialTheme.colorScheme.outlineVariant,
    padding: PaddingValues = PaddingValues(12.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(color)
            .border(0.5.dp, border, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun <T> WhispSegmentedRow(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tickHaptic: Boolean = true,
    tnum: Boolean = false,
    textStyle: TextStyle = MaterialTheme.typography.labelMedium,
    tag: ((T) -> String)? = null,
) {
    val haptics = rememberWhispHaptics()
    val style = if (tnum) textStyle.tnum else textStyle
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = selected == option,
                onClick = {
                    if (tickHaptic) haptics.tick()
                    onSelect(option)
                },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                modifier = tag?.invoke(option)?.let { Modifier.testTag(it) } ?: Modifier,
            ) {
                Text(label(option), style = style, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun WhispTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    password: Boolean = false,
    keyboardType: KeyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
    radius: Dp = 14.dp,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let { { Text(it) } },
        enabled = enabled,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        shape = RoundedCornerShape(radius),
        visualTransformation =
            if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions =
            if (keyboardType != KeyboardType.Text) KeyboardOptions(keyboardType = keyboardType)
            else KeyboardOptions.Default,
        trailingIcon = trailingIcon,
    )
}

@Composable
internal fun WhispSheetFooter(
    cancelLabel: String = "取消",
    confirmLabel: String? = null,
    busy: Boolean = false,
    confirmEnabled: Boolean = !busy,
    confirmTag: String? = null,
    confirmSpinner: Boolean = false,
    onCancel: () -> Unit,
    onConfirm: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            enabled = !busy,
            onClick = onCancel,
            modifier = Modifier.weight(1f).height(48.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text(cancelLabel)
        }
        if (confirmLabel != null && onConfirm != null) {
            Button(
                enabled = confirmEnabled && !busy,
                onClick = onConfirm,
                modifier =
                    Modifier.weight(1f)
                        .height(48.dp)
                        .then(if (confirmTag != null) Modifier.testTag(confirmTag) else Modifier),
                shape = RoundedCornerShape(14.dp),
            ) {
                if (confirmSpinner && busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(confirmLabel, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
internal fun <T> WhispSelectionSheet(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    subtitle: ((T) -> String)? = null,
    icon: ((T) -> ImageVector)? = null,
) {
    val haptics = rememberWhispHaptics()
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall,
            color = Cream,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            options.forEach { option ->
                val isSelected = selected == option
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            haptics.tick()
                            onSelect(option)
                            dismiss()
                        }
                        .padding(
                            horizontal = 24.dp,
                            vertical = if (subtitle != null) 12.dp else 14.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (icon != null) {
                        Icon(
                            icon(option),
                            null,
                            tint = if (isSelected) Rose else Muted,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(
                        Modifier.weight(1f)
                            .padding(start = if (icon != null) 14.dp else 0.dp, end = 14.dp),
                    ) {
                        Text(
                            label(option),
                            style = MaterialTheme.typography.titleMedium,
                            color = if (isSelected) Rose else Cream,
                        )
                        subtitle?.invoke(option)?.let { sub ->
                            Text(
                                sub,
                                style = MaterialTheme.typography.bodySmall,
                                color = Muted,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                    if (isSelected) {
                        Icon(
                            WhispIcons.Outlined.Check,
                            null,
                            tint = Rose,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun WhispTextInputDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    confirmLabel: String,
    label: String? = null,
    maxLength: Int = 80,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title, color = Cream) },
        text = {
            WhispTextField(
                value = value,
                onValueChange = { onValueChange(it.take(maxLength)) },
                label = label,
                radius = 12.dp,
            )
        },
        confirmButton = {
            TextButton(
                enabled = value.isNotBlank(),
                onClick = { onConfirm(value.trim()) },
            ) {
                Text(confirmLabel, color = Rose)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun WhispErrorBanner(
    message: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f))
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
internal fun RemovableFilterChip(
    label: String,
    closeDescription: String? = null,
    iconSize: Dp = 15.dp,
    onRemove: () -> Unit,
) {
    InputChip(
        selected = true,
        onClick = onRemove,
        label = { Text(label) },
        trailingIcon = {
            Icon(WhispIcons.Outlined.Close, closeDescription, Modifier.size(iconSize))
        },
    )
}

@Composable
internal fun WhispFadeVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enterMs: Int = 180,
    exitMs: Int = 150,
    reducedMs: Int = 0,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val reduced = LocalReducedMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(if (reduced) reducedMs else enterMs)),
        exit = fadeOut(tween(if (reduced) reducedMs else exitMs)),
        content = content,
    )
}
