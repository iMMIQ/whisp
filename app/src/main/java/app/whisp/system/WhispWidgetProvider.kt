// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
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
 * Lightweight dark-themed home screen widget for one-tap bedside resume and sleep-timer control.
 * Honors [Settings.hideArtwork] and [Settings.appLockEnabled] privacy toggles.
 */
class WhispWidgetProvider : AppWidgetProvider() {
    companion object {
        const val ACTION_TOGGLE_PLAY = "app.whisp.widget.TOGGLE_PLAY"
        const val ACTION_EXTEND_TIMER = "app.whisp.widget.EXTEND_TIMER"
        private const val PI_FLAGS =
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        private val updateLock = Any()
        private var activeUpdateJob: Job? = null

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
            val job =
                graph.scope.launch {
                    try {
                        if (awaitAction != null) {
                            withTimeoutOrNull(4_000L) { awaitAction.join() }
                        }
                        val settings = graph.settings.settingsUpdates.first()
                        val state = graph.playbackOrNull()?.state?.value ?: PlaybackState()
                        val privateMode = settings.isPrivateExternalMetadata
                        val remaining = SleepTimer.remainingMinutes(state.timerEnd)
                        val isExternalTrack = state.trackId?.startsWith("external|") == true
                        val resolved =
                            if (privateMode) null
                            else if (isExternalTrack) {
                                val extTitle =
                                    graph
                                        .playbackOrNull()
                                        ?.queueTracks
                                        ?.value
                                        ?.firstOrNull { it.id == state.trackId }
                                        ?.title
                                        ?.takeIf { it.isNotBlank() } ?: "外部媒体"
                                extTitle to "外部文件"
                            } else
                                withContext(Dispatchers.IO) {
                                    val dao = graph.database.library()
                                    val workId =
                                        state.trackId?.let { dao.track(it)?.workId }
                                            ?: dao.latestProgress()?.workId
                                    workId
                                        ?.let { dao.work(it) }
                                        ?.let {
                                            shortTitle(it.title).ifBlank { it.title } to it.artist
                                        }
                                }
                        val title =
                            if (privateMode) if (state.playWhenReady) "正在收听" else "Whisp"
                            else resolved?.first ?: "Whisp"
                        val subtitle =
                            when {
                                remaining > 0 ->
                                    if (privateMode) "助眠定时剩余约 $remaining 分钟"
                                    else "助眠剩余约 $remaining 分钟"
                                state.timerStopAfterTrack -> "播完当前曲目后停止"
                                !privateMode && !resolved?.second.isNullOrBlank() -> resolved.second
                                state.playWhenReady -> if (privateMode) "点击控制播放" else "正在播放"
                                else -> context.getString(R.string.widget_default_subtitle)
                            }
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
                            appWidgetIds.forEach { widgetId ->
                                val views =
                                    RemoteViews(context.packageName, R.layout.widget_whisp_player)
                                views.setTextViewText(R.id.widget_title, title)
                                val useLiveCountdown = state.timerEnd > 0L && remaining > 0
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
                                views.setTextViewText(
                                    R.id.widget_play_btn,
                                    if (state.playWhenReady) "暂停"
                                    else context.getString(R.string.widget_action_play),
                                )
                                views.setTextViewText(
                                    R.id.widget_timer_btn,
                                    if (remaining > 0) "+15分"
                                    else context.getString(R.string.widget_action_timer),
                                )
                                views.setOnClickPendingIntent(R.id.widget_root, openPending)
                                views.setOnClickPendingIntent(R.id.widget_play_btn, togglePending)
                                views.setOnClickPendingIntent(R.id.widget_timer_btn, timerPending)
                                manager.updateAppWidget(widgetId, views)
                            }
                        }
                    } finally {
                        pendingResult?.finish()
                    }
                }
            if (pendingResult == null) {
                synchronized(updateLock) {
                    activeUpdateJob?.cancel()
                    activeUpdateJob = job
                }
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pending = goAsync()
        updateWidgetsAsync(context, appWidgetManager, appWidgetIds, pendingResult = pending)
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
                            graph.playback.extendTimer(15)
                            null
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
