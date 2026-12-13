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

/** Abstraction over ExoPlayer-only hooks so [PlaybackRuntime] runs natively on JVM tests. */
@androidx.annotation.OptIn(UnstableApi::class)
internal interface PlaybackPlayerHost {
    val player: Player

    fun setAudioAttributes(attributes: AudioAttributes, handleAudioFocus: Boolean)

    fun setPauseAtEndOfMediaItems(pause: Boolean)

    fun setWakeMode(wakeMode: Int)

    fun createLoopMessageScheduler(): LoopMessageScheduler

    fun addAudioOffloadListener(onSleepingChanged: (Boolean) -> Unit)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class ExoPlaybackPlayerHost(private val exoPlayer: ExoPlayer) : PlaybackPlayerHost {
    override val player: Player = exoPlayer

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
        exoPlayer.addAudioOffloadListener(
            object : ExoPlayer.AudioOffloadListener {
                override fun onSleepingForOffloadChanged(sleeping: Boolean) {
                    onSleepingChanged(sleeping)
                }
            },
        )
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
    private val onControllerStateChanged: () -> Unit,
    private val onRefreshSystemSurfaces: () -> Unit,
    private val onCloseIdlePools: suspend () -> Unit,
    private val onMessage: (String) -> Unit,
    private val clock: WhispClock = SystemWhispClock,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    alarmContext: Context? = null,
    alarmScheduler: SleepAlarmScheduler? = alarmContext?.let(::AndroidSleepAlarmScheduler),
) {
    companion object {
        internal const val IDLE_POOL_CLOSE_DELAY_MS = 30_000L
        internal const val CHECKPOINT_INTERVAL_MS = 15_000L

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
    private var checkpointJob: Job? = null
    private var idleCloseJob: Job? = null
    private var softFadeJob: Job? = null
    private var workVolumeJob: Job? = null
    private var activeWorkId: String? = null
    private var sleepingForOffload: Boolean = false
    private var videoTrackEnabled: Boolean = false
    private var textTrackEnabled: Boolean = false
    private var pendingAppliedProfile: DeviceAudioProfile? = null
    private var lastAppliedDeviceKey: String? = null
    private var lastAppliedGain: Float = 1f
    private var pausedAtElapsedMs: Long = 0L

    private val currentSettings: Settings
        get() = settingsStore.settings.value

    private val playerListener =
        object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    loop.onReady()
                    onClearPlaybackError()
                } else if (!player.playWhenReady) {
                    timer.restorePendingVolumeIfNeeded()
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
                    applySmartResumeRewindIfNeeded()
                    startSoftResumeFadeIfEligible()
                } else {
                    cancelSoftFade(restoreSteadyVolume = false)
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                        if (loop.onEndOfMediaItem()) return
                        if (timer.consumeStopAfterTrack()) {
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
                if (mediaItem?.mediaId != currentTrackId) {
                    currentTrackId = mediaItem?.mediaId
                    pausedAtElapsedMs = 0L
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
                val id = player.currentMediaItem?.mediaId ?: return
                val duration = player.duration
                if (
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

            override fun onEvents(player: Player, events: Player.Events) {
                loop.onEvents()
                reconcileCheckpoint()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                val loopSeek = loop.onPositionDiscontinuity(oldPosition, newPosition, reason)
                if (oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId) {
                    savePosition(oldPosition.mediaItem, oldPosition.positionMs)
                }
                reconcileSessionPolicies()
                if (!loopSeek) saveProgress()
            }

            override fun onPlayerError(error: PlaybackException) {
                val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme?.lowercase()
                val info = PlaybackErrorFormatter.describe(error, scheme)
                onPlaybackError(info)
                onMessage(info.message)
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
        loop = AbLoopController(player, host.createLoopMessageScheduler(), ::publishSessionState)
        val persistedAnchor =
            settingsStore.sleepStartAnchor.value?.let {
                TimerStartAnchor(it.trackId, it.positionMs, it.workId)
            }
        timer =
            SleepTimerController(
                    context = alarmContext,
                    scope = scope,
                    onExpired = {
                        player.pause()
                        saveProgress(immediate = true)
                    },
                    onChanged = ::publishSessionState,
                    getVolume = { player.volume },
                    setVolume = { player.volume = it },
                    captureStartAnchor = {
                        player.currentMediaItem?.let { item ->
                            TimerStartAnchor(
                                trackId = item.mediaId,
                                positionMs = player.currentPosition.coerceAtLeast(0L),
                                workId = item.mediaMetadata.extras?.getString("workId").orEmpty(),
                            )
                        }
                    },
                    initialStartAnchor = persistedAnchor,
                    onStartAnchorChanged = { anchor ->
                        ioScope.launch {
                            settingsStore.saveSleepStartAnchor(
                                anchor?.let {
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
        workVolumeJob?.cancel()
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
        if (restoreSteadyVolume && wasRunning && player.volume > 0.01f) {
            player.volume = lastAppliedGain
        }
    }

    private fun startSoftResumeFadeIfEligible() {
        cancelSoftFade(restoreSteadyVolume = false)
        timer.restorePendingVolumeIfNeeded()
        if (!currentSettings.softFadePause || timer.fading) return
        val target = player.volume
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
            if (!timer.fading) player.volume = lastAppliedGain.takeIf { target > 0.01f } ?: target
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

    private fun reconcileIdleConnectionClose() {
        val active = player.playWhenReady || player.isPlaying || player.isLoading
        if (active) {
            idleCloseJob?.cancel()
            idleCloseJob = null
        } else if (idleCloseJob?.isActive != true) {
            idleCloseJob = scope.launch {
                delay(IDLE_POOL_CLOSE_DELAY_MS)
                if (!player.playWhenReady && !player.isPlaying && !player.isLoading) {
                    onCloseIdlePools()
                }
            }
        }
    }

    private fun observeSettings() {
        var prev: Settings? = null
        scope.launch {
            settingsStore.settingsUpdates.collect { s ->
                val old = prev
                prev = s
                if (abs(player.playbackParameters.speed - s.playbackSpeed) > 0.005f) {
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
                    timer.clearPendingVolumeRestore()
                    if (!timer.fading) {
                        cancelSoftFade(restoreSteadyVolume = false)
                        player.volume = s.volumeGain
                    }
                }
                val dspOrProfileChanged =
                    old == null ||
                        old.swapChannels != s.swapChannels ||
                        old.monoAudio != s.monoAudio ||
                        old.nightDynamics != s.nightDynamics ||
                        old.nightDynamicsStrength != s.nightDynamicsStrength ||
                        old.stereoBalance != s.stereoBalance ||
                        old.highPassFilter != s.highPassFilter ||
                        old.gaplessPriority != s.gaplessPriority ||
                        old.sleepFadeSeconds != s.sleepFadeSeconds ||
                        old.shakeExtendTimer != s.shakeExtendTimer ||
                        old.autoDeviceAudioProfile != s.autoDeviceAudioProfile
                if (dspOrProfileChanged) {
                    syncAudioProcessor(s)
                    timer.fadeDurationMs = s.sleepFadeSeconds * 1000L
                    reconcileSessionPolicies()
                }
                if (dspOrProfileChanged || gainChanged) {
                    val expectedApplied = pendingAppliedProfile
                    if (
                        expectedApplied != null &&
                            s.toDeviceAudioProfile().normalized() == expectedApplied
                    ) {
                        pendingAppliedProfile = null
                    } else {
                        persistActiveDeviceProfileIfNeeded(s)
                    }
                }
                if (old == null || old.hideArtwork != s.hideArtwork) {
                    onHideArtworkChanged(s.hideArtwork)
                }
            }
        }
    }

    private fun observeAudioOutputProfiles() {
        scope.launch {
            audioDevices.output.collect { output ->
                if (!currentSettings.autoDeviceAudioProfile || !output.hasExternalOutput) {
                    if (!output.hasExternalOutput) {
                        lastAppliedDeviceKey = null
                        pendingAppliedProfile = null
                    }
                    return@collect
                }
                if (output.deviceKey == lastAppliedDeviceKey) return@collect
                lastAppliedDeviceKey = output.deviceKey
                val saved = settingsStore.deviceAudioProfileFor(output.deviceKey)
                if (saved != null) {
                    val normalized = saved.normalized()
                    if (currentSettings.toDeviceAudioProfile().normalized() != normalized) {
                        pendingAppliedProfile = normalized
                        try {
                            settingsStore.update { it.applyingDeviceAudioProfile(normalized) }
                        } catch (e: Exception) {
                            pendingAppliedProfile = null
                            throw e
                        }
                    }
                } else {
                    persistActiveDeviceProfileIfNeeded(currentSettings)
                }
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
        if (workId.isNullOrBlank()) {
            audioProcessor.workGainLinear = 1f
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
                // Metadata renderer is unused and keeping it active blocks Media3 offload sleep.
                .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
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

    internal fun reconcileSessionPolicies() {
        val decision = computeSessionDecision()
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
    }

    private fun publishSessionState() {
        val decision = computeSessionDecision()
        lastSessionDecision = decision
        host.setPauseAtEndOfMediaItems(decision.pauseAtEndOfMediaItems)
        onPublishSessionExtras(timer.deadlineMs, timer.stopAfterTrack, loop.startMs, loop.endMs)
        reconcileSessionPolicies()
        onControllerStateChanged()
        onRefreshSystemSurfaces()
    }

    private fun reconcileCheckpoint() {
        val shouldRun = computeSessionDecision().checkpointActive
        if (shouldRun) {
            if (checkpointJob?.isActive != true) {
                checkpointJob = scope.launch {
                    while (isActive) {
                        delay(CHECKPOINT_INTERVAL_MS)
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
        val clamped = position.coerceAtLeast(0L)
        onSaveProgress(ProgressEntity(workId, id, clamped), immediate)
        // Persist per-track position asynchronously for effortless multi-track/edition switching.
        if (clamped > 0L) {
            ioScope.launch { onRememberTrackPosition(id, clamped) }
        }
    }
}
