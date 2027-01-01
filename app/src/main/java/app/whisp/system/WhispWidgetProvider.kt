// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.createBitmap
import app.whisp.MainActivity
import app.whisp.R
import app.whisp.WhispApp
import app.whisp.playback.SleepTimer
import app.whisp.ui.PlaybackState
import app.whisp.ui.shortTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Home screen playback widget with cover thumbnail, progress bar, resume toggle, and quick sleep
 * timer. Respects [Settings.hideArtwork] and [Settings.appLockEnabled].
 */
class WhispWidgetProvider : AppWidgetProvider() {
    companion object {
        const val ACTION_TOGGLE_PLAY = "app.whisp.widget.TOGGLE_PLAY"
        const val ACTION_EXTEND_TIMER = "app.whisp.widget.EXTEND_TIMER"
        private const val PI_FLAGS =
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        private val updateLock = Any()
        private var activeUpdateJob: Job? = null
        private var updateGeneration = 0L
        private var pendingForcedPublish = false
        private var lastPublishedSignature: WidgetRenderSignature? = null
        private val artworkCacheLock = Any()
        private var cachedArtworkKey: String? = null
        private var cachedArtworkBitmap: Bitmap? = null

        internal data class WidgetRenderSignature(
            val widgetIdsKey: String,
            val privateMode: Boolean,
            val title: String,
            val subtitle: String,
            val useLiveCountdown: Boolean,
            val timerEnd: Long,
            val progressPermille: Int?,
            val playWhenReady: Boolean,
            val timerButtonLabel: String,
            val artworkKey: String?,
        )

        internal fun resetRenderSignatureForTest() {
            synchronized(updateLock) {
                lastPublishedSignature = null
                pendingForcedPublish = false
            }
        }

        private fun cachedRoundedArtwork(
            coverId: String,
            bytes: ByteArray,
            sizePx: Int,
            radiusPx: Float,
            isCurrentGeneration: () -> Boolean,
        ): Bitmap? {
            val key = "$coverId|$sizePx|${bytes.size}"
            synchronized(artworkCacheLock) {
                val existing = cachedArtworkBitmap
                if (cachedArtworkKey == key && existing != null && !existing.isRecycled) {
                    return existing
                }
            }
            val decoded = runCatching { decodeRoundedArtwork(bytes, sizePx, radiusPx) }.getOrNull()
            if (decoded != null && isCurrentGeneration()) {
                synchronized(artworkCacheLock) {
                    if (isCurrentGeneration()) {
                        cachedArtworkKey = key
                        cachedArtworkBitmap = decoded
                    }
                }
            }
            return decoded
        }

        fun requestUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids =
                manager.getAppWidgetIds(ComponentName(context, WhispWidgetProvider::class.java))
            if (ids.isNotEmpty()) updateWidgetsAsync(context, manager, ids)
        }

        private fun broadcastIntent(context: Context, requestCode: Int, action: String) =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(context, WhispWidgetActionReceiver::class.java).setAction(action),
                PI_FLAGS,
            )

        private data class WidgetMediaSnapshot(
            val title: String,
            val artist: String,
            val artwork: Bitmap?,
            val artworkKey: String?,
            val progressPermille: Int?,
        )

        private fun decodeRoundedArtwork(bytes: ByteArray, sizePx: Int, radiusPx: Float): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            val minSide = minOf(bounds.outWidth, bounds.outHeight)
            while (minSide / (sample * 2) >= sizePx) sample *= 2
            val src =
                BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return null
            return try {
                val out = createBitmap(sizePx, sizePx)
                val canvas = Canvas(out)
                val scale = maxOf(sizePx.toFloat() / src.width, sizePx.toFloat() / src.height)
                val dx = (sizePx - src.width * scale) * 0.5f
                val dy = (sizePx - src.height * scale) * 0.5f
                val matrix =
                    Matrix().apply {
                        setScale(scale, scale)
                        postTranslate(dx, dy)
                    }
                val shader =
                    BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                        setLocalMatrix(matrix)
                    }
                val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                        this.shader = shader
                    }
                canvas.drawRoundRect(
                    RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()),
                    radiusPx,
                    radiusPx,
                    paint,
                )
                out
            } finally {
                src.recycle()
            }
        }

        internal fun updateWidgetsAsync(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray,
            pendingResult: PendingResult? = null,
            awaitAction: Job? = null,
        ) {
            val graph = (context.applicationContext as? WhispApp)?.graph
            if (graph == null) {
                pendingResult?.finish()
                return
            }
            fun isCurrentGeneration(gen: Long): Boolean =
                synchronized(updateLock) { updateGeneration == gen }

            val launchBody: suspend () -> Unit = body@{
                try {
                    if (awaitAction != null) {
                        withTimeoutOrNull(4_000L) { awaitAction.join() }
                    }
                    val generation = synchronized(updateLock) { ++updateGeneration }
                    val settings = graph.settings.settingsUpdates.first()
                    val playback = graph.playbackOrNull()
                    val state = playback?.state?.value ?: PlaybackState()
                    val privateMode = settings.isPrivateExternalMetadata
                    if (privateMode) {
                        synchronized(artworkCacheLock) {
                            cachedArtworkKey = null
                            cachedArtworkBitmap = null
                        }
                    }
                    val remaining = SleepTimer.remainingMinutes(state.timerEnd)
                    val isExternalTrack = state.trackId?.startsWith("external|") == true
                    // ExoPlayer / MediaController must only be read on its application looper.
                    val livePositionMs =
                        if (!privateMode && playback != null && state.trackId != null) {
                            withContext(Dispatchers.Main.immediate) { playback.currentPosition() }
                        } else {
                            state.positionMs
                        }
                    val artPx =
                        (52f * context.resources.displayMetrics.density).toInt().coerceIn(96, 192)
                    val artRadius = artPx * 0.24f
                    val resolved: WidgetMediaSnapshot? =
                        if (privateMode) null
                        else if (isExternalTrack) {
                            val extTitle =
                                playback
                                    ?.queueTracks
                                    ?.value
                                    ?.firstOrNull { it.id == state.trackId }
                                    ?.title
                                    ?.takeIf { it.isNotBlank() } ?: "外部媒体"
                            val dur = state.durationMs
                            val permille =
                                if (dur > 0L)
                                    ((livePositionMs * 1000L) / dur).toInt().coerceIn(0, 1000)
                                else null
                            WidgetMediaSnapshot(extTitle, "外部文件", null, null, permille)
                        } else
                            withContext(Dispatchers.IO) {
                                val dao = graph.database.library()
                                val activeTrack = state.trackId?.let { dao.track(it) }
                                val latestProgress =
                                    if (activeTrack == null) dao.latestProgress() else null
                                val workId = activeTrack?.workId ?: latestProgress?.workId
                                val work = workId?.let { dao.work(it) } ?: return@withContext null
                                var artKey: String? = null
                                val artBitmap =
                                    work.coverId?.let { coverId ->
                                        graph.images.thumbnailBytes(coverId)?.let { bytes ->
                                            artKey = "$coverId|${bytes.size}"
                                            cachedRoundedArtwork(
                                                coverId,
                                                bytes,
                                                artPx,
                                                artRadius,
                                            ) {
                                                isCurrentGeneration(generation)
                                            }
                                        }
                                    }
                                val dur =
                                    state.durationMs.takeIf { state.trackId != null && it > 0L }
                                        ?: activeTrack?.durationMs?.takeIf { it > 0L }
                                        ?: latestProgress?.trackId?.let {
                                            dao.track(it)?.durationMs
                                        }
                                        ?: 0L
                                val pos =
                                    if (state.trackId != null) livePositionMs
                                    else latestProgress?.positionMs ?: 0L
                                val permille =
                                    if (dur > 0L && pos > 0L)
                                        ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                                    else null
                                WidgetMediaSnapshot(
                                    title = shortTitle(work.title).ifBlank { work.title },
                                    artist = work.artist,
                                    artwork = artBitmap,
                                    artworkKey = artKey,
                                    progressPermille = permille,
                                )
                            }
                    val title =
                        if (privateMode) if (state.playWhenReady) "正在收听" else "Whisp"
                        else resolved?.title ?: "Whisp"
                    val subtitle =
                        when {
                            remaining > 0 ->
                                if (privateMode) "助眠定时剩余约 $remaining 分钟" else "助眠剩余约 $remaining 分钟"
                            state.timerStopAfterTrack -> "播完当前曲目后停止"
                            !privateMode && !resolved?.artist.isNullOrBlank() -> resolved.artist
                            state.playWhenReady -> if (privateMode) "点击控制播放" else "正在播放"
                            else -> context.getString(R.string.widget_default_subtitle)
                        }
                    val useLiveCountdown = state.timerEnd > 0L && remaining > 0
                    val progress = if (privateMode) null else resolved?.progressPermille
                    val timerButtonLabel =
                        if (remaining > 0) "+15分"
                        else context.getString(R.string.widget_action_timer)
                    val signature =
                        WidgetRenderSignature(
                            widgetIdsKey = appWidgetIds.sorted().joinToString(","),
                            privateMode = privateMode,
                            title = title,
                            subtitle = subtitle,
                            useLiveCountdown = useLiveCountdown,
                            timerEnd = if (useLiveCountdown) state.timerEnd else 0L,
                            progressPermille = progress,
                            playWhenReady = state.playWhenReady,
                            timerButtonLabel = timerButtonLabel,
                            artworkKey = if (privateMode) null else resolved?.artworkKey,
                        )
                    val openPending =
                        PendingIntent.getActivity(
                            context,
                            201,
                            Intent(context, MainActivity::class.java)
                                .setAction(ExternalIntentParser.ACTION_OPEN_PLAYER)
                                .addFlags(
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                                ),
                            PI_FLAGS,
                        )
                    val togglePending = broadcastIntent(context, 202, ACTION_TOGGLE_PLAY)
                    val timerPending = broadcastIntent(context, 203, ACTION_EXTEND_TIMER)

                    withContext(Dispatchers.Main.immediate) {
                        val staleOrUnchanged =
                            synchronized(updateLock) {
                                val stale =
                                    updateGeneration != generation ||
                                        (!privateMode &&
                                            graph.settings.hasLoadedSettings &&
                                            graph.settings.settings.value.isPrivateExternalMetadata)
                                val mustPublish = pendingResult != null || pendingForcedPublish
                                stale || (!mustPublish && lastPublishedSignature == signature)
                            }
                        if (staleOrUnchanged) return@withContext
                        appWidgetIds.forEach { widgetId ->
                            val views =
                                RemoteViews(context.packageName, R.layout.widget_whisp_player)
                            val artwork = if (privateMode) null else resolved?.artwork
                            if (artwork != null) {
                                views.setImageViewBitmap(R.id.widget_artwork, artwork)
                            } else {
                                views.setImageViewResource(
                                    R.id.widget_artwork,
                                    R.drawable.ic_whisp_fg,
                                )
                            }
                            views.setTextViewText(R.id.widget_title, title)
                            if (useLiveCountdown) {
                                views.setViewVisibility(R.id.widget_subtitle, View.GONE)
                                views.setViewVisibility(
                                    R.id.widget_timer_chronometer,
                                    View.VISIBLE,
                                )
                                views.setChronometerCountDown(
                                    R.id.widget_timer_chronometer,
                                    true,
                                )
                                views.setChronometer(
                                    R.id.widget_timer_chronometer,
                                    state.timerEnd,
                                    if (privateMode) "助眠定时剩余 %s" else "助眠剩余 %s",
                                    true,
                                )
                            } else {
                                views.setViewVisibility(
                                    R.id.widget_timer_chronometer,
                                    View.GONE,
                                )
                                views.setViewVisibility(R.id.widget_subtitle, View.VISIBLE)
                                views.setTextViewText(R.id.widget_subtitle, subtitle)
                            }
                            if (progress != null) {
                                views.setViewVisibility(R.id.widget_progress, View.VISIBLE)
                                views.setProgressBar(
                                    R.id.widget_progress,
                                    1000,
                                    progress,
                                    false,
                                )
                            } else {
                                views.setViewVisibility(R.id.widget_progress, View.GONE)
                            }
                            views.setTextViewText(
                                R.id.widget_play_btn,
                                if (state.playWhenReady) "暂停"
                                else context.getString(R.string.widget_action_play),
                            )
                            views.setTextViewText(R.id.widget_timer_btn, timerButtonLabel)
                            views.setOnClickPendingIntent(R.id.widget_root, openPending)
                            views.setOnClickPendingIntent(R.id.widget_play_btn, togglePending)
                            views.setOnClickPendingIntent(R.id.widget_timer_btn, timerPending)
                            manager.updateAppWidget(widgetId, views)
                        }
                        synchronized(updateLock) {
                            if (updateGeneration == generation) {
                                lastPublishedSignature = signature
                                pendingForcedPublish = false
                            }
                        }
                    }
                } finally {
                    pendingResult?.finish()
                }
            }
            if (pendingResult == null) {
                synchronized(updateLock) {
                    activeUpdateJob?.cancel()
                    activeUpdateJob = graph.scope.launch { launchBody() }
                }
            } else {
                synchronized(updateLock) { pendingForcedPublish = true }
                graph.scope.launch { launchBody() }
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pending = goAsync()
        val allIds =
            (appWidgetManager
                    .getAppWidgetIds(ComponentName(context, WhispWidgetProvider::class.java))
                    .toSet() + appWidgetIds.toSet())
                .toIntArray()
        updateWidgetsAsync(context, appWidgetManager, allIds, pendingResult = pending)
    }
}

/**
 * Non-exported receiver for widget control actions so third-party apps cannot spoof playback or
 * sleep-timer broadcasts to bypass App Lock or Speaker Guard.
 */
class WhispWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val graph = (context.applicationContext as? WhispApp)?.graph ?: return
        when (intent.action) {
            WhispWidgetProvider.ACTION_TOGGLE_PLAY,
            WhispWidgetProvider.ACTION_EXTEND_TIMER -> {
                val pending = goAsync()
                val manager = AppWidgetManager.getInstance(context)
                val ids =
                    manager?.getAppWidgetIds(
                        ComponentName(context, WhispWidgetProvider::class.java),
                    ) ?: IntArray(0)
                val actionJob: Job? =
                    if (intent.action == WhispWidgetProvider.ACTION_TOGGLE_PLAY) {
                        graph.playback.togglePlayFromSystem()
                    } else {
                        val remaining =
                            SleepTimer.remainingMinutes(
                                graph.playbackOrNull()?.state?.value?.timerEnd ?: 0L,
                            )
                        if (remaining > 0) {
                            graph.playback.extendTimerFromSystem(15)
                        } else {
                            graph.playback.startSleepTimerFromSystem(30)
                        }
                    }
                if (manager != null && ids.isNotEmpty()) {
                    WhispWidgetProvider.updateWidgetsAsync(
                        context,
                        manager,
                        ids,
                        pendingResult = pending,
                        awaitAction = actionJob,
                    )
                } else if (actionJob != null) {
                    graph.scope.launch {
                        try {
                            withTimeoutOrNull(4_000L) { actionJob.join() }
                        } finally {
                            pending.finish()
                        }
                    }
                } else {
                    pending.finish()
                }
            }
        }
    }
}
