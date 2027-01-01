// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.whisp.data.*

@Composable
internal fun AsmrWorkListRow(
    item: AsmrGridItem,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
    onReviewClick: () -> Unit,
) {
    val ext = whispColors
    val work = item.work
    WhispCardRow(
        modifier = modifier,
        radius = 16.dp,
        padding = PaddingValues(start = 10.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        onClick = onOpen,
    ) {
        Artwork(
            image = item.image,
            description = work.title,
            modifier =
                Modifier.size(width = 116.dp, height = 87.dp).clip(RoundedCornerShape(11.dp)),
        )
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp)) {
            Text(
                work.title,
                style = MaterialTheme.typography.titleSmall,
                color = ext.textPrimary,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (work.artist.isNotBlank()) {
                Text(
                    work.artist,
                    Modifier.padding(top = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val reviewBadge =
                remember(work.review) {
                    work.review
                        ?.let { rev ->
                            listOfNotNull(rev.progressLabel, rev.rating?.let { "${it}星" })
                                .joinToString(" · ")
                        }
                        .orEmpty()
                }
            Row(
                Modifier.padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (work.rj.isNotBlank()) {
                    Text(
                        work.rj,
                        style = MaterialTheme.typography.labelSmall.tnum,
                        color = ext.textSecondary.copy(alpha = 0.75f),
                    )
                }
                if (reviewBadge.isNotBlank()) {
                    Text(
                        reviewBadge,
                        style = MaterialTheme.typography.labelSmall.tnum,
                        color = ext.accent,
                    )
                }
            }
        }
        IconAction(
            icon = WhispIcons.Outlined.Bookmarks,
            label = "更新列表标记",
            tint =
                if (work.review?.hasAny == true) ext.accent
                else ext.textSecondary.copy(alpha = 0.8f),
            haptic = HapticKind.Tick,
            action = onReviewClick,
        )
    }
}

@Composable
internal fun AsmrSuggestionsOverlay(
    visible: Boolean,
    suggestedHistory: List<String>,
    suggestedFacets: List<AsmrFacet>,
    onDismiss: () -> Unit,
    onSelectHistory: (String) -> Unit,
    onSelectFacet: (AsmrFacet) -> Unit,
    onClearHistory: () -> Unit,
) {
    // Float suggestions as an overlay so focusing the search bar never causes layout shift.
    WhispFadeVisibility(visible = visible) {
        Box(
            Modifier.fillMaxSize()
                .background(ScrimDark.copy(alpha = 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "关闭建议",
                    onClick = onDismiss,
                ),
        ) {
            val ext = whispColors
            val cardShape = RoundedCornerShape(16.dp)
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, cardShape)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent()
                            }
                        }
                    }
                    .padding(vertical = 4.dp),
            ) {
                suggestedHistory.forEach { value ->
                    SuggestionRow(
                        WhispIcons.Outlined.History,
                        ext.textSecondary,
                        value,
                        ext.textPrimary,
                    ) {
                        onSelectHistory(value)
                    }
                }
                suggestedFacets.forEach { facet ->
                    SuggestionRow(
                        WhispIcons.Outlined.FilterList,
                        ext.accent,
                        "${facet.label} · ${facet.name}",
                        ext.accent,
                    ) {
                        onSelectFacet(facet)
                    }
                }
                if (suggestedHistory.isNotEmpty()) {
                    TextButton(
                        onClick = onClearHistory,
                        Modifier.align(Alignment.End).padding(end = 8.dp),
                    ) {
                        Text("清除记录", fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    icon: ImageVector,
    iconTint: Color,
    text: String,
    textColor: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = iconTint)
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = textColor,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun CatalogAppend(appending: Boolean, error: String?, retry: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(18.dp), contentAlignment = Alignment.Center) {
        when {
            appending ->
                CircularProgressIndicator(
                    Modifier.size(24.dp),
                    color = whispColors.accent,
                    strokeWidth = 2.dp,
                )
            error != null -> TextButton(onClick = retry) { Text("重试") }
        }
    }
}

private val AsmrFilterKindTabs = listOf("va" to "声优", "circle" to "社团", "tagw" to "标签")

@Composable
internal fun AsmrFilters(
    query: AsmrQuery,
    choices: List<AsmrFacet>,
    close: () -> Unit,
    apply: (AsmrQuery) -> Unit,
) {
    val ext = whispColors
    var selected by remember { mutableStateOf(query.facets) }
    var subtitles by rememberSaveable { mutableStateOf(query.subtitlesOnly) }
    var kind by rememberSaveable { mutableStateOf("va") }
    var name by rememberSaveable { mutableStateOf("") }
    val filteredChoices =
        remember(choices, kind, name, selected) {
            choices
                .filter {
                    it.kind == kind &&
                        (name.isBlank() || it.name.contains(name, true)) &&
                        it !in selected
                }
                .take(20)
        }
    WhispSheet(close) { dismiss ->
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("筛选", style = MaterialTheme.typography.headlineSmall, color = ext.textPrimary)
            WhispTabBar(
                options = AsmrFilterKindTabs,
                selected = kind,
                onSelect = { value ->
                    kind = value
                    name = ""
                },
            )
            WhispTextField(
                value = name,
                onValueChange = { name = it.take(160) },
                modifier = Modifier.testTag("asmr-facet-input"),
                placeholder =
                    when (kind) {
                        "va" -> "输入声优名"
                        "circle" -> "输入社团名"
                        else -> "输入标签"
                    },
                trailingIcon = {
                    IconAction(
                        WhispIcons.Outlined.Add,
                        "添加筛选",
                        ext.accent,
                        enabled = name.isNotBlank() && '$' !in name,
                        haptic = HapticKind.Tick,
                    ) {
                        selected = (selected + AsmrFacet(kind, name.trim())).distinct()
                        name = ""
                    }
                },
            )
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 200.dp)) {
                items(
                    filteredChoices,
                    key = { "${it.kind}|${it.name}" },
                ) { facet ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                selected = (selected + facet).distinct()
                                name = ""
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            facet.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            WhispIcons.Outlined.Add,
                            null,
                            tint = ext.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            if (selected.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(selected, key = { "${it.kind}|${it.name}" }) { facet ->
                        RemovableFilterChip(facet.name, iconSize = 16.dp) {
                            selected = selected - facet
                        }
                    }
                }
            }
            WhispToggleRow(
                label = "有字幕",
                checked = subtitles,
                onCheckedChange = { subtitles = it },
            )
            WhispSheetFooter(
                cancelLabel = "重置",
                confirmLabel = "应用",
                onCancel = {
                    name = ""
                    selected = emptyList()
                    subtitles = false
                },
                onConfirm = {
                    val pending =
                        name
                            .trim()
                            .takeIf { it.isNotBlank() && '$' !in it }
                            ?.let { AsmrFacet(kind, it) }
                    apply(
                        query.copy(
                            facets = (selected + listOfNotNull(pending)).distinct(),
                            subtitlesOnly = subtitles,
                        ),
                    )
                    dismiss()
                },
            )
        }
    }
}
