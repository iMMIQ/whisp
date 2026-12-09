// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.*
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import app.whisp.WhispApp
import app.whisp.data.ProgressEntity
import app.whisp.data.Settings
import app.whisp.system.SleepShakeDetector
import app.whisp.system.WhispShortcuts
import app.whisp.system.WhispWidgetProvider
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Thin MediaLibraryService owning ExoPlayer lifecycle, SystemUI media session, and progress IO. */
@androidx.annotation.OptIn(UnstableApi::class, ExperimentalApi::class)
class PlaybackService : MediaLibraryService() {
    companion object {
        const val TIMER = "whisp.timer"
        const val LOOP = "whisp.loop"
        const val QUICK_BOOKMARK = "whisp.quick_bookmark"
        const val EXTEND_TIMER = "whisp.extend_timer"
        const val RECENT_ROOT = ResumeCatalog.RECENT_ROOT
        private const val LONG_PAUSE_REWIND_THRESHOLD_MS = 5 * 60_000L
        private const val SMART_RESUME_REWIND_MS = 3_000L
        private const val IDLE_POOL_CLOSE_DELAY_MS = 30_000L
    }

    private val graph
        get() = (application as WhispApp).graph

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var player: ExoPlayer
    private lateinit var loop: AbLoopController
    private lateinit var timer: SleepTimerController
    private lateinit var shakeDetector: SleepShakeDetector
    private val audioProcessor = WhispAudioProcessor()
    private var session: MediaLibrarySession? = null
    private var currentTrackId: String? = null
    private var checkpointJob: Job? = null
    private var idleCloseJob: Job? = null
    private var softFadeJob: Job? = null
    private var workVolumeJob: Job? = null
    private var activeWorkId: String? = null
    private var currentWakeMode: Int = C.WAKE_MODE_LOCAL
    private var sleepingForOffload: Boolean = false
    private var videoTrackEnabled: Boolean = false
    private var textTrackEnabled: Boolean = false
    private var currentSkipMs: Long = 10_000L
    private var applyingDeviceProfile: Boolean = false
    private var lastAppliedDeviceKey: String? = null
    private var lastAppliedGain: Float = 1f
    private var pausedAtElapsedMs: Long = 0L

    private val currentSettings: Settings
        get() = graph.settings.settings.value

    private fun syncAudioProcessor(s: Settings) {
        audioProcessor.swapChannels = s.swapChannels
        audioProcessor.monoAudio = s.monoAudio
        audioProcessor.nightDynamics = s.nightDynamics
        audioProcessor.nightDynamicsStrength = s.nightDynamicsStrength
        audioProcessor.stereoBalance = s.stereoBalance
        audioProcessor.highPassFilter = s.highPassFilter
    }

    override fun onCreate() {
        super.onCreate()
        val initialSettings = currentSettings
        currentSkipMs = initialSettings.skipSeconds * 1000L
        lastAppliedGain = initialSettings.volumeGain
        syncAudioProcessor(initialSettings)

        val renderersFactory =
            object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink =
                    DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setAudioProcessors(arrayOf(audioProcessor))
                        .build()
            }
        val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val mediaSourceFactory =
            DefaultMediaSourceFactory(graph.media.playbackFactory, extractorsFactory)
                .setLoadErrorHandlingPolicy(WhispLoadErrorHandlingPolicy())

        player =
            ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(WhispLoadControl.create())
                .setAudioAttributes(
                    buildAudioAttributes(
                        initialSettings.duckOnInterrupt,
                        initialSettings.preserveBinaural,
                    ),
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .experimentalSetDynamicSchedulingEnabled(true)
                .setSeekBackIncrementMs(currentSkipMs)
                .setSeekForwardIncrementMs(currentSkipMs)
                .build()
        if (initialSettings.volumeGain < 0.999f) player.volume = initialSettings.volumeGain
        applyTrackDisables(videoEnabled = false, textEnabled = false, force = true)
        loop = AbLoopController(player, ::publishSessionState)
        val persistedAnchor =
            graph.settings.sleepStartAnchor.value?.let {
                TimerStartAnchor(it.trackId, it.positionMs, it.workId)
            }
        timer =
            SleepTimerController(
                    context = this,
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
                        graph.scope.launch {
                            graph.settings.saveSleepStartAnchor(
                                anchor?.let {
                                    app.whisp.data.PersistedSleepAnchor(
                                        workId = it.workId,
                                        trackId = it.trackId,
                                        positionMs = it.positionMs,
                                    )
                                },
                            )
                        }
                    },
                )
                .apply {
                    fadeDurationMs = initialSettings.sleepFadeSeconds * 1000L
                }
        timer.register()
        shakeDetector =
            SleepShakeDetector(this) {
                if (timer.deadlineMs > 0L) {
                    timer.extendMinutes(15)
                    graph.messages.tryEmit("摇一摇已延长定时 15 分钟")
                }
            }
        applyAudioOffload()
        installPlayerListener()
        session = buildMediaSession()
        updateMediaButtonPreferences()
        graph.playback.attach(player, loop, timer, ::setVideoEnabled, ::setTextEnabled)
        observeSettings()
        observeAudioOutputProfiles()
        refreshSystemSurfaces()
    }

    private fun buildAudioAttributes(
        duckOnInterrupt: Boolean,
        preserveBinaural: Boolean,
    ): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(
                if (duckOnInterrupt) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_SPEECH,
            )
            .setSpatializationBehavior(
                if (preserveBinaural) C.SPATIALIZATION_BEHAVIOR_NEVER
                else C.SPATIALIZATION_BEHAVIOR_AUTO,
            )
            .build()

    private fun applyAudioOffload() {
        AudioOffload.apply(
            player = player,
            loop = loop,
            timer = timer,
            dspEffectsActive = audioProcessor.hasActiveEffects,
            gaplessRequired = currentSettings.gaplessPriority,
        )
    }

    private fun startSoftResumeFadeIfEligible() {
        softFadeJob?.cancel()
        softFadeJob = null
        timer.restorePendingVolumeIfNeeded()
        if (!currentSettings.softFadePause || timer.fading) return
        val target = player.volume
        // Respect external mute (e.g. integration tests or intentional 0 volume).
        if (target <= 0.01f) return
        player.volume = (target * 0.15f).coerceAtLeast(0.02f)
        softFadeJob = scope.launch {
            val steps = 8
            for (step in 1..steps) {
                delay(24L)
                if (!player.playWhenReady || timer.fading) break
                val fraction = step.toFloat() / steps.toFloat()
                player.volume = target * (0.15f + 0.85f * fraction * fraction)
            }
            if (!timer.fading) player.volume = target
        }
    }

    private fun applySmartResumeRewindIfNeeded() {
        val pausedAt = pausedAtElapsedMs
        pausedAtElapsedMs = 0L
        if (!currentSettings.smartResumeRewind || pausedAt <= 0L || loop.active) return
        val pauseDuration = SystemClock.elapsedRealtime() - pausedAt
        if (pauseDuration < LONG_PAUSE_REWIND_THRESHOLD_MS) return
        val pos = player.currentPosition
        if (pos > 5_000L && player.playbackState == Player.STATE_READY) {
            player.seekTo((pos - SMART_RESUME_REWIND_MS).coerceAtLeast(0L))
        }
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
                    withContext(Dispatchers.IO) {
                        graph.sources.smb.closeIdle()
                        graph.sources.nfs.closeIdle()
                    }
                }
            }
        }
    }

    private fun updateMediaButtonPreferences() {
        session?.setMediaButtonPreferences(buildMediaButtonPreferences(currentSkipMs))
    }

    private fun installPlayerListener() {
        player.addAudioOffloadListener(
            object : ExoPlayer.AudioOffloadListener {
                override fun onSleepingForOffloadChanged(sleeping: Boolean) {
                    if (sleepingForOffload == sleeping) return
                    sleepingForOffload = sleeping
                    if (sleeping) saveProgress()
                    reconcileWakeMode()
                    reconcileCheckpoint()
                }
            },
        )
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        loop.onReady()
                        graph.playback.clearPlaybackError()
                    } else if (!player.playWhenReady) {
                        timer.restorePendingVolumeIfNeeded()
                    }
                    reconcileWakeMode()
                    reconcileIdleConnectionClose()
                    saveProgress()
                    refreshSystemSurfaces()
                }

                override fun onIsLoadingChanged(isLoading: Boolean) {
                    reconcileWakeMode()
                    reconcileIdleConnectionClose()
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (playWhenReady) {
                        applySmartResumeRewindIfNeeded()
                        startSoftResumeFadeIfEligible()
                    } else {
                        softFadeJob?.cancel()
                        softFadeJob = null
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
                            pausedAtElapsedMs = SystemClock.elapsedRealtime()
                        }
                        loop.onPauseRequested()
                        saveProgress()
                    }
                    reconcileWakeMode()
                    reconcileIdleConnectionClose()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (mediaItem?.mediaId != currentTrackId) {
                        currentTrackId = mediaItem?.mediaId
                        pausedAtElapsedMs = 0L
                        loop.onTrackTransition()
                        observeActiveWorkVolume(
                            mediaItem?.mediaMetadata?.extras?.getString("workId"),
                        )
                        reconcileWakeMode()
                        saveProgress()
                        refreshSystemSurfaces()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && player.playWhenReady) player.pause()
                    if (playbackState == Player.STATE_READY) {
                        loop.onReady()
                        graph.playback.clearPlaybackError()
                    }
                    reconcileWakeMode()
                    val id = player.currentMediaItem?.mediaId ?: return
                    val duration = player.duration
                    if (
                        duration > 0 &&
                            (playbackState == Player.STATE_READY ||
                                playbackState == Player.STATE_ENDED)
                    ) {
                        graph.scope.launch { graph.library.dao.updateDuration(id, duration) }
                    }
                    saveProgress()
                }

                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    applyAudioOffload()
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
                    reconcileWakeMode()
                    if (!loopSeek) saveProgress()
                }

                override fun onPlayerError(error: PlaybackException) {
                    val scheme =
                        player.currentMediaItem?.localConfiguration?.uri?.scheme?.lowercase()
                    val info = PlaybackErrorFormatter.describe(error, scheme)
                    graph.playback.setPlaybackError(info)
                    graph.messages.tryEmit(info.message)
                    saveProgress()
                }
            },
        )
    }

    private fun buildMediaSession(): MediaLibrarySession =
        buildPlaybackMediaSession(
            graph = graph,
            player = player,
            loop = loop,
            timer = timer,
            scope = scope,
            currentSkipMs = { currentSkipMs },
        )

    private fun observeSettings() {
        var prev: Settings? = null
        scope.launch {
            graph.settings.settingsUpdates.collect { s ->
                val old = prev
                prev = s
                if (abs(player.playbackParameters.speed - s.playbackSpeed) > 0.005f) {
                    player.setPlaybackSpeed(s.playbackSpeed)
                }
                val nextSkipMs = s.skipSeconds * 1000L
                if (currentSkipMs != nextSkipMs) {
                    currentSkipMs = nextSkipMs
                    updateMediaButtonPreferences()
                }
                val desiredAttrs = buildAudioAttributes(s.duckOnInterrupt, s.preserveBinaural)
                if (player.audioAttributes != desiredAttrs) {
                    player.setAudioAttributes(desiredAttrs, true)
                }
                val gainChanged = abs(lastAppliedGain - s.volumeGain) > 0.005f
                if (gainChanged) {
                    lastAppliedGain = s.volumeGain
                    if (!timer.fading) {
                        softFadeJob?.cancel()
                        softFadeJob = null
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
                    applyAudioOffload()
                    reconcileShakeDetector()
                }
                if (dspOrProfileChanged || gainChanged) persistActiveDeviceProfileIfNeeded(s)
                if (old == null || old.hideArtwork != s.hideArtwork) {
                    applyHideArtworkChange(s.hideArtwork)
                }
            }
        }
    }

    private suspend fun applyHideArtworkChange(hide: Boolean) {
        refreshSessionArtworkVisibility(graph, player, session, hide)
        refreshSystemSurfaces()
    }

    private fun observeAudioOutputProfiles() {
        scope.launch {
            graph.audioDevices.output.collect { output ->
                if (!currentSettings.autoDeviceAudioProfile || !output.hasExternalOutput) {
                    if (!output.hasExternalOutput) lastAppliedDeviceKey = null
                    return@collect
                }
                if (output.deviceKey == lastAppliedDeviceKey) return@collect
                lastAppliedDeviceKey = output.deviceKey
                val saved = graph.settings.deviceAudioProfileFor(output.deviceKey)
                if (saved != null) {
                    applyingDeviceProfile = true
                    try {
                        graph.settings.update { it.applyingDeviceAudioProfile(saved) }
                    } finally {
                        applyingDeviceProfile = false
                    }
                } else {
                    persistActiveDeviceProfileIfNeeded(currentSettings)
                }
            }
        }
    }

    private fun persistActiveDeviceProfileIfNeeded(settings: Settings) {
        if (!settings.autoDeviceAudioProfile || applyingDeviceProfile) return
        val output = graph.audioDevices.output.value
        if (!output.hasExternalOutput) return
        lastAppliedDeviceKey = output.deviceKey
        val profile = settings.toDeviceAudioProfile()
        graph.scope.launch { graph.settings.saveDeviceAudioProfile(output.deviceKey, profile) }
    }

    private fun observeActiveWorkVolume(workId: String?) {
        if (workId == activeWorkId && workVolumeJob?.isActive == true) return
        activeWorkId = workId
        workVolumeJob?.cancel()
        workVolumeJob = null
        if (workId.isNullOrBlank()) {
            audioProcessor.workGainLinear = 1f
            applyAudioOffload()
            return
        }
        workVolumeJob = scope.launch {
            graph.library
                .observeDetails(workId)
                .map { it?.work?.volumeOffsetDb ?: 0f }
                .distinctUntilChanged()
                .collect { db ->
                    audioProcessor.workGainLinear = WhispAudioProcessor.dbToLinear(db)
                    applyAudioOffload()
                }
        }
    }

    private fun reconcileShakeDetector() {
        if (::shakeDetector.isInitialized) {
            shakeDetector.setActive(currentSettings.shakeExtendTimer && timer.deadlineMs > 0L)
        }
    }

    private fun refreshSystemSurfaces() {
        WhispWidgetProvider.requestUpdate(this)
        graph.scope.launch { WhispShortcuts.refresh(this@PlaybackService, graph) }
    }

    private fun setVideoEnabled(enabled: Boolean) {
        applyTrackDisables(videoEnabled = enabled, textEnabled = textTrackEnabled)
    }

    private fun setTextEnabled(enabled: Boolean) {
        applyTrackDisables(videoEnabled = videoTrackEnabled, textEnabled = enabled)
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

    private fun reconcileWakeMode() {
        val item = player.currentMediaItem
        val scheme = item?.localConfiguration?.uri?.scheme?.lowercase()
        val trackId = item?.mediaId
        val isLocal =
            scheme == null ||
                scheme == "file" ||
                scheme == "content" ||
                (trackId != null && trackId in graph.media.completedDownloads.value)
        val idleBetweenBursts = !player.isLoading && player.playbackState == Player.STATE_READY
        val desired =
            if (isLocal || sleepingForOffload || idleBetweenBursts) C.WAKE_MODE_LOCAL
            else C.WAKE_MODE_NETWORK
        if (desired != currentWakeMode) {
            currentWakeMode = desired
            player.setWakeMode(desired)
        }
    }

    private fun publishSessionState() {
        player.setPauseAtEndOfMediaItems(loop.active || timer.stopAfterTrack)
        session?.setSessionExtras(
            Bundle().apply {
                putLong("timerEnd", timer.deadlineMs)
                putBoolean("timerStopAfterTrack", timer.stopAfterTrack)
                putLong("loopStart", loop.startMs)
                putLong("loopEnd", loop.endMs)
            },
        )
        applyAudioOffload()
        reconcileShakeDetector()
        graph.playback.onControllerStateChanged()
        refreshSystemSurfaces()
    }

    private fun reconcileCheckpoint() {
        val playbackState = player.playbackState
        val shouldRun =
            !sleepingForOffload &&
                player.playWhenReady &&
                (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)
        if (shouldRun) {
            if (checkpointJob?.isActive != true) {
                checkpointJob = scope.launch {
                    while (isActive) {
                        delay(15_000)
                        if (player.isPlaying && !sleepingForOffload) saveProgress()
                    }
                }
            }
        } else {
            checkpointJob?.cancel()
            checkpointJob = null
        }
    }

    private fun saveProgress(immediate: Boolean = false) {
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

    private fun savePosition(item: MediaItem?, position: Long, immediate: Boolean = false) {
        val id = item?.mediaId ?: return
        val workId = item.mediaMetadata.extras?.getString("workId") ?: return
        val clamped = position.coerceAtLeast(0)
        val entity = ProgressEntity(workId, id, clamped)
        if (immediate) graph.library.savePlaybackProgressImmediate(entity)
        else graph.library.savePlaybackProgress(entity)
        // Persist per-track position asynchronously for effortless multi-track/edition switching.
        if (clamped > 0L) {
            graph.scope.launch { graph.library.rememberTrackPosition(id, clamped) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        session

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveProgress(immediate = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        saveProgress(immediate = true)
        softFadeJob?.cancel()
        idleCloseJob?.cancel()
        workVolumeJob?.cancel()
        if (::shakeDetector.isInitialized) shakeDetector.release()
        graph.playback.detach(player)
        loop.release()
        timer.release()
        scope.cancel()
        session?.release()
        player.release()
        session = null
        WhispWidgetProvider.requestUpdate(this)
        super.onDestroy()
    }
}
