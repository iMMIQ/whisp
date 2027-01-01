// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.whisp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first

/** Queue launching, playlist/work/external URI preparation, and MediaItem construction. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackQueueLauncher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: LibraryStore,
    private val images: WhispImages,
    private val settings: SettingsStore,
    private val messages: MutableSharedFlow<String>,
    private val coordinator: PlaybackCoordinator,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var openJob: Job? = null
    private val appendJobs = mutableSetOf<Job>()
    private var queueEpoch = 0L
    private var pendingStartPlaying = true
    private val queueEntryIdSeq = java.util.concurrent.atomic.AtomicLong(0L)

    private fun nextQueueEntryId(): Long = queueEntryIdSeq.incrementAndGet()

    fun isOpening(): Boolean = openJob?.isActive == true

    fun togglePendingPlay(): Boolean {
        pendingStartPlaying = !pendingStartPlaying
        return pendingStartPlaying
    }

    fun launchLatestResume() {
        launchOpen("无法恢复上次播放") {
            val latest = withContext(ioDispatcher) { library.latestDetails() }
            if (latest == null) {
                coordinator.reportError("暂无可继续收听的作品")
                return@launchOpen
            }
            openWork(latest)
        }
    }

    private fun cancelPendingAppends() {
        queueEpoch++
        appendJobs.toList().forEach { it.cancel() }
        appendJobs.clear()
    }

    internal fun cancelPendingOpen() {
        openJob?.cancel()
        openJob = null
        cancelPendingAppends()
        coordinator.openingTrackId.value = null
        coordinator.syncPlayWhenReadyFromPlayer()
    }

    private fun launchOpen(
        fallbackError: String,
        initialTrackId: String? = null,
        block: suspend () -> Unit,
    ): Job {
        coordinator.error.value = null
        openJob?.cancel()
        pendingStartPlaying = true
        coordinator.openingTrackId.value = initialTrackId
        val launched = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coordinator.reportError(e.message ?: fallbackError)
            } finally {
                if (openJob === currentCoroutineContext()[Job]) {
                    coordinator.openingTrackId.value = null
                    coordinator.syncPlayWhenReadyFromPlayer()
                }
            }
        }
        openJob = launched
        return launched
    }

    private fun MediaItem.isClipped(): Boolean =
        clippingConfiguration.startPositionMs > 0L ||
            clippingConfiguration.endPositionMs != C.TIME_END_OF_SOURCE

    private fun applyQueueAndStart(
        player: Player,
        tracks: List<TrackEntity>,
        items: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
        shuffledIndices: IntArray? = null,
    ) {
        if (coordinator.activePlayer !== player) return
        cancelPendingAppends()
        coordinator.loopDraftStart.value = -1L
        coordinator.activeLoop?.clear()
        coordinator.queueSnapshot.clear()
        tracks.forEach { coordinator.queueSnapshot[it.id] = it }
        coordinator.clearActiveErrorInfo()
        if (shuffledIndices != null) {
            player.setMediaItems(items, shuffledIndices[0], 0L)
            coordinator.shuffleOrderSetter?.invoke(shuffledIndices)
            player.shuffleModeEnabled = true
        } else {
            player.shuffleModeEnabled = false
            player.setMediaItems(items, startIndex, startPositionMs)
        }
        player.prepare()
        if (pendingStartPlaying) player.play() else player.pause()
        coordinator.refreshFromPlayer(player, queueDirty = true)
    }

    fun playWork(
        detail: WorkDetails,
        trackId: String? = null,
        shuffle: Boolean = false,
        restart: Boolean = false,
        startPosition: Long? = null,
        loopAfterStart: LoopState? = null,
        bypassSpeakerGuard: Boolean = false,
    ) {
        playWorkJob(
            detail,
            trackId,
            shuffle,
            restart,
            startPosition,
            loopAfterStart,
            bypassSpeakerGuard,
        )
    }

    internal fun playWorkJob(
        detail: WorkDetails,
        trackId: String? = null,
        shuffle: Boolean = false,
        restart: Boolean = false,
        startPosition: Long? = null,
        loopAfterStart: LoopState? = null,
        bypassSpeakerGuard: Boolean = false,
    ): Job? {
        if (
            !bypassSpeakerGuard &&
                coordinator.guardSpeakerPlayback {
                    playWork(detail, trackId, shuffle, restart, startPosition, loopAfterStart)
                }
        ) {
            return null
        }
        return launchOpen("无法播放该作品", trackId ?: detail.tracks.firstOrNull()?.id) {
            openWork(detail, trackId, shuffle, restart, startPosition, loopAfterStart)
        }
    }

    private suspend fun openWork(
        detail: WorkDetails,
        trackId: String? = null,
        shuffle: Boolean = false,
        restart: Boolean = false,
        startPosition: Long? = null,
        loopAfterStart: LoopState? = null,
    ) {
        val savedProgress =
            if (!restart && !shuffle && trackId == null && startPosition == null) {
                library.flushPlaybackProgress()
                library.progress(detail.work.id)
            } else null
        val editionPreference = settings.settingsUpdates.first().editionPreference
        val rawQueue =
            TrackSections.queue(
                detail.tracks,
                trackId ?: savedProgress?.trackId,
                editionPreference,
            )
        val ordered = library.availableTracks(detail.work, rawQueue)
        if (ordered.isEmpty() || (trackId != null && ordered.none { it.id == trackId })) {
            coordinator.reportError("音轨文件不可用，请检查来源或重新下载")
            return
        }
        val effectiveShuffle = shuffle && ordered.size > 1
        val shuffledIndices =
            if (effectiveShuffle) ordered.indices.shuffled().toIntArray() else null
        val resume =
            when {
                effectiveShuffle -> QueuePosition(shuffledIndices!![0], 0L)
                restart -> QueuePosition(0, 0L)
                trackId != null ->
                    QueuePosition(
                        ordered.indexOfFirst { it.id == trackId }.coerceAtLeast(0),
                        startPosition?.coerceAtLeast(0L) ?: 0L,
                    )
                else -> {
                    val pos = PlaybackQueue.resume(ordered, savedProgress)
                    QueuePosition(pos.index, startPosition?.coerceAtLeast(0L) ?: pos.positionMs)
                }
            }
        val selectedTrack = ordered[resume.index]
        coordinator.openingTrackId.value = selectedTrack.id
        val (player, prebuiltItems, continuingSame) =
            coroutineScope {
                val playerDeferred = async { coordinator.ensurePlayer() }
                val itemsDeferred = async(ioDispatcher) { mediaItems(ordered, detail.work) }
                val resolvedPlayer = playerDeferred.await()
                val currentQueueIds =
                    (0 until resolvedPlayer.mediaItemCount).map {
                        resolvedPlayer.getMediaItemAt(it).mediaId
                    }
                val hasClippedItems =
                    (0 until resolvedPlayer.mediaItemCount).any {
                        resolvedPlayer.getMediaItemAt(it).isClipped()
                    }
                val same =
                    !restart &&
                        !effectiveShuffle &&
                        startPosition == null &&
                        resolvedPlayer.playerError == null &&
                        resolvedPlayer.currentMediaItem?.mediaId == selectedTrack.id
                if (same && !hasClippedItems && currentQueueIds == ordered.map { it.id }) {
                    itemsDeferred.cancel()
                    Triple(resolvedPlayer, null, true)
                } else {
                    Triple(resolvedPlayer, itemsDeferred.await(), same)
                }
            }
        if (coordinator.activePlayer !== player) return
        if (continuingSame) coordinator.subtitles.retry(selectedTrack.id)
        if (continuingSame && prebuiltItems == null) {
            coordinator.queueSnapshot.clear()
            ordered.forEach { coordinator.queueSnapshot[it.id] = it }
            coordinator.clearActiveErrorInfo()
            player.shuffleModeEnabled = false
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(resume.index, 0)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            if (pendingStartPlaying) player.play() else player.pause()
            coordinator.refreshFromPlayer(player, queueDirty = true)
            loopAfterStart?.let { coordinator.setLoop(it.startMs, it.endMs) }
            return
        }
        val liveCurrent = player.currentMediaItem
        val stillSameTrack =
            continuingSame && player.playerError == null && liveCurrent?.mediaId == selectedTrack.id
        val resumePosition =
            if (stillSameTrack) {
                if (player.playbackState == Player.STATE_ENDED) {
                    0L
                } else {
                    val clipStart =
                        liveCurrent.clippingConfiguration.startPositionMs.coerceAtLeast(0L)
                    clipStart + player.currentPosition.coerceAtLeast(0L)
                }
            } else {
                resume.positionMs
            }
        applyQueueAndStart(
            player = player,
            tracks = ordered,
            items = prebuiltItems!!,
            startIndex = resume.index,
            startPositionMs = resumePosition,
            shuffledIndices = shuffledIndices,
        )
        loopAfterStart?.let { coordinator.setLoop(it.startMs, it.endMs) }
    }

    fun playBookmark(detail: WorkDetails, bookmark: BookmarkEntity, repeat: Boolean = false) {
        val repeatLoop =
            if (repeat && bookmark.endMs != null && bookmark.endMs > bookmark.positionMs) {
                LoopState(bookmark.positionMs, bookmark.endMs)
            } else null
        playWork(
            detail = detail,
            trackId = bookmark.trackId,
            startPosition = bookmark.positionMs,
            loopAfterStart = repeatLoop,
        )
    }

    fun playPlaylist(
        playlistId: String,
        startItemId: String? = null,
        shuffle: Boolean = false,
    ) {
        if (coordinator.guardSpeakerPlayback { playPlaylist(playlistId, startItemId, shuffle) }) {
            return
        }
        launchOpen("无法播放歌单") {
            val resolved =
                withContext(ioDispatcher) {
                    val rawItems = library.dao.playlistItems(playlistId)
                    if (rawItems.isEmpty()) return@withContext emptyList()
                    val tracksById =
                        chunkedQuery(rawItems.map { it.trackId }.distinct()) {
                                library.dao.tracksByIds(it)
                            }
                            .associateBy { it.id }
                    val worksById =
                        chunkedQuery(rawItems.map { it.workId }.distinct()) {
                                library.dao.worksByIds(it)
                            }
                            .associateBy { it.id }
                    val availableIdsByWork =
                        worksById.values.associate { work ->
                            val workTracks = rawItems.mapNotNull { item ->
                                if (item.workId == work.id) tracksById[item.trackId] else null
                            }
                            work.id to
                                library.availableTracks(work, workTracks).mapTo(HashSet()) { it.id }
                        }
                    rawItems.mapNotNull { item ->
                        val track = tracksById[item.trackId] ?: return@mapNotNull null
                        val work = worksById[item.workId] ?: return@mapNotNull null
                        if (track.id !in availableIdsByWork[work.id].orEmpty()) {
                            return@mapNotNull null
                        }
                        Triple(item, track, work)
                    }
                }
            if (resolved.isEmpty()) {
                coordinator.reportError("歌单中暂无可播放曲目")
                return@launchOpen
            }
            val startIndex =
                if (shuffle) 0
                else resolved.indexOfFirst { it.first.id == startItemId }.coerceAtLeast(0)
            val firstEntry = resolved[startIndex]
            coordinator.openingTrackId.value = firstEntry.second.id
            val (player, items) =
                coroutineScope {
                    val playerDeferred = async { coordinator.ensurePlayer() }
                    val itemsDeferred =
                        async(ioDispatcher) {
                            mediaItemsForPlaylistEntries(resolved)
                        }
                    playerDeferred.await() to itemsDeferred.await()
                }
            val shuffledIndices =
                if (shuffle && items.size > 1) items.indices.shuffled().toIntArray() else null
            applyQueueAndStart(
                player = player,
                tracks = resolved.map { it.second },
                items = items,
                startIndex = startIndex,
                startPositionMs = 0L,
                shuffledIndices = shuffledIndices,
            )
        }
    }

    fun appendToQueue(work: WorkEntity, tracks: List<TrackEntity>, playNext: Boolean = false) {
        if (tracks.isEmpty()) return
        val player = coordinator.activePlayer
        if (player == null || player.mediaItemCount == 0) {
            if (coordinator.guardSpeakerPlayback { appendToQueue(work, tracks, playNext) }) return
            launchOpen("无法播放该作品", tracks.first().id) {
                val detail = withContext(ioDispatcher) { library.workDetails(work.id) }
                if (detail != null) openWork(detail, tracks.first().id)
            }
            return
        }
        val startEpoch = queueEpoch
        lateinit var job: Job
        job = scope.launch {
            try {
                val available = library.availableTracks(work, tracks)
                if (available.isEmpty()) {
                    coordinator.reportError("音轨文件不可用，请检查来源或重新下载")
                    return@launch
                }
                val items = withContext(ioDispatcher) { mediaItems(available, work) }
                val currentPlayer = coordinator.activePlayer
                if (
                    queueEpoch != startEpoch ||
                        currentPlayer !== player ||
                        currentPlayer.mediaItemCount == 0
                ) {
                    return@launch
                }
                available.forEach { coordinator.queueSnapshot[it.id] = it }
                val currentIdx = currentPlayer.currentMediaItemIndex
                val insertAt =
                    if (playNext) (currentIdx + 1).coerceIn(0, currentPlayer.mediaItemCount)
                    else currentPlayer.mediaItemCount
                val preShuffleOrder =
                    if (playNext && currentPlayer.shuffleModeEnabled) {
                        coordinator.orderedQueueIndices(currentPlayer)
                    } else null
                currentPlayer.addMediaItems(insertAt, items)
                if (preShuffleOrder != null) {
                    val insertedCount = items.size
                    val shifted = preShuffleOrder.map {
                        if (it >= insertAt) it + insertedCount else it
                    }
                    val curPos = shifted.indexOf(currentIdx).coerceAtLeast(0)
                    val newOrder =
                        buildList(shifted.size + insertedCount) {
                            addAll(shifted.subList(0, curPos + 1))
                            for (k in 0 until insertedCount) add(insertAt + k)
                            addAll(shifted.subList(curPos + 1, shifted.size))
                        }
                    coordinator.shuffleOrderSetter?.invoke(newOrder.toIntArray())
                }
                coordinator.refreshFromPlayer(currentPlayer, queueDirty = true)
                messages.tryEmit(
                    if (playNext) "已设为下一首播放（${available.size} 曲）"
                    else "已加入播放队列（${available.size} 曲）",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coordinator.reportError(e.message ?: "加入队列失败")
            } finally {
                appendJobs.remove(job)
            }
        }
        appendJobs += job
    }

    fun playExternalUri(uri: Uri, mimeType: String? = null) {
        if (coordinator.guardSpeakerPlayback { playExternalUri(uri, mimeType) }) return
        launchOpen("无法打开外部媒体文件") {
            if (withContext(ioDispatcher) { isDisallowedPrivateFileUri(uri) }) {
                coordinator.reportError("拒绝访问应用私有目录文件")
                return@launchOpen
            }
            val displayName =
                withContext(ioDispatcher) { resolveDisplayName(uri) }
                    ?: uri.lastPathSegment
                    ?: "外部媒体"
            val player = coordinator.ensurePlayer()
            val hide = settings.settingsUpdates.first().isPrivateExternalMetadata
            val extras =
                Bundle().apply {
                    putString("externalTitle", displayName)
                    putLong("queueEntryId", nextQueueEntryId())
                }
            val metadata =
                MediaMetadata.Builder()
                    .setTitle(if (hide) "正在收听" else displayName)
                    .setDisplayTitle(if (hide) "正在收听" else displayName)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setExtras(extras)
                    .build()
            val item =
                MediaItem.Builder()
                    .setMediaId("external|$uri")
                    .setUri(uri)
                    .setMimeType(mimeType ?: MediaFormats.videoMimeType(displayName))
                    .setMediaMetadata(metadata)
                    .build()
            applyQueueAndStart(player, emptyList(), listOf(item), 0, 0L)
        }
    }

    private fun isDisallowedPrivateFileUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme == "content") {
            val authority = uri.authority?.substringAfterLast('@')?.lowercase().orEmpty()
            val pkg = context.packageName.lowercase()
            return authority == pkg || authority.startsWith("$pkg.")
        }
        if (scheme != "file") return false
        val path = uri.path ?: return true
        return runCatching {
                val target = java.io.File(path).canonicalFile
                val roots =
                    listOfNotNull(
                        context.dataDir.canonicalFile,
                        runCatching {
                            context.createDeviceProtectedStorageContext().dataDir.canonicalFile
                        }
                            .getOrNull(),
                    )
                roots.any { root ->
                    target == root || target.path.startsWith(root.path + java.io.File.separator)
                }
            }
            .getOrDefault(true)
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
    }
        .getOrNull()

    fun detachTracks(ids: Set<String>) {
        if (ids.isEmpty()) return
        cancelPendingAppends()
        coordinator.subtitles.removeCached(ids)
        ids.forEach(coordinator.queueSnapshot::remove)
        if (coordinator.openingTrackId.value in ids) {
            openJob?.cancel()
            coordinator.openingTrackId.value = null
        }
        val player = coordinator.activePlayer ?: return
        val currentId = player.currentMediaItem?.mediaId
        if (currentId != null && currentId in ids) {
            openJob?.cancel()
            coordinator.openingTrackId.value = null
            player.pause()
            player.clearMediaItems()
            coordinator.refreshFromPlayer(player)
            return
        }
        for (i in player.mediaItemCount - 1 downTo 0) {
            if (player.getMediaItemAt(i).mediaId in ids) player.removeMediaItem(i)
        }
        coordinator.refreshFromPlayer(player)
    }

    fun mediaMetadata(
        track: TrackEntity,
        work: WorkEntity,
        hide: Boolean,
        artworkBytes: ByteArray? = if (hide) null else images.thumbnailBytes(work.coverId),
        queueEntryId: Long? = null,
    ): MediaMetadata {
        val extras =
            Bundle().apply {
                putString("workId", work.id)
                if (queueEntryId != null) putLong("queueEntryId", queueEntryId)
            }
        val builder =
            MediaMetadata.Builder()
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setExtras(extras)
        if (hide) {
            builder.setTitle("正在收听").setDisplayTitle("正在收听")
        } else {
            builder.setTitle(track.title)
            if (work.artist.isNotBlank()) builder.setArtist(work.artist)
            builder.setAlbumTitle(work.title)
            artworkBytes?.let {
                builder.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
        }
        return builder.build()
    }

    suspend fun mediaItem(track: TrackEntity, work: WorkEntity): MediaItem =
        mediaItemsForEntries(listOf(track to work)).single()

    suspend fun mediaItems(tracks: List<TrackEntity>, work: WorkEntity): List<MediaItem> =
        mediaItemsForEntries(tracks.map { it to work })

    suspend fun mediaItemsForEntries(
        entries: List<Pair<TrackEntity, WorkEntity>>,
    ): List<MediaItem> {
        if (entries.isEmpty()) return emptyList()
        val hide = settings.settingsUpdates.first().isPrivateExternalMetadata
        val artworkByCover =
            if (hide) emptyMap()
            else
                entries
                    .mapNotNull { it.second.coverId }
                    .distinct()
                    .mapNotNull { coverId ->
                        images.thumbnailBytes(coverId)?.let { coverId to it }
                    }
                    .toMap()
        val urisByTrackId = HashMap<String, String>(entries.size)
        entries
            .groupBy { it.second.id }
            .values
            .forEach { group ->
                urisByTrackId.putAll(
                    library.resolveTrackUris(group.map { it.first }, group.first().second),
                )
            }
        return entries.map { (track, work) ->
            val uri = urisByTrackId[track.id] ?: library.resolveTrackUri(track, work)
            MediaItem.Builder()
                .setMediaId(track.id)
                .setUri(uri.toUri())
                .setMimeType(MediaFormats.videoMimeType(track.fileName))
                .setCustomCacheKey(track.id)
                .setMediaMetadata(
                    mediaMetadata(
                        track,
                        work,
                        hide,
                        work.coverId?.let(artworkByCover::get),
                        queueEntryId = nextQueueEntryId(),
                    ),
                )
                .build()
        }
    }

    private suspend fun mediaItemsForPlaylistEntries(
        entries: List<Triple<PlaylistItemEntity, TrackEntity, WorkEntity>>,
    ): List<MediaItem> {
        if (entries.isEmpty()) return emptyList()
        val baseItems = mediaItemsForEntries(entries.map { it.second to it.third })
        return baseItems.mapIndexed { index, base ->
            val playlistItem = entries[index].first
            val clipStart = (playlistItem.startMs ?: 0L).coerceAtLeast(0L)
            val clipEnd = playlistItem.endMs?.takeIf { it > clipStart }
            if (clipStart > 0L || clipEnd != null) {
                val clip =
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clipStart)
                        .apply { if (clipEnd != null) setEndPositionMs(clipEnd) }
                        .build()
                base.buildUpon().setClippingConfiguration(clip).build()
            } else {
                base
            }
        }
    }
}
