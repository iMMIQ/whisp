// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import app.whisp.AppGraph
import app.whisp.MainActivity
import app.whisp.data.PlaybackQueue
import app.whisp.data.TrackSections
import app.whisp.data.chunkedQuery
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** MediaLibrarySession construction, SystemUI media buttons, and hide-artwork metadata refresh. */
@androidx.annotation.OptIn(UnstableApi::class, ExperimentalApi::class)
internal fun buildMediaButtonPreferences(skipMs: Long): List<CommandButton> {
    val skipSec = (skipMs / 1000L).toInt()
    val backIcon =
        when (skipSec) {
            5 -> CommandButton.ICON_SKIP_BACK_5
            15 -> CommandButton.ICON_SKIP_BACK_15
            30 -> CommandButton.ICON_SKIP_BACK_30
            else -> CommandButton.ICON_SKIP_BACK_10
        }
    val forwardIcon =
        when (skipSec) {
            5 -> CommandButton.ICON_SKIP_FORWARD_5
            15 -> CommandButton.ICON_SKIP_FORWARD_15
            30 -> CommandButton.ICON_SKIP_FORWARD_30
            else -> CommandButton.ICON_SKIP_FORWARD_10
        }
    return listOf(
        CommandButton.Builder(backIcon)
            .setDisplayName("后退${skipSec}秒")
            .setPlayerCommand(Player.COMMAND_SEEK_BACK)
            .build(),
        CommandButton.Builder(forwardIcon)
            .setDisplayName("前进${skipSec}秒")
            .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
            .build(),
        CommandButton.Builder(CommandButton.ICON_BOOKMARK_UNFILLED)
            .setDisplayName("保存片段")
            .setSessionCommand(SessionCommand(PlaybackService.QUICK_BOOKMARK, Bundle.EMPTY))
            .build(),
        CommandButton.Builder(CommandButton.ICON_PLUS)
            .setDisplayName("定时+15分")
            .setSessionCommand(SessionCommand(PlaybackService.EXTEND_TIMER, Bundle.EMPTY))
            .build(),
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
internal data class PlaybackMediaSessionHandle(
    val session: MediaLibrarySession,
    val invalidateState: () -> Unit,
)

@androidx.annotation.OptIn(UnstableApi::class, ExperimentalApi::class)
internal fun PlaybackService.buildPlaybackMediaSession(
    graph: AppGraph,
    player: ExoPlayer,
    loop: AbLoopController,
    timer: SleepTimerController,
    scope: CoroutineScope,
    currentSkipMs: () -> Long,
): PlaybackMediaSessionHandle {
    val sessionPlayer =
        object : ForwardingSimpleBasePlayer(player) {
            fun notifyStateInvalidated() {
                invalidateState()
            }

            override fun getState(): State {
                val skip = currentSkipMs()
                val base = super.getState()
                val builder =
                    base.buildUpon().setSeekBackIncrementMs(skip).setSeekForwardIncrementMs(skip)
                if (graph.settings.settings.value.isPrivateExternalMetadata) {
                    val privateMeta = privateSessionMetadata()
                    val sanitizedTimeline =
                        if (base.timeline.isEmpty) base.timeline
                        else PrivateSessionTimeline(base.timeline)
                    builder
                        .setPlaylist(sanitizedTimeline, base.currentTracks, privateMeta)
                        .setPlaylistMetadata(privateMeta)
                        .setTimedMetadata(Metadata(C.TIME_UNSET))
                }
                return builder.build()
            }

            private var pendingPlayJob: Job? = null
            private var pendingPlayFuture: SettableFuture<Void>? = null

            private fun cancelPendingPlay() {
                pendingPlayJob?.cancel()
                pendingPlayJob = null
                pendingPlayFuture?.let { pending ->
                    if (!pending.isDone) pending.set(null)
                }
                pendingPlayFuture = null
            }

            override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
                cancelPendingPlay()
                if (playWhenReady) {
                    val future = SettableFuture.create<Void>()
                    pendingPlayFuture = future
                    val job =
                        scope.launch(Dispatchers.Main.immediate) {
                            try {
                                if (graph.playback.isBlockedBySpeakerGuardSuspended()) {
                                    graph.messages.tryEmit(
                                        "已开启外放前确认，请连接耳机或打开应用确认",
                                    )
                                    future.set(null)
                                    return@launch
                                }
                                if (player.playbackState == Player.STATE_ENDED) {
                                    if (loop.active && loop.startMs >= 0L) {
                                        player.seekTo(loop.startMs)
                                    } else {
                                        player.seekTo(firstQueueWindowIndex(player), 0)
                                    }
                                }
                                if (
                                    player.playbackState == Player.STATE_IDLE &&
                                        player.mediaItemCount > 0
                                ) {
                                    player.prepare()
                                }
                                player.playWhenReady = true
                                future.set(null)
                            } catch (e: CancellationException) {
                                if (!future.isDone) future.cancel(false)
                            } catch (e: Throwable) {
                                future.setException(e)
                            } finally {
                                if (pendingPlayFuture === future) {
                                    pendingPlayFuture = null
                                    pendingPlayJob = null
                                }
                            }
                        }
                    pendingPlayJob = job
                    future.addListener({ if (future.isCancelled) job.cancel() }, Runnable::run)
                    return future
                }
                return super.handleSetPlayWhenReady(false)
            }

            override fun handleSeek(
                mediaItemIndex: Int,
                positionMs: Long,
                seekCommand: Int,
            ): ListenableFuture<*> {
                val skip = currentSkipMs()
                if (seekCommand == Player.COMMAND_SEEK_BACK) {
                    val target = (player.currentPosition - skip).coerceAtLeast(0L)
                    return super.handleSeek(
                        player.currentMediaItemIndex,
                        target,
                        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    )
                }
                if (seekCommand == Player.COMMAND_SEEK_FORWARD) {
                    val dur = player.duration.takeIf { it > 0L }
                    val raw = player.currentPosition + skip
                    val target = if (dur != null) raw.coerceAtMost(dur) else raw
                    return super.handleSeek(
                        player.currentMediaItemIndex,
                        target,
                        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    )
                }
                if (
                    player.playbackState == Player.STATE_ENDED &&
                        seekCommand == Player.COMMAND_SEEK_TO_DEFAULT_POSITION
                ) {
                    if (loop.active && loop.startMs >= 0L) {
                        return super.handleSeek(
                            player.currentMediaItemIndex,
                            loop.startMs,
                            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                        )
                    }
                    return super.handleSeek(
                        firstQueueWindowIndex(player),
                        0,
                        Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                    )
                }
                return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
            }
        }
    val catalog = ResumeCatalog(graph.library, graph.settings, graph.playback)
    return MediaLibrarySession.Builder(
            this,
            sessionPlayer,
            object : MediaLibrarySession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                ): MediaSession.ConnectionResult {
                    val isSelf =
                        controller.uid == android.os.Process.myUid() &&
                            controller.packageName == packageName
                    if (!controller.isTrusted && !isSelf)
                        return MediaSession.ConnectionResult.reject()
                    val commands =
                        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                            .buildUpon()
                            .add(SessionCommand(PlaybackService.TIMER, Bundle.EMPTY))
                            .add(SessionCommand(PlaybackService.LOOP, Bundle.EMPTY))
                            .add(SessionCommand(PlaybackService.QUICK_BOOKMARK, Bundle.EMPTY))
                            .add(SessionCommand(PlaybackService.EXTEND_TIMER, Bundle.EMPTY))
                            .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                        .setAvailableSessionCommands(commands)
                        .build()
                }

                override fun onGetLibraryRoot(
                    session: MediaLibrarySession,
                    browser: MediaSession.ControllerInfo,
                    params: LibraryParams?,
                ): ListenableFuture<LibraryResult<MediaItem>> =
                    Futures.immediateFuture(
                        LibraryResult.ofItem(
                            ResumeCatalog.folderItem(
                                if (params?.isRecent == true) PlaybackService.RECENT_ROOT
                                else ResumeCatalog.ROOT,
                                "Whisp",
                            ),
                            params,
                        ),
                    )

                override fun onGetChildren(
                    session: MediaLibrarySession,
                    browser: MediaSession.ControllerInfo,
                    parentId: String,
                    page: Int,
                    pageSize: Int,
                    params: LibraryParams?,
                ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                    if (parentId !in ResumeCatalog.VALID_PARENTS || page < 0 || pageSize < 1) {
                        return Futures.immediateFuture(
                            LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
                        )
                    }
                    return scope.ioResult {
                        val allItems = catalog.childrenFor(parentId)
                        val fromIndex = page.toLong() * pageSize.toLong()
                        val items =
                            if (fromIndex >= allItems.size) {
                                emptyList()
                            } else {
                                val start = fromIndex.toInt()
                                val end =
                                    minOf(allItems.size.toLong(), fromIndex + pageSize.toLong())
                                        .toInt()
                                allItems.subList(start, end)
                            }
                        LibraryResult.ofItemList(items, params)
                    }
                }

                override fun onGetItem(
                    session: MediaLibrarySession,
                    browser: MediaSession.ControllerInfo,
                    mediaId: String,
                ): ListenableFuture<LibraryResult<MediaItem>> = scope.ioResult {
                    val item = catalog.itemFor(mediaId)
                    if (item == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                    else LibraryResult.ofItem(item, null)
                }

                override fun onSetMediaItems(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                    startIndex: Int,
                    startPositionMs: Long,
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.ioResult {
                    // When an external browser (Android Auto / SystemUI) picks a single work item,
                    // expand it into the full available queue at its saved resume position.
                    if (mediaItems.size == 1 && startPositionMs == C.TIME_UNSET) {
                        val pickedTrack = graph.library.dao.track(mediaItems[0].mediaId)
                        val detail = pickedTrack?.let { graph.library.dao.details(it.workId) }
                        if (pickedTrack != null && detail != null) {
                            val edition = graph.settings.settingsUpdates.first().editionPreference
                            graph.library.flushPlaybackProgress()
                            val saved = graph.library.progress(detail.work.id)
                            val raw =
                                TrackSections.queue(
                                    detail.tracks,
                                    saved?.trackId ?: pickedTrack.id,
                                    edition,
                                )
                            val ordered = graph.library.availableTracks(detail.work, raw)
                            if (ordered.isNotEmpty()) {
                                val resume = PlaybackQueue.resume(ordered, saved)
                                val resolved = graph.playback.mediaItems(ordered, detail.work)
                                return@ioResult MediaSession.MediaItemsWithStartPosition(
                                    resolved,
                                    resume.index,
                                    resume.positionMs,
                                )
                            }
                        }
                    }
                    val resolved = resolveMediaItems(graph, mediaItems)
                    val safeIndex =
                        if (startIndex in resolved.indices) startIndex
                        else if (resolved.isNotEmpty()) 0 else C.INDEX_UNSET
                    MediaSession.MediaItemsWithStartPosition(resolved, safeIndex, startPositionMs)
                }

                override fun onAddMediaItems(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: List<MediaItem>,
                ): ListenableFuture<List<MediaItem>> = scope.ioResult {
                    resolveMediaItems(graph, mediaItems)
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle,
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        PlaybackService.TIMER -> timer.setMinutes(args.getInt("minutes", 0))
                        PlaybackService.LOOP ->
                            loop.set(args.getLong("start", -1), args.getLong("end", -1))
                        PlaybackService.QUICK_BOOKMARK -> graph.playback.quickBookmarkCurrent()
                        PlaybackService.EXTEND_TIMER -> {
                            val mins = args.getInt("minutes", 15).coerceIn(1, 60)
                            timer.extendMinutes(mins)
                            graph.messages.tryEmit("已延长定时 $mins 分钟")
                        }
                        else ->
                            return Futures.immediateFuture(
                                SessionResult(SessionError.ERROR_NOT_SUPPORTED),
                            )
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                override fun onPlaybackResumption(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    isForPlayback: Boolean,
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.ioResult {
                    if (isForPlayback && graph.playback.isBlockedBySpeakerGuardSuspended()) {
                        graph.messages.tryEmit("已开启外放前确认，请连接耳机或打开应用确认")
                        error("已开启外放前确认")
                    }
                    val snapshot = catalog.snapshot() ?: error("暂无播放记录")
                    if (isForPlayback) {
                        val items = graph.playback.mediaItems(snapshot.tracks, snapshot.work)
                        MediaSession.MediaItemsWithStartPosition(
                            items,
                            snapshot.position.index,
                            snapshot.position.positionMs,
                        )
                    } else {
                        MediaSession.MediaItemsWithStartPosition(
                            listOf(catalog.recentItem(snapshot)),
                            0,
                            snapshot.position.positionMs,
                        )
                    }
                }
            },
        )
        .setSessionActivity(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java)
                    .setAction(MainActivity.OPEN_PLAYER)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()
        .let { built -> PlaybackMediaSessionHandle(built, sessionPlayer::notifyStateInvalidated) }
}

@androidx.annotation.OptIn(UnstableApi::class)
private suspend fun resolveMediaItems(
    graph: AppGraph,
    mediaItems: List<MediaItem>,
): List<MediaItem> {
    if (mediaItems.isEmpty()) return emptyList()
    val ids = mediaItems.map { it.mediaId }.distinct()
    val tracksById = chunkedQuery(ids) { graph.library.dao.tracksByIds(it) }.associateBy { it.id }
    val worksById =
        chunkedQuery(tracksById.values.map { it.workId }.distinct()) {
                graph.library.dao.worksByIds(it)
            }
            .associateBy { it.id }
    val entries = mediaItems.mapNotNull { item ->
        val track = tracksById[item.mediaId] ?: return@mapNotNull null
        val work = worksById[track.workId] ?: return@mapNotNull null
        track to work
    }
    if (entries.isEmpty()) error("音轨不可用")
    return graph.playback.mediaItemsForEntries(entries)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun refreshSessionArtworkVisibility(
    graph: AppGraph,
    player: ExoPlayer,
    session: MediaLibrarySession?,
    hide: Boolean,
) {
    val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
    if (items.isNotEmpty()) {
        val metadataByTrack =
            withContext(Dispatchers.IO) {
                val tracks =
                    chunkedQuery(items.map { it.mediaId }.distinct()) {
                        graph.library.dao.tracksByIds(it)
                    }
                val works =
                    chunkedQuery(tracks.map { it.workId }.distinct()) {
                            graph.library.dao.worksByIds(it)
                        }
                        .associateBy { it.id }
                val artworkByCover =
                    if (hide) emptyMap()
                    else
                        works.values
                            .mapNotNull { it.coverId }
                            .distinct()
                            .mapNotNull { id -> graph.images.thumbnailBytes(id)?.let { id to it } }
                            .toMap()
                tracks
                    .mapNotNull { track ->
                        works[track.workId]?.let { work ->
                            track.id to
                                graph.playback.mediaMetadata(
                                    track,
                                    work,
                                    hide,
                                    work.coverId?.let(artworkByCover::get),
                                )
                        }
                    }
                    .toMap()
            }
        fun resolveUpdatedMetadata(current: MediaItem): MediaMetadata? {
            val currentExtras = current.mediaMetadata.extras
            val queueEntryId =
                if (currentExtras != null && currentExtras.containsKey("queueEntryId")) {
                    currentExtras.getLong("queueEntryId")
                } else null
            metadataByTrack[current.mediaId]?.let { base ->
                if (queueEntryId == null) return base
                val mergedExtras =
                    Bundle().apply {
                        base.extras?.let(::putAll)
                        putLong("queueEntryId", queueEntryId)
                    }
                return base.buildUpon().setExtras(mergedExtras).build()
            }
            if (!current.mediaId.startsWith("external|")) return null
            val originalTitle =
                currentExtras?.getString("externalTitle")?.takeIf(String::isNotBlank)
                    ?: current.localConfiguration?.uri?.lastPathSegment
                    ?: "外部媒体"
            val extras =
                Bundle().apply {
                    putString("externalTitle", originalTitle)
                    if (queueEntryId != null) putLong("queueEntryId", queueEntryId)
                }
            return MediaMetadata.Builder()
                .setTitle(if (hide) "正在收听" else originalTitle)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setExtras(extras)
                .build()
        }
        if (
            player.mediaItemCount == items.size &&
                items.indices.all { player.getMediaItemAt(it).mediaId == items[it].mediaId }
        ) {
            val updated = items.mapIndexed { index, _ ->
                val current = player.getMediaItemAt(index)
                val metadata = resolveUpdatedMetadata(current)
                if (metadata != null) current.buildUpon().setMediaMetadata(metadata).build()
                else current
            }
            player.replaceMediaItems(0, items.size, updated)
        } else {
            for (index in 0 until player.mediaItemCount) {
                val current = player.getMediaItemAt(index)
                val metadata =
                    resolveUpdatedMetadata(current)
                        ?: if (hide) {
                            privateSessionMetadata(current.mediaMetadata.extras)
                        } else null
                if (metadata != null) {
                    player.replaceMediaItem(
                        index,
                        current.buildUpon().setMediaMetadata(metadata).build(),
                    )
                }
            }
        }
    }
    val counts =
        withContext(Dispatchers.IO) {
            ResumeCatalog(graph.library, graph.settings, graph.playback).browseCounts(hide)
        }
    session?.notifyChildrenChanged(PlaybackService.RECENT_ROOT, counts.recent, null)
    session?.notifyChildrenChanged(ResumeCatalog.FAVORITES_ROOT, counts.favorites, null)
    session?.notifyChildrenChanged(ResumeCatalog.OFFLINE_ROOT, counts.offline, null)
    session?.notifyChildrenChanged(ResumeCatalog.ROOT, counts.root, null)
}

internal fun firstQueueWindowIndex(player: Player): Int {
    val timeline = player.currentTimeline
    if (timeline.isEmpty) return 0
    val first = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
    return if (first != C.INDEX_UNSET) first else 0
}

internal fun privateSessionMetadata(extras: Bundle? = null): MediaMetadata =
    MediaMetadata.Builder()
        .setTitle("正在收听")
        .setDisplayTitle("正在收听")
        .setIsBrowsable(false)
        .setIsPlayable(true)
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        .setExtras(extras)
        .build()

@androidx.annotation.OptIn(UnstableApi::class)
internal class PrivateSessionTimeline(timeline: Timeline) : ForwardingTimeline(timeline) {
    override fun getWindow(
        windowIndex: Int,
        window: Window,
        defaultPositionProjectionUs: Long,
    ): Window {
        super.getWindow(windowIndex, window, defaultPositionProjectionUs)
        window.mediaItem =
            MediaItem.Builder()
                .setMediaId("private|$windowIndex")
                .setClippingConfiguration(window.mediaItem.clippingConfiguration)
                .setMediaMetadata(privateSessionMetadata())
                .build()
        return window
    }
}

internal fun <T> CoroutineScope.ioResult(block: suspend () -> T): ListenableFuture<T> {
    val future = SettableFuture.create<T>()
    val job =
        launch(Dispatchers.IO) {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
            } catch (e: Throwable) {
                future.setException(e)
            }
        }
    future.addListener({ if (future.isCancelled) job.cancel() }, Runnable::run)
    return future
}
