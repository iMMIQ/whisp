// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.whisp.AppGraph
import app.whisp.MainActivity
import app.whisp.WhispApp
import app.whisp.playback.SleepTimer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

abstract class WhispTileService : TileService() {
    protected val graph: AppGraph
        get() = (application as WhispApp).graph

    private var stateJob: Job? = null
    private var listening = false

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        syncTile()
        ensureListening()
    }

    protected fun ensureListening() {
        if (!listening || stateJob?.isActive == true) return
        stateJob =
            graph.mainScope.launch {
                if (graph.playbackOrNull() == null) {
                    graph.playbackInitialized.first { it }
                }
                graph.playback.state.collect { syncTile() }
            }
    }

    override fun onStopListening() {
        listening = false
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listening = false
        stateJob?.cancel()
        stateJob = null
        super.onDestroy()
    }

    protected abstract fun syncTile()

    protected fun renderTile(active: Boolean, label: String, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = label
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = subtitle
        tile.updateTile()
    }
}

/** Quick Settings tile to cycle a bedtime sleep timer (30m -> 60m -> Off) without unlocking. */
class WhispSleepTimerTileService : WhispTileService() {
    override fun onClick() {
        super.onClick()
        val remaining =
            SleepTimer.remainingMinutes(graph.playbackOrNull()?.state?.value?.timerEnd ?: 0L)
        val next = if (remaining <= 0) 30 else if (remaining <= 35) 60 else 0
        graph.playback.startSleepTimerFromSystem(next)
        ensureListening()
        updateUi(next)
    }

    override fun syncTile() =
        updateUi(SleepTimer.remainingMinutes(graph.playbackOrNull()?.state?.value?.timerEnd ?: 0L))

    private fun updateUi(minutes: Int) =
        renderTile(
            active = minutes > 0,
            label = "Whisp 定时",
            subtitle = if (minutes > 0) "剩余约 $minutes 分钟" else "点击开启 30 分钟",
        )
}

/** Quick Settings tile to resume or pause the latest Whisp playback directly from shade. */
class WhispResumeTileService : WhispTileService() {
    override fun onClick() {
        super.onClick()
        val playing = graph.playbackOrNull()?.state?.value?.playWhenReady == true
        // Android 12+ (API 31+) disallows starting a mediaPlayback foreground service directly
        // from TileService.onClick() while the app has no visible Activity. Launch MainActivity
        // via startActivityAndCollapse to elevate legally into the foreground before resuming.
        val launchForegroundResume = !playing && Build.VERSION.SDK_INT >= 31 && !graph.hasActiveUi()
        val perform = {
            if (launchForegroundResume) {
                val intent =
                    Intent(this, MainActivity::class.java)
                        .setAction(ExternalIntentParser.ACTION_RESUME_PLAYBACK)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP,
                        )
                if (Build.VERSION.SDK_INT >= 34) {
                    val pending =
                        PendingIntent.getActivity(
                            this,
                            0,
                            intent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    startActivityAndCollapse(pending)
                } else {
                    @Suppress("DEPRECATION")
                    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
                    startActivityAndCollapse(intent)
                }
            } else {
                graph.playback.togglePlayFromSystem()
                ensureListening()
                syncTile()
            }
        }
        // Fail closed on cold start from lock screen before DataStore settings have loaded.
        val requireUnlock =
            !playing &&
                isLocked &&
                (!graph.settings.hasLoadedSettings || graph.settings.settings.value.appLockEnabled)
        if (requireUnlock) {
            unlockAndRun(perform)
        } else {
            perform()
        }
    }

    override fun syncTile() = updateUi(graph.playbackOrNull()?.state?.value?.playWhenReady == true)

    private fun updateUi(playing: Boolean) =
        renderTile(
            active = playing,
            label = if (playing) "正在收听" else "继续收听",
            subtitle = if (playing) "点击暂停" else "Whisp",
        )
}
