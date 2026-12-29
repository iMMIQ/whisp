// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.get
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import app.whisp.data.ProgressEntity
import app.whisp.data.TrackEntity
import app.whisp.data.TrackSummary
import app.whisp.data.WhispImage
import app.whisp.data.WorkEntity
import app.whisp.data.isVideo
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalSharedTransitionApi::class)
internal val LocalArtworkTransition = compositionLocalOf<SharedTransitionScope?> { null }

internal val LocalArtworkVisibility = compositionLocalOf<AnimatedVisibilityScope?> { null }

internal val LocalShareArtwork = compositionLocalOf { true }

internal val LocalCoverControls = compositionLocalOf { false }

internal val LocalImageCacheEpoch = compositionLocalOf { 0 }

internal val LocalSnackbarHost = compositionLocalOf<SnackbarHostState?> { null }

internal fun workProgressFraction(
    tracks: List<TrackSummary>,
    progress: ProgressEntity?,
): Float? {
    if (progress == null) return null
    if (tracks.isEmpty()) return null
    val index = tracks.indexOfFirst { it.id == progress.trackId }
    if (index < 0) return null
    if (index == 0 && progress.positionMs <= 0L) return null
    val totalDuration = tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
    val allKnown = tracks.all { it.durationMs > 0L }
    return if (allKnown && totalDuration > 0L) {
        val before = tracks.take(index).sumOf { it.durationMs }
        val current = progress.positionMs.coerceIn(0L, tracks[index].durationMs)
        ((before + current).toFloat() / totalDuration.toFloat()).coerceIn(0.04f, 1f)
    } else if (tracks.size > 1) {
        val trackDur = tracks[index].durationMs
        val inTrack =
            if (trackDur > 0L) (progress.positionMs.toFloat() / trackDur).coerceIn(0f, 1f)
            else if (progress.positionMs > 0L) 0.35f else 0f
        ((index + inTrack) / tracks.size.toFloat()).coerceIn(0.04f, 0.98f)
    } else {
        val dur = tracks[0].durationMs
        if (dur > 0L) (progress.positionMs.toFloat() / dur).coerceIn(0.04f, 1f) else 0.12f
    }
}

@Immutable internal data class AmbientPalette(val primary: Color, val secondary: Color)

private val ambientColorCache = LruCache<String, Int>(48)
private val ambientPaletteCache = LruCache<String, AmbientPalette>(48)

private fun sampleBandColor(bitmap: Bitmap, startY: Int, endY: Int): Color {
    val width = bitmap.width
    val safeStart = startY.coerceIn(0, bitmap.height)
    val safeEnd = endY.coerceIn(safeStart, bitmap.height)
    if (width <= 0 || safeEnd <= safeStart) return RoseContainer
    val stepX = (width / 8).coerceAtLeast(1)
    val stepY = ((safeEnd - safeStart) / 4).coerceAtLeast(1)
    var redSum = 0L
    var greenSum = 0L
    var blueSum = 0L
    var weightSum = 0L
    val hsv = FloatArray(3)
    var y = safeStart
    while (y < safeEnd) {
        var x = 0
        while (x < width) {
            val pixel = bitmap[x, y]
            val r = android.graphics.Color.red(pixel)
            val g = android.graphics.Color.green(pixel)
            val b = android.graphics.Color.blue(pixel)
            android.graphics.Color.RGBToHSV(r, g, b, hsv)
            val weight = (1 + (hsv[1] * 4f).toInt()).toLong()
            redSum += r * weight
            greenSum += g * weight
            blueSum += b * weight
            weightSum += weight
            x += stepX
        }
        y += stepY
    }
    if (weightSum <= 0L) return RoseContainer
    val avgR = (redSum / weightSum).toInt().coerceIn(0, 255)
    val avgG = (greenSum / weightSum).toInt().coerceIn(0, 255)
    val avgB = (blueSum / weightSum).toInt().coerceIn(0, 255)
    android.graphics.Color.RGBToHSV(avgR, avgG, avgB, hsv)
    // Strictly clamp saturation and brightness so ambient backdrop remains calm and nocturnal.
    hsv[1] = hsv[1].coerceIn(0.18f, 0.52f)
    hsv[2] = hsv[2].coerceIn(0.18f, 0.34f)
    return Color(android.graphics.Color.HSVToColor(hsv))
}

internal fun sampleAmbientPalette(key: String, bitmap: Bitmap): AmbientPalette {
    ambientPaletteCache[key]?.let {
        return it
    }
    val height = bitmap.height
    if (bitmap.width <= 0 || height <= 0) return AmbientPalette(RoseContainer, PlumContainer)
    val midY = (height / 2).coerceAtLeast(1)
    val primary = sampleBandColor(bitmap, 0, height)
    val upper = sampleBandColor(bitmap, 0, midY)
    val lower = sampleBandColor(bitmap, midY.coerceAtMost(height - 1), height)
    // Pick the band that contrasts more with primary as secondary glow; if monochrome, subtly
    // shift hue by 24 deg while preserving nocturnal luminance.
    val secondary =
        if (upper != lower) lower
        else {
            val hsv = FloatArray(3)
            android.graphics.Color.colorToHSV(primary.toArgb(), hsv)
            hsv[0] = (hsv[0] + 24f) % 360f
            hsv[1] = (hsv[1] * 0.92f).coerceIn(0.18f, 0.50f)
            hsv[2] = (hsv[2] * 0.92f).coerceIn(0.18f, 0.34f)
            Color(android.graphics.Color.HSVToColor(hsv))
        }
    val palette = AmbientPalette(primary, secondary)
    ambientColorCache.put(key, primary.toArgb())
    ambientPaletteCache.put(key, palette)
    return palette
}

internal fun cachedAmbientPalette(key: String?): AmbientPalette? =
    key?.let { ambientPaletteCache[it] }
        ?: key?.let { ambientColorCache[it] }?.let { c -> AmbientPalette(Color(c), PlumContainer) }

internal fun sampleAmbientColor(key: String, bitmap: Bitmap): Color {
    ambientColorCache[key]?.let {
        return Color(it)
    }
    return sampleAmbientPalette(key, bitmap).primary
}

internal fun cachedAmbientColor(key: String?): Color? =
    key?.let { ambientColorCache[it] }?.let { Color(it) }

private fun WhispImage.withEpoch(epoch: Int): WhispImage =
    when (this) {
        is WhispImage.Asset -> copy(epoch = epoch)
        is WhispImage.Catalog -> copy(epoch = epoch)
        is WhispImage.Official -> copy(epoch = epoch)
    }

internal val ArtworkLoadStateKey =
    androidx.compose.ui.semantics.SemanticsPropertyKey<String>("ArtworkLoadState")

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun Artwork(
    image: WhispImage?,
    description: String?,
    modifier: Modifier = Modifier,
    scale: ContentScale = ContentScale.Crop,
    sharedKey: String? = null,
    decodeSizePx: Int? = null,
    onAmbientColor: ((Color) -> Unit)? = null,
    onAmbientPalette: ((AmbientPalette) -> Unit)? = null,
    onAspectRatio: ((Float) -> Unit)? = null,
) {
    val epoch = LocalImageCacheEpoch.current
    val reduced = LocalReducedMotion.current
    val platformContext = LocalPlatformContext.current
    val colors = whispColors
    val requestData = remember(image, epoch) { image?.withEpoch(epoch) }
    val wantsAmbient = onAmbientColor != null || onAmbientPalette != null
    val currentOnAmbient by rememberUpdatedState(onAmbientColor)
    val currentOnPalette by rememberUpdatedState(onAmbientPalette)
    var loaded by remember(requestData) { mutableStateOf(false) }
    var failed by remember(requestData) { mutableStateOf(false) }

    // Keep display ImageRequests on GPU-backed hardware bitmaps; extract 24x24 ambient palette
    // asynchronously from Coil's disk cache with memoryCachePolicy(DISABLED) (~2.3 KiB transient).
    if (wantsAmbient) {
        LaunchedEffect(requestData, loaded, platformContext) {
            val data = requestData ?: return@LaunchedEffect
            val cacheKey = data.diskKey
            cachedAmbientPalette(cacheKey)?.let { cached ->
                currentOnAmbient?.invoke(cached.primary)
                currentOnPalette?.invoke(cached)
                return@LaunchedEffect
            }
            if (!loaded) return@LaunchedEffect
            val sampled =
                withContext(Dispatchers.Default) {
                    runCatching {
                        val sampleRequest =
                            ImageRequest.Builder(platformContext)
                                .data(data)
                                .size(24, 24)
                                .allowHardware(false)
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .build()
                        val result =
                            SingletonImageLoader.get(platformContext).execute(sampleRequest)
                        val successImage =
                            (result as? SuccessResult)?.image ?: return@runCatching null
                        val bmp = successImage.toBitmap(24, 24)
                        sampleAmbientPalette(cacheKey, bmp)
                    }
                        .getOrNull()
                }
            if (sampled != null) {
                currentOnAmbient?.invoke(sampled.primary)
                currentOnPalette?.invoke(sampled)
            }
        }
    }
    val imageRequest =
        remember(requestData, reduced, platformContext, decodeSizePx) {
            requestData?.let { data ->
                ImageRequest.Builder(platformContext)
                    .data(data)
                    .allowRgb565(true)
                    .crossfade(if (reduced) 0 else 200)
                    .apply { if (decodeSizePx != null) size(decodeSizePx, decodeSizePx) }
                    .build()
            }
        }
    val transition = LocalArtworkTransition.current
    val visibility = LocalArtworkVisibility.current
    val share = LocalShareArtwork.current && !reduced
    val sharedModifier =
        if (transition != null && visibility != null && sharedKey != null && share) {
            with(transition) {
                Modifier.sharedBounds(
                    rememberSharedContentState("cover:$sharedKey"),
                    visibility,
                    boundsTransform = { _, _ -> tween(280) },
                )
            }
        } else Modifier
    val surface = MaterialTheme.colorScheme.surface
    val raised = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier
            .then(sharedModifier)
            .background(surface)
            .then(
                if (requestData != null)
                    Modifier.semantics {
                        this[ArtworkLoadStateKey] =
                            when {
                                loaded -> "loaded"
                                failed -> "failed"
                                else -> "loading"
                            }
                    }
                else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (requestData == null || failed) {
            Box(
                Modifier.fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            colors = listOf(raised.copy(alpha = 0.72f), surface),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    WhispIcons.Outlined.Headphones,
                    description,
                    tint = colors.textSecondary.copy(alpha = .42f),
                    modifier =
                        Modifier.fillMaxSize(0.28f)
                            .sizeIn(
                                minWidth = 20.dp,
                                minHeight = 20.dp,
                                maxWidth = 54.dp,
                                maxHeight = 54.dp,
                            ),
                )
            }
        } else {
            if (!loaded) {
                Box(Modifier.fillMaxSize().background(raised.copy(alpha = 0.35f)))
            }
            AsyncImage(
                model = imageRequest,
                contentDescription = description,
                modifier = Modifier.fillMaxSize(),
                contentScale = scale,
                onLoading = {
                    loaded = false
                    failed = false
                },
                onError = {
                    loaded = false
                    failed = true
                },
                onSuccess = { success ->
                    loaded = true
                    failed = false
                    if (onAspectRatio != null) {
                        val w = success.result.image.width
                        val h = success.result.image.height
                        if (w > 0 && h > 0) onAspectRatio(w.toFloat() / h.toFloat())
                    }
                },
            )
        }
    }
}

internal fun adaptiveWorkGridColumnCount(
    availableWidthPx: Int,
    minCellSizePx: Int,
    spacingPx: Int,
    minColumns: Int,
): Int {
    val floorCols = minColumns.coerceAtLeast(1)
    if (availableWidthPx <= 0 || minCellSizePx <= 0) return floorCols
    val safeSpacing = spacingPx.coerceAtLeast(0)
    val computed = (availableWidthPx + safeSpacing) / (minCellSizePx + safeSpacing)
    return maxOf(computed, floorCols)
}

internal data class WhispAdaptiveGridCells(
    private val minSize: Dp,
    private val minColumns: Int = 2,
) : GridCells {
    init {
        require(minSize > 0.dp) { "minSize must be positive" }
        require(minColumns >= 1) { "minColumns must be at least 1" }
    }

    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val count =
            adaptiveWorkGridColumnCount(
                availableWidthPx = availableSize,
                minCellSizePx = minSize.roundToPx(),
                spacingPx = spacing,
                minColumns = minColumns,
            )
        val gridSizeWithoutSpacing = (availableSize - spacing * (count - 1)).coerceAtLeast(0)
        val slotSize = gridSizeWithoutSpacing / count
        val remainingPixels = gridSizeWithoutSpacing % count
        return List(count) { index -> slotSize + if (index < remainingPixels) 1 else 0 }
    }
}

private val StandardWorkGridCells = WhispAdaptiveGridCells(minSize = 148.dp, minColumns = 2)
private val CompactWorkGridCells = WhispAdaptiveGridCells(minSize = 104.dp, minColumns = 3)

@Composable
private fun WorkBadges(
    favorite: Boolean,
    offline: Boolean,
    hasSubtitles: Boolean,
    iconSize: Dp,
    spacing: Dp,
    offlineAlpha: Float,
    modifier: Modifier = Modifier,
    overArtwork: Boolean = false,
) {
    val colors = whispColors
    val subTint = if (overArtwork) Lavender.copy(alpha = 0.94f) else colors.secondaryAccent
    val offTint =
        if (overArtwork) Sage.copy(alpha = offlineAlpha)
        else colors.positive.copy(alpha = offlineAlpha)
    val favTint = if (overArtwork) Rose else colors.accent
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(spacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasSubtitles) {
            Icon(
                WhispIcons.Outlined.Subtitles,
                null,
                tint = subTint,
                modifier = Modifier.size(iconSize),
            )
        }
        if (offline) {
            Icon(
                WhispIcons.Outlined.DownloadDone,
                null,
                tint = offTint,
                modifier = Modifier.size(iconSize),
            )
        }
        if (favorite) {
            Icon(
                WhispIcons.Filled.Favorite,
                null,
                tint = favTint,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

@Composable
private fun WorkProgressBar(
    progressFraction: Float?,
    height: Dp,
    trackAlpha: Float,
    modifier: Modifier = Modifier,
) {
    if (progressFraction == null || progressFraction <= 0f) return
    val accent = whispColors.accent
    Box(
        modifier.fillMaxWidth().height(height).background(ScrimDark.copy(alpha = trackAlpha)),
    ) {
        Box(
            Modifier.fillMaxHeight()
                .fillMaxWidth(progressFraction.coerceIn(0.04f, 1f))
                .background(accent),
        )
    }
}

@Composable
private fun ShimmerBar(fraction: Float, height: Dp, phaseState: State<Float>) {
    Box(
        Modifier.fillMaxWidth(fraction)
            .height(height)
            .clip(RoundedCornerShape(6.dp))
            .whispShimmer(phaseState),
    )
}

@Composable
internal fun WorkCard(
    work: WorkEntity,
    image: WhispImage?,
    click: () -> Unit,
    modifier: Modifier = Modifier,
    progressFraction: Float? = null,
    offline: Boolean = false,
    hasSubtitles: Boolean = false,
    compact: Boolean = false,
    isPlaying: Boolean = false,
    isActiveWork: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = whispColors
    val borderColor =
        when {
            selected -> colors.accent
            isActiveWork -> colors.accent.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.outlineVariant
        }
    WhispCard(
        modifier = modifier,
        radius = if (compact) 14.dp else 18.dp,
        border = borderColor,
        padding = PaddingValues(0.dp),
        spacing = 0.dp,
        onClick = click,
        onLongClick = onLongClick,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (compact) 1.22f else 1.28f)) {
            Artwork(
                image = image,
                description = work.title,
                modifier = Modifier.matchParentSize(),
                sharedKey = work.id,
            )
            // Soft bottom vignette for crisp badge & progress legibility over bright artwork.
            Box(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(if (compact) 20.dp else 28.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, ScrimDark.copy(alpha = 0.42f)),
                        ),
                    ),
            )
            if (selectionMode) {
                Box(
                    Modifier.align(Alignment.TopStart)
                        .padding(if (compact) 5.dp else 8.dp)
                        .size(if (compact) 20.dp else 24.dp)
                        .clip(CircleShape)
                        .background(
                            if (selected) colors.accent else ScrimDark.copy(alpha = 0.62f),
                        )
                        .border(
                            1.2.dp,
                            if (selected) colors.accent else Cream.copy(alpha = 0.72f),
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(
                            WhispIcons.Outlined.Check,
                            "已选中",
                            tint = colors.onAccent,
                            modifier = Modifier.size(if (compact) 13.dp else 15.dp),
                        )
                    }
                }
            }
            if (isActiveWork) {
                Box(
                    Modifier.align(Alignment.BottomStart)
                        .padding(
                            start = if (compact) 5.dp else 8.dp,
                            bottom = if (compact) 6.dp else 8.dp,
                        )
                        .clip(RoundedCornerShape(999.dp))
                        .background(ScrimDark.copy(alpha = 0.72f))
                        .border(
                            0.5.dp,
                            colors.accent.copy(alpha = 0.5f),
                            RoundedCornerShape(999.dp),
                        )
                        .padding(horizontal = if (compact) 5.dp else 7.dp, vertical = 3.dp),
                ) {
                    AnimatedPlayingBars(
                        color = Rose,
                        active = isPlaying,
                        modifier = Modifier.size(if (compact) 11.dp else 13.dp),
                    )
                }
            }
            if (work.favorite || offline || hasSubtitles) {
                WorkBadges(
                    favorite = work.favorite,
                    offline = offline,
                    hasSubtitles = hasSubtitles,
                    iconSize = if (compact) 10.dp else 12.dp,
                    spacing = if (compact) 3.dp else 4.dp,
                    offlineAlpha = 0.94f,
                    overArtwork = true,
                    modifier =
                        Modifier.align(Alignment.TopEnd)
                            .padding(if (compact) 5.dp else 8.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(ScrimDark.copy(alpha = .64f))
                            .padding(
                                horizontal = if (compact) 5.dp else 6.dp,
                                vertical = if (compact) 3.dp else 4.dp,
                            ),
                )
            }
            WorkProgressBar(
                progressFraction = progressFraction,
                height = if (compact) 2.5.dp else 3.dp,
                trackAlpha = 0.50f,
                modifier = Modifier.align(Alignment.BottomStart),
            )
        }
        Column(
            Modifier.fillMaxWidth()
                .padding(
                    horizontal = if (compact) 8.dp else 12.dp,
                    vertical = if (compact) 7.dp else 10.dp,
                ),
        ) {
            val displayTitle =
                remember(work.title) { shortTitle(work.title).ifBlank { work.title } }
            Text(
                displayTitle,
                style =
                    if (compact) {
                        MaterialTheme.typography.titleSmall.copy(
                            fontSize = 12.5.sp,
                            lineHeight = 16.sp,
                        )
                    } else MaterialTheme.typography.titleSmall,
                color = if (isActiveWork) colors.accent else colors.textPrimary,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = work.artist.ifBlank { work.rj.orEmpty() }
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style =
                        if (compact) {
                            MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                            )
                        } else MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = if (compact) 2.dp else 4.dp),
                )
            }
        }
    }
}

@Composable
internal fun WorkCardPlaceholder(
    compact: Boolean = false,
    shimmerPhase: State<Float>? = null,
) {
    val phase = shimmerPhase ?: rememberShimmerPhase()
    WhispCard(
        radius = if (compact) 14.dp else 18.dp,
        padding = PaddingValues(0.dp),
        spacing = 0.dp,
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(if (compact) 1.22f else 1.28f).whispShimmer(phase),
        )
        Column(
            Modifier.fillMaxWidth()
                .padding(
                    horizontal = if (compact) 8.dp else 12.dp,
                    vertical = if (compact) 7.dp else 10.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 6.dp),
        ) {
            ShimmerBar(0.88f, if (compact) 12.dp else 14.dp, phase)
            ShimmerBar(0.60f, if (compact) 11.dp else 13.dp, phase)
            ShimmerBar(0.42f, if (compact) 10.dp else 11.dp, phase)
        }
    }
}

@Composable
internal fun WorkGridSkeleton(modifier: Modifier = Modifier, compact: Boolean = false) {
    val bottomChrome = LocalBottomChromePadding.current
    val sharedShimmerPhase = rememberShimmerPhase()
    LazyVerticalGrid(
        columns = if (compact) CompactWorkGridCells else StandardWorkGridCells,
        modifier = modifier.fillMaxSize(),
        userScrollEnabled = false,
        contentPadding =
            if (compact)
                PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = 10.dp,
                    bottom = 10.dp + bottomChrome,
                )
            else
                PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 12.dp + bottomChrome,
                ),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp),
    ) {
        items(if (compact) 12 else 8) {
            WorkCardPlaceholder(compact = compact, shimmerPhase = sharedShimmerPhase)
        }
    }
}

@Composable
internal fun WorkListSkeleton(modifier: Modifier = Modifier) {
    val bottomChrome = LocalBottomChromePadding.current
    val sharedShimmerPhase = rememberShimmerPhase()
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        userScrollEnabled = false,
        contentPadding =
            PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp + bottomChrome),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(8) { CompactWorkRowPlaceholder(shimmerPhase = sharedShimmerPhase) }
    }
}

@Composable
internal fun CompactWorkRow(
    work: WorkEntity,
    image: WhispImage?,
    click: () -> Unit,
    modifier: Modifier = Modifier,
    progressFraction: Float? = null,
    offline: Boolean = false,
    hasSubtitles: Boolean = false,
    isPlaying: Boolean = false,
    isActiveWork: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = whispColors
    val borderColor =
        when {
            selected -> colors.accent
            isActiveWork -> colors.accent.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.outlineVariant
        }
    WhispCard(
        modifier = modifier,
        radius = 16.dp,
        border = borderColor,
        padding = PaddingValues(0.dp),
        spacing = 0.dp,
        onClick = click,
        onLongClick = onLongClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode) {
                Box(
                    Modifier.padding(end = 10.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(if (selected) colors.accent else Color.Transparent)
                        .border(
                            1.5.dp,
                            if (selected) colors.accent
                            else colors.textSecondary.copy(alpha = 0.6f),
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(
                            WhispIcons.Outlined.Check,
                            "已选中",
                            tint = colors.onAccent,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
            if (image != null) {
                Artwork(
                    image = image,
                    description = work.title,
                    modifier =
                        Modifier.size(width = 58.dp, height = 45.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    sharedKey = work.id,
                )
            } else {
                Box(
                    Modifier.size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        WhispIcons.Outlined.Headphones,
                        work.title,
                        tint = colors.textSecondary.copy(alpha = 0.7f),
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Column(Modifier.weight(1f).padding(start = 12.dp, end = 6.dp)) {
                val displayTitle =
                    remember(work.title) { shortTitle(work.title).ifBlank { work.title } }
                Text(
                    displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (isActiveWork) colors.accent else colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle =
                    remember(work.artist, work.rj) {
                        listOfNotNull(
                                work.artist.takeIf(String::isNotBlank),
                                work.rj?.takeIf(String::isNotBlank),
                            )
                            .joinToString(" · ")
                    }
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall.tnum,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (isActiveWork) {
                AnimatedPlayingBars(
                    color = colors.accent,
                    active = isPlaying,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
            if (offline || work.favorite || hasSubtitles) {
                WorkBadges(
                    favorite = work.favorite,
                    offline = offline,
                    hasSubtitles = hasSubtitles,
                    iconSize = 15.dp,
                    spacing = 6.dp,
                    offlineAlpha = 0.88f,
                )
            }
        }
        WorkProgressBar(progressFraction, height = 2.5.dp, trackAlpha = 0.40f)
    }
}

@Composable
internal fun CompactWorkRowPlaceholder(shimmerPhase: State<Float>? = null) {
    val phase = shimmerPhase ?: rememberShimmerPhase()
    WhispCardRow(radius = 16.dp, padding = PaddingValues(horizontal = 10.dp, vertical = 9.dp)) {
        Box(
            Modifier.size(width = 58.dp, height = 45.dp)
                .clip(RoundedCornerShape(10.dp))
                .whispShimmer(phase),
        )
        Column(
            Modifier.weight(1f).padding(start = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ShimmerBar(0.75f, 14.dp, phase)
            ShimmerBar(0.42f, 11.dp, phase)
        }
    }
}

@Composable
private fun WorkGridShell(
    modifier: Modifier,
    state: LazyGridState,
    tag: String?,
    compact: Boolean,
    header: (LazyGridScope.() -> Unit)?,
    footer: (LazyGridScope.() -> Unit)?,
    body: LazyGridScope.() -> Unit,
) {
    val bottomChrome = LocalBottomChromePadding.current
    LazyVerticalGrid(
        columns = if (compact) CompactWorkGridCells else StandardWorkGridCells,
        modifier =
            modifier.fillMaxSize().then(if (tag != null) Modifier.testTag(tag) else Modifier),
        state = state,
        contentPadding =
            if (compact)
                PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = 10.dp,
                    bottom = 14.dp + bottomChrome,
                )
            else
                PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 16.dp + bottomChrome,
                ),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp),
    ) {
        header?.invoke(this)
        body()
        footer?.invoke(this)
    }
}

@Composable
private fun WorkListShell(
    modifier: Modifier,
    state: LazyListState,
    tag: String?,
    header: (LazyListScope.() -> Unit)?,
    footer: (LazyListScope.() -> Unit)?,
    body: LazyListScope.() -> Unit,
) {
    val bottomChrome = LocalBottomChromePadding.current
    LazyColumn(
        modifier =
            modifier.fillMaxSize().then(if (tag != null) Modifier.testTag(tag) else Modifier),
        state = state,
        contentPadding =
            PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp + bottomChrome),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        header?.invoke(this)
        body()
        footer?.invoke(this)
    }
}

@Composable
internal fun <T> WorkGrid(
    items: List<T>,
    key: (T) -> Any,
    workOf: (T) -> WorkEntity,
    imageOf: (T) -> WhispImage?,
    onClick: (T) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    tag: String? = null,
    compact: Boolean = false,
    progressOf: ((T) -> Float?)? = null,
    offlineOf: ((T) -> Boolean)? = null,
    header: (LazyGridScope.() -> Unit)? = null,
    footer: (LazyGridScope.() -> Unit)? = null,
) {
    val reduced = LocalReducedMotion.current
    WorkGridShell(modifier, state, tag, compact, header, footer) {
        items(items = items, key = { item -> key(item) }) { item ->
            WorkCard(
                work = workOf(item),
                image = imageOf(item),
                click = { onClick(item) },
                modifier = if (reduced) Modifier else Modifier.animateItem(),
                progressFraction = progressOf?.invoke(item),
                offline = offlineOf?.invoke(item) == true,
                compact = compact,
            )
        }
    }
}

@Composable
internal fun <T> WorkList(
    items: List<T>,
    key: (T) -> Any,
    workOf: (T) -> WorkEntity,
    imageOf: (T) -> WhispImage?,
    onClick: (T) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    tag: String? = null,
    progressOf: ((T) -> Float?)? = null,
    offlineOf: ((T) -> Boolean)? = null,
    header: (LazyListScope.() -> Unit)? = null,
    footer: (LazyListScope.() -> Unit)? = null,
) {
    val reduced = LocalReducedMotion.current
    WorkListShell(modifier, state, tag, header, footer) {
        items(items = items, key = { item -> key(item) }) { item ->
            CompactWorkRow(
                work = workOf(item),
                image = imageOf(item),
                click = { onClick(item) },
                modifier = if (reduced) Modifier else Modifier.animateItem(),
                progressFraction = progressOf?.invoke(item),
                offline = offlineOf?.invoke(item) == true,
            )
        }
    }
}

@Composable
internal fun TrackRow(
    track: TrackEntity,
    active: Boolean,
    modifier: Modifier = Modifier,
    playing: Boolean = active,
    click: () -> Unit,
) {
    val colors = whispColors
    WhispCardRow(
        modifier =
            modifier.padding(horizontal = 16.dp, vertical = 2.dp).semantics {
                selected = active
                if (active) stateDescription = if (playing) "正在播放" else "当前曲目"
            },
        radius = 14.dp,
        color = if (active) colors.accent.copy(alpha = 0.11f) else Color.Transparent,
        border = if (active) colors.accent.copy(alpha = 0.28f) else Color.Transparent,
        padding = PaddingValues(horizontal = 14.dp, vertical = 13.dp),
        onClick = click,
    ) {
        if (track.order < 9999) {
            Text(
                "%02d".format(java.util.Locale.ROOT, track.order),
                color = if (active) colors.accent else colors.textSecondary,
                style = MaterialTheme.typography.labelLarge.tnum,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.widthIn(min = 30.dp).padding(end = 6.dp),
            )
        }
        Text(
            track.title,
            color = if (active) colors.accent else colors.textPrimary,
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 15.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 10.dp),
        )
        if (active) {
            AnimatedPlayingBars(
                color = colors.accent,
                active = playing,
                modifier = Modifier.padding(end = 8.dp),
            )
        }
        if (track.isVideo) {
            Icon(
                WhispIcons.Outlined.Videocam,
                "视频",
                tint = if (active) colors.accent.copy(alpha = 0.85f) else colors.textSecondary,
                modifier = Modifier.padding(end = 6.dp).size(16.dp),
            )
        }
        if (track.subtitleId != null) {
            Icon(
                WhispIcons.Outlined.Subtitles,
                "含字幕",
                tint =
                    if (active) colors.accent.copy(alpha = 0.85f)
                    else colors.secondaryAccent.copy(alpha = 0.85f),
                modifier = Modifier.padding(end = 8.dp).size(16.dp),
            )
        }
        if (track.durationMs > 0) {
            Text(
                clock(track.durationMs),
                color = if (active) colors.accent.copy(alpha = 0.9f) else colors.textSecondary,
                style = MaterialTheme.typography.bodySmall.tnum,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
internal fun PagedWorkGrid(
    items: androidx.paging.compose.LazyPagingItems<WorkEntity>,
    imageOf: (WorkEntity) -> WhispImage?,
    onClick: (WorkEntity) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    tag: String? = null,
    compact: Boolean = false,
    progressOf: ((WorkEntity) -> Float?)? = null,
    offlineOf: ((WorkEntity) -> Boolean)? = null,
    hasSubtitlesOf: ((WorkEntity) -> Boolean)? = null,
    activeWorkId: String? = null,
    isPlaying: Boolean = false,
    selectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    onLongClick: ((WorkEntity) -> Unit)? = null,
    header: (LazyGridScope.() -> Unit)? = null,
    footer: (LazyGridScope.() -> Unit)? = null,
) {
    val reduced = LocalReducedMotion.current
    WorkGridShell(modifier, state, tag, compact, header, footer) {
        items(
            count = items.itemCount,
            key = items.itemKey { it.id },
            contentType = items.itemContentType { "work" },
        ) { index ->
            val item = items[index]
            if (item == null) {
                WorkCardPlaceholder(compact = compact)
            } else {
                val active = item.id == activeWorkId
                WorkCard(
                    work = item,
                    image = imageOf(item),
                    click = { onClick(item) },
                    modifier = if (reduced) Modifier else Modifier.animateItem(),
                    progressFraction = progressOf?.invoke(item),
                    offline = offlineOf?.invoke(item) == true,
                    hasSubtitles = hasSubtitlesOf?.invoke(item) == true,
                    compact = compact,
                    isActiveWork = active,
                    isPlaying = active && isPlaying,
                    selectionMode = selectionMode,
                    selected = item.id in selectedIds,
                    onLongClick = onLongClick?.let { cb -> { cb(item) } },
                )
            }
        }
    }
}

@Composable
internal fun PagedWorkList(
    items: androidx.paging.compose.LazyPagingItems<WorkEntity>,
    imageOf: (WorkEntity) -> WhispImage?,
    onClick: (WorkEntity) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    tag: String? = null,
    progressOf: ((WorkEntity) -> Float?)? = null,
    offlineOf: ((WorkEntity) -> Boolean)? = null,
    hasSubtitlesOf: ((WorkEntity) -> Boolean)? = null,
    activeWorkId: String? = null,
    isPlaying: Boolean = false,
    selectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    onLongClick: ((WorkEntity) -> Unit)? = null,
    header: (LazyListScope.() -> Unit)? = null,
    footer: (LazyListScope.() -> Unit)? = null,
) {
    val reduced = LocalReducedMotion.current
    WorkListShell(modifier, state, tag, header, footer) {
        items(
            count = items.itemCount,
            key = items.itemKey { it.id },
            contentType = items.itemContentType { "work" },
        ) { index ->
            val item = items[index]
            if (item == null) {
                CompactWorkRowPlaceholder()
            } else {
                val active = item.id == activeWorkId
                CompactWorkRow(
                    work = item,
                    image = imageOf(item),
                    click = { onClick(item) },
                    modifier = if (reduced) Modifier else Modifier.animateItem(),
                    progressFraction = progressOf?.invoke(item),
                    offline = offlineOf?.invoke(item) == true,
                    hasSubtitles = hasSubtitlesOf?.invoke(item) == true,
                    isActiveWork = active,
                    isPlaying = active && isPlaying,
                    selectionMode = selectionMode,
                    selected = item.id in selectedIds,
                    onLongClick = onLongClick?.let { cb -> { cb(item) } },
                )
            }
        }
    }
}
