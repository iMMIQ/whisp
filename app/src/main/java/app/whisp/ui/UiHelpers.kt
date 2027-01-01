// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.whisp.AppGraph
import app.whisp.data.LibraryLayout
import app.whisp.data.StorageUsage
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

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
    var hasLine = false
    var start = 0
    while (start <= text.length) {
        val nl = text.indexOf('\n', start)
        val end = if (nl < 0) text.length else nl
        val lineLen = end - start
        if (hasLine && current.length + 1 + lineLen > maxChunkChars) {
            chunks += current.toString()
            current.setLength(0)
            hasLine = false
        }
        if (lineLen > maxChunkChars) {
            // Hard-split pathologically long single lines so StaticLayout never stalls,
            // without splitting UTF-16 surrogate pairs across chunk boundaries.
            if (hasLine) {
                chunks += current.toString()
                current.setLength(0)
                hasLine = false
            }
            var pos = start
            while (pos < end) {
                var sliceEnd = minOf(pos + maxChunkChars, end)
                if (
                    sliceEnd < end &&
                        sliceEnd > pos + 1 &&
                        Character.isHighSurrogate(text[sliceEnd - 1]) &&
                        Character.isLowSurrogate(text[sliceEnd])
                ) {
                    sliceEnd--
                }
                chunks += text.substring(pos, sliceEnd)
                pos = sliceEnd
            }
        } else {
            if (hasLine) current.append('\n')
            current.append(text, start, end)
            hasLine = true
        }
        if (nl < 0) break
        start = nl + 1
    }
    if (hasLine) chunks += current.toString()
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
        graph.settings.update { it.copy(libraryLayout = nextLayout) }
        kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            if (nextLayout == LibraryLayout.LIST && previousLayout != LibraryLayout.LIST) {
                listState.scrollToItem(anchor)
            } else if (nextLayout != LibraryLayout.LIST && previousLayout == LibraryLayout.LIST) {
                gridState.scrollToItem(anchor)
            }
        }
    }
}
