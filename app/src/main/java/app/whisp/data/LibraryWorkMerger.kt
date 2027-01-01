// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.media3.common.util.UnstableApi

internal data class WorkMergePlan(
    val work: WorkEntity,
    val tracks: List<TrackEntity>,
    val attachments: List<AttachmentEntity>,
    val obsoleteTracks: List<String>,
    val staleAttachments: List<String>,
)

/** Atomic merge & obsolete-download reclamation helper shared across all source sync engines. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class LibraryWorkMerger(
    private val library: LibraryStore,
    private val media: MediaSourceRouting,
    private val offline: OfflineStore,
) {
    fun planWorkMerge(
        old: WorkDetails?,
        freshWork: WorkEntity,
        tracks: List<TrackEntity>,
        attachments: List<AttachmentEntity>,
        preserveAnyLocalTitle: Boolean = false,
        preserveOfficialMetadata: Boolean = false,
        catalogArtistFallback: String = "",
        completedDownloads: Set<String>,
        offlineFiles: Set<String>,
        customArtworkFiles: Set<String>,
    ): WorkMergePlan {
        val attachmentIds = attachments.mapTo(HashSet()) { it.id }
        val hasCustomCover = old?.work?.coverId?.let { it in customArtworkFiles } == true
        val mergedWork =
            old?.work?.let { prev ->
                val keepOfficial = preserveOfficialMetadata && prev.coverUrl != null
                val preserveMetadata = preserveAnyLocalTitle || keepOfficial
                val keptCover =
                    prev.coverId?.takeIf { cover ->
                        hasCustomCover ||
                            (preserveMetadata &&
                                (prev.coverUrl != null ||
                                    cover in attachmentIds ||
                                    cover in offlineFiles)) ||
                            (preserveOfficialMetadata && cover in offlineFiles)
                    } ?: freshWork.coverId
                freshWork.copy(
                    title =
                        if (preserveMetadata || prev.title != prev.originalTitle) prev.title
                        else freshWork.title,
                    originalTitle =
                        if (
                            (preserveAnyLocalTitle || preserveOfficialMetadata) &&
                                prev.coverUrl != null
                        )
                            prev.originalTitle
                        else freshWork.originalTitle,
                    artist =
                        if (
                            preserveMetadata ||
                                prev.artist != prev.originalArtist.ifBlank { catalogArtistFallback }
                        )
                            prev.artist
                        else freshWork.artist,
                    originalArtist =
                        if (preserveMetadata) prev.originalArtist else freshWork.originalArtist,
                    series =
                        if (
                            (preserveAnyLocalTitle || preserveOfficialMetadata) &&
                                prev.coverUrl != null
                        )
                            prev.series
                        else if (preserveOfficialMetadata) prev.series ?: freshWork.series
                        else freshWork.series,
                    favorite = prev.favorite,
                    coverId = keptCover,
                    coverUrl =
                        if (preserveMetadata) prev.coverUrl ?: freshWork.coverUrl
                        else freshWork.coverUrl,
                    addedAt = prev.addedAt,
                    offlineAttachments = prev.offlineAttachments,
                    searchMetadata = prev.searchMetadata.ifBlank { freshWork.searchMetadata },
                    userTags = prev.userTags,
                    volumeOffsetDb = prev.volumeOffsetDb,
                )
            } ?: freshWork
        val replacedFallbackCover =
            old != null &&
                mergedWork.coverId != freshWork.coverId &&
                (hasCustomCover || preserveAnyLocalTitle || preserveOfficialMetadata)
        val prevCoverAttachment =
            if (replacedFallbackCover && mergedWork.coverId != null) {
                old.attachments.firstOrNull { it.id == mergedWork.coverId && it.kind == "cover" }
            } else null
        val effectiveAttachments =
            if (replacedFallbackCover) {
                val withoutFallbackCover = attachments.filterNot {
                    it.id == freshWork.coverId && it.kind == "cover"
                }
                if (
                    prevCoverAttachment != null &&
                        withoutFallbackCover.none { it.id == prevCoverAttachment.id }
                ) {
                    withoutFallbackCover + prevCoverAttachment
                } else {
                    withoutFallbackCover
                }
            } else {
                attachments
            }
        val effectiveAttachmentIds = effectiveAttachments.mapTo(HashSet()) { it.id }
        val offlinePresent =
            effectiveAttachments.all { it.id in offlineFiles } &&
                (mergedWork.coverId == null ||
                    mergedWork.coverId in offlineFiles ||
                    mergedWork.coverId in customArtworkFiles)
        val retainedWork =
            mergedWork.copy(
                offlineAttachments = mergedWork.offlineAttachments && offlinePresent,
            )
        val oldTracks = old?.tracks.orEmpty().associateBy { it.id }
        val pinnedTracks =
            oldTracks.values
                .filter { it.id in completedDownloads || it.id in offlineFiles }
                .map { it.id }
        val keepTracks = (tracks.map { it.id } + pinnedTracks).toSet()
        val obsoleteTracks = oldTracks.keys.filter { it !in keepTracks }
        val oldAttachments = old?.attachments.orEmpty()
        val customAttachments = oldAttachments.filter {
            it.relativePath.startsWith("_external/") || it.relativePath.startsWith("_linked/")
        }
        val pinnedAttachments =
            (oldAttachments.filter { it.id in offlineFiles } + customAttachments).map { it.id }
        val keepAttachments = (effectiveAttachments.map { it.id } + pinnedAttachments).toSet()
        val mergedTracks = tracks.map { track ->
            val keptOldSub = oldTracks[track.id]?.subtitleId?.takeIf { it in keepAttachments }
            val keptOldScript = oldTracks[track.id]?.scriptId?.takeIf { it in keepAttachments }
            track.copy(
                durationMs =
                    track.durationMs.takeIf { it > 0 } ?: oldTracks[track.id]?.durationMs ?: 0,
                subtitleId = track.subtitleId?.takeIf { it in keepAttachments } ?: keptOldSub,
                scriptId = track.scriptId?.takeIf { it in keepAttachments } ?: keptOldScript,
            )
        }
        val staleAttachments = oldAttachments.map { it.id }.filter { it !in keepAttachments }
        val mergedAttachments =
            (effectiveAttachments + customAttachments.filter { it.id !in effectiveAttachmentIds })
                .distinctBy { it.id }
        return WorkMergePlan(
            work = retainedWork,
            tracks = mergedTracks,
            attachments = mergedAttachments,
            obsoleteTracks = obsoleteTracks,
            staleAttachments = staleAttachments,
        )
    }

    /** Single unified merge helper shared by local/NAS scans and ASMR.ONE/DLsite imports. */
    suspend fun mergeWorkInTransaction(
        freshWork: WorkEntity,
        tracks: List<TrackEntity>,
        attachments: List<AttachmentEntity>,
        preserveAnyLocalTitle: Boolean = false,
        preserveOfficialMetadata: Boolean = false,
        catalogArtistFallback: String = "",
        metadata: DlsiteDetails? = null,
    ): List<String> {
        val old = library.dao.details(freshWork.id)
        val offlineFiles = library.offlineDir.list()?.toHashSet().orEmpty()
        val customArtworkFiles = library.customArtworkDir.list()?.toHashSet().orEmpty()
        val completedDownloads =
            media.snapshotCompletedDownloads() - offline.pendingRemovedSnapshot()
        val plan =
            planWorkMerge(
                old = old,
                freshWork = freshWork,
                tracks = tracks,
                attachments = attachments,
                preserveAnyLocalTitle = preserveAnyLocalTitle,
                preserveOfficialMetadata = preserveOfficialMetadata,
                catalogArtistFallback = catalogArtistFallback,
                completedDownloads = completedDownloads,
                offlineFiles = offlineFiles,
                customArtworkFiles = customArtworkFiles,
            )
        if (plan.work != old?.work) {
            library.dao.putWorks(listOf(plan.work))
        }
        plan.obsoleteTracks.chunked(500).forEach { chunk ->
            library.dao.deleteProgressForTracks(chunk)
            library.dao.deleteBookmarksForTracks(chunk)
            library.dao.deleteTracks(chunk)
        }
        val oldTracksById = old?.tracks.orEmpty().associateBy { it.id }
        val changedTracks = plan.tracks.filter { oldTracksById[it.id] != it }
        if (changedTracks.isNotEmpty()) library.dao.putTracks(changedTracks)
        plan.staleAttachments.chunked(500).forEach { chunk ->
            library.dao.clearPrimarySubtitleRefs(chunk)
            library.dao.clearSecondarySubtitleRefs(chunk)
            library.dao.clearTrackSubtitleRefs(chunk)
            library.dao.clearTrackScriptRefs(chunk)
            library.dao.deleteAttachments(chunk)
        }
        val oldAttachmentsById = old?.attachments.orEmpty().associateBy { it.id }
        val changedAttachments = plan.attachments.filter { oldAttachmentsById[it.id] != it }
        if (changedAttachments.isNotEmpty()) library.dao.putAttachments(changedAttachments)
        metadata?.let { fresh ->
            library.saveDlsiteDetailsInTx(freshWork.id, fresh, plan.work.searchMetadata)
        }
        return plan.obsoleteTracks
    }

    fun removeObsoleteDownloads(ids: List<String>) {
        if (ids.isEmpty()) return
        val existingDownloads = if (ids.size > 1) media.snapshotAllDownloadIds() else null
        for (id in ids) {
            val hasDownload =
                if (existingDownloads != null) id in existingDownloads
                else media.downloadManager.downloadIndex.getDownload(id) != null
            if (hasDownload) offline.removeTrackDownload(id)
            media.streamingCache.removeResource(id)
        }
    }
}
