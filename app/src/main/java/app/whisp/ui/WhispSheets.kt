// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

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
            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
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
                        .heightIn(min = 48.dp)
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
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding(),
        ) {
            options.forEach { option ->
                val isSelected = selected == option
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = isSelected,
                            role = androidx.compose.ui.semantics.Role.RadioButton,
                            onClick = {
                                haptics.tick()
                                onSelect(option)
                                dismiss()
                            },
                        )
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
