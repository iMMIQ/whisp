// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.room.withTransaction
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.whisp.WhispApp
import app.whisp.playback.OfflineService
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString

/**
 * Offline downloads (whole work, edition/section, or single track), attachment persistence,
 * external/cross-source subtitle import, and custom cover assignment.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class OfflineStore(
    private val context: Context,
    private val library: LibraryStore,
    private val media: MediaSourceRouting,
    private val images: WhispImages,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val detachTracks: (Set<String>) -> Unit = {},
) {
    companion object {
        internal const val REMOTE_ATTACHMENTS_TAG = "whisp-attachments-remote"
        private const val WORK_ID_TAG_PREFIX = "work:"

        internal fun attachmentWorkConstraints(
            isRemoteOrigin: Boolean,
            wifiOnlyDownloads: Boolean,
        ): Constraints =
            Constraints.Builder()
                .setRequiresStorageNotLow(true)
                .apply {
                    if (isRemoteOrigin) {
                        setRequiredNetworkType(
                            if (wifiOnlyDownloads) NetworkType.UNMETERED else NetworkType.CONNECTED,
                        )
                    }
                }
                .build()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingLock = Any()
    private val pendingRemovedDownloads = ConcurrentHashMap.newKeySet<String>()
    private val pendingAddedDownloads = ConcurrentHashMap.newKeySet<String>()
    private val inFlightRemovals = HashMap<String, Int>()
    private val ignoreNextRemovalForAdd = HashMap<String, Int>()

    init {
        media.addOnDownloadChangedListener { id ->
            synchronized(pendingLock) {
                if ((ignoreNextRemovalForAdd[id] ?: 0) == 0) {
                    pendingAddedDownloads.remove(id)
                }
            }
        }
        media.addOnDownloadRemovedListener { id ->
            synchronized(pendingLock) {
                val remainingRemovals = (inFlightRemovals[id] ?: 0) - 1
                if (remainingRemovals > 0) {
                    inFlightRemovals[id] = remainingRemovals
                } else {
                    inFlightRemovals.remove(id)
                    pendingRemovedDownloads.remove(id)
                }
                val ignored = ignoreNextRemovalForAdd[id] ?: 0
                if (ignored > 0) {
                    if (ignored > 1) ignoreNextRemovalForAdd[id] = ignored - 1
                    else ignoreNextRemovalForAdd.remove(id)
                } else {
                    pendingAddedDownloads.remove(id)
                }
            }
        }
    }

    internal fun pendingRemovedSnapshot(): Set<String> =
        synchronized(pendingLock) { pendingRemovedDownloads.toSet() }

    private fun pendingAddedSnapshot(): Set<String> =
        synchronized(pendingLock) { pendingAddedDownloads.toSet() }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    private suspend fun withWork(id: String, block: suspend (WorkDetails) -> Unit) {
        library.withWorkLock(id) {
            val detail = library.dao.details(id) ?: return@withWorkLock
            block(detail)
        }
    }

    /**
     * Mutates the in-process [DownloadManager] directly so background cleanups (e.g. ScanWorker)
     * never fail with ForegroundServiceStartNotAllowedException on API 26–36.
     */
    internal suspend fun removeTrackDownloadsNow(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val wasPendingMap = HashMap<String, Boolean>(ids.size)
        synchronized(pendingLock) {
            for (id in ids) {
                val wasPendingAdd = pendingAddedDownloads.remove(id)
                ignoreNextRemovalForAdd.remove(id)
                val known =
                    wasPendingAdd ||
                        id in media.downloads.value ||
                        id in media.completedDownloads.value
                if (known) pendingRemovedDownloads.add(id)
                wasPendingMap[id] = wasPendingAdd
            }
        }
        withContext(Dispatchers.Main.immediate) {
            for (id in ids) {
                val shouldRemove =
                    wasPendingMap[id] == true ||
                        media.downloadManager.currentDownloads.any { it.request.id == id } ||
                        runCatching { media.downloadManager.downloadIndex.getDownload(id) != null }
                            .getOrDefault(false)
                if (shouldRemove) {
                    synchronized(pendingLock) {
                        pendingAddedDownloads.remove(id)
                        ignoreNextRemovalForAdd.remove(id)
                        pendingRemovedDownloads.add(id)
                        inFlightRemovals[id] = (inFlightRemovals[id] ?: 0) + 1
                    }
                    media.downloadManager.removeDownload(id)
                } else {
                    synchronized(pendingLock) {
                        if ((inFlightRemovals[id] ?: 0) == 0) {
                            pendingRemovedDownloads.remove(id)
                        }
                    }
                }
            }
        }
    }

    fun removeTrackDownload(id: String) {
        val wasPendingAdd =
            synchronized(pendingLock) {
                val was = pendingAddedDownloads.remove(id)
                ignoreNextRemovalForAdd.remove(id)
                val known =
                    was || id in media.downloads.value || id in media.completedDownloads.value
                if (known) pendingRemovedDownloads.add(id)
                was
            }
        onMain {
            val shouldRemove =
                wasPendingAdd ||
                    media.downloadManager.currentDownloads.any { it.request.id == id } ||
                    runCatching { media.downloadManager.downloadIndex.getDownload(id) != null }
                        .getOrDefault(false)
            if (shouldRemove) {
                synchronized(pendingLock) {
                    pendingAddedDownloads.remove(id)
                    ignoreNextRemovalForAdd.remove(id)
                    pendingRemovedDownloads.add(id)
                    inFlightRemovals[id] = (inFlightRemovals[id] ?: 0) + 1
                }
                media.downloadManager.removeDownload(id)
            } else {
                synchronized(pendingLock) {
                    if ((inFlightRemovals[id] ?: 0) == 0) {
                        pendingRemovedDownloads.remove(id)
                    }
                }
            }
        }
    }

    fun resumeDownloads() {
        runCatching {
            DownloadService.sendResumeDownloads(context, OfflineService::class.java, true)
        }
            .onFailure { onMain { media.downloadManager.resumeDownloads() } }
    }

    fun pauseDownloads() {
        onMain { media.downloadManager.pauseDownloads() }
    }

    suspend fun downloadWork(id: String) = downloadTracks(id, null)

    private fun enqueueAttachmentsWork(
        id: String,
        isRemoteOrigin: Boolean,
        replace: Boolean = true,
    ) {
        val constraints =
            attachmentWorkConstraints(
                isRemoteOrigin = isRemoteOrigin,
                wifiOnlyDownloads = media.isWifiOnlyDownloads,
            )
        val requestBuilder =
            OneTimeWorkRequestBuilder<AttachmentsWorker>()
                .setInputData(workDataOf("workId" to id))
                .setConstraints(constraints)
                .addTag("$WORK_ID_TAG_PREFIX$id")
        if (isRemoteOrigin) requestBuilder.addTag(REMOTE_ATTACHMENTS_TAG)
        try {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    "attachments-$id",
                    if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                    requestBuilder.build(),
                )
        } catch (_: IllegalStateException) {}
    }

    suspend fun retryAttachments(id: String) =
        withContext(ioDispatcher) {
            library.withWorkLock(id) {
                val detail = library.dao.details(id) ?: throw IllegalStateException("作品已移除")
                val sourceId =
                    detail.work.sourceId ?: throw IllegalArgumentException("作品来源已移除，无法重试附件下载")
                val sourceKind = library.dao.source(sourceId)?.kindType ?: detail.work.originKind
                enqueueAttachmentsWork(
                    id = id,
                    isRemoteOrigin = sourceKind != SourceKind.LOCAL,
                    replace = true,
                )
            }
        }

    suspend fun refreshRemoteAttachmentConstraints() =
        withContext(ioDispatcher) {
            val infos =
                try {
                    WorkManager.getInstance(context).getWorkInfosByTag(REMOTE_ATTACHMENTS_TAG).get()
                } catch (_: Exception) {
                    return@withContext
                }
            for (info in infos) {
                if (
                    info.state == androidx.work.WorkInfo.State.ENQUEUED ||
                        info.state == androidx.work.WorkInfo.State.BLOCKED
                ) {
                    val workId =
                        info.tags
                            .firstOrNull { it.startsWith(WORK_ID_TAG_PREFIX) }
                            ?.removePrefix(WORK_ID_TAG_PREFIX)
                            ?.takeIf(String::isNotBlank) ?: continue
                    enqueueAttachmentsWork(workId, isRemoteOrigin = true, replace = true)
                }
            }
        }

    /**
     * Downloads either all tracks ([trackIds] == null) or a chosen subset (e.g. MP3 edition only or
     * a single track) along with the work's cover and subtitle/script attachments.
     */
    suspend fun downloadTracks(id: String, trackIds: Collection<String>?) =
        library.withWorkLock(id) {
            val detail = library.dao.details(id) ?: throw IllegalStateException("作品已移除")
            require(detail.work.sourceId != null) { "作品来源已移除，无法离线下载" }
            val targets =
                if (trackIds == null) detail.tracks
                else {
                    val wanted = trackIds.toSet()
                    detail.tracks.filter { it.id in wanted }
                }
            require(targets.isNotEmpty()) { "作品没有可下载音轨" }
            val alreadyCompleted = media.snapshotCompletedDownloads() - pendingRemovedSnapshot()
            val toDownload = targets.filterNot {
                it.id in alreadyCompleted || library.offlineFile(it.id) != null
            }
            val requests =
                if (toDownload.isNotEmpty()) {
                    val resolvedUris =
                        library.resolveTrackUris(toDownload, detail.work, ignoreCompleted = true)
                    toDownload.map { track ->
                        val uri =
                            resolvedUris[track.id]
                                ?: library.resolveTrackUri(
                                    track,
                                    detail.work,
                                    ignoreCompleted = true,
                                )
                        DownloadRequest.Builder(track.id, uri.toUri())
                            .setMimeType(MediaFormats.videoMimeType(track.fileName))
                            .setCustomCacheKey(track.id)
                            .build()
                    }
                } else {
                    emptyList()
                }
            val sourceKind =
                if (requests.isNotEmpty() || !detail.work.offlineAttachments) {
                    library.dao.source(detail.work.sourceId)?.kindType ?: detail.work.originKind
                } else {
                    null
                }
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                if (requests.isNotEmpty()) {
                    withContext(Dispatchers.Main.immediate) {
                        synchronized(pendingLock) {
                            for (request in requests) {
                                pendingRemovedDownloads.remove(request.id)
                                pendingAddedDownloads.add(request.id)
                                val activeRemovals = inFlightRemovals[request.id] ?: 0
                                if (activeRemovals > 0) {
                                    ignoreNextRemovalForAdd[request.id] = activeRemovals
                                } else {
                                    ignoreNextRemovalForAdd.remove(request.id)
                                }
                            }
                        }
                        for (request in requests) {
                            media.downloadManager.addDownload(request)
                        }
                    }
                    resumeDownloads()
                }
                if (sourceKind != null) {
                    enqueueAttachmentsWork(
                        id = id,
                        isRemoteOrigin = sourceKind != SourceKind.LOCAL,
                        replace = true,
                    )
                }
            }
        }

    suspend fun removeTrackOffline(workId: String, trackId: String) =
        withContext(ioDispatcher + NonCancellable) {
            withWork(workId) { detail ->
                removeTrackDownloadsNow(listOf(trackId))
                File(library.offlineDir, trackId).delete()
                val activeOrCompletedIds =
                    (media.snapshotActiveOrCompletedDownloadIds() + pendingAddedSnapshot()) -
                        pendingRemovedSnapshot()
                val remainingOffline =
                    detail.tracks.any {
                        it.id != trackId &&
                            (it.id in activeOrCompletedIds || library.offlineFile(it.id) != null)
                    }
                if (detail.work.sourceId == null) {
                    withContext(Dispatchers.Main.immediate) { detachTracks(setOf(trackId)) }
                }
                if (!remainingOffline) {
                    try {
                        WorkManager.getInstance(context).cancelUniqueWork("attachments-$workId")
                    } catch (_: IllegalStateException) {}
                    library.dao.attachmentsReady(workId, false)
                    detail.attachments
                        .filterNot {
                            it.relativePath.startsWith("_external/") ||
                                it.relativePath.startsWith("_linked/")
                        }
                        .forEach { File(library.offlineDir, it.id).delete() }
                    detail.work.coverId?.let {
                        if (!library.dao.otherOfflineCover(it, workId)) {
                            File(library.offlineDir, it).delete()
                        }
                    }
                    if (detail.work.sourceId == null) {
                        detail.attachments.forEach { File(library.offlineDir, it.id).delete() }
                        val trackIds = detail.tracks.map { it.id }.toSet()
                        if (trackIds.isNotEmpty()) {
                            withContext(Dispatchers.Main.immediate) { detachTracks(trackIds) }
                        }
                        library.dao.deleteWork(workId)
                        images.purgeWorkAssets(
                            workId,
                            (trackIds +
                                    detail.attachments.map { it.id } +
                                    listOfNotNull(detail.work.coverId))
                                .toSet(),
                        )
                        library.invalidateResumeWork(workId)
                    }
                } else if (detail.work.sourceId == null) {
                    library.database.withTransaction {
                        library.dao.deleteProgressForTracks(listOf(trackId))
                        library.dao.deleteBookmarksForTracks(listOf(trackId))
                        library.dao.deleteTracks(listOf(trackId))
                    }
                }
                library.storageChanged()
            }
        }

    suspend fun downloadAttachments(id: String, requireTrackedDownload: Boolean = false) =
        withWork(id) { detail ->
            fun hasTrackedOffline(): Boolean {
                val activeOrCompleted =
                    (media.snapshotActiveOrCompletedDownloadIds() + pendingAddedSnapshot()) -
                        pendingRemovedSnapshot()
                return detail.tracks.any {
                    it.id in activeOrCompleted || library.offlineFile(it.id) != null
                }
            }
            if (requireTrackedDownload && !hasTrackedOffline()) {
                library.dao.attachmentsReady(id, false)
                return@withWork
            }
            detail.attachments.forEach { attachment ->
                currentCoroutineContext().ensureActive()
                if (library.offlineFile(attachment.id) == null) {
                    atomicStream(File(library.offlineDir, attachment.id)) { sink ->
                        library.streamAssetToSink(attachment.id, sink, 64 * 1024 * 1024)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            detail.work.coverId?.let { cover ->
                val target = File(library.offlineDir, cover)
                if (!target.isFile) {
                    val custom = File(library.customArtworkDir, cover).takeIf { it.isFile }
                    if (custom != null) {
                        atomicFile(target, custom.readBytes())
                    } else {
                        atomicStream(target) { sink ->
                            library.streamAssetToSink(cover, sink, 16 * 1024 * 1024)
                        }
                    }
                }
            }
            if (requireTrackedDownload && !hasTrackedOffline()) {
                library.dao.attachmentsReady(id, false)
                detail.attachments
                    .filterNot {
                        it.relativePath.startsWith("_external/") ||
                            it.relativePath.startsWith("_linked/")
                    }
                    .forEach { File(library.offlineDir, it.id).delete() }
                detail.work.coverId?.let {
                    if (!library.dao.otherOfflineCover(it, id)) {
                        File(library.offlineDir, it).delete()
                    }
                }
                library.storageChanged()
                return@withWork
            }
            library.dao.attachmentsReady(id, true)
            library.storageChanged()
        }

    /**
     * Imports a user-selected external subtitle file (`.vtt`, `.srt`, `.lrc`, `.ass`, `.ssa`) via
     * SAF into durable app storage, registers it on [workId], and optionally selects it for
     * [trackId].
     */
    suspend fun importExternalSubtitle(
        workId: String,
        trackId: String?,
        uri: Uri,
        displayName: String,
    ): AttachmentEntity =
        withContext(ioDispatcher) {
            val cleanName =
                displayName.replace(Regex("[\\\\/\\u0000]"), "_").trim().ifBlank { "external.vtt" }
            val ext = MediaFormats.extension(cleanName)
            require(ext in MediaFormats.subtitles) {
                "仅支持 ${MediaFormats.subtitles.joinToString("/")} 字幕格式"
            }
            val bytes =
                context.contentResolver.openInputStream(uri)?.use {
                    boundedRead(it, 16 * 1024 * 1024)
                } ?: error("无法读取字幕文件")
            require(bytes.isNotEmpty()) { "字幕文件为空" }
            library.withWorkLock(workId) {
                library.dao.work(workId) ?: throw IOException("作品已删除")
                val digest = bytes.toByteString().sha256().substring(0, 6).hex()
                val relative = "_external/${digest}_$cleanName"
                val attachmentId = stableId("$workId|$relative")
                val targetFile = File(library.offlineDir, attachmentId)
                val existedBefore = targetFile.exists()
                atomicFile(targetFile, bytes)
                val entity =
                    AttachmentEntity(
                        id = attachmentId,
                        workId = workId,
                        title = LibraryIndexer.trackTitle(cleanName),
                        fileName = cleanName,
                        relativePath = relative,
                        kind = "subtitle",
                        uri = Uri.fromFile(targetFile).toString(),
                        size = bytes.size.toLong(),
                    )
                try {
                    library.database.withTransaction {
                        library.dao.putAttachments(listOf(entity))
                        if (trackId != null) {
                            val prev = library.dao.trackState(trackId)?.subtitleSelectionOrNull()
                            val nextSecondary = prev?.secondaryId?.takeIf { it != attachmentId }
                            library.dao.upsertTrackSubtitleSelection(
                                trackId = trackId,
                                primaryId = attachmentId,
                                secondaryId = nextSecondary,
                                updatedAt = System.currentTimeMillis(),
                            )
                        }
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        if (!existedBefore) targetFile.delete()
                    }
                    throw t
                }
                library.storageChanged()
                entity
            }
        }

    /**
     * Copies all subtitle attachments from [sourceWorkId] (e.g. an ASMR.ONE or local sibling with
     * the same RJ/VJ code) onto [targetWorkId] into local offline storage so high-res NAS/DLsite
     * tracks can reuse community subtitles seamlessly.
     */
    suspend fun linkSiblingSubtitles(targetWorkId: String, sourceWorkId: String): Int =
        withContext(ioDispatcher) {
            require(targetWorkId != sourceWorkId) { "不能关联同一作品" }
            val sourceDetail = library.dao.details(sourceWorkId) ?: throw IOException("来源作品不存在")
            val subtitles = sourceDetail.attachments.filter { it.kind == "subtitle" }
            if (subtitles.isEmpty()) return@withContext 0
            library.withWorkLock(targetWorkId) {
                if (library.dao.work(targetWorkId) == null) throw IOException("目标作品已删除")
                val staged = mutableListOf<AttachmentEntity>()
                val newlyCreatedFiles = mutableListOf<Pair<String, File>>()
                try {
                    for (sub in subtitles) {
                        currentCoroutineContext().ensureActive()
                        val relative = "_linked/${sub.relativePath}"
                        val newId = stableId("$targetWorkId|$relative")
                        val file = File(library.offlineDir, newId)
                        val existedBefore = file.exists()
                        val written =
                            try {
                                atomicStream(file) { sink ->
                                    library.streamAssetToSink(sub.id, sink, 16 * 1024 * 1024)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                continue
                            }
                        if (!existedBefore) newlyCreatedFiles += newId to file
                        staged +=
                            AttachmentEntity(
                                id = newId,
                                workId = targetWorkId,
                                title = sub.title,
                                fileName = sub.fileName,
                                relativePath = relative,
                                kind = "subtitle",
                                uri = Uri.fromFile(file).toString(),
                                size = written,
                            )
                    }
                    if (staged.isEmpty()) return@withWorkLock 0
                    library.database.withTransaction {
                        val targetDetail =
                            library.dao.details(targetWorkId) ?: throw IOException("目标作品已删除")
                        val newAttachmentIds = staged.mapTo(HashSet()) { it.id }
                        val mergedAttachments = targetDetail.attachments + staged
                        library.dao.putAttachments(staged)
                        for (track in targetDetail.tracks) {
                            if (track.subtitleId != null) continue
                            val best =
                                LibraryIndexer.subtitleCandidates(track, mergedAttachments)
                                    .firstOrNull { candidate ->
                                        candidate.id in newAttachmentIds &&
                                            (LibraryIndexer.subtitleBaseStem(candidate.fileName)
                                                .equals(
                                                    LibraryIndexer.subtitleBaseStem(track.fileName),
                                                    ignoreCase = true,
                                                ) ||
                                                (track.order < 9999 &&
                                                    LibraryIndexer.number(candidate.fileName) ==
                                                        track.order))
                                    }
                            if (best != null) {
                                library.dao.updateTrackSubtitleId(track.id, best.id)
                            }
                        }
                    }
                    library.storageChanged()
                    staged.size
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        for ((attachmentId, file) in newlyCreatedFiles) {
                            if (library.dao.attachment(attachmentId) == null) {
                                file.delete()
                            }
                        }
                    }
                    throw t
                }
            }
        }

    suspend fun setCover(work: WorkEntity, uri: Uri) =
        withContext(ioDispatcher) {
            library.withWorkLock(work.id) {
                val latest = library.dao.work(work.id) ?: throw IOException("作品已删除")
                val bytes =
                    context.contentResolver.openInputStream(uri)?.use {
                        boundedRead(it, 16 * 1024 * 1024)
                    } ?: error("无法读取图片")
                // Content-addressed ID invalidates Room & Coil automatically without revision
                // flows.
                val digest = bytes.toByteString().sha256().substring(0, 8).hex()
                val newId = stableId("${work.id}|custom-cover|$digest")
                val customFile = File(library.customArtworkDir, newId)
                val customExisted = customFile.exists()
                val offlineTarget = File(library.offlineDir, newId)
                val offlineExisted = offlineTarget.exists()
                var wroteOffline = false
                try {
                    atomicFile(customFile, bytes)
                    if (latest.offlineAttachments) {
                        atomicFile(offlineTarget, bytes)
                        wroteOffline = true
                    }
                    val updated = library.dao.updateWorkCover(work.id, newId)
                    if (updated == 0) throw IOException("作品已删除")
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        if (!customExisted && !library.dao.otherCover(newId, work.id)) {
                            customFile.delete()
                        }
                        if (
                            wroteOffline &&
                                !offlineExisted &&
                                !library.dao.otherOfflineCover(newId, work.id)
                        ) {
                            offlineTarget.delete()
                        }
                    }
                    throw t
                }
                latest.coverId
                    ?.takeIf { it != newId }
                    ?.let { previous ->
                        val isAttachment = library.dao.attachment(previous) != null
                        if (!isAttachment && !library.dao.otherCover(previous, work.id)) {
                            File(library.customArtworkDir, previous).delete()
                            images.removeFromMemoryAndDisk(previous)
                        }
                        if (!isAttachment && !library.dao.otherOfflineCover(previous, work.id)) {
                            File(library.offlineDir, previous).delete()
                        }
                    }
                library.invalidateResumeWork(work.id)
                library.storageChanged()
            }
        }

    suspend fun removeOffline(id: String) =
        withContext(ioDispatcher + NonCancellable) {
            try {
                WorkManager.getInstance(context).cancelUniqueWork("attachments-$id")
            } catch (_: IllegalStateException) {}
            withWork(id) { detail ->
                try {
                    WorkManager.getInstance(context).cancelUniqueWork("attachments-$id")
                } catch (_: IllegalStateException) {}
                removeTrackDownloadsNow(detail.tracks.map { it.id })
                library.dao.attachmentsReady(id, false)
                detail.tracks.forEach { File(library.offlineDir, it.id).delete() }
                detail.attachments
                    .filterNot {
                        it.relativePath.startsWith("_external/") ||
                            it.relativePath.startsWith("_linked/")
                    }
                    .forEach { File(library.offlineDir, it.id).delete() }
                detail.work.coverId?.let {
                    if (!library.dao.otherOfflineCover(it, id)) {
                        File(library.offlineDir, it).delete()
                    }
                }
                if (detail.work.sourceId == null) {
                    detail.attachments.forEach { File(library.offlineDir, it.id).delete() }
                    val trackIds = detail.tracks.map { it.id }.toSet()
                    if (trackIds.isNotEmpty()) {
                        withContext(Dispatchers.Main.immediate) { detachTracks(trackIds) }
                    }
                    library.dao.deleteWork(id)
                    images.purgeWorkAssets(
                        id,
                        (trackIds +
                                detail.attachments.map { it.id } +
                                listOfNotNull(detail.work.coverId))
                            .toSet(),
                    )
                    library.invalidateResumeWork(id)
                }
                library.storageChanged()
            }
        }

    fun isOffline(detail: WorkDetails): Boolean =
        detail.work.offlineAttachments &&
            detail.tracks.isNotEmpty() &&
            detail.tracks.all { media.downloads.value[it.id]?.state == Download.STATE_COMPLETED }
}

class AttachmentsWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("workId") ?: return Result.failure()
        return try {
            (applicationContext as WhispApp)
                .graph
                .offline
                .downloadAttachments(id, requireTrackedDownload = true)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount >= 3) Result.failure() else Result.retry()
        }
    }
}
