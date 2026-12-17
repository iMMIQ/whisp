// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import app.whisp.MainActivity
import app.whisp.R
import app.whisp.WhispApp
import app.whisp.playback.SleepTimer
import app.whisp.ui.shortTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                Intent(context, WhispWidgetProvider::class.java).setAction(action),
                PI_FLAGS,
            )

        private fun updateWidgetsAsync(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray,
            pendingResult: PendingResult? = null,
            afterActionDelayMs: Long = 0L,
        ) {
            val graph = (context.applicationContext as? WhispApp)?.graph
            if (graph == null) {
                pendingResult?.finish()
                return
            }
            graph.scope.launch {
                try {
                    if (afterActionDelayMs > 0L) delay(afterActionDelayMs)
                    val settings = graph.settings.settingsUpdates.first()
                    val state = graph.playback.state.value
                    val privateMode = settings.hideArtwork || settings.appLockEnabled
                    val remaining = SleepTimer.remainingMinutes(state.timerEnd)
                    val resolved =
                        if (privateMode) null
                        else
                            withContext(Dispatchers.IO) {
                                val workId =
                                    state.trackId?.let { graph.library.dao.track(it)?.workId }
                                        ?: graph.library.dao.latestProgress()?.workId
                                workId
                                    ?.let { graph.library.dao.work(it) }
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
                                if (privateMode) "助眠定时剩余约 $remaining 分钟" else "助眠剩余约 $remaining 分钟"
                            state.timerStopAfterTrack -> "播完当前曲目后停止"
                            !privateMode && !resolved?.second.isNullOrBlank() -> resolved.second
                            state.playWhenReady -> if (privateMode) "点击控制播放" else "正在播放"
                            else -> "轻触继续收听"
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
                            views.setTextViewText(R.id.widget_subtitle, subtitle)
                            views.setTextViewText(
                                R.id.widget_play_btn,
                                if (state.playWhenReady) "暂停" else "播放",
                            )
                            views.setTextViewText(
                                R.id.widget_timer_btn,
                                if (remaining > 0) "+15分" else "定时30分",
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

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val graph = (context.applicationContext as? WhispApp)?.graph ?: return
        when (intent.action) {
            ACTION_TOGGLE_PLAY,
            ACTION_EXTEND_TIMER -> {
                val pending = goAsync()
                val manager = AppWidgetManager.getInstance(context)
                val ids =
                    manager?.getAppWidgetIds(
                        ComponentName(context, WhispWidgetProvider::class.java),
                    ) ?: IntArray(0)
                if (intent.action == ACTION_TOGGLE_PLAY) {
                    graph.playback.togglePlayFromSystem()
                } else {
                    val remaining = SleepTimer.remainingMinutes(graph.playback.state.value.timerEnd)
                    if (remaining > 0) graph.playback.extendTimer(15)
                    else graph.playback.startSleepTimerFromSystem(30)
                }
                if (manager != null && ids.isNotEmpty()) {
                    updateWidgetsAsync(
                        context,
                        manager,
                        ids,
                        pendingResult = pending,
                        afterActionDelayMs = 250L,
                    )
                } else {
                    pending.finish()
                }
            }
        }
    }
}
