// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.whisp.data.*
import app.whisp.system.AudioOutputPort
import app.whisp.ui.PlaybackState
import app.whisp.ui.SubtitleLoader
import com.google.common.util.concurrent.ListenableFuture
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Single-source-of-truth in-process playback coordinator. Directly observes and controls the active
 * ExoPlayer inside [PlaybackService] instead of duplicating state over MediaController IPC.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: LibraryStore,
    private val images: WhispImages,
    private val settings: SettingsStore,
    private val audioDevices: AudioOutputPort,
    private val messages: MutableSharedFlow<String>,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    initialUiStartedCount: Int = 0,
) {
    val state =
        MutableStateFlow(
            PlaybackState(
                timerStartAnchor =
                    settings.sleepStartAnchor.value?.let {
                        TimerStartAnchor(it.trackId, it.positionMs, it.workId)
                    },
            ),
        )
    val positionMs = MutableStateFlow(0L)
    val bufferedMs = MutableStateFlow(0L)
    val queueTracks = MutableStateFlow<List<TrackEntity>>(emptyList())
    val queueEntryKeys = MutableStateFlow<List<String>>(emptyList())
    val openingTrackId = MutableStateFlow<String?>(null)
    val embeddedSubtitle = MutableStateFlow("")
    val playerFlow = MutableStateFlow<Player?>(null)
    val loopDraftStart = MutableStateFlow(-1L)
    val lastClearedLoop = MutableStateFlow<LoopState?>(null)
    val audioOnly = MutableStateFlow(false)
    val videoOutputActive = MutableStateFlow(false)
    val sleepAutoStopped = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val speakerGuardPrompt = MutableStateFlow<String?>(null)
    val subtitles = SubtitleLoader(context, scope, library, settings)

    private val queueLauncher =
        PlaybackQueueLauncher(
            context,
            scope,
            library,
            images,
            settings,
            messages,
            this,
            ioDispatcher,
        )
    private val loopControls = PlaybackLoopControls(scope, library, settings, messages, this)

    @Volatile private var speakerConfirmedForSession = false
    private var pendingSpeakerAction: (() -> Unit)? = null

    init {
        scope.launch {
            audioDevices.output.collect { snapshot ->
                if (snapshot.hasExternalOutput) {
                    speakerConfirmedForSession = false
                    if (speakerGuardPrompt.value != null) {
                        speakerGuardPrompt.value = null
                        pendingSpeakerAction = null
                    }
                }
            }
        }
        scope.launch {
            settings.sleepStartAnchor.collect { persisted ->
                val anchor =
                    activeTimer?.lastStartAnchor
                        ?: persisted?.let { TimerStartAnchor(it.trackId, it.positionMs, it.workId) }
                if (state.value.timerStartAnchor != anchor) {
                    state.update { it.copy(timerStartAnchor = anchor) }
                }
            }
        }
    }

    fun isBlockedBySpeakerGuard(): Boolean =
        settings.settings.value.speakerGuard &&
            !speakerConfirmedForSession &&
            audioDevices.refresh().isBuiltInSpeakerOnly

    suspend fun isBlockedBySpeakerGuardSuspended(): Boolean =
        settings.settingsUpdates.first().speakerGuard &&
            !speakerConfirmedForSession &&
            audioDevices.refresh().isBuiltInSpeakerOnly

    internal fun guardSpeakerPlayback(action: () -> Unit): Boolean {
        if (!isBlockedBySpeakerGuard()) return false
        pendingSpeakerAction = action
        speakerGuardPrompt.value = "当前音频输出为手机扬声器，确定要外放播放吗？"
        return true
    }

    fun confirmSpeakerPlayback() {
        speakerConfirmedForSession = true
        speakerGuardPrompt.value = null
        val pending = pendingSpeakerAction
        pendingSpeakerAction = null
        pending?.invoke()
    }

    fun dismissSpeakerGuard() {
        speakerGuardPrompt.value = null
        pendingSpeakerAction = null
    }

    internal var activePlayer: Player? = null
    internal var activeLoop: AbLoopController? = null
    internal var activeTimer: SleepTimerController? = null
    internal var pendingTimerDeadlineMs: Long = 0L
    internal var pendingStopAfterTrack: Boolean = false
    internal var shuffleOrderSetter: ((IntArray) -> Unit)? = null
    private var videoToggle: ((Boolean) -> Unit)? = null
    private var textToggle: ((Boolean) -> Unit)? = null
    private val videoOwners = mutableSetOf<Any>()
    private val subtitleOwners = mutableSetOf<Any>()
    private var lastQueueItemIndex: Int = C.INDEX_UNSET
    private var lastQueueEntryId: Long? = null
    private var lastQueueWindowUid: Any? = null
    private var lastQueueClipStartMs: Long = 0L
    private var lastQueueClipEndMs: Long = C.TIME_END_OF_SOURCE
    private val coordinatorTimelineWindow = Timeline.Window()

    private data class TimelineObserveInput(
        val active: Boolean,
        val clipStartMs: Long,
        val cues: List<Cue>,
        val offsetMs: Long,
    )

    private fun queueEntryIdOf(item: MediaItem?): Long? {
        val extras = item?.mediaMetadata?.extras ?: return null
        return if (extras.containsKey("queueEntryId")) extras.getLong("queueEntryId") else null
    }

    private fun currentWindowUidOf(player: Player): Any? {
        val timeline = player.currentTimeline
        val index = player.currentMediaItemIndex
        if (timeline.isEmpty || index < 0 || index >= timeline.windowCount) return null
        return runCatching { timeline.getWindow(index, coordinatorTimelineWindow).uid }.getOrNull()
    }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controllerWaiters = 0
    private var uiStartedCount = initialUiStartedCount.coerceAtLeast(0)
    private var queueLoadJob: Job? = null
    internal val queueSnapshot = mutableMapOf<String, TrackEntity>()

    private val playerListener =
        object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.size() == 1 && events.contains(Player.EVENT_VOLUME_CHANGED)) return
                val queueChanged =
                    events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_PLAYLIST_METADATA_CHANGED,
                    )
                refreshFromPlayer(player, queueDirty = queueChanged)
            }

            override fun onCues(cueGroup: CueGroup) {
                embeddedSubtitle.value =
                    cueGroup.cues
                        .mapNotNull { it.text?.toString()?.trim()?.ifEmpty { null } }
                        .joinToString("\n")
            }
        }

    private var activeErrorInfo: PlaybackErrorInfo? = null

    internal fun clearActiveErrorInfo() {
        activeErrorInfo = null
    }

    internal fun setPlaybackError(info: PlaybackErrorInfo) {
        activeErrorInfo = info
        activePlayer?.let { refreshFromPlayer(it, queueDirty = false) }
    }

    internal fun clearPlaybackError() {
        if (activeErrorInfo != null) {
            activeErrorInfo = null
            activePlayer?.let { refreshFromPlayer(it, queueDirty = false) }
        }
    }

    fun isVideoOutputActive(): Boolean = videoOutputActive.value

    internal fun setSleepAutoStopped(stopped: Boolean) {
        if (sleepAutoStopped.value != stopped) sleepAutoStopped.value = stopped
    }

    fun clearSleepAutoStopped() {
        sleepAutoStopped.value = false
    }

    private var onUiInactiveCallback: (() -> Unit)? = null
    private var activeRequiresControllerBinding: Boolean = false
    private var serviceStopping: Boolean = false

    fun onUiStarted() {
        uiStartedCount++
        if (activePlayer?.playWhenReady != true) {
            activeTimer?.discardIfExpiredWhilePaused(graceMs = 0L)
        }
    }

    fun onUiStopped() {
        uiStartedCount = (uiStartedCount - 1).coerceAtLeast(0)
        if (uiStartedCount == 0) onUiInactiveCallback?.invoke()
    }

    fun hasActiveUi(): Boolean = uiStartedCount > 0

    internal fun markServiceStopping(player: Player) {
        if (activePlayer === player) serviceStopping = true
    }

    internal fun hasLiveServiceBinding(): Boolean {
        if (serviceStopping) return false
        if (activePlayer == null) return false
        if (!activeRequiresControllerBinding) return true
        val future = controllerFuture ?: return false
        if (!future.isDone) return false
        return runCatching { future.get().isConnected }.getOrDefault(false)
    }

    internal fun releaseControllerIfIdle(
        requireNoActiveUi: Boolean = false,
        ignoreLoop: Boolean = false,
    ): Boolean {
        if (controllerWaiters > 0) return false
        if (requireNoActiveUi && uiStartedCount > 0) return false
        val player = activePlayer
        if (player != null && (player.isPlaying || player.playWhenReady)) return false
        val timerActive = activeTimer?.hasActiveTimer() == true
        if (timerActive) return false
        if (!ignoreLoop && activeLoop?.active == true) return false
        val future = controllerFuture
        if (future != null) {
            controllerFuture = null
            MediaController.releaseFuture(future)
        }
        return true
    }

    internal fun attach(
        player: Player,
        loop: AbLoopController,
        timer: SleepTimerController,
        setVideoEnabled: (Boolean) -> Unit,
        setTextEnabled: (Boolean) -> Unit = {},
        setShuffleOrder: ((IntArray) -> Unit)? = null,
        onUiInactive: (() -> Unit)? = null,
        requiresControllerBinding: Boolean = false,
    ) {
        activePlayer?.removeListener(playerListener)
        activePlayer = player
        activeLoop = loop
        activeTimer = timer
        activeRequiresControllerBinding = requiresControllerBinding
        serviceStopping = false
        onUiInactiveCallback = onUiInactive
        shuffleOrderSetter =
            setShuffleOrder
                ?: { indices ->
                    (player as? ExoPlayer)?.setShuffleOrder(
                        ShuffleOrder.DefaultShuffleOrder(indices, Random.nextLong()),
                    )
                }
        videoToggle = setVideoEnabled
        textToggle = setTextEnabled
        player.addListener(playerListener)
        playerFlow.value = player
        if (!loopControls.hasPendingTimerJob()) {
            pendingTimerDeadlineMs = 0L
            pendingStopAfterTrack = false
        }
        setVideoEnabled(videoOwners.isNotEmpty() && !audioOnly.value)
        setTextEnabled(subtitleOwners.isNotEmpty())
        refreshFromPlayer(player)
    }

    internal fun detach(player: Player) {
        if (activePlayer !== player) return
        player.removeListener(playerListener)
        queueLauncher.cancelPendingOpen()
        queueLoadJob?.cancel()
        queueLoadJob = null
        onUiInactiveCallback = null
        if (controllerWaiters == 0) {
            controllerFuture?.let { MediaController.releaseFuture(it) }
            controllerFuture = null
        }
        activeRequiresControllerBinding = false
        serviceStopping = false
        activePlayer = null
        activeLoop = null
        activeTimer = null
        pendingTimerDeadlineMs = 0L
        pendingStopAfterTrack = false
        shuffleOrderSetter = null
        videoToggle = null
        textToggle = null
        playerFlow.value = null
        queueSnapshot.clear()
        activeErrorInfo = null
        val persistedAnchor =
            settings.sleepStartAnchor.value?.let {
                TimerStartAnchor(it.trackId, it.positionMs, it.workId)
            }
        state.value = PlaybackState(timerStartAnchor = persistedAnchor)
        positionMs.value = 0L
        bufferedMs.value = 0L
        queueTracks.value = emptyList()
        queueEntryKeys.value = emptyList()
        embeddedSubtitle.value = ""
        loopDraftStart.value = -1L
        lastClearedLoop.value = null
        sleepAutoStopped.value = false
        subtitles.load(null)
    }

    internal fun onControllerStateChanged() {
        activePlayer?.let { refreshFromPlayer(it, queueDirty = false) }
    }

    fun refreshPlayer() {
        activePlayer?.let { refreshFromPlayer(it) }
        subtitles.ensureLoaded()
    }

    fun currentPosition(): Long {
        val player = activePlayer ?: return positionMs.value
        val appLooper = runCatching { player.applicationLooper }.getOrNull()
        return if (appLooper == null || appLooper == android.os.Looper.myLooper()) {
            player.currentPosition.coerceAtLeast(0L)
        } else {
            positionMs.value
        }
    }

    /** Connects to PlaybackService on demand so MediaLibraryService stays started & bound. */
    internal suspend fun ensurePlayer(): Player {
        val current = activePlayer
        if (current != null && hasLiveServiceBinding()) return current
        val existing = controllerFuture
        if (existing != null && existing.isDone) {
            val connected = runCatching { existing.get().isConnected }.getOrDefault(false)
            if (!connected) {
                MediaController.releaseFuture(existing)
                controllerFuture = null
            }
        }
        val future =
            controllerFuture
                ?: MediaController.Builder(
                        context,
                        SessionToken(context, ComponentName(context, PlaybackService::class.java)),
                    )
                    .buildAsync()
                    .also { controllerFuture = it }
        suspend fun releaseIfLastWaiter() {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (
                    controllerFuture === future &&
                        controllerWaiters <= 1 &&
                        !hasLiveServiceBinding()
                ) {
                    MediaController.releaseFuture(future)
                    controllerFuture = null
                }
            }
        }
        controllerWaiters++
        try {
            if (!future.isDone) {
                val connected =
                    withTimeoutOrNull(10_000L) {
                        suspendCancellableCoroutine<Unit> { continuation ->
                            future.addListener(
                                {
                                    try {
                                        future.get()
                                        if (continuation.isActive) continuation.resume(Unit)
                                    } catch (e: Exception) {
                                        if (controllerFuture === future) {
                                            MediaController.releaseFuture(future)
                                            controllerFuture = null
                                        }
                                        if (continuation.isActive) {
                                            continuation.resumeWithException(e)
                                        }
                                    }
                                },
                                { runnable -> scope.launch { runnable.run() } },
                            )
                        }
                    }
                if (connected == null) {
                    releaseIfLastWaiter()
                    throw IllegalStateException("播放服务连接超时")
                }
            }
            val resolved =
                activePlayer
                    ?: withTimeoutOrNull(10_000L) { playerFlow.filterNotNull().first() }
                    ?: run {
                        releaseIfLastWaiter()
                        throw IllegalStateException("播放服务响应超时")
                    }
            if (runCatching { future.get().isConnected }.getOrDefault(false)) {
                serviceStopping = false
            }
            return resolved
        } catch (e: CancellationException) {
            releaseIfLastWaiter()
            throw e
        } finally {
            controllerWaiters = (controllerWaiters - 1).coerceAtLeast(0)
        }
    }

    /**
     * Ticks live playback position ONLY while collected by a visible foreground PlayerPage AND the
     * player is actively playing or buffering. Schedules wakeups at exact subtitle cue boundaries
     * (and adaptive seekbar/clock intervals when no cues are loaded) to avoid fixed 10Hz wakeups.
     */
    suspend fun observeTimeline() {
        combine(
                state.map { (it.playing || it.buffering) to it.clipStartMs }.distinctUntilChanged(),
                subtitles.cues,
                subtitles.activeSubtitleOffsetMs,
            ) { (active, clipStartMs), cues, offsetMs ->
                TimelineObserveInput(active, clipStartMs, cues, offsetMs)
            }
            .distinctUntilChanged()
            .collectLatest { (active, clipStartMs, cues, offsetMs) ->
                syncTimelineOnce()
                if (!active) return@collectLatest
                while (currentCoroutineContext().isActive) {
                    val player = activePlayer
                    val delayMs =
                        computeTimelinePollDelayMs(
                            positionMs =
                                player?.currentPosition?.coerceAtLeast(0L) ?: positionMs.value,
                            durationMs =
                                player?.duration?.takeIf { it > 0L } ?: state.value.durationMs,
                            speed = player?.playbackParameters?.speed ?: state.value.speed,
                            cues = cues,
                            subtitleOffsetMs = offsetMs,
                            clipStartMs = clipStartMs,
                        )
                    delay(delayMs)
                    syncTimelineOnce()
                }
            }
    }

    companion object {
        internal const val MIN_CUE_POLL_MS = 80L
        internal const val MAX_TIMELINE_POLL_MS = 500L
        internal const val SHORT_TRACK_MAX_POLL_MS = 250L
        private const val SHORT_TRACK_THRESHOLD_MS = 180_000L

        internal fun nextCueBoundaryMs(cues: List<Cue>, adjustedPosMs: Long): Long? {
            if (cues.isEmpty()) return null
            var lo = 0
            var hi = cues.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (cues[mid].startMs <= adjustedPosMs) lo = mid + 1 else hi = mid
            }
            var earliest = if (lo < cues.size) cues[lo].startMs else Long.MAX_VALUE
            // Check up to 4 preceding cues for active/overlapping endMs boundaries.
            var idx = lo - 1
            var checked = 0
            while (idx >= 0 && checked < 4) {
                val end = cues[idx].endMs
                if (end in (adjustedPosMs + 1L) until earliest && end < Long.MAX_VALUE) {
                    earliest = end
                }
                idx--
                checked++
            }
            return earliest.takeIf { it < Long.MAX_VALUE }
        }

        internal fun computeTimelinePollDelayMs(
            positionMs: Long,
            durationMs: Long,
            speed: Float,
            cues: List<Cue>,
            subtitleOffsetMs: Long,
            clipStartMs: Long = 0L,
        ): Long {
            val safePos = positionMs.coerceAtLeast(0L)
            val safeSpeed = speed.takeIf { it.isFinite() && it > 0.05f } ?: 1f
            val mediaToNextSec = 1_000L - (safePos % 1_000L)
            val realToNextSec = (mediaToNextSec / safeSpeed).toLong().coerceAtLeast(1L)
            if (cues.isNotEmpty()) {
                val absolutePos = safePos + clipStartMs.coerceAtLeast(0L)
                val adjustedPos = absolutePos - subtitleOffsetMs
                val nextBoundary = nextCueBoundaryMs(cues, adjustedPos)
                val realToNextCue =
                    if (nextBoundary != null) {
                        ((nextBoundary - adjustedPos).coerceAtLeast(1L) / safeSpeed)
                            .toLong()
                            .coerceAtLeast(1L)
                    } else {
                        MAX_TIMELINE_POLL_MS
                    }
                return minOf(realToNextCue, realToNextSec, MAX_TIMELINE_POLL_MS)
                    .coerceIn(MIN_CUE_POLL_MS, MAX_TIMELINE_POLL_MS)
            }
            return if (durationMs in 1L..SHORT_TRACK_THRESHOLD_MS) {
                minOf(realToNextSec, SHORT_TRACK_MAX_POLL_MS)
                    .coerceIn(100L, SHORT_TRACK_MAX_POLL_MS)
            } else {
                minOf(realToNextSec, MAX_TIMELINE_POLL_MS).coerceIn(180L, MAX_TIMELINE_POLL_MS)
            }
        }
    }

    private fun syncTimelineOnce() {
        val player = activePlayer ?: return
        val pos = player.currentPosition.coerceAtLeast(0L)
        if (positionMs.value != pos) positionMs.value = pos
        val buf = player.bufferedPosition.coerceAtLeast(0L)
        if (bufferedMs.value != buf) bufferedMs.value = buf
    }

    internal fun indexOfTrack(player: Player, trackId: String): Int? =
        (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == trackId }

    private fun resumeReadyPlayer(player: Player) {
        activeErrorInfo = null
        if (player.playbackState == Player.STATE_ENDED) {
            val loop = activeLoop
            if (loop != null && loop.active && loop.startMs >= 0L) {
                player.seekTo(loop.startMs)
            } else {
                player.seekTo(firstQueueWindowIndex(player), 0)
            }
        }
        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
        player.play()
    }

    fun playWork(
        detail: WorkDetails,
        trackId: String? = null,
        shuffle: Boolean = false,
        restart: Boolean = false,
        startPosition: Long? = null,
    ) = queueLauncher.playWork(detail, trackId, shuffle, restart, startPosition)

    fun playBookmark(detail: WorkDetails, bookmark: BookmarkEntity, repeat: Boolean = false) =
        queueLauncher.playBookmark(detail, bookmark, repeat)

    fun playPlaylist(
        playlistId: String,
        startItemId: String? = null,
        shuffle: Boolean = false,
    ) = queueLauncher.playPlaylist(playlistId, startItemId, shuffle)

    fun appendToQueue(work: WorkEntity, tracks: List<TrackEntity>, playNext: Boolean = false) =
        queueLauncher.appendToQueue(work, tracks, playNext)

    fun playExternalUri(uri: Uri, mimeType: String? = null) =
        queueLauncher.playExternalUri(uri, mimeType)

    fun detachTracks(ids: Set<String>) = queueLauncher.detachTracks(ids)

    fun mediaMetadata(
        track: TrackEntity,
        work: WorkEntity,
        hide: Boolean,
        artworkBytes: ByteArray? = if (hide) null else images.thumbnailBytes(work.coverId),
    ): MediaMetadata = queueLauncher.mediaMetadata(track, work, hide, artworkBytes)

    suspend fun mediaItem(track: TrackEntity, work: WorkEntity): MediaItem =
        queueLauncher.mediaItem(track, work)

    suspend fun mediaItems(tracks: List<TrackEntity>, work: WorkEntity): List<MediaItem> =
        queueLauncher.mediaItems(tracks, work)

    suspend fun mediaItemsForEntries(
        entries: List<Pair<TrackEntity, WorkEntity>>,
    ): List<MediaItem> = queueLauncher.mediaItemsForEntries(entries)

    fun togglePlay() {
        if (queueLauncher.isOpening()) {
            val next = queueLauncher.togglePendingPlay()
            state.update { it.copy(playWhenReady = next) }
            return
        }
        val player = activePlayer
        if (player != null && player.playWhenReady) {
            player.pause()
            return
        }
        if (guardSpeakerPlayback { togglePlay() }) return
        if (player == null || player.mediaItemCount == 0) {
            queueLauncher.launchLatestResume()
            return
        }
        resumeReadyPlayer(player)
    }

    fun togglePlayFromSystem(): Job? {
        val player = activePlayer
        if (player != null && player.playWhenReady) {
            player.pause()
            return null
        }
        return scope.launch {
            if (isBlockedBySpeakerGuardSuspended()) {
                messages.tryEmit("已开启外放前确认，请连接耳机或打开应用确认")
                return@launch
            }
            val current = activePlayer
            if (current != null && current.playWhenReady) {
                current.pause()
                return@launch
            }
            if (current == null || current.mediaItemCount == 0) {
                withContext(ioDispatcher) { library.latestDetails() }
                    ?.let { queueLauncher.playWorkJob(it, bypassSpeakerGuard = true)?.join() }
                return@launch
            }
            resumeReadyPlayer(current)
        }
    }

    fun seek(position: Long) {
        val player = activePlayer ?: return
        val duration = player.duration.takeIf { it > 0 }
        val clamped =
            if (duration != null) position.coerceIn(0L, duration) else position.coerceAtLeast(0L)
        positionMs.value = clamped
        player.seekTo(clamped)
    }

    fun seekAndPlay(position: Long) {
        val player = activePlayer ?: return
        if (!player.playWhenReady && guardSpeakerPlayback { seekAndPlay(position) }) return
        activeErrorInfo = null
        seek(position)
        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
        player.play()
    }

    fun skip(deltaMs: Long) {
        val player = activePlayer ?: return
        seek(player.currentPosition + deltaMs)
    }

    fun next() {
        activePlayer?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() }
    }

    fun previous() {
        activePlayer?.let {
            if (it.currentPosition > 3000L || !it.hasPreviousMediaItem()) it.seekTo(0L)
            else it.seekToPreviousMediaItem()
        }
    }

    fun selectQueuedTrack(trackId: String) {
        val player = activePlayer ?: return
        val index = indexOfTrack(player, trackId) ?: return
        if (!player.playWhenReady && guardSpeakerPlayback { selectQueuedTrack(trackId) }) return
        player.seekTo(index, 0L)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    fun selectQueuedItemAt(displayIndex: Int) {
        val player = activePlayer ?: return
        val playerIndex = orderedQueueIndices(player).getOrNull(displayIndex) ?: return
        if (!player.playWhenReady && guardSpeakerPlayback { selectQueuedItemAt(displayIndex) }) {
            return
        }
        player.seekTo(playerIndex, 0L)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    fun retryPlayback() {
        val player = activePlayer ?: return
        if (player.mediaItemCount == 0) return
        if (guardSpeakerPlayback { retryPlayback() }) return
        activeErrorInfo = null
        player.prepare()
        player.play()
        refreshFromPlayer(player, queueDirty = false)
    }

    fun toggleShuffle() {
        val player = activePlayer ?: return
        val next = !player.shuffleModeEnabled
        if (next && player.mediaItemCount <= 1) return
        if (next) {
            val currentIdx = player.currentMediaItemIndex.coerceIn(0, player.mediaItemCount - 1)
            val rest = (0 until player.mediaItemCount).filter { it != currentIdx }.shuffled()
            val indices = (listOf(currentIdx) + rest).toIntArray()
            shuffleOrderSetter?.invoke(indices)
        }
        player.shuffleModeEnabled = next
        refreshFromPlayer(player, queueDirty = true)
    }

    fun moveQueuedTrack(trackId: String, delta: Int) {
        val player = activePlayer ?: return
        if (player.shuffleModeEnabled || player.mediaItemCount <= 1) return
        val fromIndex = indexOfTrack(player, trackId) ?: return
        moveQueuedItemAt(fromIndex, delta)
    }

    fun moveQueuedItemAt(fromIndex: Int, delta: Int) {
        val player = activePlayer ?: return
        if (player.shuffleModeEnabled || player.mediaItemCount <= 1) return
        if (fromIndex !in 0 until player.mediaItemCount) return
        val toIndex = (fromIndex + delta).coerceIn(0, player.mediaItemCount - 1)
        if (fromIndex == toIndex) return
        player.moveMediaItem(fromIndex, toIndex)
        refreshFromPlayer(player, queueDirty = true)
    }

    fun removeQueuedTrack(trackId: String) {
        val player = activePlayer ?: return
        if (player.mediaItemCount <= 1) return
        val idx = indexOfTrack(player, trackId) ?: return
        removeMediaItemAtPlayerIndex(player, idx)
    }

    fun removeQueuedItemAt(displayIndex: Int) {
        val player = activePlayer ?: return
        if (player.mediaItemCount <= 1) return
        val playerIdx = orderedQueueIndices(player).getOrNull(displayIndex) ?: return
        removeMediaItemAtPlayerIndex(player, playerIdx)
    }

    private fun removeMediaItemAtPlayerIndex(player: Player, playerIdx: Int) {
        if (playerIdx !in 0 until player.mediaItemCount || player.mediaItemCount <= 1) return
        val removedId = player.getMediaItemAt(playerIdx).mediaId
        player.removeMediaItem(playerIdx)
        val stillPresent =
            (0 until player.mediaItemCount).any { player.getMediaItemAt(it).mediaId == removedId }
        if (!stillPresent) queueSnapshot.remove(removedId)
        refreshFromPlayer(player, queueDirty = true)
    }

    fun setTemporarySpeed(speed: Float) {
        activePlayer?.setPlaybackSpeed(speed.coerceIn(0.5f, 3.0f))
    }

    fun restoreConfiguredSpeed() {
        activePlayer?.setPlaybackSpeed(settings.settings.value.playbackSpeed.coerceIn(0.5f, 2.0f))
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        val player = activePlayer
        if (player != null) {
            player.setPlaybackSpeed(clamped)
        } else {
            state.update { it.copy(speed = clamped) }
        }
        scope.launch { settings.update { it.copy(playbackSpeed = clamped) } }
    }

    fun cycleRepeatMode() {
        val player = activePlayer ?: return
        player.repeatMode =
            when (player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
    }

    fun startSleepTimerFromSystem(minutes: Int): Job =
        loopControls.startSleepTimerFromSystem(minutes)

    fun quickBookmarkCurrent() = loopControls.quickBookmarkCurrent()

    fun jumpToTimerStartAnchor() = loopControls.jumpToTimerStartAnchor()

    fun setTimer(minutes: Int) = loopControls.setTimer(minutes)

    fun extendTimer(deltaMinutes: Int) {
        loopControls.extendTimer(deltaMinutes)
    }

    fun extendTimerFromSystem(deltaMinutes: Int): Job = loopControls.extendTimer(deltaMinutes)

    fun setStopAfterTrack(enabled: Boolean) = loopControls.setStopAfterTrack(enabled)

    fun setLoop(start: Long, end: Long) = loopControls.setLoop(start, end)

    fun setLoopDraftStart(positionMs: Long) = loopControls.setLoopDraftStart(positionMs)

    fun adjustLoop(deltaStartMs: Long = 0L, deltaEndMs: Long = 0L, preview: Boolean = false) =
        loopControls.adjustLoop(deltaStartMs, deltaEndMs, preview)

    fun restoreLastClearedLoop() = loopControls.restoreLastClearedLoop()

    fun dismissClearedLoop() = loopControls.dismissClearedLoop()

    fun markLoopStart() = loopControls.markLoopStart()

    fun markLoopEnd(): Boolean = loopControls.markLoopEnd()

    fun clearLoop() = loopControls.clearLoop()

    fun videoVisibility(owner: Any, visible: Boolean) {
        if (visible) videoOwners += owner else videoOwners -= owner
        val active = videoOwners.isNotEmpty() && !audioOnly.value
        videoOutputActive.value = active
        videoToggle?.invoke(active)
    }

    fun subtitleVisibility(owner: Any, visible: Boolean) {
        if (visible) subtitleOwners += owner else subtitleOwners -= owner
        textToggle?.invoke(subtitleOwners.isNotEmpty())
        if (visible) subtitles.ensureLoaded()
    }

    fun setAudioOnly(enabled: Boolean) {
        audioOnly.value = enabled
        val active = videoOwners.isNotEmpty() && !enabled
        videoOutputActive.value = active
        videoToggle?.invoke(active)
    }

    internal fun reportError(message: String) {
        error.value = message
    }

    internal fun syncPlayWhenReadyFromPlayer() {
        val actual = activePlayer?.playWhenReady == true
        if (state.value.playWhenReady != actual) {
            state.update { it.copy(playWhenReady = actual) }
        }
    }

    internal fun refreshFromPlayer(player: Player, queueDirty: Boolean = true) {
        val item = player.currentMediaItem
        val trackId = item?.mediaId
        val previousTrackId = state.value.trackId
        val currentIndex = player.currentMediaItemIndex
        val currentEntryId = queueEntryIdOf(item)
        val currentWindowUid = currentWindowUidOf(player)
        val currentClipStartMs =
            item?.clippingConfiguration?.startPositionMs?.coerceAtLeast(0L) ?: 0L
        val currentClipEndMs = item?.clippingConfiguration?.endPositionMs ?: C.TIME_END_OF_SOURCE
        val itemChanged =
            trackId != previousTrackId ||
                currentEntryId != lastQueueEntryId ||
                currentWindowUid != lastQueueWindowUid ||
                currentClipStartMs != lastQueueClipStartMs ||
                currentClipEndMs != lastQueueClipEndMs ||
                (currentEntryId == null &&
                    currentWindowUid == null &&
                    currentIndex != lastQueueItemIndex)
        if (itemChanged) {
            embeddedSubtitle.value = ""
            loopDraftStart.value = -1L
        }
        lastQueueItemIndex = currentIndex
        lastQueueEntryId = currentEntryId
        lastQueueWindowUid = currentWindowUid
        lastQueueClipStartMs = currentClipStartMs
        lastQueueClipEndMs = currentClipEndMs
        if (trackId != previousTrackId) {
            subtitles.load(trackId)
        }
        val orderedIndices = orderedQueueIndices(player)
        val queueIds =
            if (queueDirty || state.value.queueIds.size != orderedIndices.size) {
                orderedIndices.map { player.getMediaItemAt(it).mediaId }
            } else {
                state.value.queueIds
            }
        val activeQueueIndex = orderedIndices.indexOf(player.currentMediaItemIndex)
        if (trackId != previousTrackId && trackId != null) {
            val nextTrackId =
                if (activeQueueIndex >= 0) queueIds.getOrNull(activeQueueIndex + 1) else null
            subtitles.prefetch(nextTrackId)
        }
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        if (positionMs.value != pos) positionMs.value = pos
        val buf = player.bufferedPosition.coerceAtLeast(0L)
        if (bufferedMs.value != buf) bufferedMs.value = buf

        val currentTracks = player.currentTracks
        val hasVideo =
            currentTracks.groups.any { group ->
                group.type == C.TRACK_TYPE_VIDEO && group.isSupported
            }
        val hasEmbeddedTextTrack =
            currentTracks.groups.any { group ->
                group.type == C.TRACK_TYPE_TEXT && group.isSupported
            }
        val tracksKnown =
            !currentTracks.isEmpty ||
                player.playbackState == Player.STATE_READY ||
                player.playbackState == Player.STATE_ENDED
        val videoSize = player.videoSize
        val aspectRatio =
            if (videoSize.width > 0 && videoSize.height > 0) {
                (videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height).coerceIn(
                    0.35f,
                    3f,
                )
            } else if (trackId == previousTrackId) {
                state.value.videoAspectRatio
            } else {
                16f / 9f
            }

        val errorInfo = if (player.playerError != null) activeErrorInfo else null
        val timer = activeTimer
        val keepPendingTimer = timer == null || loopControls.hasPendingTimerJob()
        val resolvedTimerEnd =
            if (keepPendingTimer) timer?.deadlineMs?.takeIf { it > 0L } ?: pendingTimerDeadlineMs
            else timer.deadlineMs
        val resolvedStopAfterTrack =
            if (keepPendingTimer) timer?.stopAfterTrack == true || pendingStopAfterTrack
            else timer.stopAfterTrack
        val nextState =
            PlaybackState(
                trackId = trackId,
                playing = player.isPlaying,
                positionMs = pos,
                durationMs = duration,
                buffering = player.playbackState == Player.STATE_BUFFERING,
                timerEnd = resolvedTimerEnd,
                timerStopAfterTrack = resolvedStopAfterTrack,
                timerStartAnchor =
                    activeTimer?.lastStartAnchor
                        ?: settings.sleepStartAnchor.value?.let {
                            TimerStartAnchor(it.trackId, it.positionMs, it.workId)
                        },
                loopStart = activeLoop?.startMs ?: -1L,
                loopEnd = activeLoop?.endMs ?: -1L,
                playWhenReady = player.playWhenReady,
                hasPrevious = player.hasPreviousMediaItem(),
                hasNext = player.hasNextMediaItem(),
                ended = player.playbackState == Player.STATE_ENDED,
                failed = player.playerError != null,
                errorInfo = errorInfo,
                queueIds = queueIds,
                activeQueueIndex = activeQueueIndex,
                clipStartMs = item?.clippingConfiguration?.startPositionMs?.coerceAtLeast(0L) ?: 0L,
                hasVideo = hasVideo,
                hasEmbeddedTextTrack = hasEmbeddedTextTrack,
                videoAspectRatio = aspectRatio,
                tracksKnown = tracksKnown,
                speed = player.playbackParameters.speed,
                repeatMode = player.repeatMode,
                shuffleEnabled = player.shuffleModeEnabled,
            )
        lastClearedLoop.value = activeLoop?.lastClearedBySeek
        if (state.value.copy(positionMs = pos) != nextState) state.value = nextState
        if (queueDirty || queueTracks.value.size != queueIds.size) {
            reconcileQueueTracks(player, orderedIndices, queueIds)
        }
    }

    private fun computeQueueEntryKeys(player: Player, orderedIndices: List<Int>): List<String> {
        val seen = HashMap<String, Int>(orderedIndices.size)
        return orderedIndices.map { index ->
            val item = player.getMediaItemAt(index)
            val extras = item.mediaMetadata.extras
            val baseKey =
                if (extras != null && extras.containsKey("queueEntryId")) {
                    "qe:${extras.getLong("queueEntryId")}"
                } else {
                    "mi:${item.mediaId}"
                }
            val count = seen.getOrDefault(baseKey, 0)
            seen[baseKey] = count + 1
            if (count == 0) baseKey else "$baseKey#$count"
        }
    }

    private fun reconcileQueueTracks(
        player: Player,
        orderedIndices: List<Int>,
        queueIds: List<String>,
    ) {
        queueLoadJob?.cancel()
        queueLoadJob = null
        if (queueIds.isEmpty()) {
            queueTracks.value = emptyList()
            queueEntryKeys.value = emptyList()
            return
        }
        val keys = computeQueueEntryKeys(player, orderedIndices)
        if (queueEntryKeys.value != keys) queueEntryKeys.value = keys
        val missing = queueIds.filter { it !in queueSnapshot }
        if (missing.isEmpty()) {
            val resolved = queueIds.mapNotNull { queueSnapshot[it] }
            if (queueTracks.value != resolved) queueTracks.value = resolved
            return
        }
        val fallbacks = orderedIndices.mapIndexed { position, index ->
            val item = player.getMediaItemAt(index)
            val displayTitle =
                item.mediaMetadata.extras?.getString("externalTitle")?.takeIf {
                    it.isNotBlank()
                } ?: item.mediaMetadata.title?.toString().orEmpty()
            queueSnapshot[item.mediaId]
                ?: TrackEntity(
                    id = item.mediaId,
                    workId = item.mediaMetadata.extras?.getString("workId").orEmpty(),
                    title = displayTitle,
                    fileName = displayTitle,
                    relativePath = "",
                    order = position + 1,
                )
        }
        val fallbacksById = fallbacks.associateBy { it.id }
        queueTracks.value = fallbacks
        var launchedJob: Job? = null
        launchedJob = scope.launch {
            val loaded =
                withContext(ioDispatcher) {
                    chunkedQuery(missing) { library.dao.tracksByIds(it) }
                }
            if (queueLoadJob !== launchedJob) return@launch
            val currentPlayer = activePlayer ?: return@launch
            val currentOrdered = orderedQueueIndices(currentPlayer)
            val currentIds = currentOrdered.map { currentPlayer.getMediaItemAt(it).mediaId }
            val currentIdSet = currentIds.toHashSet()
            loaded.forEach { if (it.id in currentIdSet) queueSnapshot[it.id] = it }
            val nextKeys = computeQueueEntryKeys(currentPlayer, currentOrdered)
            if (queueEntryKeys.value != nextKeys) queueEntryKeys.value = nextKeys
            queueTracks.value = currentIds.mapIndexed { idx, id ->
                queueSnapshot[id]
                    ?: fallbacksById[id]
                    ?: TrackEntity(
                        id = id,
                        workId = "",
                        title = "",
                        fileName = "",
                        relativePath = "",
                        order = idx + 1,
                    )
            }
        }
        queueLoadJob = launchedJob
    }

    internal fun orderedQueueIndices(player: Player): List<Int> {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return (0 until player.mediaItemCount).toList()
        val shuffle = player.shuffleModeEnabled
        return buildList(timeline.windowCount) {
            var index = timeline.getFirstWindowIndex(shuffle)
            while (index != C.INDEX_UNSET && size < timeline.windowCount) {
                add(index)
                index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, shuffle)
            }
        }
    }
}
