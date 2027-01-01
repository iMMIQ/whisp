// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.media3.common.util.UnstableApi
import androidx.room.withTransaction
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** DLsite purchase sync, catalog metadata enrichment, work import, and metadata refresh. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class DlsiteLibrarySync(
    private val library: LibraryStore,
    private val sources: SourceRegistry,
    private val images: WhispImages,
    private val merger: LibraryWorkMerger,
    private val detachTracks: (Set<String>) -> Unit = {},
) {
    companion object {
        private const val DLSITE_SYNC_OVERLAP_MS = 5 * 60_000L
        private const val DLSITE_ENRICH_BACKOFF_MS = 24 * 60 * 60 * 1000L
    }

    suspend fun syncPurchases(
        sourceId: String,
        full: Boolean = false,
        client: DlsiteAccountClient? = null,
        enrich: Boolean = true,
    ) {
        val activeClient = client ?: sources.dlsiteAccount(sourceId)
        val source =
            sources.dlsiteCookieWrites.withLock {
                sources.requireDlsiteClient(sourceId, activeClient)
                library.dao.source(sourceId) ?: throw CancellationException("来源已移除")
            }
        val querySince =
            if (full || source.lastScan <= 0L) 0L
            else (source.lastScan - DLSITE_SYNC_OVERLAP_MS).coerceAtLeast(0L)
        val synced =
            try {
                activeClient.purchases(querySince)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sources.dlsiteCookieWrites.withLock {
                    sources.requireDlsiteClient(sourceId, activeClient)
                }
                throw e
            }
        sources.dlsiteCookieWrites.withLock {
            sources.requireDlsiteClient(sourceId, activeClient)
            library.database.withTransaction {
                val latest = library.dao.source(sourceId) ?: throw CancellationException("来源已移除")
                val syncedWorknos = synced.works.map { it.workno }
                val existingByWorkno =
                    chunkedQuery(syncedWorknos) {
                            library.dao.dlsitePurchasesByWorknos(sourceId, it)
                        }
                        .associate { it.workno to decodeOwnedWork(it.snapshot) }
                library.dao.putDlsitePurchases(
                    synced.works.map {
                        val old = existingByWorkno[it.workno]
                        val merged =
                            it.copy(
                                artist = it.artist.ifBlank { old?.artist.orEmpty() },
                                circle = it.circle.ifBlank { old?.circle.orEmpty() },
                                coverUrl = it.coverUrl ?: old?.coverUrl,
                                purchasedAt =
                                    it.purchasedAt.takeIf { date -> date > 0 }
                                        ?: old?.purchasedAt
                                        ?: 0,
                                metadataReady = old?.metadataReady == true,
                                metadataAttemptedAt = old?.metadataAttemptedAt ?: 0,
                            )
                        DlsitePurchaseEntity(
                            sourceId,
                            merged.workno,
                            merged.purchasedAt,
                            merged.encode(),
                        )
                    },
                )
                library.dao.putSource(latest.copy(lastScan = synced.completedAt, error = null))
            }
        }
        if (enrich) enrichCatalog(sourceId, activeClient)
    }

    internal suspend fun enrichCatalog(sourceId: String, client: DlsiteAccountClient) =
        coroutineScope {
            val now = System.currentTimeMillis()
            val pending =
                library.dlsitePurchases(sourceId).first().filter {
                    !it.metadataReady && now - it.metadataAttemptedAt >= DLSITE_ENRICH_BACKOFF_MS
                }
            if (pending.isEmpty()) return@coroutineScope
            val lanes = Semaphore(2)
            for (batch in pending.chunked(20)) {
                val results =
                    batch
                        .map { owned ->
                            async {
                                lanes.withPermit {
                                    val attemptTime = System.currentTimeMillis()
                                    val metadata =
                                        try {
                                            sources.dlsite.work(owned.workno)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            null
                                        }
                                    Triple(owned.workno, metadata, attemptTime)
                                }
                            }
                        }
                        .awaitAll()
                val batchWorknos = results.map { it.first }
                sources.dlsiteCookieWrites.withLock {
                    sources.requireDlsiteClient(sourceId, client)
                    library.database.withTransaction {
                        if (library.dao.source(sourceId) == null) return@withTransaction
                        val existingByWorkno =
                            library.dao.dlsitePurchasesByWorknos(sourceId, batchWorknos).associate {
                                it.workno to decodeOwnedWork(it.snapshot)
                            }
                        val updates = mutableListOf<DlsitePurchaseEntity>()
                        for ((workno, metadata, attemptTime) in results) {
                            val current = existingByWorkno[workno] ?: continue
                            val enriched =
                                if (metadata != null) {
                                    val voices =
                                        metadata.details.credits
                                            .filter { it.role == "voice_by" }
                                            .joinToString(" / ") { it.name }
                                    current.copy(
                                        title = metadata.title,
                                        artist = voices.ifBlank { current.artist },
                                        circle = metadata.details.circle ?: current.circle,
                                        coverUrl = metadata.coverUrl,
                                        metadataReady = metadata.details.completeProduct,
                                        metadataAttemptedAt = attemptTime,
                                    )
                                } else {
                                    current.copy(metadataAttemptedAt = attemptTime)
                                }
                            updates +=
                                DlsitePurchaseEntity(
                                    sourceId,
                                    enriched.workno,
                                    enriched.purchasedAt,
                                    enriched.encode(),
                                )
                        }
                        if (updates.isNotEmpty()) library.dao.putDlsitePurchases(updates)
                    }
                }
            }
        }

    suspend fun importWork(
        sourceId: String,
        workno: String,
        refresh: Boolean = false,
    ): WorkDetails =
        withContext(Dispatchers.IO) {
            val workId = stableId("dlsite|$sourceId|$workno")
            library.withWorkLock(workId) {
                val cached =
                    decodeOwnedWork(
                        library.dao.dlsitePurchase(sourceId, workno)?.snapshot.orEmpty(),
                    )
                val client = sources.dlsiteAccount(sourceId)
                val work = cached ?: client.work(workno)
                if (!refresh)
                    library.dao
                        .details(workId)
                        ?.takeIf { it.tracks.isNotEmpty() && it.work.sourceId == sourceId }
                        ?.let {
                            return@withWorkLock it
                        }
                val indexed = client.index(work, sourceId)
                val metadata =
                    try {
                        sources.dlsite.work(workno).withPrevious(library.readDlsiteDetails(workId))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                val base = indexed.works.single()
                val fresh =
                    metadata?.let {
                        base.copy(
                            title = it.title,
                            originalTitle = it.title,
                            artist = it.artist,
                            originalArtist = it.artist,
                            coverId = stableId("dlsite-cover|${it.coverUrl}"),
                            coverUrl = it.coverUrl,
                            series = it.series,
                        )
                    } ?: base
                val existingWork = library.dao.work(workId)
                var wroteNewOfflineCover = false
                var newOfflineCoverId: String? = null
                var newOfflineCoverTarget: File? = null
                if (existingWork?.offlineAttachments == true) {
                    val coverId = fresh.coverId
                    val coverUrl = fresh.coverUrl
                    val hasCustomCover =
                        existingWork.coverId?.let {
                            File(library.customArtworkDir, it).isFile
                        } == true
                    val keepPreviousCover =
                        metadata == null &&
                            existingWork.coverId != null &&
                            (existingWork.coverUrl != null ||
                                File(library.offlineDir, existingWork.coverId).isFile)
                    if (
                        !hasCustomCover && !keepPreviousCover && coverId != null && coverUrl != null
                    ) {
                        val target = File(library.offlineDir, coverId)
                        if (!target.isFile) {
                            try {
                                atomicFile(target, sources.fetchDlsiteBytes(coverUrl))
                                wroteNewOfflineCover = true
                                newOfflineCoverId = coverId
                                newOfflineCoverTarget = target
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Best-effort cover caching while syncing metadata.
                            }
                        }
                    }
                }
                var obsoleteTracks = emptyList<String>()
                var supersededOfflineCover: String? = null
                try {
                    library.database.withTransaction {
                        val latestSource = library.dao.source(sourceId) ?: error("来源已移除")
                        require(latestSource.kindType == SourceKind.DLSITE) { "来源已移除" }
                        val latestBefore = library.dao.work(workId)
                        val hadCustomBefore =
                            latestBefore?.coverId?.let {
                                File(library.customArtworkDir, it).isFile
                            } == true
                        obsoleteTracks =
                            merger.mergeWorkInTransaction(
                                freshWork = fresh,
                                tracks = indexed.tracks,
                                attachments = indexed.attachments,
                                preserveOfficialMetadata = metadata == null,
                                metadata = metadata?.details,
                            )
                        val mergedWork = library.dao.work(workId) ?: fresh
                        if (
                            latestBefore?.offlineAttachments == true &&
                                !hadCustomBefore &&
                                latestBefore.coverId != null &&
                                latestBefore.coverId != mergedWork.coverId
                        ) {
                            supersededOfflineCover = latestBefore.coverId
                        }
                        library.dao.putDlsitePurchases(
                            listOf(
                                DlsitePurchaseEntity(
                                    sourceId,
                                    workno,
                                    work.purchasedAt,
                                    work
                                        .copy(
                                            title = mergedWork.originalTitle,
                                            artist = mergedWork.originalArtist,
                                            coverUrl = mergedWork.coverUrl,
                                            metadataReady =
                                                metadata?.details?.completeProduct == true ||
                                                    work.metadataReady,
                                            metadataAttemptedAt = System.currentTimeMillis(),
                                        )
                                        .encode(),
                                ),
                            ),
                        )
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        val writtenId = newOfflineCoverId
                        val writtenFile = newOfflineCoverTarget
                        if (
                            wroteNewOfflineCover &&
                                writtenId != null &&
                                writtenFile != null &&
                                library.dao.attachment(writtenId) == null &&
                                !library.dao.otherOfflineCover(writtenId, workId) &&
                                library.dao.work(workId)?.coverId != writtenId
                        ) {
                            writtenFile.delete()
                        }
                    }
                    throw t
                }
                supersededOfflineCover?.let { previousCover ->
                    if (
                        library.dao.attachment(previousCover) == null &&
                            !library.dao.otherOfflineCover(previousCover, workId)
                    ) {
                        File(library.offlineDir, previousCover).delete()
                    }
                }
                if (obsoleteTracks.isNotEmpty()) {
                    withContext(Dispatchers.Main.immediate) {
                        detachTracks(obsoleteTracks.toSet())
                    }
                }
                merger.removeObsoleteDownloads(obsoleteTracks)
                library.invalidateResumeWork(workId)
                library.storageChanged()
                library.dao.details(workId) ?: error("作品保存失败")
            }
        }

    suspend fun updateMetadata(id: String, client: DlsiteClient = sources.dlsite) =
        withContext(Dispatchers.IO) {
            library.withWorkLock(id) {
                val old = library.dao.work(id) ?: error("作品已删除")
                val metadata =
                    client
                        .work(old.rj ?: error("作品没有 RJ 编号"))
                        .withPrevious(library.readDlsiteDetails(id))
                val coverId =
                    if (old.originKind == SourceKind.DLSITE) {
                        stableId("dlsite-cover|${metadata.coverUrl}")
                    } else {
                        stableId("$id|${metadata.coverPath}")
                    }
                val coverUrl = metadata.coverUrl.toHttpUrlOrNull() ?: error("封面地址无效")
                val bytes = client.fetchBytes(coverUrl.toString())
                images.putCachedBytes(coverId, bytes)
                val keepCustomPre =
                    old.coverId?.let { File(library.customArtworkDir, it).isFile } == true
                val offlineTarget = File(library.offlineDir, coverId)
                val wroteNewOfflineCover =
                    if (old.offlineAttachments && !keepCustomPre && !offlineTarget.isFile) {
                        atomicFile(offlineTarget, bytes)
                        true
                    } else false
                var supersededOfflineCover: String? = null
                try {
                    library.database.withTransaction {
                        val latest = library.dao.work(id) ?: error("作品已删除")
                        val keepCustom =
                            latest.coverId?.let { File(library.customArtworkDir, it).isFile } ==
                                true
                        if (
                            latest.offlineAttachments &&
                                !keepCustom &&
                                latest.coverId != null &&
                                latest.coverId != coverId
                        ) {
                            supersededOfflineCover = latest.coverId
                        }
                        val previous = decodeDlsiteDetails(library.dao.dlsiteMetadata(id)?.snapshot)
                        val mergedMetadata = metadata.withPrevious(previous)
                        val mergedDetails = mergedMetadata.details
                        library.dao.putWorks(
                            listOf(
                                latest.copy(
                                    title = mergedMetadata.title,
                                    originalTitle = mergedMetadata.title,
                                    artist = mergedMetadata.artist,
                                    originalArtist = mergedMetadata.artist,
                                    series = mergedMetadata.series,
                                    coverUrl = mergedMetadata.coverUrl,
                                    coverId = if (keepCustom) latest.coverId else coverId,
                                    searchMetadata = buildSearchMetadata(mergedDetails),
                                ),
                            ),
                        )
                        library.dao.putDlsiteMetadata(
                            DlsiteMetadataEntity(id, mergedDetails.encode()),
                        )
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        if (
                            wroteNewOfflineCover &&
                                library.dao.attachment(coverId) == null &&
                                !library.dao.otherOfflineCover(coverId, id)
                        ) {
                            offlineTarget.delete()
                        }
                    }
                    throw t
                }
                supersededOfflineCover?.let { previousCover ->
                    if (
                        library.dao.attachment(previousCover) == null &&
                            !library.dao.otherOfflineCover(previousCover, id)
                    ) {
                        File(library.offlineDir, previousCover).delete()
                    }
                }
                library.invalidateResumeWork(id)
                library.storageChanged()
            }
        }
}
