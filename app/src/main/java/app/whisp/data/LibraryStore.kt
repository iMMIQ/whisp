// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.room.withTransaction
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Buffer
import okio.BufferedSink

data class LibraryQueryFilter(
    val favoriteOnly: Boolean = false,
    val offlineOnly: Boolean = false,
    val series: String? = null,
    val sourceId: String? = null,
    val artist: String? = null,
    val tag: String? = null,
    val hasSubtitlesOnly: Boolean = false,
    val listenFilter: String = ListenFilter.ALL,
    val query: String = "",
)

/**
 * Owns Room queries/mutations, per-work locking, progress persistence, source registration,
 * playlists, and asset resolution/reading.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class LibraryStore(
    val context: Context,
    val scope: CoroutineScope,
    val database: LibraryDatabase,
    val sources: SourceRegistry,
    val media: MediaSourceRouting,
    val offlineDir: File,
    val customArtworkDir: File,
    storageChanged: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val storageVersion = MutableStateFlow(0)
    val storageChanged: () -> Unit = {
        storageVersion.update { it + 1 }
        storageChanged()
    }
    val dao: LibraryDao = database.library()
    private val workLocks = KeyedMutex<String>()
    private val playlistStore = LibraryPlaylistStore(database, dao)
    private val sourceMutations = LibrarySourceMutations(database, dao, sources)

    val sourceListState: StateFlow<List<SourceEntity>?> by lazy {
        dao.observeSources().stateIn(scope, SharingStarted.Eagerly, null)
    }

    val sourceList: StateFlow<List<SourceEntity>> by lazy {
        sourceListState.map { it.orEmpty() }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    }

    val works: StateFlow<List<WorkEntity>> by lazy {
        combine(
                dao.observeWorks(),
                orphanOfflineWorkIds,
            ) { allWorks, offlineWorkIds ->
                allWorks.filter { work ->
                    work.sourceId != null || work.offlineAttachments || work.id in offlineWorkIds
                }
            }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    }

    val orphanOfflineWorkIdsState: StateFlow<Set<String>?> by lazy {
        combine(
                dao.observeOrphanTrackWorkPairs(),
                media.completedDownloads,
                media.downloadsLoaded,
            ) { orphanTrackPairs, completed, loaded ->
                if (!loaded) null
                else if (orphanTrackPairs.isEmpty() || completed.isEmpty()) emptySet()
                else orphanTrackPairs.filter { it.id in completed }.map { it.workId }.toSet()
            }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), null)
    }

    val orphanOfflineWorkIds: StateFlow<Set<String>> by lazy {
        orphanOfflineWorkIdsState
            .map { it.orEmpty() }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptySet())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val fullyOfflineWorkIds: StateFlow<Set<String>> by lazy {
        combine(media.completedDownloads, dao.observeWorkTrackCounts(), storageVersion) {
                completed,
                trackCounts,
                _ ->
                completed to trackCounts
            }
            .mapLatest { (completed, trackCounts) ->
                if (trackCounts.isEmpty()) return@mapLatest emptySet()
                val offlineFiles = offlineDir.list()?.toHashSet().orEmpty()
                val offlineTrackIds =
                    if (offlineFiles.isEmpty()) completed
                    else
                        HashSet<String>(completed.size + offlineFiles.size).apply {
                            addAll(completed)
                            addAll(offlineFiles)
                        }
                if (offlineTrackIds.isEmpty()) return@mapLatest emptySet()
                val offlineTracks = chunkedQuery(offlineTrackIds) { dao.tracksByIds(it) }
                val offlineCountByWork = offlineTracks.groupingBy { it.workId }.eachCount()
                buildSet {
                    for (row in trackCounts) {
                        if (row.count > 0 && (offlineCountByWork[row.workId] ?: 0) >= row.count) {
                            add(row.workId)
                        }
                    }
                }
            }
            .flowOn(ioDispatcher)
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptySet())
    }

    private val orphanSyncMutex = Mutex()
    private var syncedOrphanOverflow: Set<String>? = null
    private val subtitleOffsetLocks = KeyedMutex<String>()
    private val latestSubtitleOffsetTargets = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val syncedOrphanQueryArgs: SharedFlow<Pair<Boolean, List<String>>> by lazy {
        orphanOfflineWorkIds
            .mapLatest { orphanIds ->
                val inline = orphanIds.take(800)
                val overflowSet =
                    if (orphanIds.size > 800) orphanIds.drop(800).toSet() else emptySet()
                orphanSyncMutex.withLock {
                    if (orphanIds != orphanOfflineWorkIds.value) return@withLock
                    if (overflowSet != syncedOrphanOverflow) {
                        if (overflowSet.isNotEmpty()) {
                            val rows = overflowSet.map { OrphanOfflineCacheEntity(it) }
                            database.withTransaction {
                                dao.clearOrphanOfflineCache()
                                rows.chunked(500).forEach { dao.putOrphanOfflineCache(it) }
                            }
                        } else if (syncedOrphanOverflow != null || dao.hasOrphanOfflineCache()) {
                            dao.clearOrphanOfflineCache()
                        }
                        syncedOrphanOverflow = overflowSet
                    }
                }
                inline.isNotEmpty() to inline.ifEmpty { listOf("") }
            }
            .distinctUntilChanged()
            .shareIn(scope, SharingStarted.WhileSubscribed(5_000L), replay = 1)
    }

    val workCountsBySource: StateFlow<Map<String, Int>> by lazy {
        dao.observeWorkCountsBySource()
            .map { rows -> rows.associate { it.sourceId to it.count } }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyMap())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val visibleWorkCountState: StateFlow<Int?> by lazy {
        syncedOrphanQueryArgs
            .flatMapLatest { (hasOrphan, list) -> dao.observeVisibleWorkCount(hasOrphan, list) }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), null)
    }

    val visibleWorkCount: StateFlow<Int> by lazy {
        visibleWorkCountState
            .map { it ?: 0 }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), 0)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val seriesSummaries: StateFlow<List<SeriesSummary>> by lazy {
        syncedOrphanQueryArgs
            .flatMapLatest { (hasOrphan, list) -> dao.observeSeriesSummaries(hasOrphan, list) }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    }

    val playlists: StateFlow<List<PlaylistSummary>> by lazy {
        dao.observePlaylistSummaries()
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    }

    private data class PagedWorksKey(val filter: LibraryQueryFilter, val sort: String)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class TrackedSharedFlow<T>(
        private val delegate: SharedFlow<T>,
        private val onSubscribe: () -> Unit,
        private val onUnsubscribe: () -> Unit,
    ) : SharedFlow<T> by delegate {
        override suspend fun collect(collector: FlowCollector<T>): Nothing {
            onSubscribe()
            try {
                delegate.collect(collector)
            } finally {
                onUnsubscribe()
            }
        }
    }

    private class CachedPagedWorks(
        val cacheScope: CoroutineScope,
        val activeCollectors: AtomicInteger,
        val everCollected: AtomicBoolean,
        val evicted: AtomicBoolean,
        val flow: Flow<PagingData<WorkEntity>>,
        var idleJob: Job? = null,
    )

    private fun scheduleIdleEviction(key: PagedWorksKey, entry: CachedPagedWorks) {
        entry.idleJob?.cancel()
        var scheduled: Job? = null
        scheduled = scope.launch {
            delay(15_000L)
            val shouldCancel =
                synchronized(pagedWorksCache) {
                    if (
                        entry.idleJob === scheduled &&
                            entry.activeCollectors.get() == 0 &&
                            !entry.evicted.get()
                    ) {
                        entry.idleJob = null
                        if (pagedWorksCache[key] === entry) pagedWorksCache.remove(key)
                        entry.evicted.set(true)
                        true
                    } else {
                        false
                    }
                }
            if (shouldCancel) entry.cacheScope.cancel()
        }
        entry.idleJob = scheduled
    }

    private val pagedWorksCache: LinkedHashMap<PagedWorksKey, CachedPagedWorks> =
        object : LinkedHashMap<PagedWorksKey, CachedPagedWorks>(8, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<PagedWorksKey, CachedPagedWorks>?,
            ): Boolean {
                if (size > 6) {
                    val entry = eldest?.value
                    if (entry != null) {
                        entry.evicted.set(true)
                        if (entry.activeCollectors.get() == 0) {
                            entry.idleJob?.cancel()
                            // Grace window so a caller that just received this flow can still
                            // start collecting before the evicted scope is torn down.
                            var graceJob: Job? = null
                            graceJob = scope.launch {
                                delay(5_000L)
                                val shouldCancel =
                                    synchronized(pagedWorksCache) {
                                        entry.idleJob === graceJob &&
                                            entry.activeCollectors.get() == 0 &&
                                            entry.evicted.get()
                                    }
                                if (shouldCancel) {
                                    entry.cacheScope.cancel()
                                }
                            }
                            entry.idleJob = graceJob
                        }
                    }
                    return true
                }
                return false
            }
        }

    private val resumeWorkCache = lruMap<String, WorkEntity>(4)

    private val dlsitePurchasesCache = lruMap<String, StateFlow<List<DlsiteOwnedWork>?>>(4)

    fun cachedResumeWork(workId: String): WorkEntity? =
        synchronized(resumeWorkCache) { resumeWorkCache[workId] }

    internal fun invalidateResumeWork(workId: String) {
        synchronized(resumeWorkCache) { resumeWorkCache.remove(workId) }
    }

    internal fun clearResumeWorkCache() {
        synchronized(resumeWorkCache) { resumeWorkCache.clear() }
    }

    internal fun evictDlsitePurchases(sourceId: String) {
        synchronized(dlsitePurchasesCache) { dlsitePurchasesCache.remove(sourceId) }
    }

    suspend fun loadResumeWork(workId: String): WorkEntity? {
        val work =
            withContext(Dispatchers.IO) {
                val w = dao.work(workId) ?: return@withContext null
                val visible =
                    w.sourceId != null ||
                        w.offlineAttachments ||
                        w.id in orphanOfflineWorkIds.value ||
                        run {
                            val tracks = dao.tracksForWork(w.id)
                            if (tracks.isEmpty()) false
                            else {
                                val completed = media.snapshotCompletedDownloads()
                                tracks.any { it.id in completed }
                            }
                        }
                if (visible) w else null
            }
        synchronized(resumeWorkCache) {
            if (work != null) resumeWorkCache[workId] = work else resumeWorkCache.remove(workId)
        }
        return work
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun pagedWorks(filter: LibraryQueryFilter, sort: String): Flow<PagingData<WorkEntity>> {
        val key = PagedWorksKey(filter, sort)
        return synchronized(pagedWorksCache) {
            val existing = pagedWorksCache[key]
            if (existing != null && existing.cacheScope.isActive && !existing.evicted.get()) {
                existing.idleJob?.cancel()
                existing.idleJob = null
                if (existing.activeCollectors.get() == 0) {
                    scheduleIdleEviction(key, existing)
                }
                return@synchronized existing.flow
            }
            pagedWorksCache.remove(key)
            val cacheScope =
                CoroutineScope(
                    scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]),
                )
            val activeCollectors = AtomicInteger(0)
            val everCollected = AtomicBoolean(false)
            val evicted = AtomicBoolean(false)
            val needsProgressTable =
                filter.listenFilter != ListenFilter.ALL || sort == LibrarySort.RECENT
            val cached =
                syncedOrphanQueryArgs
                    .flatMapLatest { (hasOrphan, orphanList) ->
                        val trimmed = filter.query.trim()
                        val fts = if (trimmed.isNotEmpty()) buildFtsQueryOrNull(trimmed) else null
                        val like = if (trimmed.isNotEmpty()) escapeLikePattern(trimmed) else null
                        val artistLike =
                            filter.artist?.trim()?.takeIf(String::isNotEmpty)?.let {
                                escapeLikePattern(it)
                            }
                        val tagLike =
                            filter.tag?.trim()?.takeIf(String::isNotEmpty)?.let {
                                escapeLikePattern(it)
                            }
                        Pager(
                                config =
                                    PagingConfig(
                                        pageSize = 40,
                                        initialLoadSize = 60,
                                        prefetchDistance = 20,
                                        enablePlaceholders = true,
                                    ),
                                pagingSourceFactory = {
                                    if (needsProgressTable) {
                                        dao.pagingWorks(
                                            hasOrphanOffline = hasOrphan,
                                            orphanOfflineIds = orphanList,
                                            favoriteOnly = filter.favoriteOnly,
                                            offlineOnly = filter.offlineOnly,
                                            series = filter.series,
                                            sourceId = filter.sourceId,
                                            artistFilter = artistLike,
                                            tagFilter = tagLike,
                                            hasSubtitlesOnly = filter.hasSubtitlesOnly,
                                            listenFilter = filter.listenFilter,
                                            ftsQuery = fts,
                                            likePattern = like,
                                            sort = sort,
                                        )
                                    } else if (sort == LibrarySort.ADDED_DESC) {
                                        dao.pagingWorksAddedDesc(
                                            hasOrphanOffline = hasOrphan,
                                            orphanOfflineIds = orphanList,
                                            favoriteOnly = filter.favoriteOnly,
                                            offlineOnly = filter.offlineOnly,
                                            series = filter.series,
                                            sourceId = filter.sourceId,
                                            artistFilter = artistLike,
                                            tagFilter = tagLike,
                                            hasSubtitlesOnly = filter.hasSubtitlesOnly,
                                            ftsQuery = fts,
                                            likePattern = like,
                                        )
                                    } else if (sort == LibrarySort.ADDED_ASC) {
                                        dao.pagingWorksAddedAsc(
                                            hasOrphanOffline = hasOrphan,
                                            orphanOfflineIds = orphanList,
                                            favoriteOnly = filter.favoriteOnly,
                                            offlineOnly = filter.offlineOnly,
                                            series = filter.series,
                                            sourceId = filter.sourceId,
                                            artistFilter = artistLike,
                                            tagFilter = tagLike,
                                            hasSubtitlesOnly = filter.hasSubtitlesOnly,
                                            ftsQuery = fts,
                                            likePattern = like,
                                        )
                                    } else {
                                        dao.pagingWorksWithoutProgress(
                                            hasOrphanOffline = hasOrphan,
                                            orphanOfflineIds = orphanList,
                                            favoriteOnly = filter.favoriteOnly,
                                            offlineOnly = filter.offlineOnly,
                                            series = filter.series,
                                            sourceId = filter.sourceId,
                                            artistFilter = artistLike,
                                            tagFilter = tagLike,
                                            hasSubtitlesOnly = filter.hasSubtitlesOnly,
                                            ftsQuery = fts,
                                            likePattern = like,
                                            sort = sort,
                                        )
                                    }
                                },
                            )
                            .flow
                    }
                    .cachedIn(cacheScope)
            lateinit var entry: CachedPagedWorks
            val onSubscribe = {
                synchronized(pagedWorksCache) {
                    everCollected.set(true)
                    activeCollectors.incrementAndGet()
                    entry.idleJob?.cancel()
                    entry.idleJob = null
                }
            }
            val onUnsubscribe = {
                val shouldCancel =
                    synchronized(pagedWorksCache) {
                        val remaining = activeCollectors.decrementAndGet()
                        if (remaining == 0) {
                            if (evicted.get()) {
                                entry.idleJob?.cancel()
                                entry.idleJob = null
                                true
                            } else {
                                scheduleIdleEviction(key, entry)
                                false
                            }
                        } else {
                            false
                        }
                    }
                if (shouldCancel) cacheScope.cancel()
            }
            val trackedFlow: Flow<PagingData<WorkEntity>> =
                if (cached is SharedFlow<PagingData<WorkEntity>>) {
                    TrackedSharedFlow(cached, onSubscribe, onUnsubscribe)
                } else {
                    cached.onStart { onSubscribe() }.onCompletion { onUnsubscribe() }
                }
            entry =
                CachedPagedWorks(
                    cacheScope,
                    activeCollectors,
                    everCollected,
                    evicted,
                    trackedFlow,
                )
            pagedWorksCache[key] = entry
            // Schedule idle eviction immediately so flows created but never collected do not leak
            // their cacheScope; onSubscribe cancels this job as soon as collection starts.
            scheduleIdleEviction(key, entry)
            entry.flow
        }
    }

    val progress: StateFlow<List<ProgressEntity>> by lazy {
        dao.observeProgress().stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    }

    val workProgressSummaries: StateFlow<Map<String, WorkProgressSummary>> by lazy {
        dao.observeWorkProgressSummaries()
            .conflate()
            .map { list -> list.associateBy { it.workId } }
            .distinctUntilChanged { old, new ->
                if (old.size != new.size) return@distinctUntilChanged false
                old.all { (id, prev) ->
                    val cur = new[id] ?: return@all false
                    val prevBucket = prev.fraction()?.let { (it * 100f).toInt() } ?: -1
                    val curBucket = cur.fraction()?.let { (it * 100f).toInt() } ?: -1
                    prevBucket == curBucket
                }
            }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyMap())
    }

    val subtitleWorkIds: StateFlow<Set<String>> by lazy {
        dao.observeSubtitleWorkIds()
            .map { it.toSet() }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptySet())
    }

    val bookmarks: StateFlow<List<BookmarkEntity>> by lazy {
        dao.observeBookmarks().stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    }

    private val progressWriter =
        ProgressWriter(
            scope,
            {
                dao.saveProgressAndTrackPosition(it.workId, it.trackId, it.positionMs, it.updatedAt)
            },
            { Log.w("WhispProgress", "Progress write deferred: ${it.javaClass.simpleName}") },
        )

    suspend fun <T> withWorkLock(workId: String, block: suspend () -> T): T =
        workLocks.withLock(workId, block)

    suspend fun <T> withWorkLocks(workIds: Collection<String>, block: suspend () -> T): T =
        workLocks.withLocks(workIds, naturalOrder(), block)

    fun offlineFile(id: String): File? = File(offlineDir, id).takeIf { it.isFile }

    fun savePlaybackProgress(entity: ProgressEntity) = progressWriter.save(entity)

    fun savePlaybackProgressImmediate(entity: ProgressEntity) = progressWriter.saveImmediate(entity)

    suspend fun flushPlaybackProgress() = progressWriter.flush()

    fun observeDetails(workId: String): Flow<WorkDetails?> = dao.observeDetails(workId)

    fun observeWorksByIds(ids: Collection<String>): Flow<List<WorkEntity>> {
        val unique = ids.distinct()
        if (unique.isEmpty()) return flowOf(emptyList())
        val chunks = unique.chunked(500)
        if (chunks.size == 1) return dao.observeWorksByIds(chunks[0])
        return combine(chunks.map { dao.observeWorksByIds(it) }) { arrays ->
            arrays.flatMap { it }
        }
    }

    fun observeWorkVolumeOffset(workId: String): Flow<Float> =
        dao.observeWorkVolumeOffset(workId).map { it ?: 0f }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeWorksByRj(rj: String): Flow<List<WorkEntity>> =
        syncedOrphanQueryArgs.flatMapLatest { (hasOrphan, list) ->
            dao.observeWorksByRj(rj, hasOrphan, list)
        }

    fun observeLatestProgress(): Flow<ProgressEntity?> = dao.observeLatestProgress()

    fun observeRecentProgress(limit: Int = 2): Flow<List<ProgressEntity>> =
        dao.observeRecentProgress(limit)

    fun observeProgress(workId: String): Flow<ProgressEntity?> = dao.observeProgressForWork(workId)

    fun observeBookmarks(workId: String): Flow<List<BookmarkEntity>> =
        dao.observeBookmarksForWork(workId)

    fun observePlaylistItems(playlistId: String): Flow<List<PlaylistItemEntity>> =
        dao.observePlaylistItems(playlistId)

    suspend fun workDetails(id: String): WorkDetails? = dao.details(id)

    suspend fun track(id: String): TrackEntity? = dao.track(id)

    suspend fun progress(workId: String): ProgressEntity? = dao.progress(workId)

    suspend fun latestDetails(): WorkDetails? {
        flushPlaybackProgress()
        val latest = dao.latestProgress() ?: return null
        return dao.details(latest.workId)
    }

    suspend fun searchWorkIds(query: String): Set<String> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptySet()
            val ftsQuery = buildFtsQueryOrNull(trimmed)
            val likePattern = escapeLikePattern(trimmed)
            val ftsMatches =
                if (ftsQuery != null) {
                    try {
                        dao.searchWorkIdsFts(ftsQuery).toSet()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptySet()
                    }
                } else {
                    emptySet()
                }
            val likeMatches = dao.searchWorkIds(likePattern).toSet()
            if (ftsMatches.isEmpty()) likeMatches else ftsMatches + likeMatches
        }

    suspend fun loadSubtitleOffset(trackId: String): Long =
        withContext(Dispatchers.IO) { dao.trackState(trackId)?.subtitleOffsetMs ?: 0L }

    suspend fun loadSubtitleSelection(trackId: String): TrackSubtitleSelection? =
        withContext(Dispatchers.IO) { dao.trackState(trackId)?.subtitleSelectionOrNull() }

    suspend fun loadSavedTrackPosition(trackId: String): Long =
        withContext(Dispatchers.IO) { dao.trackState(trackId)?.positionMs ?: 0L }

    fun observeTrackState(trackId: String): Flow<TrackStateEntity?> = dao.observeTrackState(trackId)

    fun observeTrackSubtitleId(trackId: String): Flow<String?> = dao.observeTrackSubtitleId(trackId)

    suspend fun setTrackSubtitleOffset(trackId: String, offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-10_000L, 10_000L)
        latestSubtitleOffsetTargets[trackId] = clamped
        subtitleOffsetLocks.withLock(trackId) {
            val latest = latestSubtitleOffsetTargets[trackId] ?: clamped
            dao.upsertTrackSubtitleOffset(trackId, latest, System.currentTimeMillis())
        }
    }

    suspend fun setTrackSubtitleSelection(trackId: String, selection: TrackSubtitleSelection?) {
        val primary = selection?.primaryId
        val secondary = selection?.secondaryId?.takeIf { it != primary }
        dao.upsertTrackSubtitleSelection(trackId, primary, secondary, System.currentTimeMillis())
    }

    suspend fun rememberTrackPosition(trackId: String, positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        dao.upsertTrackPosition(trackId, clamped, System.currentTimeMillis())
    }

    suspend fun toggleFavorite(id: String) {
        dao.toggleFavorite(id)
        invalidateResumeWork(id)
    }

    suspend fun toggleFavoriteBatch(ids: List<String>): Int {
        val unique = ids.distinct()
        if (unique.isEmpty()) return 0
        var updated = 0
        database.withTransaction {
            unique.chunked(500).forEach { updated += dao.toggleFavorites(it) }
        }
        unique.forEach(::invalidateResumeWork)
        return updated
    }

    suspend fun editWorkIdentity(id: String, title: String, artist: String) {
        dao.updateWorkIdentity(id, title, artist)
        invalidateResumeWork(id)
    }

    suspend fun updateWorkTags(id: String, rawTags: String) {
        val normalized = normalizeUserTags(rawTags)
        dao.updateWorkTags(id, normalized)
        invalidateResumeWork(id)
    }

    suspend fun updateWorkVolumeOffset(id: String, db: Float) {
        val safeDb = if (db.isFinite()) db.coerceIn(-12f, 12f) else 0f
        dao.updateWorkVolumeOffset(id, safeDb)
        invalidateResumeWork(id)
    }

    suspend fun saveBookmark(bookmark: BookmarkEntity) = dao.saveBookmark(bookmark)

    suspend fun deleteBookmark(id: String) = dao.deleteBookmark(id)

    // Playlists CRUD
    suspend fun createPlaylist(name: String): String = playlistStore.createPlaylist(name)

    suspend fun renamePlaylist(id: String, name: String) = playlistStore.renamePlaylist(id, name)

    suspend fun deletePlaylist(id: String) = playlistStore.deletePlaylist(id)

    suspend fun addToPlaylist(
        playlistId: String,
        workId: String,
        trackId: String,
        startMs: Long? = null,
        endMs: Long? = null,
        label: String? = null,
    ) = playlistStore.addToPlaylist(playlistId, workId, trackId, startMs, endMs, label)

    suspend fun addTracksToPlaylist(playlistId: String, workId: String, trackIds: List<String>) =
        playlistStore.addTracksToPlaylist(playlistId, workId, trackIds)

    suspend fun removePlaylistItem(playlistId: String, itemId: String) =
        playlistStore.removePlaylistItem(playlistId, itemId)

    suspend fun movePlaylistItem(playlistId: String, itemId: String, delta: Int) =
        playlistStore.movePlaylistItem(playlistId, itemId, delta)

    fun dlsiteDetails(id: String): Flow<DlsiteDetails?> =
        dao.observeDlsiteMetadata(id)
            .map { decodeDlsiteDetails(it?.snapshot) }
            .flowOn(Dispatchers.Default)

    suspend fun readDlsiteDetails(id: String): DlsiteDetails? =
        withContext(Dispatchers.Default) { decodeDlsiteDetails(dao.dlsiteMetadata(id)?.snapshot) }

    internal suspend fun saveDlsiteDetailsInTx(
        id: String,
        details: DlsiteDetails,
        currentSearchMetadata: String? = null,
    ) {
        val previous = decodeDlsiteDetails(dao.dlsiteMetadata(id)?.snapshot)
        val merged = details.preserving(previous)
        dao.putDlsiteMetadata(DlsiteMetadataEntity(id, merged.encode()))
        val meta = buildSearchMetadata(merged)
        if (meta != currentSearchMetadata) dao.updateWorkSearchMetadata(id, meta)
    }

    suspend fun saveDlsiteDetails(id: String, details: DlsiteDetails) =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val work = dao.work(id)
                if (work != null && work.rj.equals(details.rj, ignoreCase = true)) {
                    saveDlsiteDetailsInTx(id, details, work.searchMetadata)
                }
            }
        }

    fun dlsitePurchases(sourceId: String): Flow<List<DlsiteOwnedWork>> = flow {
        var previousDecoded = emptyMap<String, Pair<String, DlsiteOwnedWork>>()
        dao.observeDlsitePurchases(sourceId).collect { rows ->
            val nextDecoded = HashMap<String, Pair<String, DlsiteOwnedWork>>(rows.size)
            val list = rows.mapNotNull { row ->
                val cached = previousDecoded[row.workno]
                val decoded =
                    if (cached != null && cached.first == row.snapshot) cached.second
                    else decodeOwnedWork(row.snapshot)
                if (decoded != null) {
                    nextDecoded[row.workno] = row.snapshot to decoded
                }
                decoded
            }
            previousDecoded = nextDecoded
            emit(list)
        }
    }
        .flowOn(Dispatchers.Default)

    fun dlsitePurchasesState(sourceId: String): StateFlow<List<DlsiteOwnedWork>?> =
        synchronized(dlsitePurchasesCache) {
            dlsitePurchasesCache.getOrPut(sourceId) {
                dlsitePurchases(sourceId)
                    .distinctUntilChanged()
                    .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), null)
            }
        }

    suspend fun availableTracks(work: WorkEntity, tracks: List<TrackEntity>): List<TrackEntity> =
        withContext(ioDispatcher) {
            val sourceOnline = work.sourceId != null && dao.source(work.sourceId) != null
            if (sourceOnline) tracks
            else {
                val completed = media.snapshotCompletedDownloads()
                tracks.filter { offlineFile(it.id) != null || it.id in completed }
            }
        }

    suspend fun resolveTrackUri(
        track: TrackEntity,
        work: WorkEntity,
        ignoreCompleted: Boolean = false,
    ): String {
        if (!ignoreCompleted) {
            offlineFile(track.id)?.let {
                return Uri.fromFile(it).toString()
            }
            media.completedUri(track.id)?.let {
                return it
            }
        }
        return sources.routeUri(work.sourceId, track.id, track.uri)
    }

    /**
     * Batch-resolves track URIs for a queue in O(1) database/index queries instead of N+1 per-track
     * Room & DownloadIndex lookups.
     */
    suspend fun resolveTrackUris(
        tracks: List<TrackEntity>,
        work: WorkEntity,
        ignoreCompleted: Boolean = false,
    ): Map<String, String> =
        withContext(ioDispatcher) {
            if (tracks.isEmpty()) return@withContext emptyMap()
            val completed = if (ignoreCompleted) emptyMap() else media.completedUrisSnapshot()
            // Avoid full offlineDir.list() directory scan for typical small queues.
            val offlineNames =
                if (!ignoreCompleted && tracks.size > 32) offlineDir.list()?.toHashSet().orEmpty()
                else null
            var cachedKind: SourceKind? = null
            var kindLoaded = false
            buildMap(tracks.size) {
                for (track in tracks) {
                    if (!ignoreCompleted && (offlineNames == null || track.id in offlineNames)) {
                        val file = File(offlineDir, track.id)
                        if (file.isFile) {
                            put(track.id, Uri.fromFile(file).toString())
                            continue
                        }
                    }
                    if (!ignoreCompleted) {
                        completed[track.id]?.let {
                            put(track.id, it)
                            continue
                        }
                    }
                    val sourceId = work.sourceId
                    if (sourceId == null || track.uri.isBlank()) {
                        throw IOException("文件已移动或来源已移除")
                    }
                    if (!kindLoaded) {
                        cachedKind = dao.source(sourceId)?.kindType
                        kindLoaded = true
                    }
                    val kind = cachedKind ?: throw IOException("来源已移除")
                    put(track.id, sources.routeUriForKind(kind, sourceId, track.id, track.uri))
                }
            }
        }

    suspend fun readAsset(id: String, limit: Int = 8 * 1024 * 1024): ByteArray =
        Buffer().also { streamAssetToSink(id, it, limit) }.readByteArray()

    suspend fun streamAssetToSink(
        id: String,
        sink: BufferedSink,
        limit: Int = 64 * 1024 * 1024,
    ): Long =
        withContext(Dispatchers.IO) {
            (offlineFile(id) ?: File(customArtworkDir, id).takeIf { it.isFile })?.let { file ->
                return@withContext file.inputStream().use { copyBounded(it, sink, limit) }
            }
            dao.workByCover(id)?.coverUrl?.let { url ->
                return@withContext sources.streamDlsiteToSink(url, sink, limit)
            }
            val (workId, uri) =
                dao.attachment(id)?.let { it.workId to it.uri }
                    ?: dao.track(id)?.let { it.workId to it.uri }
                    ?: throw IOException("文件已移动或来源已移除")
            val work = dao.work(workId) ?: throw IOException("作品已移除")
            sources.streamRemoteToSink(work.sourceId, id, uri, sink, limit)
        }

    suspend fun addLocal(root: String, name: String): String = sourceMutations.addLocal(root, name)

    suspend fun addWebDav(name: String, root: String, username: String, password: String): String =
        sourceMutations.addWebDav(name, root, username, password)

    suspend fun addSmb(
        name: String,
        root: String,
        username: String,
        password: String,
        encrypt: Boolean? = null,
    ): String = sourceMutations.addSmb(name, root, username, password, encrypt)

    suspend fun addNfs(
        name: String,
        root: String,
        version: Int = 4,
        uid: Int = 65534,
        gid: Int = 65534,
    ): String = sourceMutations.addNfs(name, root, version, uid, gid)

    suspend fun ensureDefaultAsmrOne(): String = sourceMutations.ensureDefaultAsmrOne()

    suspend fun addAsmrOne(
        name: String = "ASMR.ONE",
        root: String = AsmrOneClient.API_ROOT,
        token: String = "",
    ): String = sourceMutations.addAsmrOne(name, root, token)

    suspend fun updateAsmrOneConfig(
        sourceId: String,
        name: String,
        root: String,
        token: String? = null,
    ): Boolean = sourceMutations.updateAsmrOneConfig(sourceId, name, root, token)

    suspend fun switchAsmrMirror(sourceId: String, newRoot: String): Boolean =
        sourceMutations.switchAsmrMirror(sourceId, newRoot)

    suspend fun switchAsmrMirrorIfUnchanged(
        sourceId: String,
        expectedRoot: String,
        newRoot: String,
    ): Boolean = sourceMutations.switchAsmrMirrorIfUnchanged(sourceId, expectedRoot, newRoot)

    suspend fun loginAsmrOne(
        sourceId: String,
        username: String,
        password: String,
        rootOverride: String? = null,
    ): AsmrSession = sourceMutations.loginAsmrOne(sourceId, username, password, rootOverride)

    suspend fun addAndLoginAsmrOne(
        name: String,
        root: String,
        username: String,
        password: String,
    ): Pair<String, AsmrSession> =
        sourceMutations.addAndLoginAsmrOne(name, root, username, password)

    suspend fun verifyAsmrSession(sourceId: String): AsmrSession =
        sourceMutations.verifyAsmrSession(sourceId)

    suspend fun logoutAsmrOne(sourceId: String) = sourceMutations.logoutAsmrOne(sourceId)
}

internal fun buildSearchMetadata(details: DlsiteDetails?): String {
    if (details == null) return ""
    val parts = buildList {
        details.circle?.takeIf(String::isNotBlank)?.let(::add)
        details.series?.takeIf(String::isNotBlank)?.let(::add)
        details.credits.forEach { if (it.name.isNotBlank()) add(it.name) }
        details.genres.forEach { if (it.name.isNotBlank()) add(it.name) }
    }
    return parts.distinct().joinToString(" ")
}

internal fun normalizeUserTags(raw: String): String =
    raw.split(',', '，', '、', '\n', '#')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(24)
        .joinToString(", ")

internal fun parseUserTags(raw: String): List<String> =
    if (raw.isBlank()) emptyList()
    else raw.split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

private val ftsAsciiWordQuery = Regex("^[A-Za-z0-9\\s_-]+$")
private val ftsDigitsOnly = Regex("^\\d+$")
private val ftsTokenSplit = Regex("[\\s_-]+")

internal fun escapeLikePattern(raw: String): String =
    buildString(raw.length + 2) {
        append('%')
        for (ch in raw) {
            if (ch == '\\' || ch == '%' || ch == '_') append('\\')
            append(ch)
        }
        append('%')
    }

internal fun buildFtsQueryOrNull(query: String): String? {
    val trimmed = query.trim()
    if (trimmed.isEmpty() || !ftsAsciiWordQuery.matches(trimmed)) return null
    // Pure numeric queries (e.g. "012345" for RJ012345) fall back to LIKE substring matching
    // because FTS4 prefix queries only match token starts.
    if (ftsDigitsOnly.matches(trimmed)) return null
    val tokens = ftsTokenSplit.split(trimmed).filter { it.isNotEmpty() }
    // Fall back to LIKE when any token is 1 character (e.g. "Track 1") rather than silently
    // dropping it and matching unrelated works.
    if (tokens.isEmpty() || tokens.any { it.length < 2 }) return null
    // Lowercase all tokens so uppercase SQLite FTS4 operators (OR/AND/NOT/NEAR) are treated as
    // literal terms under the case-insensitive unicode61 tokenizer.
    return tokens.joinToString(" ") { "${it.lowercase()}*" }
}
