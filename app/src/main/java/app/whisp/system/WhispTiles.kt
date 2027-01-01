// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.whisp.AppGraph
import app.whisp.WhispApp
import app.whisp.playback.SleepTimer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

abstract class WhispTileService : TileService() {
    protected val graph: AppGraph
        get() = (application as WhispApp).graph

    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
        ensureListening()
    }

    protected fun ensureListening() {
        if (stateJob?.isActive == true) return
        stateJob =
            graph.mainScope.launch {
                if (graph.playbackOrNull() == null) {
                    graph.playbackInitialized.first { it }
                }
                graph.playback.state.collect { syncTile() }
            }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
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
        val perform = {
            graph.playback.togglePlayFromSystem()
            ensureListening()
            syncTile()
        }
        val playing = graph.playbackOrNull()?.state?.value?.playWhenReady == true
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
