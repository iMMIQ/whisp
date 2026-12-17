// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.media3.common.util.UnstableApi
import androidx.room.withTransaction
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** ASMR.ONE mirror failover, catalog/reviews/playlists forwarding, preview, and ingestion. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AsmrLibrarySync(
    private val library: LibraryStore,
    private val sources: SourceRegistry,
    private val messages: MutableSharedFlow<String>,
    private val merger: LibraryWorkMerger,
    private val detachTracks: (Set<String>) -> Unit = {},
) {
    var officialMirrorCandidates: List<String> = AsmrOneClient.MIRROR_PRESETS
    private val mirrorFailoverLock = Mutex()

    private fun isRetriableMirrorError(error: Throwable): Boolean {
        if (error is CancellationException) return false
        val chain = generateSequence(error) { it.cause }.take(6).toList()
        if (chain.any { it is AsmrAuthRequiredException }) return false
        return chain.any {
            it is java.net.SocketTimeoutException ||
                it is java.net.UnknownHostException ||
                it is java.net.ConnectException ||
                it is javax.net.ssl.SSLException ||
                (it is OnlineHttpException &&
                    it.code in setOf(502, 503, 504, 520, 521, 522, 523, 524, 525, 526))
        }
    }

    private suspend fun <T> withMirrorFallback(
        sourceId: String,
        allowRetry: Boolean = true,
        block: suspend (SourceEntity, AsmrOneClient) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            val source = library.dao.source(sourceId) ?: error("来源已移除")
            require(source.kindType == SourceKind.ASMRONE) { "来源类型不匹配" }
            try {
                block(source, sources.asmrClient(source))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!allowRetry) throw e
                val currentUrl = source.root.toHttpUrlOrNull()
                val normalizedCurrent = currentUrl?.let {
                    AsmrOneClient.normalizeRootUrl(it.toString()).toString()
                }
                val customTestPool = officialMirrorCandidates !== AsmrOneClient.MIRROR_PRESETS
                val eligibleCluster =
                    currentUrl != null &&
                        (AsmrOneClient.isOfficialMirrorHost(currentUrl.host) ||
                            (customTestPool && normalizedCurrent in officialMirrorCandidates))
                if (!eligibleCluster || !isRetriableMirrorError(e)) throw e
                val refreshed = mirrorFailoverLock.withLock {
                    val latest = library.dao.source(sourceId) ?: error("来源已移除")
                    if (latest.root.trim().trimEnd('/') != source.root.trim().trimEnd('/')) {
                        latest
                    } else {
                        val candidates = officialMirrorCandidates.filter {
                            it.trim().trimEnd('/') != latest.root.trim().trimEnd('/')
                        }
                        val fastest =
                            AsmrOneClient.probeMirrors(
                                    sources.onlineHttp,
                                    candidates,
                                    timeoutMs = 4_000L,
                                )
                                .firstOrNull { it.reachable } ?: throw e
                        if (customTestPool) {
                            library.dao.putSource(
                                latest.copy(root = fastest.root, error = null),
                            )
                        } else {
                            library.switchAsmrMirror(sourceId, fastest.root)
                        }
                        messages.tryEmit("当前节点不可达，已切换至 ${fastest.host}")
                        library.dao.source(sourceId) ?: error("来源已移除")
                    }
                }
                block(refreshed, sources.asmrClient(refreshed))
            }
        }

    suspend fun page(query: AsmrQuery, page: Int): AsmrPage =
        withMirrorFallback(query.sourceId) { _, client ->
            when {
                query.isReviews -> client.reviews(page = page, filter = query.reviewFilter)
                query.isPlaylist -> client.playlistWorks(playlistId = query.playlistId, page = page)
                else -> {
                    val direct = asmrWorkNumber(query.text)
                    if (direct != null && query.facets.isEmpty() && !query.subtitlesOnly) {
                        if (page != 1) AsmrPage(emptyList(), false)
                        else
                            try {
                                val work = client.work(direct)
                                require(work.id == direct) { "作品编号不匹配" }
                                AsmrPage(listOf(work), false)
                            } catch (e: IOException) {
                                if ((e.cause as? OnlineHttpException)?.code == 404) {
                                    AsmrPage(emptyList(), false)
                                } else {
                                    throw e
                                }
                            }
                    } else {
                        client.catalog(page, query.serverText, query.order, query.subtitlesOnly)
                    }
                }
            }
        }

    suspend fun workReviewState(sourceId: String, workId: Long): AsmrReviewState =
        withMirrorFallback(sourceId) { _, client -> client.workReviewState(workId) }

    suspend fun submitReview(
        sourceId: String,
        workId: Long,
        progress: String?,
        rating: Int?,
        reviewText: String?,
        previousRating: Int? = null,
        previousReviewText: String? = null,
    ): AsmrReviewState {
        withMirrorFallback(sourceId, allowRetry = false) { src, client ->
            client.submitReview(
                workId = workId,
                progress = progress,
                rating = rating,
                reviewText = reviewText,
                previousRating = previousRating,
                previousReviewText = previousReviewText,
                userName = src.username,
            )
        }
        return AsmrReviewState(
            progress = progress?.trim()?.takeIf { it in AsmrReviewProgress.VALID },
            rating = rating?.takeIf { it in 1..5 },
            reviewText = reviewText?.trim().orEmpty(),
        )
    }

    suspend fun deleteReview(sourceId: String, workId: Long) =
        withMirrorFallback(sourceId, allowRetry = false) { _, client ->
            client.deleteReview(workId)
        }

    suspend fun playlists(sourceId: String): List<AsmrPlaylist> =
        withMirrorFallback(sourceId) { _, client -> client.allPlaylists() }

    suspend fun addWorkToPlaylist(sourceId: String, playlistId: String, rjCode: String) =
        withMirrorFallback(sourceId, allowRetry = false) { _, client ->
            client.addWorksToRemotePlaylist(playlistId, listOf(rjCode))
        }

    suspend fun removeWorkFromPlaylist(sourceId: String, playlistId: String, workId: Long) =
        withMirrorFallback(sourceId, allowRetry = false) { _, client ->
            client.removeWorksFromRemotePlaylist(playlistId, listOf(workId))
        }

    suspend fun previewWork(
        sourceId: String,
        id: Long,
        metadataClient: DlsiteClient = sources.dlsite,
    ): AsmrPreview =
        withContext(Dispatchers.IO) {
            val catalog =
                withMirrorFallback(sourceId) { _, client ->
                    client.work(id).also { require(it.id == id) { "作品编号不匹配" } }
                }
            val previousDetails = library.readDlsiteDetails(catalog.workId)
            val official =
                try {
                    metadataClient.work(catalog.rj).withPrevious(previousDetails)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            val work = official?.applyTo(catalog) ?: catalog
            val indexed = withMirrorFallback(sourceId) { _, client -> client.index(work, sourceId) }
            AsmrPreview(
                sourceId = sourceId,
                catalogArtist = catalog.artist,
                work = work,
                indexed = indexed,
                metadata = official?.details ?: previousDetails,
            )
        }

    suspend fun addPreview(preview: AsmrPreview): String =
        withContext(Dispatchers.IO) {
            library.withWorkLock(preview.work.workId) { commitPreview(preview) }
        }

    suspend fun importWork(
        sourceId: String,
        id: Long,
        metadataClient: DlsiteClient = sources.dlsite,
        existingOnly: Boolean = false,
    ): String =
        withContext(Dispatchers.IO) {
            val workId = stableId("asmr.one|work|$id")
            library.withWorkLock(workId) {
                val source = library.dao.source(sourceId) ?: error("来源已移除")
                if (existingOnly && library.dao.work(workId) == null) return@withWorkLock workId
                require(source.kindType == SourceKind.ASMRONE) { "来源类型不匹配" }
                commitPreview(previewWork(sourceId, id, metadataClient))
            }
        }

    private suspend fun commitPreview(preview: AsmrPreview): String {
        val sourceId = preview.sourceId
        val work = preview.work
        val indexed = preview.indexed
        val generation = System.currentTimeMillis()
        val source = library.dao.source(sourceId) ?: error("来源已移除")
        val client = sources.asmrClient(source)
        val previous = library.dao.work(work.workId)
        if (previous?.offlineAttachments == true) {
            val hasCustomCover =
                previous.coverId?.let { File(library.customArtworkDir, it).isFile } == true
            val coverId = work.coverId
            val coverUrl = work.coverUrl
            if (!hasCustomCover && coverId != null && coverUrl != null) {
                val target = File(library.offlineDir, coverId)
                if (!target.isFile) {
                    try {
                        atomicFile(target, client.bytes(coverUrl, 16 * 1024 * 1024))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Best-effort cover caching while syncing metadata.
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        var obsoleteTracks = emptyList<String>()
        library.database.withTransaction {
            val latestSource = library.dao.source(sourceId) ?: error("来源已移除")
            require(latestSource.kindType == SourceKind.ASMRONE) { "来源已移除" }
            obsoleteTracks =
                merger.mergeWorkInTransaction(
                    freshWork = indexed.works.single(),
                    tracks = indexed.tracks,
                    attachments = indexed.attachments,
                    catalogArtistFallback = preview.catalogArtist,
                    metadata = preview.metadata,
                )
            library.dao.putSource(latestSource.copy(lastScan = generation, error = null))
        }
        if (obsoleteTracks.isNotEmpty()) {
            withContext(Dispatchers.Main.immediate) { detachTracks(obsoleteTracks.toSet()) }
        }
        merger.removeObsoleteDownloads(obsoleteTracks)
        library.invalidateResumeWork(work.workId)
        library.storageChanged()
        return work.workId
    }
}
