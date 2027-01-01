// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import app.whisp.data.*
import app.whisp.playback.PlaybackCoordinator
import app.whisp.system.AudioDeviceMonitor
import coil3.ImageLoader
import coil3.SingletonImageLoader
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Flat dependency container forming an acyclic DAG from storage primitives up to playback
 * coordination, with lazy initialization for non-cold-start protocol clients and services.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class AppGraph(val context: Context) {
    private val uncaughtHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("WhispApp", "Uncaught coroutine error: ${throwable.javaClass.simpleName}", throwable)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + uncaughtHandler)
    val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + uncaughtHandler)

    val database: LibraryDatabase =
        Room.databaseBuilder(context, LibraryDatabase::class.java, "whisp.db")
            .addMigrations(
                LibraryDatabase.MIGRATION_1_2,
                LibraryDatabase.MIGRATION_2_3,
                LibraryDatabase.MIGRATION_3_4,
                LibraryDatabase.MIGRATION_4_5,
                LibraryDatabase.MIGRATION_5_6,
            )
            .addCallback(
                object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        // WAL + synchronous=NORMAL is crash-safe on Android while avoiding extra
                        // fsync stalls on frequent progress checkpoints and library scans.
                        try {
                            db.execSQL("PRAGMA synchronous = NORMAL")
                            db.execSQL("PRAGMA temp_store = MEMORY")
                        } catch (_: Exception) {}
                    }
                },
            )
            .build()

    val secrets by lazy { SecretStore() }
    val settings = SettingsStore(context, scope)
    val audioDevices by lazy { AudioDeviceMonitor(context) }
    val dlsiteDiagnostics by lazy { DlsiteDiagnostics(context) }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }

    // Share underlying ConnectionPool & Dispatcher threads with [http] to cut memory and TLS churn.
    val onlineHttp: OkHttpClient by lazy {
        http
            .newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }

    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val storageChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val offlineDir = File(context.filesDir, "offline/assets")
    private val customArtworkDir = File(context.filesDir, "custom-artwork")

    val sources by lazy {
        SourceRegistry(
            context,
            scope,
            database.library(),
            secrets,
            { http },
            { onlineHttp },
            { dlsiteDiagnostics },
        )
    }

    val media: MediaSourceRouting by lazy {
        MediaSourceRouting(
            context = context,
            scope = scope,
            sources = sources,
            headersFor = { uri -> sources.headersFor(uri, library.sourceList.value) },
            storageChanged = { storageChanges.tryEmit(Unit) },
            streamingCacheMiBUpdates = settings.streamingCacheMiBUpdates,
            wifiOnlyDownloadsUpdates = settings.wifiOnlyDownloadsUpdates,
            onWifiOnlyChanged = { scope.launch { offline.refreshRemoteAttachmentConstraints() } },
            messages = messages,
        )
    }

    val library: LibraryStore by lazy {
        LibraryStore(
            context = context,
            scope = scope,
            database = database,
            sources = sources,
            media = media,
            offlineDir = offlineDir,
            customArtworkDir = customArtworkDir,
            storageChanged = { storageChanges.tryEmit(Unit) },
        )
    }

    val images: WhispImages by lazy {
        WhispImages(
            context = context,
            scope = scope,
            dao = database.library(),
            sources = sources,
            offlineDir = offlineDir,
            customArtworkDir = customArtworkDir,
            streamAsset = { id, sink, limit -> library.streamAssetToSink(id, sink, limit) },
            streamingCacheBytes = { media.streamingCache.cacheSpace },
            downloadCacheBytes = { media.downloadCache.cacheSpace },
            storageChanged = { storageChanges.tryEmit(Unit) },
        )
    }

    val offline: OfflineStore by lazy {
        OfflineStore(context, library, media, images) { playbackOrNull()?.detachTracks(it) }
    }

    private val uiStartedCounter = AtomicInteger(0)
    @Volatile var appBackgroundedAtElapsedMs: Long = 0L
    @Volatile var pendingAppRelock: Boolean = false
    val playbackInitialized = MutableStateFlow(false)

    private val playbackInitLock = Any()
    @Volatile private var playbackInstance: PlaybackCoordinator? = null

    val playback: PlaybackCoordinator
        get() {
            playbackInstance?.let {
                return it
            }
            var created = false
            val instance =
                synchronized(playbackInitLock) {
                    playbackInstance
                        ?: PlaybackCoordinator(
                                context,
                                mainScope,
                                library,
                                images,
                                settings,
                                audioDevices,
                                messages,
                                initialUiStartedCount = uiStartedCounter.get(),
                            )
                            .also {
                                playbackInstance = it
                                created = true
                            }
                }
            if (created) playbackInitialized.value = true
            return instance
        }

    fun playbackOrNull(): PlaybackCoordinator? = playbackInstance

    fun hasActiveUi(): Boolean = uiStartedCounter.get() > 0

    fun markUiStarted() {
        uiStartedCounter.incrementAndGet()
        playbackOrNull()?.onUiStarted()
    }

    fun markUiStopped(isChangingConfigurations: Boolean = false) {
        val remaining = uiStartedCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
        if (remaining == 0 && !isChangingConfigurations && appBackgroundedAtElapsedMs == 0L) {
            appBackgroundedAtElapsedMs = SystemClock.elapsedRealtime()
        }
        playbackOrNull()?.onUiStopped()
    }

    val sync: LibrarySync by lazy {
        LibrarySync(
            context = context,
            library = library,
            sources = sources,
            media = media,
            offline = offline,
            images = images,
            messages = messages,
            detachTracks = { playbackOrNull()?.detachTracks(it) },
            onSourceRemoved = ::resetAsmrCatalogs,
        )
    }

    val dlsiteLoader: app.whisp.ui.DlsiteDetailsLoader by lazy {
        app.whisp.ui.DlsiteDetailsLoader(mainScope, library, sources.dlsite)
    }

    private val asmrCatalogLazy = lazy {
        app.whisp.ui.AsmrCatalogController(
            scope = mainScope,
            fetchPage = sync::asmrPage,
            rememberSearch = settings::rememberAsmrSearch,
        )
    }

    val asmrCatalog: app.whisp.ui.AsmrCatalogController by asmrCatalogLazy

    private val scopedAsmrCatalogs =
        object : LinkedHashMap<String, app.whisp.ui.AsmrCatalogController>(8, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, app.whisp.ui.AsmrCatalogController>?,
            ): Boolean {
                if (size > 6) {
                    eldest?.value?.cancelPending()
                    return true
                }
                return false
            }
        }

    fun resetAsmrCatalogs(sourceId: String) {
        val matchingScoped =
            synchronized(scopedAsmrCatalogs) {
                val removed = mutableListOf<app.whisp.ui.AsmrCatalogController>()
                val iter = scopedAsmrCatalogs.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    val controller = entry.value
                    if (
                        controller.query.value?.sourceId == sourceId ||
                            entry.key.startsWith("$sourceId|")
                    ) {
                        removed += controller
                        iter.remove()
                    }
                }
                removed
            }
        mainScope.launch {
            if (asmrCatalogLazy.isInitialized() && asmrCatalog.query.value?.sourceId == sourceId) {
                asmrCatalog.reset()
            }
            matchingScoped.forEach { it.reset() }
        }
    }

    fun refreshAsmrCatalogs(
        sourceId: String,
        clearItems: Boolean = true,
        resetPlaylist: Boolean = false,
        resetReviews: Boolean = false,
    ) {
        val matchingScoped =
            synchronized(scopedAsmrCatalogs) {
                scopedAsmrCatalogs.values.filter { it.query.value?.sourceId == sourceId }
            }
        mainScope.launch {
            fun handle(controller: app.whisp.ui.AsmrCatalogController) {
                if (resetPlaylist || resetReviews) {
                    controller.resetUserScopedModeAndRefresh(
                        clearItems = clearItems,
                        resetPlaylist = resetPlaylist,
                        resetReviews = resetReviews,
                    )
                } else {
                    controller.refresh(clearItems = clearItems)
                }
            }
            if (asmrCatalogLazy.isInitialized() && asmrCatalog.query.value?.sourceId == sourceId) {
                handle(asmrCatalog)
            }
            matchingScoped.forEach(::handle)
        }
    }

    fun asmrCatalogFor(scopeKey: String?): app.whisp.ui.AsmrCatalogController {
        if (scopeKey == null) return asmrCatalog
        return synchronized(scopedAsmrCatalogs) {
            scopedAsmrCatalogs.getOrPut(scopeKey) {
                app.whisp.ui.AsmrCatalogController(
                    scope = mainScope,
                    fetchPage = sync::asmrPage,
                    rememberSearch = settings::rememberAsmrSearch,
                )
            }
        }
    }

    fun updateAsmrWorkReview(sourceId: String, workId: Long, review: AsmrReviewState?) {
        if (asmrCatalog.query.value?.sourceId == sourceId) {
            asmrCatalog.updateWorkReview(workId, review)
        }
        val matchingScoped =
            synchronized(scopedAsmrCatalogs) {
                scopedAsmrCatalogs.values.filter { it.query.value?.sourceId == sourceId }
            }
        matchingScoped.forEach { it.updateWorkReview(workId, review) }
    }
}

class WhispApp : Application(), SingletonImageLoader.Factory {
    companion object {
        internal val processSessionId: String = java.util.UUID.randomUUID().toString()
    }

    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }

    override fun newImageLoader(context: Context): ImageLoader = graph.images.imageLoader
}
