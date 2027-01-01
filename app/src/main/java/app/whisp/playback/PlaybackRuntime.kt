// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.content.Context
import android.os.Build
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.whisp.data.DeviceAudioProfile
import app.whisp.data.PersistedSleepAnchor
import app.whisp.data.ProgressEntity
import app.whisp.data.Settings
import app.whisp.data.SettingsStore
import app.whisp.system.AudioOutputPort
import app.whisp.system.SystemWhispClock
import app.whisp.system.WhispClock
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

/** Abstraction over ExoPlayer-only hooks so [PlaybackRuntime] runs natively on JVM tests. */
@androidx.annotation.OptIn(UnstableApi::class)
internal interface PlaybackPlayerHost {
    val player: Player

    fun setAudioAttributes(attributes: AudioAttributes, handleAudioFocus: Boolean)

    fun setPauseAtEndOfMediaItems(pause: Boolean)

    fun setWakeMode(wakeMode: Int)

    fun createLoopMessageScheduler(): LoopMessageScheduler

    fun addAudioOffloadListener(onSleepingChanged: (Boolean) -> Unit)

    fun removeAudioOffloadListener() {}
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class ExoPlaybackPlayerHost(private val exoPlayer: ExoPlayer) : PlaybackPlayerHost {
    override val player: Player = exoPlayer
    private var offloadListener: ExoPlayer.AudioOffloadListener? = null

    override fun setAudioAttributes(attributes: AudioAttributes, handleAudioFocus: Boolean) {
        exoPlayer.setAudioAttributes(attributes, handleAudioFocus)
    }

    override fun setPauseAtEndOfMediaItems(pause: Boolean) {
        exoPlayer.setPauseAtEndOfMediaItems(pause)
    }

    override fun setWakeMode(wakeMode: Int) {
        exoPlayer.setWakeMode(wakeMode)
    }

    override fun createLoopMessageScheduler(): LoopMessageScheduler =
        ExoLoopMessageScheduler(exoPlayer)

    override fun addAudioOffloadListener(onSleepingChanged: (Boolean) -> Unit) {
        removeAudioOffloadListener()
        val listener =
            object : ExoPlayer.AudioOffloadListener {
                override fun onSleepingForOffloadChanged(sleeping: Boolean) {
                    onSleepingChanged(sleeping)
                }
            }
        offloadListener = listener
        exoPlayer.addAudioOffloadListener(listener)
    }

    override fun removeAudioOffloadListener() {
        offloadListener?.let(exoPlayer::removeAudioOffloadListener)
        offloadListener = null
    }
}

/**
 * Testable playback orchestration runtime decoupled from Android [MediaLibraryService]. Owns A-B
 * loop, sleep timer, DSP sync, audio offload arbitration, smart resume rewind, soft fade, device
 * audio profiles, wake mode, and progress checkpointing.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackRuntime(
    private val host: PlaybackPlayerHost,
    private val scope: CoroutineScope,
    private val ioScope: CoroutineScope,
    val audioProcessor: WhispAudioProcessor,
    private val settingsStore: SettingsStore,
    private val audioDevices: AudioOutputPort,
    private val isTrackDownloaded: (String) -> Boolean,
    private val observeWorkVolumeDb: (String) -> Flow<Float>,
    private val onSaveProgress: (ProgressEntity, Boolean) -> Unit,
    private val onRememberTrackPosition: suspend (String, Long) -> Unit,
    private val onUpdateDuration: suspend (String, Long) -> Unit,
    private val onPlaybackError: (PlaybackErrorInfo) -> Unit,
    private val onClearPlaybackError: () -> Unit,
    private val onPublishSessionExtras: (Long, Boolean, Long, Long) -> Unit,
    private val onSkipMsChanged: (Long) -> Unit,
    private val onHideArtworkChanged: suspend (Boolean) -> Unit,
    private val onShakeDetectorActiveChanged: (Boolean) -> Unit,
    private val onShakeDetectorUrgentChanged: (Boolean) -> Unit = {},
    private val onSleepAutoStoppedChanged: (Boolean) -> Unit = {},
    private val isUiActive: () -> Boolean = { true },
    private val onControllerStateChanged: () -> Unit,
    private val onRefreshSystemSurfaces: () -> Unit,
    private val onCloseIdlePools: suspend () -> Unit,
    private val onIdleServiceTimeout: () -> Unit = {},
    private val onMessage: (String) -> Unit,
    private val clock: WhispClock = SystemWhispClock,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    alarmContext: Context? = null,
    alarmScheduler: SleepAlarmScheduler? = alarmContext?.let(::AndroidSleepAlarmScheduler),
) {
    companion object {
        internal const val IDLE_POOL_CLOSE_DELAY_MS = 30_000L
        // Keep PlaybackService alive past the 5-minute Smart Resume Rewind threshold so pauses
        // do not destroy rewind state, A-B loops, or custom queues after 30 seconds.
        internal const val IDLE_SERVICE_STOP_DELAY_MS = 15 * 60_000L
        internal const val CHECKPOINT_INTERVAL_MS = 15_000L
        internal const val BACKGROUND_CHECKPOINT_INTERVAL_MS = 45_000L

        internal fun buildAudioAttributes(
            duckOnInterrupt: Boolean,
            preserveBinaural: Boolean,
        ): AudioAttributes =
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(
                    if (duckOnInterrupt) C.AUDIO_CONTENT_TYPE_MUSIC
                    else C.AUDIO_CONTENT_TYPE_SPEECH,
                )
                .setSpatializationBehavior(
                    if (preserveBinaural) C.SPATIALIZATION_BEHAVIOR_NEVER
                    else C.SPATIALIZATION_BEHAVIOR_AUTO,
                )
                .build()
    }

    private val player: Player = host.player

    val loop: AbLoopController
    val timer: SleepTimerController

    var currentSkipMs: Long = 10_000L
        private set

    internal var currentWakeMode: Int = C.WAKE_MODE_LOCAL
        private set

    internal var lastSessionDecision: PlaybackAudioPolicy.SessionDecision? = null
        private set

    private var currentTrackId: String? = null
    private var currentMediaItemIndex: Int = C.INDEX_UNSET
    private var currentQueueEntryId: Long? = null
    private var currentWindowUid: Any? = null
    private val runtimeTimelineWindow = Timeline.Window()

    private fun entryIdOf(item: MediaItem?): Long? {
        val extras = item?.mediaMetadata?.extras ?: return null
        return if (extras.containsKey("queueEntryId")) extras.getLong("queueEntryId") else null
    }

    private fun currentTimelineWindowUid(): Any? {
        val timeline = player.currentTimeline
        val index = player.currentMediaItemIndex
        if (timeline.isEmpty || index < 0 || index >= timeline.windowCount) return null
        return runCatching { timeline.getWindow(index, runtimeTimelineWindow).uid }.getOrNull()
    }

    private var checkpointJob: Job? = null
    private var idleCloseJob: Job? = null
    private var idleServiceStopJob: Job? = null
    private var softFadeJob: Job? = null
    private var workVolumeJob: Job? = null
    private var settingsJob: Job? = null
    private var audioProfileJob: Job? = null
    private var hideArtworkJob: Job? = null
    private var activeWorkId: String? = null
    private var sleepingForOffload: Boolean = false
    private var videoTrackEnabled: Boolean = false
    private var textTrackEnabled: Boolean = false
    private var pendingAppliedProfile: DeviceAudioProfile? = null
    private var applyingDeviceProfile: Boolean = false
    private var lastAppliedDeviceKey: String? = null
    private var lastAppliedGain: Float = 1f
    private var softFadeInterrupted: Boolean = false
    private var suppressNextSoftFade: Boolean = false
    private var pausedAtElapsedMs: Long = 0L
    private var lastRememberedTrackId: String? = null
    private var lastRememberedPosMs: Long = -1L
    private var lastRememberedElapsedMs: Long = 0L
    private var lastSavedUpdatedAt: Long = 0L
    private var sleepAutoStopped: Boolean = false

    private fun setSleepAutoStopped(stopped: Boolean) {
        if (sleepAutoStopped == stopped) return
        sleepAutoStopped = stopped
        onSleepAutoStoppedChanged(stopped)
    }

    private val currentSettings: Settings
        get() = settingsStore.settings.value

    private val playerListener =
        object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    audioDevices.refresh()
                    timer.restorePendingVolumeIfNeeded()
                    timer.reconcileOnResume()
                    loop.onReady()
                    onClearPlaybackError()
                }
                reconcileSessionPolicies()
                reconcileIdleConnectionClose()
                saveProgress()
                onRefreshSystemSurfaces()
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                reconcileSessionPolicies()
                reconcileIdleConnectionClose()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    timer.discardIfExpiredWhilePaused()
                    setSleepAutoStopped(false)
                    applySmartResumeRewindIfNeeded()
                    startSoftResumeFadeIfEligible()
                } else {
                    cancelSoftFade(restoreSteadyVolume = false)
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                        suppressNextSoftFade = true
                        if (loop.onEndOfMediaItem()) return
                        suppressNextSoftFade = false
                        if (timer.consumeStopAfterTrack()) {
                            setSleepAutoStopped(true)
                            saveProgress(immediate = true)
                            return
                        }
                    } else if (
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                    ) {
                        pausedAtElapsedMs = clock.elapsedRealtimeMs()
                    }
                    loop.onPauseRequested()
                    saveProgress()
                }
                reconcileSessionPolicies()
                reconcileIdleConnectionClose()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val nextIndex = player.currentMediaItemIndex
                val nextEntryId = entryIdOf(mediaItem)
                val nextWindowUid = currentTimelineWindowUid()
                if (
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                        mediaItem?.mediaId != currentTrackId ||
                        nextIndex != currentMediaItemIndex ||
                        nextEntryId != currentQueueEntryId ||
                        nextWindowUid != currentWindowUid
                ) {
                    currentTrackId = mediaItem?.mediaId
                    currentMediaItemIndex = nextIndex
                    currentQueueEntryId = nextEntryId
                    currentWindowUid = nextWindowUid
                    pausedAtElapsedMs = 0L
                    setSleepAutoStopped(false)
                    loop.onTrackTransition()
                    observeActiveWorkVolume(mediaItem?.mediaMetadata?.extras?.getString("workId"))
                    reconcileSessionPolicies()
                    saveProgress()
                    onRefreshSystemSurfaces()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && player.playWhenReady) player.pause()
                if (playbackState == Player.STATE_READY) {
                    loop.onReady()
                    onClearPlaybackError()
                }
                reconcileSessionPolicies()
                val item = player.currentMediaItem ?: return
                val id = item.mediaId
                val clip = item.clippingConfiguration
                val isClipped =
                    clip.startPositionMs > 0L || clip.endPositionMs != C.TIME_END_OF_SOURCE
                val duration = player.duration
                if (
                    !isClipped &&
                        duration > 0 &&
                        (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED)
                ) {
                    ioScope.launch { onUpdateDuration(id, duration) }
                }
                saveProgress()
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                reconcileSessionPolicies()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val item = player.currentMediaItem
                val nextEntryId = entryIdOf(item)
                val nextWindowUid = currentTimelineWindowUid()
                val sameActiveItem =
                    item != null &&
                        item.mediaId == currentTrackId &&
                        nextEntryId == currentQueueEntryId &&
                        (currentWindowUid == null || nextWindowUid == currentWindowUid)
                if (sameActiveItem) {
                    currentMediaItemIndex = player.currentMediaItemIndex
                    if (currentWindowUid == null) currentWindowUid = nextWindowUid
                }
                loop.onTimelineChanged(reason)
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.size() == 1 && events.contains(Player.EVENT_VOLUME_CHANGED)) return
                loop.onEvents()
                reconcileCheckpoint()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                val loopSeek = loop.onPositionDiscontinuity(oldPosition, newPosition, reason)
                if (!loopSeek && reason == Player.DISCONTINUITY_REASON_SEEK) {
                    pausedAtElapsedMs = 0L
                    setSleepAutoStopped(false)
                }
                if (
                    reason == Player.DISCONTINUITY_REASON_REMOVE ||
                        oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId ||
                        oldPosition.mediaItemIndex != newPosition.mediaItemIndex ||
                        entryIdOf(oldPosition.mediaItem) != entryIdOf(newPosition.mediaItem)
                ) {
                    val oldItem = oldPosition.mediaItem
                    val oldClipStart =
                        oldItem?.clippingConfiguration?.startPositionMs?.coerceAtLeast(0L) ?: 0L
                    val oldPos = oldPosition.positionMs.coerceAtLeast(0L)
                    savePosition(oldItem, oldPos)
                    val absoluteOldPos = oldPos + oldClipStart
                    // ProgressWriter coalesces by workId so the immediate new-track save below can
                    // overwrite oldItem before flush; persist oldItem's per-track resume position.
                    if (
                        oldItem != null &&
                            absoluteOldPos > 0L &&
                            oldItem.mediaMetadata.extras?.getString("workId") != null
                    ) {
                        rememberTrackPositionDebounced(
                            oldItem.mediaId,
                            absoluteOldPos,
                            immediate = false,
                        )
                    }
                }
                reconcileSessionPolicies()
                if (!loopSeek) saveProgress()
            }

            override fun onPlayerError(error: PlaybackException) {
                val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme?.lowercase()
                val info = PlaybackErrorFormatter.describe(error, scheme)
                onPlaybackError(info)
                onMessage(info.message)
                if (player.playWhenReady) player.pause()
                reconcileSessionPolicies()
                reconcileIdleConnectionClose()
                saveProgress()
            }
        }

    init {
        val initialSettings = currentSettings
        currentSkipMs = initialSettings.skipSeconds * 1000L
        lastAppliedGain = initialSettings.volumeGain
        syncAudioProcessor(initialSettings)
        if (initialSettings.volumeGain < 0.999f) player.volume = initialSettings.volumeGain
        applyTrackDisables(videoEnabled = false, textEnabled = false, force = true)
        loop =
            AbLoopController(player, host.createLoopMessageScheduler()) {
                publishSessionState(refreshSurfaces = false)
            }
        val persistedAnchor =
            settingsStore.sleepStartAnchor.value?.let {
                TimerStartAnchor(it.trackId, it.positionMs, it.workId)
            }
        timer =
            SleepTimerController(
                    context = alarmContext,
                    scope = scope,
                    onExpired = {
                        setSleepAutoStopped(true)
                        player.pause()
                        saveProgress(immediate = true)
                    },
                    onChanged = {
                        if (timer.deadlineMs > 0L || timer.stopAfterTrack) {
                            setSleepAutoStopped(false)
                        }
                        publishSessionState(refreshSurfaces = true)
                    },
                    getVolume = { player.volume },
                    setVolume = { player.volume = it },
                    captureStartAnchor = {
                        player.currentMediaItem?.let { item ->
                            val clipStart =
                                item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
                            TimerStartAnchor(
                                trackId = item.mediaId,
                                positionMs = clipStart + player.currentPosition.coerceAtLeast(0L),
                                workId = item.mediaMetadata.extras?.getString("workId").orEmpty(),
                            )
                        }
                    },
                    initialStartAnchor = persistedAnchor,
                    onStartAnchorChanged = { anchor ->
                        ioScope.launch {
                            settingsStore.saveSleepStartAnchor(
                                anchor
                                    ?.takeIf { it.workId.isNotBlank() }
                                    ?.let {
                                        PersistedSleepAnchor(
                                            workId = it.workId,
                                            trackId = it.trackId,
                                            positionMs = it.positionMs,
                                        )
                                    },
                            )
                        }
                    },
                    getBaseVolume = { lastAppliedGain },
                    onFadeStarting = { cancelSoftFade(restoreSteadyVolume = true) },
                    clock = clock,
                    alarmScheduler = alarmScheduler,
                )
                .apply { fadeDurationMs = initialSettings.sleepFadeSeconds * 1000L }
    }

    fun start() {
        timer.register()
        host.addAudioOffloadListener { sleeping ->
            if (sleepingForOffload == sleeping) return@addAudioOffloadListener
            sleepingForOffload = sleeping
            if (sleeping) saveProgress()
            reconcileSessionPolicies()
            reconcileCheckpoint()
        }
        player.addListener(playerListener)
        reconcileSessionPolicies()
        reconcileIdleConnectionClose()
        observeSettings()
        observeAudioOutputProfiles()
    }

    fun onShakeDetected() {
        if (timer.deadlineMs > 0L) {
            timer.extendMinutes(15)
            onMessage("摇一摇已延长定时 15 分钟")
        }
    }

    fun setVideoEnabled(enabled: Boolean) {
        applyTrackDisables(videoEnabled = enabled, textEnabled = textTrackEnabled)
    }

    fun setTextEnabled(enabled: Boolean) {
        applyTrackDisables(videoEnabled = videoTrackEnabled, textEnabled = enabled)
    }

    fun saveProgress(immediate: Boolean = false) {
        if (
            !immediate &&
                loop.suppressAutoProgress &&
                player.playWhenReady &&
                player.playbackState != Player.STATE_ENDED &&
                player.playerError == null
        ) {
            return
        }
        savePosition(player.currentMediaItem, player.currentPosition, immediate)
    }

    fun release() {
        saveProgress(immediate = true)
        cancelSoftFade(restoreSteadyVolume = false)
        checkpointJob?.cancel()
        idleCloseJob?.cancel()
        idleServiceStopJob?.cancel()
        workVolumeJob?.cancel()
        settingsJob?.cancel()
        audioProfileJob?.cancel()
        hideArtworkJob?.cancel()
        host.removeAudioOffloadListener()
        player.removeListener(playerListener)
        loop.release()
        timer.release()
    }

    private fun syncAudioProcessor(s: Settings) {
        audioProcessor.swapChannels = s.swapChannels
        audioProcessor.monoAudio = s.monoAudio
        audioProcessor.nightDynamics = s.nightDynamics
        audioProcessor.nightDynamicsStrength = s.nightDynamicsStrength
        audioProcessor.stereoBalance = s.stereoBalance
        audioProcessor.highPassFilter = s.highPassFilter
    }

    private fun cancelSoftFade(restoreSteadyVolume: Boolean) {
        val wasRunning = softFadeJob?.isActive == true
        softFadeJob?.cancel()
        softFadeJob = null
        if (wasRunning || (restoreSteadyVolume && softFadeInterrupted)) {
            if (restoreSteadyVolume && player.volume > 0.01f) {
                softFadeInterrupted = false
                player.volume = lastAppliedGain
            } else if (!restoreSteadyVolume) {
                softFadeInterrupted = true
            }
        }
    }

    private fun startSoftResumeFadeIfEligible() {
        val wasInterrupted = softFadeInterrupted || softFadeJob?.isActive == true
        val suppress = suppressNextSoftFade
        suppressNextSoftFade = false
        cancelSoftFade(restoreSteadyVolume = false)
        softFadeInterrupted = false
        timer.restorePendingVolumeIfNeeded()
        if (suppress || !currentSettings.softFadePause || timer.fading) {
            if (wasInterrupted && !timer.fading && player.volume > 0.01f) {
                player.volume = lastAppliedGain
            }
            return
        }
        val target = if (wasInterrupted) lastAppliedGain else player.volume
        // Respect external mute (e.g. integration tests or intentional 0 volume).
        if (target <= 0.01f) return
        player.volume =
            PlaybackAudioPolicy.resolveVolume(
                PlaybackAudioPolicy.VolumeInput(
                    configuredGain = target,
                    softResumeActive = true,
                    softResumeLinearFraction = 0f,
                ),
            )
        softFadeJob = scope.launch {
            val steps = 8
            for (step in 1..steps) {
                delay(24L)
                if (!player.playWhenReady || timer.fading) break
                val fraction = step.toFloat() / steps.toFloat()
                player.volume =
                    PlaybackAudioPolicy.resolveVolume(
                        PlaybackAudioPolicy.VolumeInput(
                            configuredGain = target,
                            softResumeActive = true,
                            softResumeLinearFraction = fraction,
                        ),
                    )
            }
            if (!timer.fading && player.playWhenReady) {
                softFadeInterrupted = false
                player.volume = lastAppliedGain.takeIf { target > 0.01f } ?: target
            }
        }
    }

    private fun applySmartResumeRewindIfNeeded() {
        val pausedAt = pausedAtElapsedMs
        pausedAtElapsedMs = 0L
        val target =
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = currentSettings.smartResumeRewind,
                pausedAtElapsedMs = pausedAt,
                nowElapsedMs = clock.elapsedRealtimeMs(),
                loopActive = loop.active,
                currentPositionMs = player.currentPosition,
                playbackState = player.playbackState,
            ) ?: return
        player.seekTo(target)
    }

    fun onUiBecameInactive() {
        reconcileIdleConnectionClose()
    }

    private fun reconcileIdleConnectionClose() {
        val active = player.playWhenReady || player.isPlaying || player.isLoading
        if (active) {
            idleCloseJob?.cancel()
            idleCloseJob = null
            idleServiceStopJob?.cancel()
            idleServiceStopJob = null
        } else {
            if (idleCloseJob?.isActive != true) {
                idleCloseJob = scope.launch {
                    delay(IDLE_POOL_CLOSE_DELAY_MS)
                    if (!player.playWhenReady && !player.isPlaying && !player.isLoading) {
                        onCloseIdlePools()
                    }
                }
            }
            if (idleServiceStopJob?.isActive != true) {
                idleServiceStopJob = scope.launch {
                    delay(IDLE_SERVICE_STOP_DELAY_MS)
                    if (!player.playWhenReady && !player.isPlaying && !player.isLoading) {
                        onIdleServiceTimeout()
                    }
                }
            }
        }
    }

    private fun observeSettings() {
        var prev: Settings? = null
        settingsJob?.cancel()
        settingsJob = scope.launch {
            settingsStore.settingsUpdates.collect { s ->
                val old = prev
                prev = s
                val speedSettingChanged =
                    old == null || abs(old.playbackSpeed - s.playbackSpeed) > 0.005f
                if (
                    speedSettingChanged &&
                        abs(player.playbackParameters.speed - s.playbackSpeed) > 0.005f
                ) {
                    player.setPlaybackSpeed(s.playbackSpeed)
                }
                val nextSkipMs = s.skipSeconds * 1000L
                if (currentSkipMs != nextSkipMs) {
                    currentSkipMs = nextSkipMs
                    onSkipMsChanged(nextSkipMs)
                }
                val desiredAttrs = buildAudioAttributes(s.duckOnInterrupt, s.preserveBinaural)
                if (player.audioAttributes != desiredAttrs) {
                    host.setAudioAttributes(desiredAttrs, true)
                }
                val gainChanged = abs(lastAppliedGain - s.volumeGain) > 0.005f
                if (gainChanged) {
                    lastAppliedGain = s.volumeGain
                    softFadeInterrupted = false
                    timer.clearPendingVolumeRestore()
                    if (!timer.fading) {
                        cancelSoftFade(restoreSteadyVolume = false)
                        softFadeInterrupted = false
                        player.volume = s.volumeGain
                    }
                }
                val autoProfileEnabledNow =
                    (old == null || !old.autoDeviceAudioProfile) && s.autoDeviceAudioProfile
                val deviceProfileFieldsChanged =
                    old == null ||
                        old.swapChannels != s.swapChannels ||
                        old.monoAudio != s.monoAudio ||
                        old.nightDynamics != s.nightDynamics ||
                        old.nightDynamicsStrength != s.nightDynamicsStrength ||
                        old.stereoBalance != s.stereoBalance ||
                        old.highPassFilter != s.highPassFilter ||
                        gainChanged
                val dspOrPolicyChanged =
                    deviceProfileFieldsChanged ||
                        old.gaplessPriority != s.gaplessPriority ||
                        old.sleepFadeSeconds != s.sleepFadeSeconds ||
                        old.shakeExtendTimer != s.shakeExtendTimer ||
                        old.autoDeviceAudioProfile != s.autoDeviceAudioProfile
                if (dspOrPolicyChanged) {
                    syncAudioProcessor(s)
                    timer.updateFadeDurationMs(s.sleepFadeSeconds * 1000L)
                    reconcileSessionPolicies()
                }
                if (autoProfileEnabledNow) {
                    lastAppliedDeviceKey = null
                    applyOrPersistDeviceProfile(audioDevices.output.value, s)
                } else if (old != null && deviceProfileFieldsChanged) {
                    val expectedApplied = pendingAppliedProfile
                    if (expectedApplied != null) {
                        if (s.toDeviceAudioProfile().normalized() == expectedApplied) {
                            pendingAppliedProfile = null
                        } else if (!applyingDeviceProfile) {
                            pendingAppliedProfile = null
                            persistActiveDeviceProfileIfNeeded(s)
                        }
                    } else {
                        persistActiveDeviceProfileIfNeeded(s)
                    }
                }
                val privacyChanged =
                    (old != null && old.isPrivateExternalMetadata != s.isPrivateExternalMetadata) ||
                        (old == null && s.isPrivateExternalMetadata && player.mediaItemCount > 0)
                if (privacyChanged) {
                    hideArtworkJob?.cancel()
                    hideArtworkJob = scope.launch {
                        onHideArtworkChanged(s.isPrivateExternalMetadata)
                    }
                }
            }
        }
    }

    private suspend fun applyOrPersistDeviceProfile(
        output: app.whisp.system.AudioOutputSnapshot,
        settings: Settings,
    ) {
        if (!settings.autoDeviceAudioProfile || !output.hasExternalOutput) {
            if (!output.hasExternalOutput) {
                lastAppliedDeviceKey = null
                pendingAppliedProfile = null
            }
            return
        }
        if (output.deviceKey == lastAppliedDeviceKey) return
        lastAppliedDeviceKey = output.deviceKey
        val saved =
            try {
                settingsStore.deviceAudioProfileFor(output.deviceKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return
            }
        if (saved != null) {
            val normalized = saved.normalized()
            if (settings.toDeviceAudioProfile().normalized() != normalized) {
                pendingAppliedProfile = normalized
                applyingDeviceProfile = true
                try {
                    settingsStore.update { it.applyingDeviceAudioProfile(normalized) }
                } catch (e: CancellationException) {
                    pendingAppliedProfile = null
                    throw e
                } catch (_: Exception) {
                    pendingAppliedProfile = null
                } finally {
                    applyingDeviceProfile = false
                }
            }
        } else {
            persistActiveDeviceProfileIfNeeded(settings)
        }
    }

    private fun observeAudioOutputProfiles() {
        audioProfileJob?.cancel()
        audioProfileJob = scope.launch {
            settingsStore.settingsUpdates.first()
            audioDevices.output.collect { output ->
                applyOrPersistDeviceProfile(output, currentSettings)
            }
        }
    }

    private fun persistActiveDeviceProfileIfNeeded(settings: Settings) {
        if (!settings.autoDeviceAudioProfile || pendingAppliedProfile != null) return
        val output = audioDevices.output.value
        if (!output.hasExternalOutput) return
        lastAppliedDeviceKey = output.deviceKey
        val profile = settings.toDeviceAudioProfile()
        ioScope.launch { settingsStore.saveDeviceAudioProfile(output.deviceKey, profile) }
    }

    private fun observeActiveWorkVolume(workId: String?) {
        if (workId == activeWorkId && workVolumeJob?.isActive == true) return
        activeWorkId = workId
        workVolumeJob?.cancel()
        workVolumeJob = null
        // Reset previous work's gain immediately so the opening frames of the next work never
        // inherit an old +12 dB boost while Room resolves the new offset.
        audioProcessor.workGainLinear = 1f
        if (workId.isNullOrBlank()) {
            reconcileSessionPolicies()
            return
        }
        workVolumeJob = scope.launch {
            observeWorkVolumeDb(workId).distinctUntilChanged().collect { db ->
                audioProcessor.workGainLinear = WhispAudioProcessor.dbToLinear(db)
                reconcileSessionPolicies()
            }
        }
    }

    private fun applyTrackDisables(
        videoEnabled: Boolean,
        textEnabled: Boolean,
        force: Boolean = false,
    ) {
        if (!force && videoTrackEnabled == videoEnabled && textTrackEnabled == textEnabled) return
        videoTrackEnabled = videoEnabled
        textTrackEnabled = textEnabled
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !videoEnabled)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !textEnabled)
                // Unused renderers block Media3 offload sleep whenever a track matches them.
                .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_IMAGE, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_CAMERA_MOTION, true)
                .build()
    }

    private fun computeSessionDecision(): PlaybackAudioPolicy.SessionDecision {
        val item = player.currentMediaItem
        val scheme = item?.localConfiguration?.uri?.scheme?.lowercase()
        val trackId = item?.mediaId
        val isLocal =
            scheme == null ||
                scheme == "file" ||
                scheme == "content" ||
                (trackId != null && isTrackDownloaded(trackId))
        return PlaybackAudioPolicy.resolveSession(
            PlaybackAudioPolicy.SessionInput(
                sdkInt = sdkInt,
                loopStartMs = loop.startMs,
                loopEndMs = loop.endMs,
                stopAfterTrack = timer.stopAfterTrack,
                timerDeadlineMs = timer.deadlineMs,
                timerHandledByAlarm = timer.handledByAlarm,
                timerFading = timer.fading,
                dspEffectsActive = audioProcessor.hasActiveEffects,
                speed = player.playbackParameters.speed,
                gaplessPriority = currentSettings.gaplessPriority,
                shakeExtendTimer = currentSettings.shakeExtendTimer,
                isLocalOrDownloaded = isLocal,
                isLoading = player.isLoading,
                playbackState = player.playbackState,
                playWhenReady = player.playWhenReady,
                sleepingForOffload = sleepingForOffload,
            ),
        )
    }

    internal fun reconcileSessionPolicies(
        precomputed: PlaybackAudioPolicy.SessionDecision? = null,
    ) {
        val decision = precomputed ?: computeSessionDecision()
        lastSessionDecision = decision
        if (AudioOffload.supported(sdkInt)) {
            if (
                player.trackSelectionParameters.audioOffloadPreferences !=
                    decision.offloadPreferences
            ) {
                player.trackSelectionParameters =
                    player.trackSelectionParameters
                        .buildUpon()
                        .setAudioOffloadPreferences(decision.offloadPreferences)
                        .build()
            }
        }
        if (decision.wakeMode != currentWakeMode) {
            currentWakeMode = decision.wakeMode
            host.setWakeMode(decision.wakeMode)
        }
        onShakeDetectorActiveChanged(decision.shakeDetectorActive)
        onShakeDetectorUrgentChanged(decision.shakeDetectorActive && timer.fading)
    }

    private fun publishSessionState(refreshSurfaces: Boolean = true) {
        val decision = computeSessionDecision()
        lastSessionDecision = decision
        host.setPauseAtEndOfMediaItems(decision.pauseAtEndOfMediaItems)
        onPublishSessionExtras(timer.deadlineMs, timer.stopAfterTrack, loop.startMs, loop.endMs)
        reconcileSessionPolicies(decision)
        reconcileIdleConnectionClose()
        onControllerStateChanged()
        if (refreshSurfaces) onRefreshSystemSurfaces()
    }

    private fun reconcileCheckpoint() {
        val shouldRun = computeSessionDecision().checkpointActive
        if (shouldRun) {
            if (checkpointJob?.isActive != true) {
                checkpointJob = scope.launch {
                    while (isActive) {
                        val intervalMs =
                            if (isUiActive()) CHECKPOINT_INTERVAL_MS
                            else BACKGROUND_CHECKPOINT_INTERVAL_MS
                        delay(intervalMs)
                        if (player.isPlaying && !sleepingForOffload) saveProgress()
                    }
                }
            }
        } else {
            checkpointJob?.cancel()
            checkpointJob = null
        }
    }

    private fun savePosition(item: MediaItem?, position: Long, immediate: Boolean = false) {
        val id = item?.mediaId ?: return
        val workId = item.mediaMetadata.extras?.getString("workId") ?: return
        val clipStart = item.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
        val clamped = position.coerceAtLeast(0L) + clipStart
        val updatedAt = maxOf(clock.currentTimeMillis(), lastSavedUpdatedAt + 1L)
        lastSavedUpdatedAt = updatedAt
        // Persists both progress and per-track position atomically via LibraryStore's
        // ProgressWriter.
        onSaveProgress(ProgressEntity(workId, id, clamped, updatedAt), immediate)
    }

    private fun rememberTrackPositionDebounced(
        id: String,
        clamped: Long,
        immediate: Boolean,
    ) {
        val now = clock.elapsedRealtimeMs()
        val redundant =
            !immediate &&
                id == lastRememberedTrackId &&
                abs(clamped - lastRememberedPosMs) < 1_000L &&
                (now - lastRememberedElapsedMs) < 1_000L
        if (!redundant) {
            lastRememberedTrackId = id
            lastRememberedPosMs = clamped
            lastRememberedElapsedMs = now
            ioScope.launch { onRememberTrackPosition(id, clamped) }
        }
    }
}
