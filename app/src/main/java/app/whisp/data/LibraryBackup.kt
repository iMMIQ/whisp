// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import androidx.core.net.toUri
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.whisp.WhispApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream

private val backupJson = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
    encodeDefaults = true
}

@Serializable
data class BackupWorkCustomization(
    val workId: String,
    val rj: String? = null,
    val title: String,
    val originalTitle: String,
    val artist: String,
    val originalArtist: String,
    val favorite: Boolean,
    val userTags: String = "",
    val volumeOffsetDb: Float = 0f,
)

@Serializable
data class BackupProgress(
    val workId: String,
    val rj: String? = null,
    val trackId: String,
    val trackRelativePath: String? = null,
    val positionMs: Long,
    val updatedAt: Long,
)

@Serializable
data class BackupBookmark(
    val id: String,
    val workId: String,
    val rj: String? = null,
    val trackId: String,
    val trackRelativePath: String? = null,
    val positionMs: Long,
    val title: String,
    val endMs: Long? = null,
)

@Serializable
data class BackupTrackState(
    val workId: String,
    val rj: String? = null,
    val trackId: String,
    val trackRelativePath: String? = null,
    val positionMs: Long = 0L,
    val subtitleOffsetMs: Long = 0L,
    val primarySubtitleId: String? = null,
    val primarySubtitlePath: String? = null,
    val secondarySubtitleId: String? = null,
    val secondarySubtitlePath: String? = null,
    val updatedAt: Long = 0L,
)

@Serializable
data class BackupPlaylistItem(
    val id: String,
    val workId: String,
    val rj: String? = null,
    val trackId: String,
    val trackRelativePath: String? = null,
    val position: Int,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val label: String? = null,
    val addedAt: Long = 0L,
)

@Serializable
data class BackupPlaylist(
    val id: String,
    val name: String,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val items: List<BackupPlaylistItem> = emptyList(),
)

/**
 * Privacy-preserving local backup snapshot (v2) for SAF export/import & periodic auto-backup.
 * Strictly excludes source credentials, passwords, cookies, and raw remote paths, while recording
 * relative paths so progress / bookmarks / playlists / per-track subtitle settings migrate cleanly
 * across sources for the same RJ/VJ.
 */
@Serializable
data class WhispBackupSnapshot(
    val version: Int = 2,
    val exportedAt: Long = System.currentTimeMillis(),
    val settings: Settings = Settings(),
    val deviceAudioProfiles: Map<String, DeviceAudioProfile> = emptyMap(),
    val sleepStartAnchor: PersistedSleepAnchor? = null,
    val works: List<BackupWorkCustomization> = emptyList(),
    val progress: List<BackupProgress> = emptyList(),
    val bookmarks: List<BackupBookmark> = emptyList(),
    val trackStates: List<BackupTrackState> = emptyList(),
    val playlists: List<BackupPlaylist> = emptyList(),
)

data class BackupRestoreSummary(
    val restoredWorks: Int,
    val restoredProgress: Int,
    val restoredBookmarks: Int,
    val restoredPlaylists: Int = 0,
)

object LibraryBackup {
    private const val AUTO_BACKUP_WORK_NAME = "whisp-auto-backup"
    const val MAX_BACKUP_BYTES = 32 * 1024 * 1024

    fun encode(snapshot: WhispBackupSnapshot): String = backupJson.encodeToString(snapshot)

    fun decode(raw: String): WhispBackupSnapshot {
        val decoded = backupJson.decodeFromString<WhispBackupSnapshot>(raw)
        require(decoded.version == 2) { "不支持的备份文件版本（v${decoded.version}）" }
        return decoded
    }

    fun scheduleAutoBackup(context: Context, enabled: Boolean) {
        val manager = WorkManager.getInstance(context)
        if (!enabled) {
            manager.cancelUniqueWork(AUTO_BACKUP_WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(24, TimeUnit.HOURS).build()
        manager.enqueueUniquePeriodicWork(
            AUTO_BACKUP_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun writeToUri(
        context: Context,
        uriString: String,
        library: LibraryStore,
        settingsStore: SettingsStore,
    ) =
        withContext(Dispatchers.IO) {
            val uri = uriString.toUri()
            val snapshot = exportSnapshot(library, settingsStore)
            // Buffer full JSON payload before opening SAF URI with "wt" so serialization errors
            // or cancellation never truncate an existing backup file.
            val payload =
                java.io.ByteArrayOutputStream().also { buf ->
                    backupJson.encodeToStream(snapshot, buf)
                }
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                payload.writeTo(out)
                out.flush()
            } ?: error("无法写入自动备份文件")
            settingsStore.update { it.copy(lastAutoBackupAt = System.currentTimeMillis()) }
        }

    suspend fun exportSnapshot(
        library: LibraryStore,
        settingsStore: SettingsStore,
    ): WhispBackupSnapshot =
        withContext(Dispatchers.IO) {
            library.flushPlaybackProgress()
            val settings = settingsStore.settingsUpdates.first()
            val deviceProfiles = settingsStore.currentDeviceAudioProfiles()
            val sleepAnchor = settingsStore.currentSleepStartAnchor()
            val allWorks = library.dao.allWorks()
            val rjByWorkId = allWorks.associate { it.id to it.rj }
            val rawProgress = library.dao.allProgress()
            val rawBookmarks = library.dao.allBookmarks()
            val rawTrackStates = library.dao.allTrackStates()
            val rawPlaylists = library.dao.allPlaylists()
            val rawPlaylistItems = library.dao.allPlaylistItems()

            val referencedTrackIds = buildSet {
                rawProgress.forEach { add(it.trackId) }
                rawBookmarks.forEach { add(it.trackId) }
                rawTrackStates.forEach { add(it.trackId) }
                rawPlaylistItems.forEach { add(it.trackId) }
            }
                .toList()
            val tracksById =
                chunkedQuery(referencedTrackIds) { library.dao.tracksByIds(it) }
                    .associateBy { it.id }

            val referencedAttachmentIds = buildSet {
                rawTrackStates.forEach { state ->
                    state.primarySubtitleId?.let(::add)
                    state.secondarySubtitleId?.let(::add)
                }
            }
                .toList()
            val attachmentsById =
                chunkedQuery(referencedAttachmentIds) { library.dao.attachmentsByIds(it) }
                    .associateBy { it.id }

            val customizedWorks =
                allWorks
                    .filter {
                        it.favorite ||
                            it.title != it.originalTitle ||
                            it.artist != it.originalArtist ||
                            it.userTags.isNotBlank() ||
                            kotlin.math.abs(it.volumeOffsetDb) > 0.05f
                    }
                    .map {
                        BackupWorkCustomization(
                            workId = it.id,
                            rj = it.rj,
                            title = it.title,
                            originalTitle = it.originalTitle,
                            artist = it.artist,
                            originalArtist = it.originalArtist,
                            favorite = it.favorite,
                            userTags = it.userTags,
                            volumeOffsetDb = it.volumeOffsetDb,
                        )
                    }
            val progressList = rawProgress.map { p ->
                BackupProgress(
                    workId = p.workId,
                    rj = rjByWorkId[p.workId],
                    trackId = p.trackId,
                    trackRelativePath = tracksById[p.trackId]?.relativePath,
                    positionMs = p.positionMs,
                    updatedAt = p.updatedAt,
                )
            }
            val bookmarkList = rawBookmarks.map { b ->
                BackupBookmark(
                    id = b.id,
                    workId = b.workId,
                    rj = rjByWorkId[b.workId],
                    trackId = b.trackId,
                    trackRelativePath = tracksById[b.trackId]?.relativePath,
                    positionMs = b.positionMs,
                    title = b.title,
                    endMs = b.endMs,
                )
            }
            val trackStateList = rawTrackStates.mapNotNull { state ->
                val track = tracksById[state.trackId] ?: return@mapNotNull null
                BackupTrackState(
                    workId = track.workId,
                    rj = rjByWorkId[track.workId],
                    trackId = state.trackId,
                    trackRelativePath = track.relativePath,
                    positionMs = state.positionMs,
                    subtitleOffsetMs = state.subtitleOffsetMs,
                    primarySubtitleId = state.primarySubtitleId,
                    primarySubtitlePath =
                        state.primarySubtitleId?.let {
                            attachmentsById[it]?.relativePath
                        },
                    secondarySubtitleId = state.secondarySubtitleId,
                    secondarySubtitlePath =
                        state.secondarySubtitleId?.let {
                            attachmentsById[it]?.relativePath
                        },
                    updatedAt = state.updatedAt,
                )
            }
            val playlistItemsByPlaylist = rawPlaylistItems.groupBy { it.playlistId }
            val playlistList = rawPlaylists.map { pl ->
                BackupPlaylist(
                    id = pl.id,
                    name = pl.name,
                    createdAt = pl.createdAt,
                    updatedAt = pl.updatedAt,
                    items =
                        playlistItemsByPlaylist[pl.id].orEmpty().map { item ->
                            BackupPlaylistItem(
                                id = item.id,
                                workId = item.workId,
                                rj = rjByWorkId[item.workId],
                                trackId = item.trackId,
                                trackRelativePath = tracksById[item.trackId]?.relativePath,
                                position = item.position,
                                startMs = item.startMs,
                                endMs = item.endMs,
                                label = item.label,
                                addedAt = item.addedAt,
                            )
                        },
                )
            }
            WhispBackupSnapshot(
                version = 2,
                exportedAt = System.currentTimeMillis(),
                settings = settings.copy(autoBackupUri = "", lastAutoBackupAt = 0L),
                deviceAudioProfiles = deviceProfiles,
                sleepStartAnchor = sleepAnchor,
                works = customizedWorks,
                progress = progressList,
                bookmarks = bookmarkList,
                trackStates = trackStateList,
                playlists = playlistList,
            )
        }

    suspend fun importSnapshot(
        snapshot: WhispBackupSnapshot,
        library: LibraryStore,
        settingsStore: SettingsStore,
    ): BackupRestoreSummary {
        var remappedSleepAnchor: PersistedSleepAnchor? = null
        val summary =
            withContext(Dispatchers.IO) {
                var restoredWorks = 0
                var restoredProgress = 0
                var restoredBookmarks = 0
                var restoredPlaylists = 0
                library.database.withTransaction {
                    val existingWorks = library.dao.allWorks()
                    val byId = existingWorks.associateBy { it.id }.toMutableMap()
                    val byRj =
                        existingWorks
                            .filter { !it.rj.isNullOrBlank() }
                            .sortedWith(
                                compareByDescending<WorkEntity> {
                                        it.sourceId != null || it.offlineAttachments
                                    }
                                    .thenByDescending { it.addedAt },
                            )
                            .groupBy { it.rj!!.uppercase() }
                    fun resolveWork(workId: String, rj: String?): WorkEntity? =
                        byId[workId] ?: rj?.uppercase()?.let { byRj[it]?.firstOrNull() }

                    val matchedWorkIds = LinkedHashSet<String>()
                    snapshot.works.forEach { entry ->
                        resolveWork(entry.workId, entry.rj)?.let { matchedWorkIds += it.id }
                    }
                    snapshot.progress.forEach { entry ->
                        resolveWork(entry.workId, entry.rj)?.let { matchedWorkIds += it.id }
                    }
                    snapshot.bookmarks.forEach { entry ->
                        resolveWork(entry.workId, entry.rj)?.let { matchedWorkIds += it.id }
                    }
                    snapshot.trackStates.forEach { entry ->
                        resolveWork(entry.workId, entry.rj)?.let { matchedWorkIds += it.id }
                    }
                    snapshot.playlists.forEach { pl ->
                        pl.items.forEach { item ->
                            resolveWork(item.workId, item.rj)?.let { matchedWorkIds += it.id }
                        }
                    }
                    snapshot.sleepStartAnchor?.let { anchor ->
                        resolveWork(anchor.workId, null)?.let { matchedWorkIds += it.id }
                    }

                    val matchedWorkIdList = matchedWorkIds.toList()
                    val tracksByWork =
                        chunkedQuery(matchedWorkIdList) { library.dao.tracksForWorks(it) }
                            .groupBy { it.workId }
                    val attachmentsByWork =
                        chunkedQuery(matchedWorkIdList) { library.dao.attachmentsForWorks(it) }
                            .groupBy { it.workId }
                    val trackIdsByWork = tracksByWork.mapValues { (_, list) ->
                        list.mapTo(HashSet()) { it.id }
                    }
                    val trackPathToIdByWork = tracksByWork.mapValues { (_, list) ->
                        val map = HashMap<String, String>(list.size)
                        for (t in list) map.putIfAbsent(t.relativePath, t.id)
                        map
                    }
                    val attachmentIdsByWork = attachmentsByWork.mapValues { (_, list) ->
                        list.mapTo(HashSet()) { it.id }
                    }
                    val attachmentPathToIdByWork = attachmentsByWork.mapValues { (_, list) ->
                        val map = HashMap<String, String>(list.size)
                        for (a in list) map.putIfAbsent(a.relativePath, a.id)
                        map
                    }
                    val progressByWork =
                        library.dao.allProgress().associateBy { it.workId }.toMutableMap()
                    val trackStateById =
                        library.dao.allTrackStates().associateBy { it.trackId }.toMutableMap()

                    fun resolveTrackId(
                        workId: String,
                        trackId: String,
                        relativePath: String?,
                    ): String? {
                        if (trackIdsByWork[workId]?.contains(trackId) == true) return trackId
                        val path = relativePath?.takeIf(String::isNotBlank) ?: return null
                        return trackPathToIdByWork[workId]?.get(path)
                    }

                    fun resolveAttachmentId(
                        workId: String,
                        attachmentId: String?,
                        relativePath: String?,
                    ): String? {
                        if (attachmentId == null && relativePath == null) return null
                        if (
                            attachmentId != null &&
                                attachmentIdsByWork[workId]?.contains(attachmentId) == true
                        ) {
                            return attachmentId
                        }
                        val path = relativePath?.takeIf(String::isNotBlank) ?: return null
                        return attachmentPathToIdByWork[workId]?.get(path)
                    }

                    val dirtyWorks = LinkedHashMap<String, WorkEntity>()
                    for (entry in snapshot.works) {
                        val target = resolveWork(entry.workId, entry.rj) ?: continue
                        val current = byId[target.id] ?: target
                        val nextTitle =
                            if (entry.title != entry.originalTitle && entry.title.isNotBlank())
                                entry.title
                            else current.title
                        val nextArtist =
                            if (entry.artist != entry.originalArtist) entry.artist
                            else current.artist
                        val nextFavorite = current.favorite || entry.favorite
                        val nextTags =
                            if (entry.userTags.isNotBlank() && current.userTags != entry.userTags) {
                                normalizeUserTags(entry.userTags)
                            } else current.userTags
                        val nextOffset =
                            if (
                                entry.volumeOffsetDb.isFinite() &&
                                    kotlin.math.abs(entry.volumeOffsetDb) > 0.05f &&
                                    kotlin.math.abs(current.volumeOffsetDb - entry.volumeOffsetDb) >
                                        0.05f
                            ) {
                                entry.volumeOffsetDb.coerceIn(-12f, 12f)
                            } else current.volumeOffsetDb
                        val updated =
                            current.copy(
                                title = nextTitle,
                                artist = nextArtist,
                                favorite = nextFavorite,
                                userTags = nextTags,
                                volumeOffsetDb = nextOffset,
                            )
                        if (updated != current) {
                            byId[current.id] = updated
                            dirtyWorks[current.id] = updated
                        }
                        restoredWorks++
                    }
                    dirtyWorks.values.chunked(500).forEach { library.dao.putWorks(it) }

                    val dirtyProgress = LinkedHashMap<String, ProgressEntity>()
                    for (entry in snapshot.progress) {
                        val target = resolveWork(entry.workId, entry.rj) ?: continue
                        val resolvedTrackId =
                            resolveTrackId(target.id, entry.trackId, entry.trackRelativePath)
                                ?: continue
                        val existing = progressByWork[target.id]
                        if (existing == null || entry.updatedAt >= existing.updatedAt) {
                            val next =
                                ProgressEntity(
                                    target.id,
                                    resolvedTrackId,
                                    entry.positionMs.coerceAtLeast(0L),
                                    entry.updatedAt,
                                )
                            progressByWork[target.id] = next
                            dirtyProgress[target.id] = next
                            restoredProgress++
                        }
                    }
                    dirtyProgress.values.chunked(500).forEach {
                        library.dao.saveProgressBatch(it)
                    }

                    val dirtyBookmarks = ArrayList<BookmarkEntity>(snapshot.bookmarks.size)
                    for (entry in snapshot.bookmarks) {
                        val target = resolveWork(entry.workId, entry.rj) ?: continue
                        val resolvedTrackId =
                            resolveTrackId(target.id, entry.trackId, entry.trackRelativePath)
                                ?: continue
                        val posMs = entry.positionMs.coerceAtLeast(0L)
                        val validEndMs = entry.endMs?.takeIf { it > posMs }
                        val bookmarkId =
                            entry.id.trim().takeIf(String::isNotEmpty)
                                ?: stableId("bm|${target.id}|$resolvedTrackId|$posMs")
                        dirtyBookmarks +=
                            BookmarkEntity(
                                id = bookmarkId,
                                workId = target.id,
                                trackId = resolvedTrackId,
                                positionMs = posMs,
                                title = entry.title.trim().take(200),
                                endMs = validEndMs,
                            )
                        restoredBookmarks++
                    }
                    dirtyBookmarks.chunked(500).forEach { library.dao.saveBookmarks(it) }

                    val dirtyTrackStates = LinkedHashMap<String, TrackStateEntity>()
                    for (entry in snapshot.trackStates) {
                        val target = resolveWork(entry.workId, entry.rj) ?: continue
                        val resolvedTrackId =
                            resolveTrackId(target.id, entry.trackId, entry.trackRelativePath)
                                ?: continue
                        val existingState = trackStateById[resolvedTrackId]
                        val nextUpdatedAt = entry.updatedAt.coerceAtLeast(0L)
                        val resolvedPrimary =
                            resolveAttachmentId(
                                target.id,
                                entry.primarySubtitleId,
                                entry.primarySubtitlePath,
                            )
                        val resolvedSecondary =
                            resolveAttachmentId(
                                target.id,
                                entry.secondarySubtitleId,
                                entry.secondarySubtitlePath,
                            )
                        val entryHadSubtitles =
                            entry.primarySubtitleId != null ||
                                !entry.primarySubtitlePath.isNullOrBlank() ||
                                entry.secondarySubtitleId != null ||
                                !entry.secondarySubtitlePath.isNullOrBlank()
                        val preserveExistingSubs =
                            (existingState != null &&
                                nextUpdatedAt < existingState.updatedAt &&
                                (existingState.primarySubtitleId != null ||
                                    existingState.secondarySubtitleId != null)) ||
                                (entryHadSubtitles &&
                                    resolvedPrimary == null &&
                                    resolvedSecondary == null)
                        val finalPrimary =
                            if (preserveExistingSubs) existingState?.primarySubtitleId
                            else resolvedPrimary
                        val finalSecondary =
                            (if (preserveExistingSubs) existingState?.secondarySubtitleId
                                else resolvedSecondary)
                                ?.takeIf { it != finalPrimary }
                        val clampedPos =
                            if (
                                existingState != null &&
                                    nextUpdatedAt < existingState.updatedAt &&
                                    existingState.positionMs > 0L
                            ) {
                                existingState.positionMs
                            } else {
                                entry.positionMs.coerceAtLeast(0L)
                            }
                        val clampedOffset =
                            if (
                                existingState != null &&
                                    nextUpdatedAt < existingState.updatedAt &&
                                    existingState.subtitleOffsetMs != 0L
                            ) {
                                existingState.subtitleOffsetMs
                            } else {
                                entry.subtitleOffsetMs.coerceIn(-10_000L, 10_000L)
                            }
                        val mergedUpdatedAt =
                            if (existingState != null) maxOf(existingState.updatedAt, nextUpdatedAt)
                            else nextUpdatedAt
                        val nextState =
                            TrackStateEntity(
                                trackId = resolvedTrackId,
                                positionMs = clampedPos,
                                subtitleOffsetMs = clampedOffset,
                                primarySubtitleId = finalPrimary,
                                secondarySubtitleId = finalSecondary,
                                updatedAt = mergedUpdatedAt,
                            )
                        trackStateById[resolvedTrackId] = nextState
                        dirtyTrackStates[resolvedTrackId] = nextState
                    }
                    dirtyTrackStates.values.chunked(500).forEach { library.dao.putTrackStates(it) }

                    val seenPlaylistItemIds = HashSet<String>()
                    for (pl in snapshot.playlists) {
                        val cleanName = pl.name.trim().take(120)
                        val playlistId = pl.id.trim()
                        if (cleanName.isEmpty() || playlistId.isEmpty()) continue
                        val resolvedItems =
                            pl.items
                                .sortedBy { it.position }
                                .mapNotNull { item ->
                                    val target =
                                        resolveWork(item.workId, item.rj) ?: return@mapNotNull null
                                    val resolvedTrackId =
                                        resolveTrackId(
                                            target.id,
                                            item.trackId,
                                            item.trackRelativePath,
                                        ) ?: return@mapNotNull null
                                    val startMs = item.startMs?.coerceAtLeast(0L)
                                    val endMs =
                                        item.endMs?.takeIf { end ->
                                            startMs != null && end > startMs
                                        }
                                    val rawId = item.id.trim()
                                    val itemId =
                                        if (rawId.isNotEmpty() && seenPlaylistItemIds.add(rawId)) {
                                            rawId
                                        } else {
                                            stableId(
                                                    "pli|$playlistId|$resolvedTrackId|${item.position}|${startMs ?: -1}|${endMs ?: -1}",
                                                )
                                                .also { seenPlaylistItemIds.add(it) }
                                        }
                                    PlaylistItemEntity(
                                        id = itemId,
                                        playlistId = playlistId,
                                        workId = target.id,
                                        trackId = resolvedTrackId,
                                        position = item.position,
                                        startMs = startMs,
                                        endMs = endMs,
                                        label = item.label?.trim()?.take(120)?.ifEmpty { null },
                                        addedAt = item.addedAt.coerceAtLeast(0L),
                                    )
                                }
                                .mapIndexed { idx, item -> item.copy(position = idx) }
                        if (resolvedItems.isNotEmpty() || pl.items.isEmpty()) {
                            library.dao.putPlaylist(
                                PlaylistEntity(
                                    id = playlistId,
                                    name = cleanName,
                                    createdAt = pl.createdAt.coerceAtLeast(0L),
                                    updatedAt = pl.updatedAt.coerceAtLeast(0L),
                                ),
                            )
                            library.dao.deletePlaylistItemsForPlaylist(playlistId)
                            if (resolvedItems.isNotEmpty()) {
                                resolvedItems.chunked(500).forEach {
                                    library.dao.putPlaylistItems(it)
                                }
                            }
                            restoredPlaylists++
                        }
                    }

                    remappedSleepAnchor =
                        snapshot.sleepStartAnchor?.let { anchor ->
                            val targetWork = resolveWork(anchor.workId, null)
                            val targetTrackId = targetWork?.let {
                                resolveTrackId(it.id, anchor.trackId, null)
                            }
                            if (targetWork != null && targetTrackId != null) {
                                anchor.copy(
                                    workId = targetWork.id,
                                    trackId = targetTrackId,
                                    positionMs = anchor.positionMs.coerceAtLeast(0L),
                                )
                            } else null
                        }
                }
                BackupRestoreSummary(
                    restoredWorks,
                    restoredProgress,
                    restoredBookmarks,
                    restoredPlaylists,
                )
            }
        settingsStore.restoreBackup(
            settings = snapshot.settings,
            deviceProfiles = snapshot.deviceAudioProfiles,
            sleepAnchor = remappedSleepAnchor,
        )
        return summary
    }
}

class AutoBackupWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = (applicationContext as WhispApp).graph
        val targetUri = graph.settings.settingsUpdates.first().autoBackupUri
        if (targetUri.isBlank()) return Result.success()
        return try {
            LibraryBackup.writeToUri(applicationContext, targetUri, graph.library, graph.settings)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount >= 2) Result.failure() else Result.retry()
        }
    }
}
