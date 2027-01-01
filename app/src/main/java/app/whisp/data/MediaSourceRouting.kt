// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadProgress
import androidx.media3.exoplayer.scheduler.Requirements
import java.io.File
import java.util.TreeSet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Same LRU policy as Media3, using only Cache's public API and an internal span index lock so
 * callers never depend on SimpleCache's private monitor object.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AdjustableCacheEvictor(
    limit: Long,
    private val changed: () -> Unit = {},
) : CacheEvictor {
    private val lock = Any()
    @Volatile private var limit: Long = limit.coerceAtLeast(0)
    private val spans =
        TreeSet<CacheSpan>(
            compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it.key }.thenBy { it.position },
        )
    private var bytes = 0L

    fun setLimit(newLimit: Long) {
        limit = newLimit.coerceAtLeast(0)
    }

    fun evictToCurrentLimit(cache: Cache) {
        evict(cache, 0)
    }

    fun resize(cache: Cache, newLimit: Long) {
        limit = newLimit.coerceAtLeast(0)
        evict(cache, 0)
    }

    override fun requiresCacheSpanTouches() = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        evict(cache, length.coerceAtLeast(0))
        changed()
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        synchronized(lock) { if (spans.add(span)) bytes += span.length }
        evict(cache, 0)
        changed()
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        val removed =
            synchronized(lock) { spans.remove(span).also { if (it) bytes -= span.length } }
        if (removed) changed()
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        synchronized(lock) {
            spans.remove(oldSpan)
            spans.add(newSpan)
        }
    }

    private fun evict(cache: Cache, incoming: Long) {
        val skipped = mutableSetOf<CacheSpan>()
        while (true) {
            val candidate =
                synchronized(lock) {
                    if (bytes + incoming <= limit) null else spans.firstOrNull { it !in skipped }
                } ?: break
            cache.removeSpan(candidate)
            val stillPresent = synchronized(lock) { candidate in spans }
            if (stillPresent) skipped += candidate
        }
    }
}

/**
 * Owns lazy Media3 DataSource routing, streaming/download SimpleCaches, and DownloadManager state.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MediaSourceRouting(
    context: Context,
    scope: CoroutineScope,
    private val sources: SourceRegistry,
    private val headersFor: (String) -> Map<String, String>,
    private val storageChanged: () -> Unit,
    streamingCacheMiBUpdates: Flow<Int>,
    wifiOnlyDownloadsUpdates: Flow<Boolean> = flowOf(true),
    private val onWifiOnlyChanged: () -> Unit = {},
    private val messages: MutableSharedFlow<String>,
    private val downloadCacheDir: File = File(context.filesDir, "offline/audio"),
    private val streamingCacheDir: File = File(context.cacheDir, "streaming"),
    warmCachesInBackground: Boolean = true,
) {
    companion object {
        internal fun downloadRequirements(wifiOnly: Boolean): Requirements =
            Requirements(
                if (wifiOnly) Requirements.DEVICE_STORAGE_NOT_LOW or Requirements.NETWORK_UNMETERED
                else Requirements.DEVICE_STORAGE_NOT_LOW,
            )
    }

    @Volatile private var currentWifiOnlyDownloads: Boolean = true

    internal val isWifiOnlyDownloads: Boolean
        get() = currentWifiOnlyDownloads

    private val streamingLimitLock = Any()
    private var configuredStreamingLimitBytes: Long = Long.MAX_VALUE
    private var initializedStreamingCache: SimpleCache? = null
    private val streamingEvictor = AdjustableCacheEvictor(Long.MAX_VALUE, storageChanged)
    private val mediaDatabaseLazy = lazy { StandaloneDatabaseProvider(context) }
    private val mediaDatabase by mediaDatabaseLazy
    private val downloadCacheLazy = lazy {
        SimpleCache(downloadCacheDir, NoOpCacheEvictor(), mediaDatabase)
    }
    val downloadCache: SimpleCache by downloadCacheLazy
    private val streamingCacheLazy = lazy {
        val cache = SimpleCache(streamingCacheDir, streamingEvictor, mediaDatabase)
        val pendingLimit =
            synchronized(streamingLimitLock) {
                initializedStreamingCache = cache
                configuredStreamingLimitBytes
            }
        if (pendingLimit < Long.MAX_VALUE) {
            streamingEvictor.evictToCurrentLimit(cache)
        }
        cache
    }
    val streamingCache: SimpleCache by streamingCacheLazy

    internal fun releaseForTest() {
        if (downloadCacheLazy.isInitialized()) {
            try {
                downloadCache.release()
            } catch (_: Exception) {}
        }
        if (streamingCacheLazy.isInitialized()) {
            try {
                streamingCache.release()
            } catch (_: Exception) {}
        }
        if (mediaDatabaseLazy.isInitialized()) {
            try {
                mediaDatabase.close()
            } catch (_: Exception) {}
        }
    }

    // Lazy scheme-dispatched DataSource: instantiates only the single backend needed for open().
    private val networkFactory = DataSource.Factory {
        object : DelegatingDataSource() {
            override fun open(spec: DataSpec): Long =
                attachActive(sources.createDataSourceForScheme(spec.uri.scheme, headersFor))
                    .open(spec)
        }
    }

    private val localDirectFactory: DataSource.Factory by lazy {
        androidx.media3.datasource.DefaultDataSource.Factory(context)
    }

    private val streamingFactory: DataSource.Factory by lazy {
        CacheDataSource.Factory()
            .setCache(streamingCache)
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory().setCache(streamingCache).setFragmentSize(16L * MIB),
            )
            .setUpstreamDataSourceFactory(networkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private val cachedPlaybackFactory: DataSource.Factory by lazy {
        CacheDataSource.Factory()
            .setCache(downloadCache)
            // Only DownloadManager writes pinned copies so paused playback never blocks downloads.
            .setCacheWriteDataSinkFactory(null)
            .setUpstreamDataSourceFactory(streamingFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private val localWithDownloadCacheFactory: DataSource.Factory by lazy {
        CacheDataSource.Factory()
            .setCache(downloadCache)
            .setCacheWriteDataSinkFactory(null)
            .setUpstreamDataSourceFactory(localDirectFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * Routes local content:// and file:// media through downloadCache (read-only) before falling
     * back to DefaultDataSource, so offline-pinned local SAF tracks still play after the original
     * document or source is removed while normal local playback never writes to streamingCache.
     */
    val playbackFactory: DataSource.Factory by lazy {
        DataSource.Factory {
            object : DelegatingDataSource() {
                override fun open(spec: DataSpec): Long {
                    val scheme = spec.uri.scheme?.lowercase()
                    val delegate =
                        if (scheme == "file" || scheme == "content") {
                            if (spec.key != null) localWithDownloadCacheFactory.createDataSource()
                            else localDirectFactory.createDataSource()
                        } else {
                            cachedPlaybackFactory.createDataSource()
                        }
                    return attachActive(delegate).open(spec)
                }
            }
        }
    }

    /**
     * Reuses already-cached streaming fragments during offline downloads before hitting the network
     * upstream, avoiding duplicate data transfer after previewing a work.
     */
    private val downloadUpstreamFactory: DataSource.Factory by lazy {
        CacheDataSource.Factory()
            .setCache(streamingCache)
            .setCacheWriteDataSinkFactory(null)
            .setUpstreamDataSourceFactory(networkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    val completedDownloads = MutableStateFlow<Set<String>>(emptySet())
    val downloads = MutableStateFlow<Map<String, Download>>(emptyMap())
    val downloadsLoaded = MutableStateFlow(!warmCachesInBackground)
    private val downloadRefresh = Channel<Unit>(Channel.CONFLATED)
    private val activeDownloads = MutableStateFlow(false)

    private val mainHandler = Handler(Looper.getMainLooper())

    private val onDownloadChangedListeners =
        java.util.concurrent.CopyOnWriteArrayList<(String, Int) -> Unit>()
    private val onDownloadRemovedListeners =
        java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val onDownloadIdleListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addOnDownloadChangedListener(listener: (String, Int) -> Unit) {
        onDownloadChangedListeners += listener
    }

    fun addOnDownloadRemovedListener(listener: (String) -> Unit) {
        onDownloadRemovedListeners += listener
    }

    fun addOnDownloadIdleListener(listener: () -> Unit) {
        onDownloadIdleListeners += listener
    }

    private val downloadManagerLazy: Lazy<DownloadManager> = lazy {
        val executor =
            ThreadPoolExecutor(
                    2,
                    2,
                    30L,
                    TimeUnit.SECONDS,
                    LinkedBlockingQueue(),
                )
                .apply { allowCoreThreadTimeOut(true) }
        val manager =
            DownloadManager(
                context,
                mediaDatabase,
                downloadCache,
                downloadUpstreamFactory,
                executor,
            )
        val configure = {
            manager.maxParallelDownloads = 2
            manager.requirements = downloadRequirements(currentWifiOnlyDownloads)
            manager.addListener(
                object : DownloadManager.Listener {
                    override fun onInitialized(manager: DownloadManager) {
                        downloadRefresh.trySend(Unit)
                    }

                    override fun onDownloadChanged(
                        manager: DownloadManager,
                        download: Download,
                        finalException: Exception?,
                    ) {
                        onDownloadChangedListeners.forEach {
                            it(download.request.id, download.state)
                        }
                        downloadRefresh.trySend(Unit)
                        storageChanged()
                        finalException?.let {
                            messages.tryEmit(
                                if (
                                    generateSequence<Throwable>(it) { cause -> cause.cause }
                                        .any { cause -> cause is DlsiteLoginRequired }
                                )
                                    "DLsite 登录已过期，请在来源页重新登录"
                                else "下载失败，可在来源页重试",
                            )
                        }
                    }

                    override fun onDownloadRemoved(
                        manager: DownloadManager,
                        download: Download,
                    ) {
                        onDownloadRemovedListeners.forEach { it(download.request.id) }
                        downloadRefresh.trySend(Unit)
                        storageChanged()
                    }

                    override fun onIdle(manager: DownloadManager) {
                        onDownloadIdleListeners.forEach { it() }
                    }
                },
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) configure()
        else mainHandler.post(configure)
        manager
    }

    val downloadManager: DownloadManager
        get() = downloadManagerLazy.value

    init {
        scope.launch {
            streamingCacheMiBUpdates.collect { mib ->
                val limit = mib * MIB
                val cache =
                    synchronized(streamingLimitLock) {
                        configuredStreamingLimitBytes = limit
                        streamingEvictor.setLimit(limit)
                        initializedStreamingCache
                    }
                if (cache != null) {
                    streamingEvictor.evictToCurrentLimit(cache)
                }
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            wifiOnlyDownloadsUpdates.distinctUntilChanged().collect { wifiOnly ->
                val changed = currentWifiOnlyDownloads != wifiOnly
                currentWifiOnlyDownloads = wifiOnly
                if (downloadManagerLazy.isInitialized()) {
                    downloadManager.requirements = downloadRequirements(wifiOnly)
                }
                if (changed) onWifiOnlyChanged()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            for (ignored in downloadRefresh) {
                val stored = withContext(Dispatchers.IO) { readDownloads() }
                completedDownloads.value =
                    stored.values
                        .filter { it.state == Download.STATE_COMPLETED }
                        .map { it.request.id }
                        .toSet()
                downloads.value = stored
                downloadsLoaded.value = true
                sampleDownloadProgress()
            }
        }
        // Warm SimpleCaches off the main thread, then instantiate DownloadManager on Main Looper.
        if (warmCachesInBackground) {
            scope.launch(Dispatchers.IO) {
                downloadCache
                streamingCache
                withContext(Dispatchers.Main.immediate) { downloadManager }
                downloadRefresh.trySend(Unit)
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            combine(downloads.subscriptionCount, activeDownloads) { observers, active ->
                    observers > 0 && active
                }
                .distinctUntilChanged()
                .collectLatest { visibleActive ->
                    if (visibleActive)
                        while (isActive) {
                            sampleDownloadProgress()
                            delay(1500)
                        }
                }
        }
    }

    fun isCompleted(trackId: String): Boolean =
        downloadManager.downloadIndex.getDownload(trackId)?.state == Download.STATE_COMPLETED

    fun snapshotCompletedDownloads(): Set<String> = readDownloads(Download.STATE_COMPLETED).keys

    fun snapshotActiveOrCompletedDownloadIds(): Set<String> =
        readDownloads(
                Download.STATE_QUEUED,
                Download.STATE_STOPPED,
                Download.STATE_DOWNLOADING,
                Download.STATE_COMPLETED,
                Download.STATE_RESTARTING,
            )
            .keys

    fun snapshotAllDownloadIds(): Set<String> = readDownloads().keys

    fun completedUri(trackId: String): String? =
        downloadManager.downloadIndex
            .getDownload(trackId)
            ?.takeIf { it.state == Download.STATE_COMPLETED }
            ?.request
            ?.uri
            ?.toString()

    fun completedUrisSnapshot(): Map<String, String> = buildMap {
        for ((id, download) in readDownloads(Download.STATE_COMPLETED)) {
            put(id, download.request.uri.toString())
        }
    }

    fun clearStreamingCache() {
        streamingCache.keys.toList().forEach { streamingCache.removeResource(it) }
    }

    private fun readDownloads(@Download.State vararg states: Int): Map<String, Download> =
        buildMap {
            downloadManager.downloadIndex.getDownloads(*states).use { cursor ->
                while (cursor.moveToNext()) {
                    val download = cursor.download
                    put(download.request.id, download)
                }
            }
        }

    private fun sampleDownloadProgress() {
        val current = downloadManager.currentDownloads
        activeDownloads.value = current.any { it.state == Download.STATE_DOWNLOADING }
        val changed = current.filter { live ->
            val old = downloads.value[live.request.id]
            old == null ||
                old.state != live.state ||
                old.bytesDownloaded != live.bytesDownloaded ||
                old.percentDownloaded != live.percentDownloaded ||
                old.contentLength != live.contentLength
        }
        if (changed.isEmpty()) return
        downloads.update { previous ->
            previous +
                changed.associate { live ->
                    live.request.id to
                        Download(
                            live.request,
                            live.state,
                            live.startTimeMs,
                            live.updateTimeMs,
                            live.contentLength,
                            live.stopReason,
                            live.failureReason,
                            DownloadProgress().apply {
                                bytesDownloaded = live.bytesDownloaded
                                percentDownloaded = live.percentDownloaded
                            },
                        )
                }
        }
    }
}
