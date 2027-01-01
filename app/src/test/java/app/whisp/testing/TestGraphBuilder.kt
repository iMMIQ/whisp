// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.testing

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import app.whisp.data.*
import app.whisp.playback.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import okhttp3.OkHttpClient
import org.robolectric.RuntimeEnvironment

/**
 * Reusable isolated test environment wiring real Room, isolated DataStore, LibraryStore,
 * OfflineStore, LibrarySync, PlaybackCoordinator, and PlaybackRuntime against deterministic doubles
 * (FakePlayer, FakeClock, FakeAudioOutputPort, FakeSleepAlarmScheduler).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class TestWhispEnv(
    val context: Context,
    val scope: CoroutineScope,
    val database: LibraryDatabase,
    val tempDir: File,
    val clock: FakeClock,
    val audioDevices: FakeAudioOutputPort,
    val alarmScheduler: FakeSleepAlarmScheduler,
    val secrets: FakeSecretStore,
    val settings: SettingsStore,
    val sources: SourceRegistry,
    val media: MediaSourceRouting,
    val library: LibraryStore,
    val images: WhispImages,
    val offline: OfflineStore,
    val sync: LibrarySync,
    val playback: PlaybackCoordinator,
    val fakePlayer: FakePlayer,
    val fakeHost: FakePlaybackPlayerHost,
    val audioProcessor: WhispAudioProcessor,
    val runtime: PlaybackRuntime,
    val messages: MutableSharedFlow<String>,
    val recordedMessages: MutableList<String>,
    val detachedTrackBatches: MutableList<Set<String>>,
    var shakeDetectorActive: Boolean = false,
    var idlePoolsClosedCount: Int = 0,
    var idleServiceTimeoutCount: Int = 0,
    var hideArtworkAppliedHistory: MutableList<Boolean> = mutableListOf(),
) : AutoCloseable {
    companion object {
        fun create(
            scope: CoroutineScope,
            sdkInt: Int = 35,
            allowAlarm: Boolean = true,
            initialOutput: FakeAudioOutputPort = FakeAudioOutputPort(),
            clock: FakeClock = FakeClock(),
        ): TestWhispEnv {
            val context = RuntimeEnvironment.getApplication()
            val envScope = CoroutineScope(scope.coroutineContext + SupervisorJob())
            val ioDispatcher =
                (envScope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
                    ?: Dispatchers.IO
            val db =
                Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java)
                    .allowMainThreadQueries()
                    .setQueryCoroutineContext(envScope.coroutineContext)
                    .build()
            val tempDir =
                File(context.cacheDir, "whisp-test-env-${UUID.randomUUID()}").apply { mkdirs() }
            val offlineDir = File(tempDir, "offline/assets").apply { mkdirs() }
            val customArtworkDir = File(tempDir, "custom-artwork").apply { mkdirs() }
            val downloadCacheDir = File(tempDir, "offline/audio").apply { mkdirs() }
            val streamingCacheDir = File(tempDir, "streaming").apply { mkdirs() }
            val settingsFile = File(tempDir, "settings.json")

            val secrets = FakeSecretStore()
            val settings = SettingsStore.createIsolatedForTest(settingsFile, envScope)
            val messages = MutableSharedFlow<String>(extraBufferCapacity = 64)
            val recordedMessages = CopyOnWriteArrayList<String>()
            val detachedBatches = CopyOnWriteArrayList<Set<String>>()
            val http = OkHttpClient()
            val diagnostics = DlsiteDiagnostics(context)

            val sources =
                SourceRegistry(
                    context = context,
                    scope = envScope,
                    dao = db.library(),
                    secrets = secrets,
                    httpProvider = { http },
                    onlineHttpProvider = { http },
                    dlsiteDiagnosticsProvider = { diagnostics },
                )
            val media =
                MediaSourceRouting(
                    context = context,
                    scope = envScope,
                    sources = sources,
                    headersFor = { emptyMap() },
                    storageChanged = {},
                    streamingCacheMiBUpdates = settings.streamingCacheMiBUpdates,
                    wifiOnlyDownloadsUpdates = settings.wifiOnlyDownloadsUpdates,
                    messages = messages,
                    downloadCacheDir = downloadCacheDir,
                    streamingCacheDir = streamingCacheDir,
                    warmCachesInBackground = false,
                )
            val library =
                LibraryStore(
                    context = context,
                    scope = envScope,
                    database = db,
                    sources = sources,
                    media = media,
                    offlineDir = offlineDir,
                    customArtworkDir = customArtworkDir,
                    storageChanged = {},
                    ioDispatcher = ioDispatcher,
                )
            val images =
                WhispImages(
                    context = context,
                    scope = envScope,
                    dao = db.library(),
                    sources = sources,
                    offlineDir = offlineDir,
                    customArtworkDir = customArtworkDir,
                    streamAsset = { id, sink, limit -> library.streamAssetToSink(id, sink, limit) },
                    streamingCacheBytes = { 0L },
                    downloadCacheBytes = { 0L },
                    storageChanged = {},
                )
            val playback =
                PlaybackCoordinator(
                    context = context,
                    scope = envScope,
                    library = library,
                    images = images,
                    settings = settings,
                    audioDevices = initialOutput,
                    messages = messages,
                    ioDispatcher = ioDispatcher,
                )
            val detach: (Set<String>) -> Unit = { ids ->
                detachedBatches += ids
                playback.detachTracks(ids)
            }
            val offline =
                OfflineStore(
                    context = context,
                    library = library,
                    media = media,
                    images = images,
                    ioDispatcher = ioDispatcher,
                    detachTracks = detach,
                )
            val sync =
                LibrarySync(
                    context = context,
                    library = library,
                    sources = sources,
                    media = media,
                    offline = offline,
                    images = images,
                    messages = messages,
                    detachTracks = detach,
                )
            val fakePlayer = FakePlayer()
            val fakeHost = FakePlaybackPlayerHost(fakePlayer)
            val audioProcessor = WhispAudioProcessor()
            val alarmScheduler = FakeSleepAlarmScheduler(allowAlarm = allowAlarm)

            var envRef: TestWhispEnv? = null
            val runtime =
                PlaybackRuntime(
                    host = fakeHost,
                    scope = envScope,
                    ioScope = envScope,
                    audioProcessor = audioProcessor,
                    settingsStore = settings,
                    audioDevices = initialOutput,
                    isTrackDownloaded = { trackId ->
                        library.offlineFile(trackId) != null ||
                            trackId in media.completedDownloads.value
                    },
                    observeWorkVolumeDb = { workId ->
                        library.observeDetails(workId).map { it?.work?.volumeOffsetDb ?: 0f }
                    },
                    onSaveProgress = { entity, immediate ->
                        if (immediate) library.savePlaybackProgressImmediate(entity)
                        else library.savePlaybackProgress(entity)
                    },
                    onRememberTrackPosition = { id, pos -> library.rememberTrackPosition(id, pos) },
                    onUpdateDuration = { id, dur -> library.dao.updateDuration(id, dur) },
                    onPlaybackError = { playback.setPlaybackError(it) },
                    onClearPlaybackError = { playback.clearPlaybackError() },
                    onPublishSessionExtras = { _, _, _, _ -> },
                    onSkipMsChanged = {},
                    onHideArtworkChanged = { hide -> envRef?.hideArtworkAppliedHistory?.add(hide) },
                    onShakeDetectorActiveChanged = { active ->
                        envRef?.shakeDetectorActive = active
                    },
                    onControllerStateChanged = { playback.onControllerStateChanged() },
                    onRefreshSystemSurfaces = {},
                    onCloseIdlePools = { envRef?.let { it.idlePoolsClosedCount++ } },
                    onIdleServiceTimeout = { envRef?.let { it.idleServiceTimeoutCount++ } },
                    onMessage = { msg ->
                        recordedMessages += msg
                        messages.tryEmit(msg)
                    },
                    clock = clock,
                    sdkInt = sdkInt,
                    alarmContext = null,
                    alarmScheduler = alarmScheduler,
                )
            val env =
                TestWhispEnv(
                    context = context,
                    scope = envScope,
                    database = db,
                    tempDir = tempDir,
                    clock = clock,
                    audioDevices = initialOutput,
                    alarmScheduler = alarmScheduler,
                    secrets = secrets,
                    settings = settings,
                    sources = sources,
                    media = media,
                    library = library,
                    images = images,
                    offline = offline,
                    sync = sync,
                    playback = playback,
                    fakePlayer = fakePlayer,
                    fakeHost = fakeHost,
                    audioProcessor = audioProcessor,
                    runtime = runtime,
                    messages = messages,
                    recordedMessages = recordedMessages,
                    detachedTrackBatches = detachedBatches,
                )
            envRef = env
            runtime.start()
            playback.attach(
                player = fakePlayer,
                loop = runtime.loop,
                timer = runtime.timer,
                setVideoEnabled = runtime::setVideoEnabled,
                setTextEnabled = runtime::setTextEnabled,
                setShuffleOrder = fakePlayer::setShuffleOrderIndices,
            )
            return env
        }
    }

    /** Seeds an offline file directly on disk (avoiding DownloadService/WorkManager in JVM). */
    fun writeOfflineAsset(id: String, bytes: ByteArray = byteArrayOf(1, 2, 3, 4)): File =
        File(library.offlineDir, id).apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

    override fun close() {
        runtime.release()
        playback.detach(fakePlayer)
        scope.cancel()
        media.releaseForTest()
        database.close()
        tempDir.deleteRecursively()
    }
}
