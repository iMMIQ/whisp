// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.whisp.WhispApp
import app.whisp.system.SleepShakeDetector
import app.whisp.system.WhispShortcuts
import app.whisp.system.WhispWidgetProvider
import kotlinx.coroutines.*

/**
 * Thin MediaLibraryService owning ExoPlayer lifecycle, SystemUI media session, and
 * [PlaybackRuntime].
 */
@androidx.annotation.OptIn(UnstableApi::class, ExperimentalApi::class)
class PlaybackService : MediaLibraryService() {
    companion object {
        const val TIMER = "whisp.timer"
        const val LOOP = "whisp.loop"
        const val QUICK_BOOKMARK = "whisp.quick_bookmark"
        const val EXTEND_TIMER = "whisp.extend_timer"
        const val RECENT_ROOT = ResumeCatalog.RECENT_ROOT
    }

    private val graph
        get() = (application as WhispApp).graph

    private val scope =
        CoroutineScope(
            SupervisorJob() +
                Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, throwable ->
                    android.util.Log.e(
                        "PlaybackService",
                        "Uncaught playback coroutine error: ${throwable.javaClass.simpleName}",
                        throwable,
                    )
                },
        )
    private lateinit var player: ExoPlayer
    private lateinit var runtime: PlaybackRuntime
    private lateinit var shakeDetector: SleepShakeDetector
    private val audioProcessor = WhispAudioProcessor()
    private var session: MediaLibrarySession? = null
    private var invalidateSessionState: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        setListener(
            object : MediaSessionService.Listener {
                override fun onForegroundServiceStartNotAllowedException() {
                    android.util.Log.w(
                        "PlaybackService",
                        "Foreground service start not allowed from background",
                    )
                    if (::player.isInitialized && player.playWhenReady) {
                        player.pause()
                    }
                    graph.messages.tryEmit("系统限制后台启动播放服务，请打开应用后继续播放")
                    refreshSystemSurfaces()
                }
            },
        )
        val initialSettings = graph.settings.settings.value
        val initialSkipMs = initialSettings.skipSeconds * 1000L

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
                    PlaybackRuntime.buildAudioAttributes(
                        initialSettings.duckOnInterrupt,
                        initialSettings.preserveBinaural,
                    ),
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .experimentalSetDynamicSchedulingEnabled(true)
                .setSeekBackIncrementMs(initialSkipMs)
                .setSeekForwardIncrementMs(initialSkipMs)
                .build()

        shakeDetector = SleepShakeDetector(this) { runtime.onShakeDetected() }

        runtime =
            PlaybackRuntime(
                host = ExoPlaybackPlayerHost(player),
                scope = scope,
                ioScope = graph.scope,
                audioProcessor = audioProcessor,
                settingsStore = graph.settings,
                audioDevices = graph.audioDevices,
                isTrackDownloaded = { trackId -> trackId in graph.media.completedDownloads.value },
                observeWorkVolumeDb = { workId ->
                    graph.library.observeWorkVolumeOffset(workId)
                },
                onSaveProgress = { entity, immediate ->
                    if (immediate) graph.library.savePlaybackProgressImmediate(entity)
                    else graph.library.savePlaybackProgress(entity)
                },
                onRememberTrackPosition = { id, pos ->
                    graph.library.rememberTrackPosition(id, pos)
                },
                onUpdateDuration = { id, duration ->
                    graph.library.dao.updateDuration(id, duration)
                },
                onPlaybackError = { graph.playback.setPlaybackError(it) },
                onClearPlaybackError = { graph.playback.clearPlaybackError() },
                onPublishSessionExtras = { timerEnd, stopAfterTrack, loopStart, loopEnd ->
                    session?.setSessionExtras(
                        Bundle().apply {
                            putLong("timerEnd", timerEnd)
                            putBoolean("timerStopAfterTrack", stopAfterTrack)
                            putLong("loopStart", loopStart)
                            putLong("loopEnd", loopEnd)
                        },
                    )
                },
                onSkipMsChanged = { skipMs ->
                    session?.setMediaButtonPreferences(buildMediaButtonPreferences(skipMs))
                    invalidateSessionState?.invoke()
                },
                onHideArtworkChanged = { hide ->
                    invalidateSessionState?.invoke()
                    refreshSessionArtworkVisibility(graph, player, session, hide)
                    invalidateSessionState?.invoke()
                    refreshSystemSurfaces()
                },
                onShakeDetectorActiveChanged = { active -> shakeDetector.setActive(active) },
                onShakeDetectorUrgentChanged = { urgent -> shakeDetector.setUrgent(urgent) },
                onSleepAutoStoppedChanged = { stopped ->
                    graph.playback.setSleepAutoStopped(stopped)
                },
                isUiActive = graph.playback::hasActiveUi,
                onControllerStateChanged = { graph.playback.onControllerStateChanged() },
                onRefreshSystemSurfaces = ::refreshSystemSurfaces,
                onCloseIdlePools = {
                    withContext(Dispatchers.IO) {
                        graph.sources.smb.closeIdle()
                        graph.sources.nfs.closeIdle()
                    }
                },
                onIdleServiceTimeout = {
                    if (graph.playback.releaseControllerIfIdle(requireNoActiveUi = true)) {
                        graph.playback.markServiceStopping(player)
                        stopSelf()
                    }
                },
                onMessage = { graph.messages.tryEmit(it) },
                alarmContext = this,
            )

        val sessionHandle =
            buildPlaybackMediaSession(
                graph = graph,
                player = player,
                loop = runtime.loop,
                timer = runtime.timer,
                scope = scope,
                currentSkipMs = { runtime.currentSkipMs },
            )
        session = sessionHandle.session
        invalidateSessionState = sessionHandle.invalidateState
        session?.setMediaButtonPreferences(buildMediaButtonPreferences(runtime.currentSkipMs))
        runtime.start()
        graph.playback.attach(
            player = player,
            loop = runtime.loop,
            timer = runtime.timer,
            setVideoEnabled = runtime::setVideoEnabled,
            setTextEnabled = runtime::setTextEnabled,
            onUiInactive = runtime::onUiBecameInactive,
            requiresControllerBinding = true,
        )
        refreshSystemSurfaces()
    }

    private var surfaceRefreshJob: kotlinx.coroutines.Job? = null

    private fun refreshSystemSurfaces() {
        surfaceRefreshJob?.cancel()
        val appContext = applicationContext
        surfaceRefreshJob = scope.launch {
            kotlinx.coroutines.delay(250L)
            WhispWidgetProvider.requestUpdate(appContext)
            graph.scope.launch { WhispShortcuts.refresh(appContext, graph) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (::runtime.isInitialized) runtime.saveProgress(immediate = true)
        if (::player.isInitialized && !player.playWhenReady && !player.isPlaying) {
            graph.playback.releaseControllerIfIdle(requireNoActiveUi = false, ignoreLoop = true)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (::shakeDetector.isInitialized) shakeDetector.release()
        if (::runtime.isInitialized) runtime.release()
        if (::player.isInitialized) graph.playback.detach(player)
        scope.cancel()
        session?.release()
        if (::player.isInitialized) player.release()
        session = null
        invalidateSessionState = null
        WhispWidgetProvider.requestUpdate(applicationContext)
        super.onDestroy()
    }
}
