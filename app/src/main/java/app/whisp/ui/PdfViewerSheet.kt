// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.createBitmap
import app.whisp.AppGraph
import app.whisp.data.AttachmentEntity
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink

private val NightInvertMatrix =
    ColorMatrix(
        floatArrayOf(
            -0.88f,
            0f,
            0f,
            0f,
            232f,
            0f,
            -0.88f,
            0f,
            0f,
            224f,
            0f,
            0f,
            -0.88f,
            0f,
            236f,
            0f,
            0f,
            0f,
            1f,
            0f,
        ),
    )

private val NightInvertColorFilter = ColorFilter.colorMatrix(NightInvertMatrix)

@Stable
private class PdfSession(
    val file: File,
    val descriptor: ParcelFileDescriptor,
    val renderer: PdfRenderer,
) {
    val pageCount: Int = renderer.pageCount
    private val lock = Mutex()
    @Volatile private var closed = false
    private val aspectRatios = ConcurrentHashMap<Int, Float>()

    fun cachedWidthOverHeight(index: Int): Float = aspectRatios[index] ?: 0.707f

    // Keep GC-managed bitmaps bounded by byte budget (32 MiB) and keyed by (page, width) so
    // orientation changes re-render sharply without excessive native RAM.
    private val cache =
        object : LruCache<Long, Bitmap>(32 * 1024 * 1024) {
            override fun sizeOf(key: Long, value: Bitmap): Int =
                value.allocationByteCount.coerceAtLeast(1)
        }

    private fun cacheKey(index: Int, width: Int): Long =
        (index.toLong() shl 32) or (width.toLong() and 0xffffffffL)

    suspend fun renderPage(index: Int, targetWidthPx: Int): ImageBitmap? {
        if (closed) return null
        val width = targetWidthPx.coerceIn(480, 2048)
        val key = cacheKey(index, width)
        cache.get(key)?.let {
            return it.asImageBitmap()
        }
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (closed) return@withLock null
                cache.get(key)?.let {
                    return@withLock it.asImageBitmap()
                }
                if (index !in 0 until pageCount) return@withLock null
                runCatching {
                    renderer.openPage(index).use { page ->
                        val aspect =
                            if (page.width > 0 && page.height > 0) {
                                page.height.toFloat() / page.width.toFloat()
                            } else {
                                1.414f
                            }
                        if (page.width > 0 && page.height > 0) {
                            aspectRatios[index] = page.width.toFloat() / page.height.toFloat()
                        }
                        val desiredHeight = (width * aspect).toInt()
                        val (renderWidth, renderHeight) =
                            if (desiredHeight > 4096) {
                                val scaledW = (4096f / aspect).toInt().coerceIn(240, width)
                                scaledW to 4096
                            } else {
                                width to desiredHeight.coerceAtLeast(1)
                            }
                        val bitmap = createBitmap(renderWidth, renderHeight)
                        Canvas(bitmap).drawColor(AndroidColor.WHITE)
                        page.render(
                            bitmap,
                            null,
                            null,
                            PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY,
                        )
                        cache.put(key, bitmap)
                        bitmap.asImageBitmap()
                    }
                }
                    .getOrNull()
            }
        }
    }

    suspend fun close() {
        withContext(NonCancellable + Dispatchers.IO) {
            lock.withLock {
                if (closed) return@withLock
                closed = true
                cache.evictAll()
                try {
                    renderer.close()
                } catch (_: Exception) {}
                try {
                    descriptor.close()
                } catch (_: Exception) {}
                try {
                    file.delete()
                } catch (_: Exception) {}
            }
        }
    }
}

/**
 * Sandbox-contained PDF booklet/script viewer backed by Android's built-in [PdfRenderer], with
 * optional night-mode color inversion for dark-room reading and zero external file leakage.
 */
@Composable
internal fun PdfViewerDialog(
    attachment: AttachmentEntity,
    graph: AppGraph,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val containerWidthPx = LocalWindowInfo.current.containerSize.width
    val targetWidthPx = remember(containerWidthPx) { containerWidthPx.coerceIn(720, 2048) }

    var session by remember(attachment.id) { mutableStateOf<PdfSession?>(null) }
    val sessionHolder = remember(attachment.id) { AtomicReference<PdfSession?>(null) }
    val disposed = remember(attachment.id) { AtomicBoolean(false) }
    var loading by remember(attachment.id) { mutableStateOf(true) }
    var error by remember(attachment.id) { mutableStateOf<String?>(null) }
    var nightInvert by rememberSaveable { mutableStateOf(true) }
    val zoomScaleState = remember(attachment.id) { mutableFloatStateOf(1f) }
    val panXState = remember(attachment.id) { mutableFloatStateOf(0f) }
    val panYState = remember(attachment.id) { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val listState = rememberLazyListState()
    val isUnzoomed by
        remember(attachment.id) {
            derivedStateOf { zoomScaleState.floatValue <= 1.02f }
        }
    // Quantize render width to discrete tiers (1x / 2x) so pinch gestures never thrash
    // PdfRenderer or evict cached pages on intermediate touch frames.
    val zoomTier by
        remember(attachment.id) {
            derivedStateOf { if (zoomScaleState.floatValue >= 1.45f) 2 else 1 }
        }
    val effectiveRenderWidthPx =
        remember(targetWidthPx, zoomTier) { (targetWidthPx * zoomTier).coerceIn(720, 2048) }

    DisposableEffect(attachment.id) {
        onDispose {
            disposed.set(true)
            sessionHolder.getAndSet(null)?.let { active ->
                graph.scope.launch(Dispatchers.IO) { active.close() }
            }
        }
    }

    LaunchedEffect(attachment.id) {
        loading = true
        error = null
        var loaded: PdfSession? = null
        try {
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "pdf-preview").apply { mkdirs() }
                val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
                dir.listFiles()?.forEach { stale ->
                    if (stale.isFile && stale.lastModified() < cutoff) stale.delete()
                }
                val temp = File(dir, "${UUID.randomUUID()}.pdf")
                var pfd: ParcelFileDescriptor? = null
                try {
                    temp.sink().buffer().use { sink ->
                        graph.library.streamAssetToSink(attachment.id, sink, 64 * 1024 * 1024)
                    }
                    pfd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = PdfRenderer(pfd)
                    loaded = PdfSession(temp, pfd, renderer)
                } catch (t: Throwable) {
                    try {
                        pfd?.close()
                    } catch (_: Exception) {}
                    temp.delete()
                    throw t
                }
            }
            val created = loaded
            loaded = null
            if (created != null) {
                if (disposed.get()) {
                    created.close()
                } else {
                    sessionHolder.getAndSet(created)?.close()
                    if (disposed.get()) {
                        sessionHolder.getAndSet(null)?.close()
                    } else {
                        session = created
                    }
                }
            }
        } catch (e: CancellationException) {
            loaded?.close()
            throw e
        } catch (e: Exception) {
            loaded?.close()
            error = e.message?.takeIf(String::isNotBlank) ?: "无法解析此 PDF 文档"
        } finally {
            loading = false
        }
    }

    // Pre-render the next page after the currently visible page settles so scrolling feels instant.
    LaunchedEffect(session, effectiveRenderWidthPx) {
        val active = session ?: return@LaunchedEffect
        if (active.pageCount <= 1) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collectLatest { visibleIndex ->
                delay(90L)
                val nextIndex = visibleIndex + 1
                if (nextIndex in 0 until active.pageCount) {
                    active.renderPage(nextIndex, effectiveRenderWidthPx)
                }
            }
    }

    Dialog(
        onDismissRequest = dismiss,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val ext = whispColors
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconAction(WhispIcons.Outlined.Close, "关闭文档", ext.textPrimary, action = dismiss)
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(
                        attachment.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = ext.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    session?.let { active ->
                        if (active.pageCount > 0) {
                            PdfPageCounter(listState, active.pageCount)
                        }
                    }
                }
                PdfZoomResetButton(
                    zoomScaleState = zoomScaleState,
                    onReset = {
                        zoomScaleState.floatValue = 1f
                        panXState.floatValue = 0f
                        panYState.floatValue = 0f
                    },
                )
                IconAction(
                    if (nightInvert) WhispIcons.Outlined.DarkMode
                    else WhispIcons.Outlined.LightMode,
                    if (nightInvert) "切换为纸质原色" else "切换为夜间护眼反色",
                    tint = if (nightInvert) ext.accent else ext.textPrimary,
                    haptic = HapticKind.Tick,
                ) {
                    nightInvert = !nightInvert
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Box(
                Modifier.weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .onSizeChanged { nextSize ->
                        viewportSize = nextSize
                        val s = zoomScaleState.floatValue
                        if (s <= 1.02f || nextSize.width == 0 || nextSize.height == 0) {
                            panXState.floatValue = 0f
                            panYState.floatValue = 0f
                        } else {
                            val maxPanX = ((nextSize.width * (s - 1f)) / 2f).coerceAtLeast(0f)
                            val maxPanY = ((nextSize.height * (s - 1f)) / 2f).coerceAtLeast(0f)
                            panXState.floatValue = panXState.floatValue.coerceIn(-maxPanX, maxPanX)
                            panYState.floatValue = panYState.floatValue.coerceIn(-maxPanY, maxPanY)
                        }
                    }
                    .pointerInput(attachment.id) {
                        detectTapGestures(
                            onDoubleTap = { tap ->
                                if (zoomScaleState.floatValue > 1.05f) {
                                    zoomScaleState.floatValue = 1f
                                    panXState.floatValue = 0f
                                    panYState.floatValue = 0f
                                } else {
                                    val target = 2.0f
                                    val maxPanX =
                                        ((viewportSize.width * (target - 1f)) / 2f).coerceAtLeast(
                                            0f,
                                        )
                                    val maxPanY =
                                        ((viewportSize.height * (target - 1f)) / 2f).coerceAtLeast(
                                            0f,
                                        )
                                    zoomScaleState.floatValue = target
                                    panXState.floatValue =
                                        ((viewportSize.width / 2f - tap.x) * (target - 1f))
                                            .coerceIn(-maxPanX, maxPanX)
                                    panYState.floatValue =
                                        ((viewportSize.height / 2f - tap.y) * (target - 1f))
                                            .coerceIn(-maxPanY, maxPanY)
                                }
                            },
                        )
                    }
                    .pointerInput(attachment.id) {
                        val slopPx = viewConfiguration.touchSlop
                        awaitEachGesture {
                            awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial,
                            )
                            var gestureActive = false
                            var totalDx = 0f
                            var totalDy = 0f
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val pressedCount = event.changes.count { it.pressed }
                                if (pressedCount == 0) {
                                    if (gestureActive) event.changes.forEach { it.consume() }
                                    break
                                }
                                val zoomChange = if (pressedCount > 1) event.calculateZoom() else 1f
                                val panChange = event.calculatePan()
                                totalDx += panChange.x
                                totalDy += panChange.y
                                val oldZoom = zoomScaleState.floatValue
                                val shouldHandle =
                                    gestureActive ||
                                        pressedCount > 1 ||
                                        (oldZoom > 1.02f && hypot(totalDx, totalDy) > slopPx)
                                if (shouldHandle) {
                                    gestureActive = true
                                    val nextZoom = (oldZoom * zoomChange).coerceIn(1f, 3f)
                                    zoomScaleState.floatValue = nextZoom
                                    if (nextZoom <= 1.02f) {
                                        panXState.floatValue = 0f
                                        panYState.floatValue = 0f
                                    } else {
                                        val maxPanX =
                                            ((viewportSize.width * (nextZoom - 1f)) / 2f)
                                                .coerceAtLeast(0f)
                                        val maxPanY =
                                            ((viewportSize.height * (nextZoom - 1f)) / 2f)
                                                .coerceAtLeast(0f)
                                        if (pressedCount > 1 && abs(nextZoom - oldZoom) > 0.0001f) {
                                            val centroid =
                                                event.calculateCentroid(useCurrent = true)
                                            val cx = viewportSize.width / 2f
                                            val cy = viewportSize.height / 2f
                                            val ratio = nextZoom / oldZoom
                                            panXState.floatValue =
                                                ((panXState.floatValue - (centroid.x - cx)) *
                                                        ratio + (centroid.x - cx) + panChange.x)
                                                    .coerceIn(-maxPanX, maxPanX)
                                            panYState.floatValue =
                                                ((panYState.floatValue - (centroid.y - cy)) *
                                                        ratio + (centroid.y - cy) + panChange.y)
                                                    .coerceIn(-maxPanY, maxPanY)
                                        } else {
                                            panXState.floatValue =
                                                (panXState.floatValue + panChange.x).coerceIn(
                                                    -maxPanX,
                                                    maxPanX,
                                                )
                                            var remainingY = panChange.y
                                            if (remainingY < 0f && panYState.floatValue > 0f) {
                                                val take = minOf(-remainingY, panYState.floatValue)
                                                panYState.floatValue -= take
                                                remainingY += take
                                            } else if (
                                                remainingY > 0f && panYState.floatValue < 0f
                                            ) {
                                                val take = minOf(remainingY, -panYState.floatValue)
                                                panYState.floatValue += take
                                                remainingY -= take
                                            }
                                            if (abs(remainingY) > 0.01f) {
                                                val unscaledScroll = -remainingY / nextZoom
                                                val consumedUnscaled =
                                                    listState.dispatchRawDelta(unscaledScroll)
                                                val leftoverScreen =
                                                    remainingY + consumedUnscaled * nextZoom
                                                if (abs(leftoverScreen) > 0.01f) {
                                                    panYState.floatValue =
                                                        (panYState.floatValue + leftoverScreen)
                                                            .coerceIn(-maxPanY, maxPanY)
                                                }
                                            } else {
                                                panYState.floatValue =
                                                    panYState.floatValue.coerceIn(-maxPanY, maxPanY)
                                            }
                                        }
                                    }
                                    event.changes.forEach { it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(color = ext.accent)
                            Text(
                                "正在加载文档",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ext.textSecondary,
                            )
                        }
                    error != null ->
                        Text(
                            error!!,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(24.dp),
                        )
                    session != null -> {
                        val active = session!!
                        if (active.pageCount == 0) {
                            Text(
                                "文档为空",
                                color = ext.textSecondary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        } else {
                            LazyColumn(
                                state = listState,
                                userScrollEnabled = isUnzoomed,
                                modifier =
                                    Modifier.fillMaxSize().graphicsLayer {
                                        val s = zoomScaleState.floatValue
                                        val maxPanX =
                                            if (s > 1.02f)
                                                ((size.width * (s - 1f)) / 2f).coerceAtLeast(0f)
                                            else 0f
                                        val maxPanY =
                                            if (s > 1.02f)
                                                ((size.height * (s - 1f)) / 2f).coerceAtLeast(0f)
                                            else 0f
                                        scaleX = s
                                        scaleY = s
                                        translationX =
                                            panXState.floatValue.coerceIn(-maxPanX, maxPanX)
                                        translationY =
                                            panYState.floatValue.coerceIn(-maxPanY, maxPanY)
                                    },
                                contentPadding =
                                    PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(
                                    active.pageCount,
                                    key = { it },
                                    contentType = { "pdf-page" },
                                ) { pageIndex ->
                                    PdfPageCard(
                                        session = active,
                                        pageIndex = pageIndex,
                                        targetWidthPx = effectiveRenderWidthPx,
                                        nightInvert = nightInvert,
                                    )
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
private fun PdfZoomResetButton(zoomScaleState: FloatState, onReset: () -> Unit) {
    val pct by
        remember(zoomScaleState) {
            derivedStateOf {
                val s = zoomScaleState.floatValue
                if (s > 1.02f) (s * 100).toInt() else 0
            }
        }
    if (pct > 0) {
        TextButton(onClick = onReset) {
            Text("$pct%", style = MaterialTheme.typography.labelMedium.tnum)
        }
    }
}

@Composable
private fun PdfPageCounter(listState: LazyListState, pageCount: Int) {
    val currentPage by
        remember(listState) { derivedStateOf { listState.firstVisibleItemIndex + 1 } }
    Text(
        "第 ${currentPage.coerceIn(1, pageCount)} / $pageCount 页",
        style = MaterialTheme.typography.bodySmall.tnum,
        color = whispColors.textSecondary,
    )
}

@Composable
private fun PdfPageCard(
    session: PdfSession,
    pageIndex: Int,
    targetWidthPx: Int,
    nightInvert: Boolean,
) {
    var bitmap by remember(session, pageIndex) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(session, pageIndex) { mutableStateOf(false) }
    var retryTick by remember(session, pageIndex) { mutableIntStateOf(0) }
    LaunchedEffect(session, pageIndex, targetWidthPx, retryTick) {
        failed = false
        val rendered = session.renderPage(pageIndex, targetWidthPx)
        if (rendered != null) {
            bitmap = rendered
        } else if (bitmap == null) {
            failed = true
        }
    }
    val shape = RoundedCornerShape(12.dp)
    val cachedAspect = session.cachedWidthOverHeight(pageIndex).coerceIn(0.15f, 4.0f)
    Box(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (nightInvert) Color(0xFF141118) else Color.White)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, shape),
        contentAlignment = Alignment.Center,
    ) {
        val current = bitmap
        if (current != null) {
            val aspect =
                if (current.height > 0) current.width.toFloat() / current.height.toFloat()
                else cachedAspect
            Image(
                bitmap = current,
                contentDescription = "第 ${pageIndex + 1} 页",
                contentScale = ContentScale.FillWidth,
                colorFilter = if (nightInvert) NightInvertColorFilter else null,
                modifier = Modifier.fillMaxWidth().aspectRatio(aspect.coerceAtLeast(0.05f)),
            )
        } else if (failed) {
            Column(
                Modifier.fillMaxWidth().aspectRatio(cachedAspect).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    "第 ${pageIndex + 1} 页渲染失败",
                    style = MaterialTheme.typography.bodyMedium,
                    color = whispColors.textSecondary,
                )
                Spacer(Modifier.height(8.dp))
                FilledTonalButton(onClick = { retryTick++ }) { Text("重试") }
            }
        } else {
            Box(
                Modifier.fillMaxWidth().aspectRatio(cachedAspect),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    Modifier.size(24.dp),
                    color = whispColors.accent,
                    strokeWidth = 2.dp,
                )
            }
        }
    }
}
