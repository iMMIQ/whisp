// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import app.whisp.data.BookmarkEntity
import app.whisp.data.LibraryStore
import app.whisp.data.SettingsStore
import app.whisp.data.SubtitleTimeline
import app.whisp.ui.clock
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A-B loop editing, sleep timer commands, anchor jump, and quick-bookmark capture. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackLoopControls(
    private val scope: CoroutineScope,
    private val library: LibraryStore,
    private val settings: SettingsStore,
    private val messages: MutableSharedFlow<String>,
    private val coordinator: PlaybackCoordinator,
) {
    private var pendingTimerJob: kotlinx.coroutines.Job? = null

    fun hasPendingTimerJob(): Boolean = pendingTimerJob?.isActive == true

    fun startSleepTimerFromSystem(minutes: Int): kotlinx.coroutines.Job {
        pendingTimerJob?.cancel()
        pendingTimerJob = null
        val targetMinutes = minutes.coerceAtLeast(0)
        val active = coordinator.activeTimer
        if (active != null && (targetMinutes == 0 || coordinator.hasLiveServiceBinding())) {
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            active.setMinutes(targetMinutes)
            return CompletableDeferred(Unit)
        }
        val optimisticDeadline = SleepTimer.deadlineMs(SystemClock.elapsedRealtime(), targetMinutes)
        coordinator.pendingTimerDeadlineMs = optimisticDeadline
        coordinator.pendingStopAfterTrack = false
        coordinator.state.update {
            it.copy(timerEnd = optimisticDeadline, timerStopAfterTrack = false)
        }
        if (targetMinutes == 0) {
            return CompletableDeferred(Unit)
        }
        val job = scope.launch {
            try {
                coordinator.ensurePlayer()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                coordinator.pendingTimerDeadlineMs = 0L
                coordinator.pendingStopAfterTrack = false
                coordinator.state.update {
                    it.copy(
                        timerEnd = coordinator.activeTimer?.deadlineMs ?: 0L,
                        timerStopAfterTrack = coordinator.activeTimer?.stopAfterTrack == true,
                    )
                }
                return@launch
            }
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            coordinator.activeTimer?.setMinutes(targetMinutes)
        }
        pendingTimerJob = job
        return job
    }

    fun quickBookmarkCurrent() {
        val player = coordinator.activePlayer ?: return
        val item = player.currentMediaItem ?: return
        val trackId = item.mediaId
        val workId = item.mediaMetadata.extras?.getString("workId") ?: return
        val clipStartMs = item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        val pos = clipStartMs + player.currentPosition.coerceAtLeast(0L)
        val cues = coordinator.subtitles.cues.value
        val fallbackTitle =
            coordinator.queueSnapshot[trackId]?.title?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() && it != "正在收听" }
        scope.launch {
            val offsetMs = library.loadSubtitleOffset(trackId)
            val cueIndex = SubtitleTimeline.current(cues, pos - offsetMs)
            val title =
                cues.getOrNull(cueIndex)?.text?.takeIf { it.isNotBlank() }
                    ?: fallbackTitle
                    ?: clock(pos)
            library.saveBookmark(
                BookmarkEntity(
                    id = UUID.randomUUID().toString(),
                    workId = workId,
                    trackId = trackId,
                    positionMs = pos,
                    title = title,
                ),
            )
            messages.tryEmit("已保存片段 · ${clock(pos)}")
        }
    }

    fun jumpToTimerStartAnchor() {
        val anchor =
            coordinator.activeTimer?.lastStartAnchor
                ?: settings.sleepStartAnchor.value?.let {
                    TimerStartAnchor(it.trackId, it.positionMs, it.workId)
                }
                ?: return
        val player = coordinator.activePlayer
        val matched =
            if (player != null && player.mediaItemCount > 0) {
                val currentIdx = player.currentMediaItemIndex
                val orderedIndices =
                    buildList(player.mediaItemCount) {
                        if (currentIdx in 0 until player.mediaItemCount) add(currentIdx)
                        for (i in 0 until player.mediaItemCount) {
                            if (i != currentIdx) add(i)
                        }
                    }
                orderedIndices.firstNotNullOfOrNull { idx ->
                    val item = player.getMediaItemAt(idx)
                    if (item.mediaId != anchor.trackId) return@firstNotNullOfOrNull null
                    val clip = item.clippingConfiguration
                    val clipStart = clip.startPositionMs.coerceAtLeast(0L)
                    val clipEnd = clip.endPositionMs
                    val fits =
                        anchor.positionMs >= clipStart &&
                            (clipEnd == C.TIME_END_OF_SOURCE || anchor.positionMs <= clipEnd)
                    if (fits) idx to clipStart else null
                }
            } else null
        if (player != null && matched != null) {
            val (index, clipStart) = matched
            player.seekTo(index, (anchor.positionMs - clipStart).coerceAtLeast(0L))
            coordinator.activeTimer?.clearStartAnchor()
            scope.launch { settings.saveSleepStartAnchor(null) }
        } else if (anchor.workId.isNotBlank()) {
            scope.launch {
                val detail = withContext(Dispatchers.IO) { library.workDetails(anchor.workId) }
                if (detail == null) {
                    coordinator.activeTimer?.clearStartAnchor()
                    settings.saveSleepStartAnchor(null)
                    messages.tryEmit("原作品已移除，无法回到定时起点")
                    return@launch
                }
                if (coordinator.guardSpeakerPlayback { jumpToTimerStartAnchor() }) return@launch
                coordinator.activeTimer?.clearStartAnchor()
                settings.saveSleepStartAnchor(null)
                coordinator.playWork(detail, anchor.trackId, startPosition = anchor.positionMs)
            }
        } else {
            coordinator.activeTimer?.clearStartAnchor()
            scope.launch { settings.saveSleepStartAnchor(null) }
            messages.tryEmit("外部媒体已离开队列，无法回到定时起点")
        }
    }

    fun setTimer(minutes: Int) {
        pendingTimerJob?.cancel()
        pendingTimerJob = null
        val active = coordinator.activeTimer
        if (active != null && (minutes <= 0 || coordinator.hasLiveServiceBinding())) {
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            active.setMinutes(minutes)
            return
        }
        if (minutes <= 0) {
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            coordinator.state.update { it.copy(timerEnd = 0L, timerStopAfterTrack = false) }
            return
        }
        startSleepTimerFromSystem(minutes)
    }

    fun extendTimer(deltaMinutes: Int): kotlinx.coroutines.Job {
        pendingTimerJob?.cancel()
        pendingTimerJob = null
        val active = coordinator.activeTimer
        if (active != null && coordinator.hasLiveServiceBinding()) {
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            active.extendMinutes(deltaMinutes)
            return CompletableDeferred(Unit)
        }
        val now = SystemClock.elapsedRealtime()
        val currentDeadline =
            maxOf(
                coordinator.pendingTimerDeadlineMs.takeIf { it > now } ?: 0L,
                active?.deadlineMs?.takeIf { it > now } ?: 0L,
            )
        val base = if (currentDeadline > now) currentDeadline else now
        val nextDeadline = (base + deltaMinutes * 60_000L).coerceAtMost(now + 180 * 60_000L)
        if (nextDeadline <= now) {
            active?.setMinutes(0)
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            coordinator.state.update { it.copy(timerEnd = 0L, timerStopAfterTrack = false) }
            return CompletableDeferred(Unit)
        }
        coordinator.pendingTimerDeadlineMs = nextDeadline
        coordinator.pendingStopAfterTrack = false
        coordinator.state.update { it.copy(timerEnd = nextDeadline, timerStopAfterTrack = false) }
        val targetMinutes = SleepTimer.remainingMinutes(nextDeadline, now).coerceIn(1, 180)
        val job = scope.launch {
            try {
                coordinator.ensurePlayer()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                coordinator.pendingTimerDeadlineMs = 0L
                coordinator.pendingStopAfterTrack = false
                coordinator.state.update {
                    it.copy(
                        timerEnd = coordinator.activeTimer?.deadlineMs ?: 0L,
                        timerStopAfterTrack = coordinator.activeTimer?.stopAfterTrack == true,
                    )
                }
                return@launch
            }
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            coordinator.activeTimer?.setMinutes(targetMinutes)
        }
        pendingTimerJob = job
        return job
    }

    fun setStopAfterTrack(enabled: Boolean) {
        pendingTimerJob?.cancel()
        pendingTimerJob = null
        val active = coordinator.activeTimer
        if (active != null && (!enabled || coordinator.hasLiveServiceBinding())) {
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            active.setStopAfterTrack(enabled)
            return
        }
        coordinator.pendingTimerDeadlineMs = 0L
        coordinator.pendingStopAfterTrack = enabled
        coordinator.state.update { it.copy(timerEnd = 0L, timerStopAfterTrack = enabled) }
        if (!enabled) return
        pendingTimerJob = scope.launch {
            try {
                coordinator.ensurePlayer()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                coordinator.pendingTimerDeadlineMs = 0L
                coordinator.pendingStopAfterTrack = false
                coordinator.state.update {
                    it.copy(
                        timerEnd = coordinator.activeTimer?.deadlineMs ?: 0L,
                        timerStopAfterTrack = coordinator.activeTimer?.stopAfterTrack == true,
                    )
                }
                return@launch
            }
            coordinator.pendingTimerDeadlineMs = 0L
            coordinator.pendingStopAfterTrack = false
            coordinator.activeTimer?.setStopAfterTrack(true)
        }
    }

    fun setLoop(start: Long, end: Long) {
        coordinator.loopDraftStart.value = -1L
        coordinator.activeLoop?.set(start, end)
    }

    fun setLoopDraftStart(positionMs: Long) {
        val player = coordinator.activePlayer ?: return
        if (player.currentMediaItem == null) return
        val duration = player.duration.takeIf { it > 0 }
        val clamped =
            if (duration != null) positionMs.coerceIn(0L, duration)
            else positionMs.coerceAtLeast(0L)
        coordinator.activeLoop?.clear()
        coordinator.loopDraftStart.value = clamped
    }

    fun adjustLoop(deltaStartMs: Long = 0L, deltaEndMs: Long = 0L, preview: Boolean = false) {
        val loop = coordinator.activeLoop ?: return
        val player = coordinator.activePlayer ?: return
        val duration = player.duration.takeIf { it > 0L }
        if (loop.active) {
            val minSpan = 500L
            val maxEnd = duration ?: Long.MAX_VALUE
            var nextStart = loop.startMs
            var nextEnd = loop.endMs.coerceAtMost(maxEnd)
            if (deltaStartMs != 0L) {
                val upperStart = (nextEnd - minSpan).coerceAtLeast(0L)
                nextStart = (loop.startMs + deltaStartMs).coerceIn(0L, upperStart)
            }
            if (deltaEndMs != 0L) {
                val lowerEnd = (nextStart + minSpan).coerceAtMost(maxEnd)
                nextEnd = (loop.endMs + deltaEndMs).coerceIn(lowerEnd, maxEnd)
            }
            if (nextEnd - nextStart >= minSpan) {
                loop.set(nextStart, nextEnd)
                if (preview) {
                    val previewTarget =
                        if (deltaEndMs != 0L && deltaStartMs == 0L) {
                            (nextEnd - 1_500L).coerceAtLeast(nextStart)
                        } else {
                            nextStart
                        }
                    player.seekTo(previewTarget)
                }
            }
        } else if (coordinator.loopDraftStart.value >= 0L && deltaStartMs != 0L) {
            val upper = duration ?: Long.MAX_VALUE
            val next = (coordinator.loopDraftStart.value + deltaStartMs).coerceIn(0L, upper)
            coordinator.loopDraftStart.value = next
            if (preview) player.seekTo(next)
        }
    }

    fun restoreLastClearedLoop() {
        val prev = coordinator.activeLoop?.lastClearedBySeek ?: return
        val player = coordinator.activePlayer ?: return
        coordinator.activeLoop?.set(prev.startMs, prev.endMs)
        player.seekTo(prev.startMs)
    }

    fun dismissClearedLoop() {
        coordinator.activeLoop?.dismissClearedHistory()
        coordinator.lastClearedLoop.value = null
    }

    fun markLoopStart() {
        val player = coordinator.activePlayer ?: return
        if (player.currentMediaItem == null) return
        coordinator.activeLoop?.clear()
        coordinator.loopDraftStart.value = player.currentPosition.coerceAtLeast(0L)
    }

    fun markLoopEnd(): Boolean {
        val player = coordinator.activePlayer ?: return false
        val start = coordinator.loopDraftStart.value
        val end = player.currentPosition.coerceAtLeast(0L)
        if (start < 0L || end - start < 500L) {
            coordinator.reportError("循环区间需至少 0.5 秒")
            return false
        }
        coordinator.loopDraftStart.value = -1L
        coordinator.activeLoop?.set(start, end)
        return true
    }

    fun clearLoop() {
        coordinator.loopDraftStart.value = -1L
        coordinator.activeLoop?.clear()
    }
}
