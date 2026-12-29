// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.testing

import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.StubPlayer
import app.whisp.data.SecretStore
import app.whisp.playback.LoopMessageScheduler
import app.whisp.playback.PlaybackPlayerHost
import app.whisp.playback.SleepAlarmScheduler
import app.whisp.system.AudioOutputKind
import app.whisp.system.AudioOutputPort
import app.whisp.system.AudioOutputSnapshot
import app.whisp.system.WhispClock
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Controllable monotonic + wall clock for deterministic virtual-time tests. */
class FakeClock(
    private var elapsedMs: Long = 100_000L,
    private var wallMs: Long = 1_700_000_000_000L,
) : WhispClock {
    override fun elapsedRealtimeMs(): Long = elapsedMs

    override fun currentTimeMillis(): Long = wallMs

    fun advanceBy(deltaMs: Long) {
        require(deltaMs >= 0L)
        elapsedMs += deltaMs
        wallMs += deltaMs
    }

    fun setElapsed(newElapsedMs: Long) {
        elapsedMs = newElapsedMs
    }
}

/** Controllable audio output route double for Speaker Guard & per-device profile testing. */
class FakeAudioOutputPort(
    initial: AudioOutputSnapshot = AudioOutputSnapshot(),
) : AudioOutputPort {
    private val _output = MutableStateFlow(initial)
    override val output: StateFlow<AudioOutputSnapshot> = _output.asStateFlow()

    override fun refresh(): AudioOutputSnapshot = _output.value

    fun setOutput(snapshot: AudioOutputSnapshot) {
        _output.value = snapshot
    }

    fun setSpeaker() = setOutput(AudioOutputSnapshot())

    fun setBluetooth(name: String) =
        setOutput(
            AudioOutputSnapshot(
                kind = AudioOutputKind.BLUETOOTH,
                label = name,
                deviceKey = "bluetooth|${name.lowercase()}",
                hasExternalOutput = true,
            ),
        )

    fun setWired(name: String = "有线耳机") =
        setOutput(
            AudioOutputSnapshot(
                kind = AudioOutputKind.WIRED_HEADSET,
                label = name,
                deviceKey = "wired_headset|${name.lowercase()}",
                hasExternalOutput = true,
            ),
        )

    fun setUsb(name: String = "USB DAC") =
        setOutput(
            AudioOutputSnapshot(
                kind = AudioOutputKind.USB_AUDIO,
                label = name,
                deviceKey = "usb_audio|${name.lowercase()}",
                hasExternalOutput = true,
            ),
        )
}

/** Deterministic sleep alarm double so alarm wakeups & fallback paths run synchronously in JVM. */
internal class FakeSleepAlarmScheduler(
    var allowAlarm: Boolean = true,
    var allowInexactAlarm: Boolean = false,
) : SleepAlarmScheduler {
    var registered: Boolean = false
        private set

    var scheduledTriggerMs: Long? = null
        private set

    var scheduledInexactTriggerMs: Long? = null
        private set

    private var onWake: (() -> Unit)? = null

    override fun register(onWake: () -> Unit) {
        this.onWake = onWake
        registered = true
    }

    override fun scheduleWake(triggerAtElapsedMs: Long): Boolean {
        if (!allowAlarm) return false
        scheduledTriggerMs = triggerAtElapsedMs
        scheduledInexactTriggerMs = null
        return true
    }

    override fun scheduleInexactWake(triggerAtElapsedMs: Long, deadlineMs: Long): Boolean {
        if (!allowInexactAlarm) return false
        scheduledInexactTriggerMs = triggerAtElapsedMs
        scheduledTriggerMs = null
        return true
    }

    override fun cancel() {
        scheduledTriggerMs = null
        scheduledInexactTriggerMs = null
    }

    override fun unregister() {
        onWake = null
        registered = false
        scheduledTriggerMs = null
        scheduledInexactTriggerMs = null
    }

    fun fireWake() {
        scheduledTriggerMs = null
        scheduledInexactTriggerMs = null
        onWake?.invoke()
    }
}

/** Deterministic SecretStore double avoiding Android Keystore dependencies in JVM tests. */
class FakeSecretStore : SecretStore() {
    override fun encrypt(value: String): String = if (value.isEmpty()) "" else "enc:$value"

    override fun decrypt(value: String): String = value.removePrefix("enc:")
}

/**
 * Deterministic in-memory Media3 [Player] double modeling queue mutations, shuffle ordering, A-B
 * loop PlayerMessage delivery, EOF pause semantics, offload sleep callbacks, and error states.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class FakePlayer : StubPlayer() {
    private val listeners = CopyOnWriteArrayList<Player.Listener>()
    private val offloadListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val items = mutableListOf<MediaItem>()
    private var shuffleOrder: IntArray = IntArray(0)
    private val scheduledMessages = mutableListOf<ScheduledBoundary>()

    data class ScheduledBoundary(
        val windowIndex: Int,
        val positionMs: Long,
        val onReached: () -> Unit,
        var cancelled: Boolean = false,
    )

    val trackDurationsMs = mutableMapOf<String, Long>()
    var defaultDurationMs: Long = 60_000L
    var pauseAtEndOfMediaItems: Boolean = false
    var wakeMode: Int = C.WAKE_MODE_LOCAL
    var currentAudioAttributes: AudioAttributes = AudioAttributes.DEFAULT
    var handleAudioFocus: Boolean = false

    private var index: Int = 0
    private var positionMs: Long = 0L
    private var bufferedPositionMs: Long = 0L
    private var pwr: Boolean = false
    private var state: Int = Player.STATE_IDLE
    private var loading: Boolean = false
    private var vol: Float = 1f
    private var params: PlaybackParameters = PlaybackParameters.DEFAULT
    private var repeat: Int = Player.REPEAT_MODE_OFF
    private var shuffle: Boolean = false
    private var trackSelParams: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
    private var tracks: Tracks = Tracks.EMPTY
    private var videoSz: VideoSize = VideoSize.UNKNOWN
    private var error: PlaybackException? = null

    fun setTrackDuration(mediaId: String, durationMs: Long) {
        trackDurationsMs[mediaId] = durationMs
    }

    fun setShuffleOrderIndices(indices: IntArray) {
        shuffleOrder = indices.copyOf()
        dispatchEvents(Player.EVENT_TIMELINE_CHANGED)
    }

    fun addOffloadListener(listener: (Boolean) -> Unit) {
        offloadListeners += listener
    }

    fun simulateSleepingForOffload(sleeping: Boolean) {
        offloadListeners.forEach { it(sleeping) }
    }

    fun simulateLoading(isLoadingNow: Boolean) {
        if (loading == isLoadingNow) return
        loading = isLoadingNow
        listeners.forEach { it.onIsLoadingChanged(isLoadingNow) }
        dispatchEvents(Player.EVENT_IS_LOADING_CHANGED)
    }

    fun simulateAudioFocusLoss() {
        if (!pwr) return
        val wasPlaying = isPlaying
        pwr = false
        listeners.forEach {
            it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        }
        if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
        dispatchEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    }

    fun simulateAdvanceTo(targetPosMs: Long) {
        if (items.isEmpty() || !isPlaying) return
        val dur = duration.takeIf { it > 0L } ?: defaultDurationMs
        val clamped = targetPosMs.coerceIn(0L, dur)
        val prev = positionMs
        val hit =
            scheduledMessages
                .filter {
                    !it.cancelled && it.windowIndex == index && it.positionMs in (prev + 1)..clamped
                }
                .minByOrNull { it.positionMs }
        if (hit != null) {
            positionMs = hit.positionMs
            hit.onReached()
            return
        }
        positionMs = clamped
        bufferedPositionMs = maxOf(bufferedPositionMs, clamped)
        if (clamped >= dur) {
            simulateEndOfMediaItem()
        }
    }

    fun simulateEndOfMediaItem() {
        if (items.isEmpty()) return
        if (pauseAtEndOfMediaItems) {
            val wasPlaying = isPlaying
            pwr = false
            listeners.forEach {
                it.onPlayWhenReadyChanged(
                    false,
                    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
                )
            }
            if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
            dispatchEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
            return
        }
        if (repeat == Player.REPEAT_MODE_ONE) {
            val oldInfo = positionInfo()
            positionMs = 0L
            val newInfo = positionInfo()
            listeners.forEach {
                it.onPositionDiscontinuity(
                    oldInfo,
                    newInfo,
                    Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                )
            }
            dispatchEvents(Player.EVENT_POSITION_DISCONTINUITY)
            return
        }
        val nextIdx = nextWindowIndexInternal()
        if (nextIdx != C.INDEX_UNSET) {
            val oldInfo = positionInfo()
            index = nextIdx
            positionMs = 0L
            val newInfo = positionInfo()
            listeners.forEach {
                it.onPositionDiscontinuity(
                    oldInfo,
                    newInfo,
                    Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                )
                it.onMediaItemTransition(
                    currentMediaItem,
                    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                )
            }
            dispatchEvents(
                Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_MEDIA_ITEM_TRANSITION,
            )
        } else {
            val wasPlaying = isPlaying
            state = Player.STATE_ENDED
            listeners.forEach { it.onPlaybackStateChanged(Player.STATE_ENDED) }
            if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
            dispatchEvents(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
        }
    }

    fun simulatePlayerError(exception: PlaybackException) {
        val wasPlaying = isPlaying
        error = exception
        state = Player.STATE_IDLE
        listeners.forEach { it.onPlayerError(exception) }
        listeners.forEach { it.onPlaybackStateChanged(Player.STATE_IDLE) }
        if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
        dispatchEvents(
            Player.EVENT_PLAYER_ERROR,
            Player.EVENT_PLAYBACK_STATE_CHANGED,
            Player.EVENT_IS_PLAYING_CHANGED,
        )
    }

    fun scheduleBoundary(windowIndex: Int, posMs: Long, onReached: () -> Unit): () -> Unit {
        val entry = ScheduledBoundary(windowIndex, posMs, onReached)
        scheduledMessages += entry
        return {
            entry.cancelled = true
            scheduledMessages.remove(entry)
        }
    }

    override fun addListener(listener: Player.Listener) {
        listeners += listener
    }

    override fun removeListener(listener: Player.Listener) {
        listeners -= listener
    }

    override fun getCurrentMediaItemIndex(): Int =
        if (items.isEmpty()) 0 else index.coerceIn(0, items.lastIndex)

    override fun getPlaybackState(): Int = state

    override fun getPlaybackSuppressionReason(): Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE

    override fun getPlayWhenReady(): Boolean = pwr

    override fun isLoading(): Boolean = loading

    override fun getDuration(): Long {
        val id = currentMediaItem?.mediaId ?: return C.TIME_UNSET
        return trackDurationsMs[id] ?: defaultDurationMs
    }

    override fun getCurrentPosition(): Long = positionMs

    override fun getBufferedPosition(): Long = bufferedPositionMs

    override fun getVolume(): Float = vol

    override fun setVolume(volume: Float) {
        vol = volume.coerceIn(0f, 1f)
    }

    override fun getPlaybackParameters(): PlaybackParameters = params

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (params == playbackParameters) return
        params = playbackParameters
        listeners.forEach { it.onPlaybackParametersChanged(playbackParameters) }
        dispatchEvents(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)
    }

    override fun getRepeatMode(): Int = repeat

    override fun setRepeatMode(repeatMode: Int) {
        if (repeat == repeatMode) return
        repeat = repeatMode
        listeners.forEach { it.onRepeatModeChanged(repeatMode) }
        dispatchEvents(Player.EVENT_REPEAT_MODE_CHANGED)
    }

    override fun getShuffleModeEnabled(): Boolean = shuffle

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        if (shuffle == shuffleModeEnabled) return
        shuffle = shuffleModeEnabled
        if (shuffle && shuffleOrder.size != items.size) {
            shuffleOrder = items.indices.toList().toIntArray()
        }
        listeners.forEach { it.onShuffleModeEnabledChanged(shuffleModeEnabled) }
        dispatchEvents(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)
    }

    override fun getTrackSelectionParameters(): TrackSelectionParameters = trackSelParams

    override fun setTrackSelectionParameters(parameters: TrackSelectionParameters) {
        trackSelParams = parameters
    }

    override fun getAudioAttributes(): AudioAttributes = currentAudioAttributes

    override fun getCurrentTracks(): Tracks = tracks

    override fun getVideoSize(): VideoSize = videoSz

    override fun getPlayerError(): PlaybackException? = error

    override fun getCurrentTimeline(): Timeline =
        if (items.isEmpty()) Timeline.EMPTY
        else
            object : Timeline() {
                override fun getWindowCount(): Int = items.size

                override fun getWindow(
                    windowIndex: Int,
                    window: Window,
                    defaultPositionProjectionUs: Long,
                ): Window =
                    window.set(
                        items[windowIndex].mediaId,
                        items[windowIndex],
                        null,
                        C.TIME_UNSET,
                        C.TIME_UNSET,
                        C.TIME_UNSET,
                        true,
                        false,
                        null,
                        0L,
                        (trackDurationsMs[items[windowIndex].mediaId] ?: defaultDurationMs) * 1000L,
                        windowIndex,
                        windowIndex,
                        0L,
                    )

                override fun getPeriodCount(): Int = items.size

                override fun getPeriod(
                    periodIndex: Int,
                    period: Period,
                    setIds: Boolean,
                ): Period =
                    period.set(
                        if (setIds) items[periodIndex].mediaId else null,
                        if (setIds) items[periodIndex].mediaId else null,
                        periodIndex,
                        (trackDurationsMs[items[periodIndex].mediaId] ?: defaultDurationMs) * 1000L,
                        0L,
                        AdPlaybackState.NONE,
                        false,
                    )

                override fun getIndexOfPeriod(uid: Any): Int = items.indexOfFirst {
                    it.mediaId == uid
                }

                override fun getUidOfPeriod(periodIndex: Int): Any = items[periodIndex].mediaId

                override fun getFirstWindowIndex(shuffleModeEnabled: Boolean): Int {
                    if (items.isEmpty()) return C.INDEX_UNSET
                    return if (shuffleModeEnabled && shuffleOrder.size == items.size) {
                        shuffleOrder[0]
                    } else 0
                }

                override fun getNextWindowIndex(
                    windowIndex: Int,
                    repeatMode: Int,
                    shuffleModeEnabled: Boolean,
                ): Int {
                    if (items.isEmpty()) return C.INDEX_UNSET
                    if (repeatMode == Player.REPEAT_MODE_ONE) return windowIndex
                    if (shuffleModeEnabled && shuffleOrder.size == items.size) {
                        val pos = shuffleOrder.indexOf(windowIndex)
                        if (pos < 0) return C.INDEX_UNSET
                        return if (pos + 1 < shuffleOrder.size) shuffleOrder[pos + 1]
                        else if (repeatMode == Player.REPEAT_MODE_ALL) shuffleOrder[0]
                        else C.INDEX_UNSET
                    }
                    return if (windowIndex + 1 < items.size) windowIndex + 1
                    else if (repeatMode == Player.REPEAT_MODE_ALL) 0 else C.INDEX_UNSET
                }

                override fun getPreviousWindowIndex(
                    windowIndex: Int,
                    repeatMode: Int,
                    shuffleModeEnabled: Boolean,
                ): Int {
                    if (items.isEmpty()) return C.INDEX_UNSET
                    if (repeatMode == Player.REPEAT_MODE_ONE) return windowIndex
                    if (shuffleModeEnabled && shuffleOrder.size == items.size) {
                        val pos = shuffleOrder.indexOf(windowIndex)
                        if (pos < 0) return C.INDEX_UNSET
                        return if (pos - 1 >= 0) shuffleOrder[pos - 1]
                        else if (repeatMode == Player.REPEAT_MODE_ALL) shuffleOrder.last()
                        else C.INDEX_UNSET
                    }
                    return if (windowIndex - 1 >= 0) windowIndex - 1
                    else if (repeatMode == Player.REPEAT_MODE_ALL) items.lastIndex
                    else C.INDEX_UNSET
                }
            }

    override fun setMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ) {
        val prevId = currentMediaItem?.mediaId
        items.clear()
        items.addAll(mediaItems)
        shuffleOrder = items.indices.toList().toIntArray()
        index = if (items.isEmpty()) 0 else startIndex.coerceIn(0, items.lastIndex)
        positionMs = startPositionMs.coerceAtLeast(0L)
        bufferedPositionMs = positionMs
        error = null
        val nextId = currentMediaItem?.mediaId
        if (nextId != prevId) {
            listeners.forEach {
                it.onMediaItemTransition(
                    currentMediaItem,
                    Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
                )
            }
        }
        dispatchEvents(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)
    }

    override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) {
        val insertAt = index.coerceIn(0, items.size)
        items.addAll(insertAt, mediaItems)
        if (insertAt <= this.index && items.size > mediaItems.size) {
            this.index += mediaItems.size
        }
        shuffleOrder = items.indices.toList().toIntArray()
        dispatchEvents(Player.EVENT_TIMELINE_CHANGED)
    }

    override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        if (from == to) return
        val prevId = currentMediaItem?.mediaId
        val wasPlaying = isPlaying
        items.subList(from, to).clear()
        if (items.isEmpty()) {
            this.index = 0
            positionMs = 0L
            bufferedPositionMs = 0L
            state = Player.STATE_IDLE
        } else if (this.index >= to) {
            this.index -= (to - from)
        } else if (this.index >= from) {
            this.index = from.coerceAtMost(items.lastIndex)
            positionMs = 0L
        }
        shuffleOrder = items.indices.toList().toIntArray()
        if (currentMediaItem?.mediaId != prevId) {
            listeners.forEach {
                it.onMediaItemTransition(
                    currentMediaItem,
                    Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
                )
            }
        }
        if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
        dispatchEvents(
            Player.EVENT_TIMELINE_CHANGED,
            Player.EVENT_MEDIA_ITEM_TRANSITION,
            Player.EVENT_PLAYBACK_STATE_CHANGED,
        )
    }

    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        if (from == to) return
        val currentId = currentMediaItem?.mediaId
        val slice = items.subList(from, to).toList()
        items.subList(from, to).clear()
        val insertAt = newIndex.coerceIn(0, items.size)
        items.addAll(insertAt, slice)
        if (currentId != null) {
            this.index = items.indexOfFirst { it.mediaId == currentId }.coerceAtLeast(0)
        }
        shuffleOrder = items.indices.toList().toIntArray()
        dispatchEvents(Player.EVENT_TIMELINE_CHANGED)
    }

    override fun prepare() {
        error = null
        val wasPlaying = isPlaying
        val nextState = if (items.isEmpty()) Player.STATE_ENDED else Player.STATE_READY
        if (state != nextState) {
            state = nextState
            listeners.forEach { it.onPlaybackStateChanged(nextState) }
        }
        if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
        dispatchEvents(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (pwr == playWhenReady) return
        val wasPlaying = isPlaying
        pwr = playWhenReady
        listeners.forEach {
            it.onPlayWhenReadyChanged(
                playWhenReady,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            )
        }
        if (wasPlaying != isPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
        dispatchEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    }

    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
        isRepeatingCurrentItem: Boolean,
    ) {
        if (items.isEmpty()) return
        val targetIdx = mediaItemIndex.coerceIn(0, items.lastIndex)
        val oldInfo = positionInfo()
        val oldId = currentMediaItem?.mediaId
        index = targetIdx
        val rawPos = if (positionMs == C.TIME_UNSET) 0L else positionMs
        val dur = duration.takeIf { it > 0L }
        this.positionMs = if (dur != null) rawPos.coerceIn(0L, dur) else rawPos.coerceAtLeast(0L)
        if (state == Player.STATE_ENDED) {
            state = Player.STATE_READY
            listeners.forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
        }
        val newInfo = positionInfo()
        listeners.forEach {
            it.onPositionDiscontinuity(oldInfo, newInfo, Player.DISCONTINUITY_REASON_SEEK)
        }
        if (currentMediaItem?.mediaId != oldId) {
            listeners.forEach {
                it.onMediaItemTransition(
                    currentMediaItem,
                    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK,
                )
            }
        }
        dispatchEvents(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_ITEM_TRANSITION)
    }

    private fun nextWindowIndexInternal(): Int =
        if (items.isEmpty()) C.INDEX_UNSET
        else currentTimeline.getNextWindowIndex(index, repeat, shuffle)

    private fun positionInfo(): Player.PositionInfo =
        Player.PositionInfo(
            null,
            index,
            currentMediaItem,
            null,
            index,
            positionMs,
            positionMs,
            C.INDEX_UNSET,
            C.INDEX_UNSET,
        )

    private fun dispatchEvents(vararg eventFlags: Int) {
        val flags = FlagSet.Builder().apply { eventFlags.forEach(::add) }.build()
        val events = Player.Events(flags)
        listeners.forEach { it.onEvents(this, events) }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class FakePlaybackPlayerHost(
    val fakePlayer: FakePlayer = FakePlayer(),
) : PlaybackPlayerHost {
    override val player: Player = fakePlayer

    override fun setAudioAttributes(attributes: AudioAttributes, handleAudioFocus: Boolean) {
        fakePlayer.currentAudioAttributes = attributes
        fakePlayer.handleAudioFocus = handleAudioFocus
    }

    override fun setPauseAtEndOfMediaItems(pause: Boolean) {
        fakePlayer.pauseAtEndOfMediaItems = pause
    }

    override fun setWakeMode(wakeMode: Int) {
        fakePlayer.wakeMode = wakeMode
    }

    override fun createLoopMessageScheduler(): LoopMessageScheduler =
        object : LoopMessageScheduler {
            override fun scheduleAt(
                windowIndex: Int,
                positionMs: Long,
                onReached: () -> Unit,
            ): () -> Unit = fakePlayer.scheduleBoundary(windowIndex, positionMs, onReached)
        }

    override fun addAudioOffloadListener(onSleepingChanged: (Boolean) -> Unit) {
        fakePlayer.addOffloadListener(onSleepingChanged)
    }
}
