// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

/**
 * Unified library synchronization & online catalog ingestion facade:
 * - Scans Local / SMB / NFS / WebDAV / ASMR.ONE / DLsite sources without scan-time duration I/O
 * - Delegates atomic merges, DLsite sync, and ASMR.ONE mirror/catalog operations to focused helpers
 * - Handles source removal and online work deletion
 */
@androidx.annotation.OptIn(UnstableApi::class)
class LibrarySync(
    private val context: Context,
    private val library: LibraryStore,
    private val sources: SourceRegistry,
    private val media: MediaSourceRouting,
    private val offline: OfflineStore,
    private val images: WhispImages,
    private val messages: MutableSharedFlow<String>,
    private val detachTracks: (Set<String>) -> Unit,
    private val onSourceRemoved: (String) -> Unit = {},
) {
    private val merger = LibraryWorkMerger(library, media, offline)
    private val dlsiteSync = DlsiteLibrarySync(library, sources, images, merger, detachTracks)
    private val asmrSync = AsmrLibrarySync(library, sources, messages, merger, detachTracks)

    val busy = MutableStateFlow<Set<String>>(emptySet())
    internal val scanOwners = ConcurrentHashMap<String, Any>()
    private val sourceLocks = KeyedMutex<String>()

    internal var officialMirrorCandidates: List<String>
        get() = asmrSync.officialMirrorCandidates
        set(value) {
            asmrSync.officialMirrorCandidates = value
        }

    fun scheduleScan(id: String, force: Boolean = false) {
        if (!force && id in busy.value) return
        val request =
            OneTimeWorkRequestBuilder<ScanWorker>()
                .setInputData(workDataOf("sourceId" to id))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("scan-$id", ExistingWorkPolicy.REPLACE, request)
    }

    suspend fun scan(id: String) {
        val source = library.dao.source(id) ?: return
        val owner = Any()
        synchronized(scanOwners) {
            scanOwners[id] = owner
            busy.update { it + id }
        }
        var dlsiteClient: DlsiteAccountClient? = null
        val startTime = SystemClock.elapsedRealtime()
        try {
            Log.i("WhispScan", "Started ${source.kind} scan")
            when (source.kindType) {
                SourceKind.DLSITE -> {
                    val activeClient =
                        sourceLocks.withLock(id) {
                            val client = sources.dlsiteAccount(source.id)
                            dlsiteClient = client
                            dlsiteSync.syncPurchases(
                                source.id,
                                full = false,
                                client = client,
                                enrich = false,
                            )
                            client
                        }
                    dlsiteSync.enrichCatalog(source.id, activeClient)
                    return
                }
                SourceKind.ASMRONE -> {
                    sourceLocks.withLock(id) {
                        val workIds = library.dao.sourceWorkIds(source.id)
                        val worksById =
                            chunkedQuery(workIds) { library.dao.worksByIds(it) }
                                .associateBy {
                                    it.id
                                }
                        var failed = 0
                        var lastFailure: Exception? = null
                        for (workId in workIds) {
                            currentCoroutineContext().ensureActive()
                            val asmrId =
                                worksById[workId]?.rj?.removePrefix("RJ")?.toLongOrNull()
                                    ?: continue
                            try {
                                importAsmrWork(source.id, asmrId, existingOnly = true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failed++
                                lastFailure = e
                            }
                        }
                        if (workIds.isNotEmpty() && failed == workIds.size && lastFailure != null) {
                            throw lastFailure
                        }
                        library.database.withTransaction {
                            library.dao.source(source.id)?.let {
                                val partialError =
                                    if (failed > 0) "有 $failed 部作品刷新失败，其余已更新" else null
                                library.dao.putSource(
                                    it.copy(
                                        lastScan = System.currentTimeMillis(),
                                        error = partialError,
                                    ),
                                )
                            }
                        }
                        if (failed > 0) {
                            messages.tryEmit("ASMR.ONE：有 $failed 部作品刷新失败，其余已更新")
                        }
                    }
                    return
                }
                else -> Unit
            }
            val indexed = run {
                val entries = sources.walk(source)
                val built = LibraryIndexer.index(entries, id, origin = source.kind)
                Log.i(
                    "WhispScan",
                    "Listed ${entries.size} files; indexed ${built.works.size} works, ${built.tracks.size} tracks",
                )
                built
            }
            require(
                indexed.tracks.isNotEmpty() ||
                    source.lastScan > 0 ||
                    library.dao.sourceWorkIds(id).isNotEmpty(),
            ) {
                "目录中未找到音频，请检查来源目录"
            }
            currentCoroutineContext().ensureActive()
            val obsoleteTracks = mutableListOf<String>()
            val purgedMissingAssets = mutableListOf<Pair<String, Set<String>>>()
            val generation = System.currentTimeMillis()
            sourceLocks.withLock(id) {
                val existingIds = library.dao.sourceWorkIds(id)
                val lockIds = (existingIds + indexed.works.map { it.id }).distinct()
                library.withWorkLocks(lockIds) {
                    library.database.withTransaction {
                        if (scanOwners[id] !== owner) throw CancellationException("扫描已被替换")
                        val latestSource = library.dao.source(id) ?: throw IOException("来源已移除")
                        val pendingRemoved = offline.pendingRemovedSnapshot()
                        val completedDownloads = media.snapshotCompletedDownloads() - pendingRemoved
                        val offlineFiles = library.offlineDir.list()?.toHashSet().orEmpty()
                        val customArtworkFiles =
                            library.customArtworkDir.list()?.toHashSet().orEmpty()
                        val existingSourceWorks = library.dao.sourceWorks(id)
                        val incomingIds = indexed.works.mapTo(HashSet()) { it.id }
                        val tracksByWork = indexed.tracks.groupBy { it.workId }
                        val attachmentsByWork = indexed.attachments.groupBy { it.workId }
                        val deletedWorkAssets = mutableListOf<Pair<String, Set<String>>>()
                        // Merge incoming works in bounded chunks to cap peak heap on large
                        // libraries.
                        for (workChunk in indexed.works.chunked(200)) {
                            val chunkIds = workChunk.map { it.id }
                            val existingWorksById =
                                library.dao.worksByIds(chunkIds).associateBy { it.id }
                            val existingTracksByWork =
                                library.dao.tracksForWorks(chunkIds).groupBy { it.workId }
                            val existingAttachmentsByWork =
                                library.dao.attachmentsForWorks(chunkIds).groupBy { it.workId }
                            val worksToUpsert = ArrayList<WorkEntity>(workChunk.size)
                            val tracksToUpsert = mutableListOf<TrackEntity>()
                            val attachmentsToUpsert = mutableListOf<AttachmentEntity>()
                            val tracksToDelete = mutableListOf<String>()
                            val attachmentsToDelete = mutableListOf<String>()
                            for (work in workChunk) {
                                val oldWork = existingWorksById[work.id]
                                val oldTracks = existingTracksByWork[work.id].orEmpty()
                                val oldAttachments = existingAttachmentsByWork[work.id].orEmpty()
                                val oldDetail = oldWork?.let {
                                    WorkDetails(it, oldTracks, oldAttachments)
                                }
                                val plan =
                                    merger.planWorkMerge(
                                        old = oldDetail,
                                        freshWork = work,
                                        tracks = tracksByWork[work.id].orEmpty(),
                                        attachments = attachmentsByWork[work.id].orEmpty(),
                                        preserveAnyLocalTitle = true,
                                        completedDownloads = completedDownloads,
                                        offlineFiles = offlineFiles,
                                        customArtworkFiles = customArtworkFiles,
                                    )
                                // Diff against stored entities so unchanged rescans avoid tens of
                                // thousands of SQLite writes and FTS4 inverted-index trigger
                                // rebuilds.
                                if (plan.work != oldWork) {
                                    worksToUpsert += plan.work
                                }
                                if (oldTracks.isEmpty()) {
                                    tracksToUpsert += plan.tracks
                                } else {
                                    val oldTracksById = oldTracks.associateBy { it.id }
                                    for (t in plan.tracks) {
                                        if (oldTracksById[t.id] != t) tracksToUpsert += t
                                    }
                                }
                                if (oldAttachments.isEmpty()) {
                                    attachmentsToUpsert += plan.attachments
                                } else {
                                    val oldAttachmentsById = oldAttachments.associateBy { it.id }
                                    for (a in plan.attachments) {
                                        if (oldAttachmentsById[a.id] != a) attachmentsToUpsert += a
                                    }
                                }
                                tracksToDelete += plan.obsoleteTracks
                                attachmentsToDelete += plan.staleAttachments
                                obsoleteTracks += plan.obsoleteTracks
                            }
                            tracksToDelete.chunked(500).forEach { chunk ->
                                library.dao.deleteProgressForTracks(chunk)
                                library.dao.deleteBookmarksForTracks(chunk)
                                library.dao.deleteTracks(chunk)
                            }
                            attachmentsToDelete.chunked(500).forEach { chunk ->
                                library.dao.clearPrimarySubtitleRefs(chunk)
                                library.dao.clearSecondarySubtitleRefs(chunk)
                                library.dao.clearTrackSubtitleRefs(chunk)
                                library.dao.clearTrackScriptRefs(chunk)
                                library.dao.deleteAttachments(chunk)
                            }
                            if (worksToUpsert.isNotEmpty()) library.dao.putWorks(worksToUpsert)
                            tracksToUpsert.chunked(500).forEach { library.dao.putTracks(it) }
                            attachmentsToUpsert.chunked(500).forEach {
                                library.dao.putAttachments(it)
                            }
                        }
                        // Reclaim tracks/works removed from this source unless pinned offline.
                        val missingWorks = existingSourceWorks.filter { it.id !in incomingIds }
                        reclaimDetachedWorksInTx(
                            works = missingWorks,
                            completedDownloads = completedDownloads,
                            offlineFiles = offlineFiles,
                            customArtworkFiles = customArtworkFiles,
                            obsoleteTracksOut = obsoleteTracks,
                            deletedWorkAssetsOut = deletedWorkAssets,
                        )
                        library.dao.putSource(
                            latestSource.copy(lastScan = generation, error = null),
                        )
                        purgedMissingAssets.addAll(deletedWorkAssets)
                    }
                    withContext(NonCancellable) {
                        if (obsoleteTracks.isNotEmpty()) {
                            withContext(Dispatchers.Main.immediate) {
                                detachTracks(obsoleteTracks.toSet())
                            }
                        }
                        merger.removeObsoleteDownloads(obsoleteTracks)
                        if (purgedMissingAssets.isNotEmpty()) {
                            images.purgeBatch(purgedMissingAssets)
                        }
                        library.clearResumeWorkCache()
                        library.storageChanged()
                    }
                }
            }
            Log.i("WhispScan", "Scan completed in ${SystemClock.elapsedRealtime() - startTime} ms")
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (scanOwners[id] !== owner)
                throw CancellationException("扫描已被替换").apply { initCause(error) }
            suspend fun reportError() {
                library.database.withTransaction {
                    if (scanOwners[id] !== owner)
                        throw CancellationException("扫描已被替换").apply { initCause(error) }
                    library.dao.source(id)?.let { latest ->
                        val rootMatches =
                            latest.root == source.root ||
                                (source.kindType == SourceKind.ASMRONE &&
                                    asmrSync.isSameMirrorCluster(latest.root, source.root))
                        if (
                            latest.kind == source.kind &&
                                rootMatches &&
                                latest.username == source.username &&
                                (dlsiteClient != null || latest.secret == source.secret)
                        ) {
                            library.dao.updateSourceError(id, error.message ?: "来源不可用")
                            messages.tryEmit("${latest.name}：${error.message ?: "扫描失败"}")
                        }
                    }
                }
            }
            if (source.kindType == SourceKind.DLSITE) {
                sources.dlsiteCookieWrites.withLock {
                    dlsiteClient?.let { sources.requireDlsiteClient(id, it) }
                    reportError()
                }
            } else reportError()
            Log.w("WhispScan", "Scan failed: ${error.javaClass.simpleName}")
            throw error
        } finally {
            synchronized(scanOwners) {
                if (scanOwners[id] === owner) {
                    scanOwners.remove(id)
                    busy.update { it - id }
                }
            }
        }
    }

    suspend fun syncDlsitePurchases(
        sourceId: String,
        full: Boolean = false,
        client: DlsiteAccountClient? = null,
    ) = dlsiteSync.syncPurchases(sourceId, full, client)

    suspend fun importDlsiteWork(
        sourceId: String,
        workno: String,
        refresh: Boolean = false,
    ): WorkDetails = dlsiteSync.importWork(sourceId, workno, refresh)

    suspend fun updateDlsiteMetadata(id: String, client: DlsiteClient = sources.dlsite) =
        dlsiteSync.updateMetadata(id, client)

    suspend fun asmrPage(query: AsmrQuery, page: Int): AsmrPage = asmrSync.page(query, page)

    suspend fun asmrWorkReviewState(sourceId: String, workId: Long): AsmrReviewState =
        asmrSync.workReviewState(sourceId, workId)

    suspend fun submitAsmrReview(
        sourceId: String,
        workId: Long,
        progress: String?,
        rating: Int?,
        reviewText: String?,
        previousRating: Int? = null,
        previousReviewText: String? = null,
    ): AsmrReviewState =
        asmrSync.submitReview(
            sourceId = sourceId,
            workId = workId,
            progress = progress,
            rating = rating,
            reviewText = reviewText,
            previousRating = previousRating,
            previousReviewText = previousReviewText,
        )

    suspend fun deleteAsmrReview(sourceId: String, workId: Long) =
        asmrSync.deleteReview(sourceId, workId)

    suspend fun asmrPlaylists(sourceId: String): List<AsmrPlaylist> = asmrSync.playlists(sourceId)

    suspend fun addWorkToAsmrPlaylist(sourceId: String, playlistId: String, rjCode: String) =
        asmrSync.addWorkToPlaylist(sourceId, playlistId, rjCode)

    suspend fun removeWorkFromAsmrPlaylist(sourceId: String, playlistId: String, workId: Long) =
        asmrSync.removeWorkFromPlaylist(sourceId, playlistId, workId)

    suspend fun previewAsmrWork(
        sourceId: String,
        id: Long,
        metadataClient: DlsiteClient = sources.dlsite,
    ): AsmrPreview = asmrSync.previewWork(sourceId, id, metadataClient)

    suspend fun addAsmrPreview(preview: AsmrPreview): String = asmrSync.addPreview(preview)

    suspend fun importAsmrWork(
        sourceId: String,
        id: Long,
        metadataClient: DlsiteClient = sources.dlsite,
        existingOnly: Boolean = false,
    ): String = asmrSync.importWork(sourceId, id, metadataClient, existingOnly)

    suspend fun removeOnlineWork(id: String) {
        WorkManager.getInstance(context).cancelUniqueWork("attachments-$id")
        library.withWorkLock(id) {
            withContext(Dispatchers.IO + NonCancellable) {
                val detail = library.dao.details(id) ?: return@withContext
                require(detail.work.isRemovableOnline) { "作品类型不支持此操作" }
                val trackIds = detail.tracks.map { it.id }.toSet()
                withContext(Dispatchers.Main.immediate) { detachTracks(trackIds) }
                library.flushPlaybackProgress()
                val assets =
                    (trackIds +
                            detail.attachments.map { it.id } +
                            listOfNotNull(detail.work.coverId))
                        .toSet()
                // Room ForeignKey CASCADE cleans tracks, attachments, progress, bookmarks,
                // dlsite_metadata.
                library.dao.deleteWork(id)
                detail.tracks.forEach {
                    offline.removeTrackDownload(it.id)
                    media.streamingCache.removeResource(it.id)
                }
                images.purgeWorkAssets(id, assets)
                library.invalidateResumeWork(id)
                library.storageChanged()
            }
        }
    }

    private suspend fun reclaimDetachedWorksInTx(
        works: List<WorkEntity>,
        completedDownloads: Set<String>,
        offlineFiles: Set<String>,
        customArtworkFiles: Set<String>,
        obsoleteTracksOut: MutableList<String>,
        deletedWorkAssetsOut: MutableList<Pair<String, Set<String>>>,
    ) {
        if (works.isEmpty()) return
        for (chunk in works.chunked(200)) {
            val chunkIds = chunk.map { it.id }
            val tracksByWork = library.dao.tracksForWorks(chunkIds).groupBy { it.workId }
            val attachmentsByWork = library.dao.attachmentsForWorks(chunkIds).groupBy { it.workId }
            val worksToUpsert = mutableListOf<WorkEntity>()
            val tracksToDelete = mutableListOf<String>()
            val attachmentsToDelete = mutableListOf<String>()
            for (work in chunk) {
                val oldTracks = tracksByWork[work.id].orEmpty()
                val oldAttachments = attachmentsByWork[work.id].orEmpty()
                val keepTracks = oldTracks.filter {
                    it.id in completedDownloads || it.id in offlineFiles
                }
                val keepTrackIds = keepTracks.mapTo(HashSet()) { it.id }
                val removedTracks = oldTracks.map { it.id }.filter { it !in keepTrackIds }
                tracksToDelete += removedTracks
                obsoleteTracksOut += removedTracks
                val removedAttachments =
                    oldAttachments.filter { it.id !in offlineFiles }.map { it.id }
                attachmentsToDelete += removedAttachments
                val keepOfflineAttachments =
                    work.offlineAttachments &&
                        keepTracks.isNotEmpty() &&
                        removedAttachments.isEmpty() &&
                        (work.coverId == null ||
                            work.coverId in offlineFiles ||
                            work.coverId in customArtworkFiles)
                if (keepTracks.isEmpty()) {
                    val assets =
                        (oldTracks.map { it.id } +
                                oldAttachments.map { it.id } +
                                listOfNotNull(work.coverId))
                            .toSet()
                    library.dao.deleteWork(work.id)
                    deletedWorkAssetsOut += work.id to assets
                } else {
                    worksToUpsert +=
                        work.copy(
                            sourceId = null,
                            offlineAttachments = keepOfflineAttachments,
                        )
                }
            }
            tracksToDelete.chunked(500).forEach { batch ->
                library.dao.deleteProgressForTracks(batch)
                library.dao.deleteBookmarksForTracks(batch)
                library.dao.deleteTracks(batch)
            }
            attachmentsToDelete.chunked(500).forEach { batch ->
                library.dao.clearPrimarySubtitleRefs(batch)
                library.dao.clearSecondarySubtitleRefs(batch)
                library.dao.clearTrackSubtitleRefs(batch)
                library.dao.clearTrackScriptRefs(batch)
                library.dao.deleteAttachments(batch)
            }
            if (worksToUpsert.isNotEmpty()) library.dao.putWorks(worksToUpsert)
        }
    }

    suspend fun removeSource(id: String) =
        withContext(Dispatchers.IO + NonCancellable) {
            // Cancel running scans and invalidate active scan ownership before waiting on
            // sourceLocks so removing a source never blocks behind long-running network scans.
            WorkManager.getInstance(context).cancelUniqueWork("scan-$id")
            synchronized(scanOwners) {
                scanOwners.remove(id)
                busy.update { it - id }
            }
            sourceLocks.withLock(id) {
                WorkManager.getInstance(context).cancelUniqueWork("scan-$id")
                val existingSource = library.dao.source(id)
                val affectedWorks = library.dao.sourceWorks(id)
                val affectedIds = affectedWorks.mapTo(LinkedHashSet()) { it.id }
                val tracksByWork =
                    chunkedQuery(affectedIds) { library.dao.tracksForWorks(it) }
                        .groupBy { it.workId }
                val completedDownloads =
                    media.snapshotCompletedDownloads() - offline.pendingRemovedSnapshot()
                val tracksToDetach = mutableSetOf<String>()
                for (workId in affectedIds) {
                    WorkManager.getInstance(context).cancelUniqueWork("attachments-$workId")
                    for (track in tracksByWork[workId].orEmpty()) {
                        media.streamingCache.removeResource(track.id)
                        if (
                            track.id !in completedDownloads && library.offlineFile(track.id) == null
                        ) {
                            offline.removeTrackDownload(track.id)
                            tracksToDetach += track.id
                        }
                    }
                }
                if (tracksToDetach.isNotEmpty()) {
                    withContext(Dispatchers.Main.immediate) { detachTracks(tracksToDetach) }
                }
                val purgedWorkAssets = mutableListOf<Pair<String, Set<String>>>()
                val lateObsoleteTracks = mutableListOf<String>()
                sources.evictSource(id)
                // Hold per-work locks across DB removal and asset purging so concurrent
                // OfflineStore
                // mutations (downloadAttachments / importExternalSubtitle / setCover) cannot race.
                val lockIds = (affectedIds + library.dao.sourceWorkIds(id)).distinct()
                library.withWorkLocks(lockIds) {
                    sources.dlsiteCookieWrites.withLock {
                        val offlineFiles = library.offlineDir.list()?.toHashSet().orEmpty()
                        val customArtworkFiles =
                            library.customArtworkDir.list()?.toHashSet().orEmpty()
                        val currentCompleted =
                            media.snapshotCompletedDownloads() - offline.pendingRemovedSnapshot()
                        library.database.withTransaction {
                            val currentSourceWorks = library.dao.sourceWorks(id)
                            val allIds = (affectedIds + currentSourceWorks.map { it.id }).distinct()
                            val latestWorks = chunkedQuery(allIds) { library.dao.worksByIds(it) }
                            reclaimDetachedWorksInTx(
                                works = latestWorks,
                                completedDownloads = currentCompleted,
                                offlineFiles = offlineFiles,
                                customArtworkFiles = customArtworkFiles,
                                obsoleteTracksOut = lateObsoleteTracks,
                                deletedWorkAssetsOut = purgedWorkAssets,
                            )
                            // CASCADE drops purchases; surviving offline works were already
                            // detached.
                            library.dao.deleteSource(id)
                        }
                    }
                    val uniqueLateTracks = lateObsoleteTracks.toSet()
                    uniqueLateTracks.forEach { trackId ->
                        media.streamingCache.removeResource(trackId)
                        if (trackId !in tracksToDetach) {
                            offline.removeTrackDownload(trackId)
                        }
                    }
                    if (purgedWorkAssets.isNotEmpty()) {
                        images.purgeBatch(purgedWorkAssets)
                    }
                }
                val uniqueLateTracks = lateObsoleteTracks.toSet()
                if (uniqueLateTracks.isNotEmpty()) {
                    withContext(Dispatchers.Main.immediate) { detachTracks(uniqueLateTracks) }
                }
                library.evictDlsitePurchases(id)
                library.clearResumeWorkCache()
                if (
                    existingSource?.kindType == SourceKind.LOCAL && existingSource.root.isNotBlank()
                ) {
                    val stillUsed =
                        library.dao.sources().any {
                            it.kindType == SourceKind.LOCAL && it.root == existingSource.root
                        }
                    if (!stillUsed) {
                        try {
                            context.contentResolver.releasePersistableUriPermission(
                                existingSource.root.toUri(),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        } catch (_: Exception) {}
                    }
                }
                onSourceRemoved(id)
                library.storageChanged()
            }
        }
}
