// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.StorageUsage
import kotlinx.coroutines.launch

private val SegmentOffline = Rose
private val SegmentStreaming = Color(0xFFC59CE6)
private val SegmentImages = Color(0xFF8AAEE0)
private val SegmentLibrary = Color(0xFF756885)
private val CacheLimitOptions = listOf(64, 128, 256, 512)
private val StorageLegend =
    listOf(
        "离线" to SegmentOffline,
        "播放缓存" to SegmentStreaming,
        "图片" to SegmentImages,
        "资料" to SegmentLibrary,
    )

@Composable
internal fun StoragePage(
    graph: AppGraph,
    backLabel: String = stringResource(R.string.action_back_sources),
    back: () -> Unit,
) {
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    var usage by rememberStorageUsage(graph)
    var clearing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()

    val ext = whispColors
    Column(
        Modifier.fillMaxSize().statusBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = 760.dp)
                .fillMaxWidth()
                .padding(start = 8.dp, end = 20.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                WhispIcons.AutoMirrored.Outlined.ArrowBack,
                backLabel,
                ext.textPrimary,
                action = back,
            )
            Text(
                stringResource(R.string.title_storage),
                style = MaterialTheme.typography.headlineLarge,
                color = ext.textPrimary,
                modifier = Modifier.padding(start = 6.dp).semantics { heading() },
            )
        }
        val bottomChrome = LocalBottomChromePadding.current
        LazyColumn(
            Modifier.widthIn(max = 760.dp).fillMaxSize().testTag("storage-page"),
            contentPadding =
                PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 14.dp,
                    bottom = 14.dp + bottomChrome,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "storage-overview") { StorageOverviewCard(usage) }
            item(key = "storage-cache") {
                WhispCard(spacing = 14.dp) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "缓存",
                            style = MaterialTheme.typography.titleLarge,
                            color = ext.textPrimary,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                        Text(
                            usage?.let { formatBytesCompact(it.cache) } ?: "—",
                            color = ext.accent,
                            style = MaterialTheme.typography.titleLarge.tnum,
                        )
                    }
                    StorageRow("在线播放", usage?.streaming, SegmentStreaming)
                    StorageRow("图片缓存", usage?.images, SegmentImages)
                    FilledTonalButton(
                        enabled = usage != null && !clearing,
                        modifier = Modifier.fillMaxWidth().testTag("clear-cache"),
                        shape = RoundedCornerShape(14.dp),
                        onClick = {
                            scope.launchGuarded(
                                onBusy = { clearing = it },
                                onError = { graph.messages.tryEmit(it.message ?: "清理失败") },
                            ) {
                                graph.images.clearCaches(graph.media::clearStreamingCache)
                                usage = graph.images.storageUsage()
                                haptics.confirm()
                                graph.messages.tryEmit("缓存已清理")
                            }
                        },
                    ) {
                        Text(if (clearing) "清理中" else "清理缓存")
                    }
                }
            }
            item(key = "storage-limit") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "在线播放上限（MiB）",
                        style = MaterialTheme.typography.titleMedium,
                        color = ext.textPrimary,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    WhispSegmentedRow(
                        options = CacheLimitOptions,
                        selected = settings.streamingCacheMiB,
                        onSelect = { limit ->
                            scope.launch {
                                graph.settings.update { it.copy(streamingCacheMiB = limit) }
                            }
                        },
                        label = { "$it" },
                        tickHaptic = false,
                        tnum = true,
                        textStyle = MaterialTheme.typography.labelLarge,
                        tag = { "cache-limit-$it" },
                    )
                }
            }
            item(key = "storage-durable") {
                WhispCard(spacing = 14.dp) {
                    StorageRow("离线下载", usage?.offline, SegmentOffline)
                    StorageRow("自定义封面", usage?.customArtwork, SegmentLibrary)
                    StorageRow("作品资料与设置", usage?.library, SegmentLibrary)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StorageOverviewCard(usage: StorageUsage?) {
    val total = usage?.let { it.offline + it.streaming + it.images + it.customArtwork + it.library }
    val segments =
        if (usage != null && total != null && total > 0L) {
            listOf(
                    usage.offline to SegmentOffline,
                    usage.streaming to SegmentStreaming,
                    usage.images to SegmentImages,
                    (usage.customArtwork + usage.library) to SegmentLibrary,
                )
                .filter { it.first > 0L }
        } else emptyList()

    val ext = whispColors
    WhispCard(spacing = 12.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(
                "已占用空间",
                style = MaterialTheme.typography.bodyMedium,
                color = ext.textSecondary,
                modifier = Modifier.weight(1f),
            )
            Text(
                total?.let(::formatBytesCompact) ?: "—",
                style = MaterialTheme.typography.headlineSmall.tnum,
                color = ext.textPrimary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Row(
            Modifier.fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            segments.forEach { (bytes, color) ->
                val weight = (bytes.toFloat() / total!!.toFloat()).coerceAtLeast(0.03f)
                Box(Modifier.weight(weight).fillMaxHeight().background(color))
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StorageLegend.forEach { (name, color) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(color))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        name,
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageRow(label: String, bytes: Long?, dotColor: Color? = null) {
    val ext = whispColors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (dotColor != null) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = ext.textPrimary,
            modifier = Modifier.weight(1f),
        )
        Text(
            bytes?.let(::formatBytesCompact) ?: "—",
            style = MaterialTheme.typography.bodyMedium.tnum,
            color = ext.textSecondary,
        )
    }
}
