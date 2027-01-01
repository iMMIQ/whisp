// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AsmrLibrarySyncTest {
    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun loginCrossClusterClearMirrorFallbackAndPlaylistPaginationWork() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val decryptCalls = AtomicInteger()
        val fakeSecrets =
            object : SecretStore() {
                override fun encrypt(value: String): String =
                    if (value.isEmpty()) "" else "enc:$value"

                override fun decrypt(value: String): String {
                    decryptCalls.incrementAndGet()
                    return value.removePrefix("enc:")
                }
            }
        val http = OkHttpClient()
        val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val sources =
            SourceRegistry(
                context = context,
                scope = scope,
                dao = db.library(),
                secrets = fakeSecrets,
                httpProvider = { http },
                onlineHttpProvider = { http },
                dlsiteDiagnosticsProvider = { DlsiteDiagnostics(context) },
            )
        val tempDir = File(context.cacheDir, "asmr-test")
        val media =
            MediaSourceRouting(
                context = context,
                scope = scope,
                sources = sources,
                headersFor = { emptyMap() },
                storageChanged = {},
                streamingCacheMiBUpdates = flowOf(64),
                wifiOnlyDownloadsUpdates = flowOf(false),
                messages = messages,
            )
        val library =
            LibraryStore(
                context = context,
                scope = scope,
                database = db,
                sources = sources,
                media = media,
                offlineDir = File(tempDir, "offline"),
                customArtworkDir = File(tempDir, "artwork"),
                storageChanged = {},
            )
        val images =
            WhispImages(
                context = context,
                scope = scope,
                dao = db.library(),
                sources = sources,
                offlineDir = File(tempDir, "offline"),
                customArtworkDir = File(tempDir, "artwork"),
                streamAsset = { _, _, _ -> 0L },
                streamingCacheBytes = { 0L },
                downloadCacheBytes = { 0L },
                storageChanged = {},
            )
        val offline = OfflineStore(context, library, media, images) {}
        val sync =
            LibrarySync(
                context = context,
                library = library,
                sources = sources,
                media = media,
                offline = offline,
                images = images,
                messages = messages,
                detachTracks = {},
            )
        MockWebServer().use { primary ->
            MockWebServer().use { backup ->
                primary.start()
                backup.start()
                try {
                    val srcId = library.addAsmrOne("ASMR.ONE", "https://api.asmr.one/")
                    db.library()
                        .putSource(
                            db.library()
                                .source(srcId)!!
                                .copy(
                                    username = "listener@example.com",
                                    secret = fakeSecrets.encrypt("official-jwt"),
                                ),
                        )
                    val clearedOfficial =
                        library.switchAsmrMirror(srcId, "https://api.asmr-200.com/")
                    assertFalse(clearedOfficial)
                    val afterOfficial = db.library().source(srcId)!!
                    assertEquals("https://api.asmr-200.com/", afterOfficial.root)
                    assertEquals("listener@example.com", afterOfficial.username)
                    assertEquals("enc:official-jwt", afterOfficial.secret)

                    val clearedCustom =
                        library.switchAsmrMirror(srcId, "https://custom.kikoeru.example/")
                    assertTrue(clearedCustom)
                    val afterCustom = db.library().source(srcId)!!
                    assertEquals("", afterCustom.username)
                    assertEquals("", afterCustom.secret)

                    primary.enqueue(
                        MockResponse.Builder()
                            .code(200)
                            .body(
                                """{"token":"server-jwt-1","user":{"loggedIn":true,"name":"listener@example.com","group":"user"}}""",
                            )
                            .build(),
                    )
                    val logged =
                        library.loginAsmrOne(
                            sourceId = srcId,
                            username = "listener@example.com",
                            password = "do-not-persist-password",
                            rootOverride = primary.url("/").toString(),
                        )
                    assertEquals("listener@example.com", logged.username)
                    val stored = db.library().source(srcId)!!
                    assertEquals("enc:server-jwt-1", stored.secret)
                    assertFalse(stored.secret.contains("do-not-persist-password"))

                    val primaryRoot =
                        AsmrOneClient.normalizeRootUrl(primary.url("/").toString()).toString()
                    val backupRoot =
                        AsmrOneClient.normalizeRootUrl(backup.url("/").toString()).toString()
                    sync.officialMirrorCandidates = listOf(primaryRoot, backupRoot)

                    primary.enqueue(MockResponse.Builder().code(503).body("Down").build())
                    backup.enqueue(MockResponse.Builder().code(200).body("OK").build())
                    backup.enqueue(
                        MockResponse.Builder()
                            .code(200)
                            .body(
                                """{"works":[{"id":1,"source_id":"RJ00000001","title":"示例作品"}],"pagination":{"totalCount":1}}""",
                            )
                            .build(),
                    )

                    val page = sync.asmrPage(AsmrQuery(srcId), 1)
                    assertEquals(1, page.works.size)
                    assertEquals(backupRoot, db.library().source(srcId)!!.root)

                    library.logoutAsmrOne(srcId)
                    val loggedOut = db.library().source(srcId)!!
                    assertEquals("", loggedOut.secret)
                    assertEquals("", loggedOut.username)

                    library.updateAsmrOneConfig(
                        sourceId = srcId,
                        name = "私有节点",
                        root = "https://kikoeru.private.example/",
                        token = "private-jwt",
                    )
                    db.library()
                        .putSource(
                            db.library()
                                .source(srcId)!!
                                .copy(username = "alice", lastScan = 42_000L),
                        )
                    val privateSnapshot = db.library().source(srcId)!!
                    assertEquals("private-jwt", fakeSecrets.decryptCached(privateSnapshot))
                    val decryptsBeforeEvict = decryptCalls.get()
                    assertEquals("private-jwt", fakeSecrets.decryptCached(privateSnapshot))
                    assertEquals(decryptsBeforeEvict, decryptCalls.get())

                    // Adding official ASMR.ONE when the old default source was reconfigured to a
                    // private Kikoeru server must allocate a distinct source ID and preserve the
                    // private server's root and credentials untouched.
                    val newOfficialId = library.addAsmrOne()
                    assertNotEquals(srcId, newOfficialId)
                    val preservedPrivate = db.library().source(srcId)!!
                    assertEquals("https://kikoeru.private.example/", preservedPrivate.root)
                    assertEquals("enc:private-jwt", preservedPrivate.secret)
                    assertEquals("alice", preservedPrivate.username)
                    assertEquals(42_000L, preservedPrivate.lastScan)
                    db.library().deleteSource(newOfficialId)

                    // Explicitly reconfiguring the private source back to official clears
                    // cross-cluster credentials and evicts the SecretStore cache.
                    val clearedOnReconfig =
                        library.updateAsmrOneConfig(srcId, "ASMR.ONE", AsmrOneClient.API_ROOT)
                    assertTrue(clearedOnReconfig)
                    val afterPrivateReadd = db.library().source(srcId)!!
                    assertEquals(AsmrOneClient.API_ROOT, afterPrivateReadd.root)
                    assertEquals("", afterPrivateReadd.secret)
                    assertEquals("", afterPrivateReadd.username)
                    assertEquals(42_000L, afterPrivateReadd.lastScan)
                    assertEquals("private-jwt", fakeSecrets.decryptCached(privateSnapshot))
                    assertEquals(decryptsBeforeEvict + 1, decryptCalls.get())

                    library.updateAsmrOneConfig(
                        sourceId = srcId,
                        name = "镜像 200",
                        root = "https://api.asmr-200.com/",
                        token = "official-cluster-jwt",
                    )
                    db.library()
                        .putSource(
                            db.library().source(srcId)!!.copy(username = "bob", lastScan = 88_000L),
                        )
                    library.addAsmrOne()
                    val afterOfficialReadd = db.library().source(srcId)!!
                    assertEquals(AsmrOneClient.API_ROOT, afterOfficialReadd.root)
                    assertEquals("enc:official-cluster-jwt", afterOfficialReadd.secret)
                    assertEquals("bob", afterOfficialReadd.username)
                    assertEquals(88_000L, afterOfficialReadd.lastScan)

                    MockWebServer().use { dlsiteServer ->
                        dlsiteServer.start()
                        val dlsiteProductHits = AtomicInteger()
                        val failDlsite = AtomicBoolean(true)
                        dlsiteServer.dispatcher =
                            object : Dispatcher() {
                                override fun dispatch(request: RecordedRequest): MockResponse {
                                    if (request.url.encodedPath == "/maniax/api/=/product.json") {
                                        dlsiteProductHits.incrementAndGet()
                                    }
                                    if (failDlsite.get()) {
                                        return MockResponse.Builder().code(503).body("Down").build()
                                    }
                                    return MockResponse.Builder()
                                        .code(200)
                                        .body(
                                            """[{"product_id":"RJ00000001","work_name":"官方标题","maker_name":"官方社团","image_main":{"url":"//img.dlsite.jp/example.jpg"}}]""",
                                        )
                                        .build()
                                }
                            }
                        val dlsiteClient = DlsiteClient(http, dlsiteServer.url("/"))
                        db.library()
                            .putSource(
                                db.library()
                                    .source(srcId)!!
                                    .copy(root = primaryRoot, secret = "", username = ""),
                            )
                        val backupCountBefore = backup.requestCount
                        val emittedMessages = mutableListOf<String>()
                        val collector = scope.launch {
                            messages.collect { msg -> emittedMessages += msg }
                        }
                        yield()

                        primary.enqueue(
                            MockResponse.Builder()
                                .code(200)
                                .body(
                                    """{"id":1,"source_id":"RJ00000001","title":"目录标题","vas":[{"name":"目录声优"}]}""",
                                )
                                .build(),
                        )
                        primary.enqueue(
                            MockResponse.Builder()
                                .code(200)
                                .body(
                                    """[{"type":"audio","title":"01.mp3","mediaStreamUrl":"${primary.url("/stream/01.mp3")}","size":1024,"duration":10.0}]""",
                                )
                                .build(),
                        )
                        val fallbackPreview = sync.previewAsmrWork(srcId, 1L, dlsiteClient)
                        assertEquals("目录标题", fallbackPreview.work.title)
                        delay(50)
                        assertEquals(primaryRoot, db.library().source(srcId)!!.root)
                        assertEquals(backupCountBefore, backup.requestCount)
                        assertEquals(1, dlsiteProductHits.get())
                        assertTrue(emittedMessages.none { it.contains("当前节点不可达") })

                        failDlsite.set(false)
                        primary.enqueue(
                            MockResponse.Builder()
                                .code(200)
                                .body(
                                    """{"id":1,"source_id":"RJ00000001","title":"目录标题","vas":[{"name":"目录声优"}]}""",
                                )
                                .build(),
                        )
                        primary.enqueue(MockResponse.Builder().code(503).body("Down").build())
                        backup.enqueue(MockResponse.Builder().code(200).body("OK").build())
                        backup.enqueue(
                            MockResponse.Builder()
                                .code(200)
                                .body(
                                    """[{"type":"audio","title":"01.wav","mediaStreamUrl":"https://media.example/01.wav","duration":12.0}]""",
                                )
                                .build(),
                        )

                        val preview = sync.previewAsmrWork(srcId, 1L, dlsiteClient)
                        assertEquals("官方标题", preview.work.title)
                        assertEquals(1, preview.indexed.tracks.size)
                        assertEquals(backupRoot, db.library().source(srcId)!!.root)
                        assertEquals(2, dlsiteProductHits.get())

                        db.library()
                            .putSource(
                                db.library()
                                    .source(srcId)!!
                                    .copy(
                                        root = backupRoot,
                                        secret = fakeSecrets.encrypt("playlist-jwt"),
                                    ),
                            )
                        val page1Items =
                            (1..50).joinToString(",") {
                                """{"id":"pl-$it","name":"歌单$it","works_count":1}"""
                            }
                        val page2Items =
                            (51..55).joinToString(",") {
                                """{"id":"pl-$it","name":"歌单$it","works_count":1}"""
                            }
                        backup.enqueue(
                            MockResponse.Builder()
                                .code(200)
                                .body(
                                    """{"playlists":[$page1Items],"pagination":{"totalCount":55}}""",
                                )
                                .build(),
                        )
                        backup.enqueue(
                            MockResponse.Builder()
                                .code(200)
                                .body(
                                    """{"playlists":[$page2Items],"pagination":{"totalCount":55}}""",
                                )
                                .build(),
                        )
                        val syncedPlaylists = sync.asmrPlaylists(srcId)
                        assertEquals(55, syncedPlaylists.size)
                        assertEquals("pl-55", syncedPlaylists.last().id)
                        collector.cancel()
                    }
                } finally {
                    scope.cancel()
                    db.close()
                }
            }
        }
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun rescanPreservesOfficialMetadataAndOfflineAttachmentsWhenDlsiteFails() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fakeSecrets =
            object : SecretStore() {
                override fun encrypt(value: String): String =
                    if (value.isEmpty()) "" else "enc:$value"

                override fun decrypt(value: String): String = value.removePrefix("enc:")
            }
        val http = OkHttpClient()
        val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val sources =
            SourceRegistry(
                context = context,
                scope = scope,
                dao = db.library(),
                secrets = fakeSecrets,
                httpProvider = { http },
                onlineHttpProvider = { http },
                dlsiteDiagnosticsProvider = { DlsiteDiagnostics(context) },
            )
        val tempDir = File(context.cacheDir, "asmr-dlsite-fallback-${System.nanoTime()}")
        val offlineDir = File(tempDir, "offline").apply { mkdirs() }
        val customDir = File(tempDir, "artwork").apply { mkdirs() }
        val media =
            MediaSourceRouting(
                context = context,
                scope = scope,
                sources = sources,
                headersFor = { emptyMap() },
                storageChanged = {},
                streamingCacheMiBUpdates = flowOf(64),
                wifiOnlyDownloadsUpdates = flowOf(false),
                messages = messages,
            )
        val library =
            LibraryStore(
                context = context,
                scope = scope,
                database = db,
                sources = sources,
                media = media,
                offlineDir = offlineDir,
                customArtworkDir = customDir,
                storageChanged = {},
            )
        val images =
            WhispImages(
                context = context,
                scope = scope,
                dao = db.library(),
                sources = sources,
                offlineDir = offlineDir,
                customArtworkDir = customDir,
                streamAsset = { _, _, _ -> 0L },
                streamingCacheBytes = { 0L },
                downloadCacheBytes = { 0L },
                storageChanged = {},
            )
        val offline = OfflineStore(context, library, media, images) {}
        val sync =
            LibrarySync(
                context = context,
                library = library,
                sources = sources,
                media = media,
                offline = offline,
                images = images,
                messages = messages,
                detachTracks = {},
            )
        MockWebServer().use { asmrServer ->
            MockWebServer().use { dlsiteServer ->
                asmrServer.start()
                dlsiteServer.start()
                try {
                    val asmrRoot = asmrServer.url("/").toString()
                    val srcId = library.addAsmrOne("ASMR.ONE", asmrRoot)
                    val dlsiteDown = AtomicBoolean(false)
                    val dlsiteCoverUrl =
                        java.util.concurrent.atomic.AtomicReference("//img.dlsite.jp/cover.jpg")
                    dlsiteServer.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                if (dlsiteDown.get()) {
                                    MockResponse.Builder().code(503).body("Down").build()
                                } else {
                                    MockResponse.Builder()
                                        .code(200)
                                        .body(
                                            """[{"product_id":"RJ00000001","work_name":"官方标题","maker_name":"官方社团","title_name":"官方系列","creaters":{"voice_by":[{"name":"官方声优"}]},"image_main":{"url":"${dlsiteCoverUrl.get()}"}}]""",
                                        )
                                        .build()
                                }
                        }
                    asmrServer.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when {
                                    request.url.encodedPath.contains("/api/workInfo/") ->
                                        MockResponse.Builder()
                                            .code(200)
                                            .body(
                                                """{"id":1,"source_id":"RJ00000001","title":"目录标题","vas":[{"name":"目录声优"}],"mainCoverUrl":"${asmrServer.url("/cover/main.jpg")}"}""",
                                            )
                                            .build()
                                    request.url.encodedPath.contains("/api/tracks/") ->
                                        MockResponse.Builder()
                                            .code(200)
                                            .body(
                                                """[{"type":"audio","title":"01.mp3","mediaStreamUrl":"${asmrServer.url("/stream/01.mp3")}","size":1024,"duration":10.0}]""",
                                            )
                                            .build()
                                    else ->
                                        MockResponse.Builder().code(503).body("No cover").build()
                                }
                        }

                    val dlsiteClient = DlsiteClient(http, dlsiteServer.url("/"))
                    val workId = sync.importAsmrWork(srcId, 1L, dlsiteClient)
                    val initial = db.library().work(workId)!!
                    assertEquals("官方标题", initial.title)
                    assertEquals("官方声优", initial.artist)
                    assertEquals("官方系列", initial.series)
                    assertEquals("https://img.dlsite.jp/cover.jpg", initial.coverUrl)
                    assertNotNull(initial.coverId)

                    // First verify online (non-offline) rescan while DLsite fails keeps official
                    // metadata AND keeps the official cover attachment row intact.
                    dlsiteDown.set(true)
                    assertEquals(workId, sync.importAsmrWork(srcId, 1L, dlsiteClient))
                    val afterOnlineRescan = db.library().details(workId)!!
                    assertEquals(initial.coverId, afterOnlineRescan.work.coverId)
                    assertTrue(
                        "Official cover attachment must remain in DB when DLsite fails",
                        afterOnlineRescan.attachments.any { it.id == initial.coverId },
                    )
                    assertTrue(
                        "Fallback _asmr-cover attachment must not be inserted",
                        afterOnlineRescan.attachments.none {
                            it.relativePath == "_asmr-cover/main.jpg"
                        },
                    )

                    // Now simulate downloaded offline state with cached official cover and rescan
                    // again while DLsite is still unreachable.
                    File(offlineDir, initial.coverId!!).writeBytes(byteArrayOf(1, 2, 3))
                    db.library()
                        .putWorks(listOf(afterOnlineRescan.work.copy(offlineAttachments = true)))
                    assertEquals(workId, sync.importAsmrWork(srcId, 1L, dlsiteClient))

                    val afterRescan = db.library().work(workId)!!
                    assertEquals("官方标题", afterRescan.title)
                    assertEquals("官方标题", afterRescan.originalTitle)
                    assertEquals("官方声优", afterRescan.artist)
                    assertEquals("官方声优", afterRescan.originalArtist)
                    assertEquals("官方系列", afterRescan.series)
                    assertEquals("https://img.dlsite.jp/cover.jpg", afterRescan.coverUrl)
                    assertEquals(initial.coverId, afterRescan.coverId)
                    assertTrue(
                        "Offline flag must remain true when DLsite fails during rescan",
                        afterRescan.offlineAttachments,
                    )

                    // Also verify Bug #2: when a work has a custom cover and DLsite succeeds on
                    // refresh, the synthetic remote cover attachment is excluded and
                    // offlineAttachments remains true.
                    val customCoverId = "custom-$workId"
                    val customArtworkDir = File(tempDir, "artwork").apply { mkdirs() }
                    File(customArtworkDir, customCoverId).writeBytes(byteArrayOf(9, 8, 7))
                    db.library()
                        .putWorks(
                            listOf(
                                afterRescan.copy(
                                    coverId = customCoverId,
                                    coverUrl = null,
                                    offlineAttachments = true,
                                ),
                            ),
                        )
                    dlsiteCoverUrl.set("//img.dlsite.jp/cover-v2.jpg")
                    dlsiteDown.set(false)
                    assertEquals(workId, sync.importAsmrWork(srcId, 1L, dlsiteClient))
                    val afterCustomCoverRefresh = db.library().details(workId)!!
                    assertEquals(customCoverId, afterCustomCoverRefresh.work.coverId)
                    assertTrue(
                        "Offline flag must remain true when work uses a custom cover during refresh",
                        afterCustomCoverRefresh.work.offlineAttachments,
                    )
                    assertTrue(
                        "Synthetic remote cover attachment must not linger when custom cover is active",
                        afterCustomCoverRefresh.attachments.none {
                            it.uri.contains("cover-v2.jpg")
                        },
                    )

                    // Also verify Bug #3: ensureDefaultAsmrOne must reuse an existing official
                    // mirror without overwriting its root URL or custom name.
                    val mirrorId = library.addAsmrOne("Mirror 200", "https://api.asmr-200.com/")
                    val ensuredId = library.ensureDefaultAsmrOne()
                    assertEquals(mirrorId, ensuredId)
                    val mirrorSource = db.library().source(mirrorId)!!
                    assertEquals("Mirror 200", mirrorSource.name)
                    assertEquals("https://api.asmr-200.com/", mirrorSource.root)
                } finally {
                    scope.cancel()
                    db.close()
                    tempDir.deleteRecursively()
                }
            }
        }
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun mirrorFailoverDoesNotOverwriteConcurrentServerSwitchOrWipeCustomCredentials() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fakeSecrets =
                object : SecretStore() {
                    override fun encrypt(value: String): String =
                        if (value.isEmpty()) "" else "enc:$value"

                    override fun decrypt(value: String): String = value.removePrefix("enc:")
                }
            val http = OkHttpClient()
            val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
            val sources =
                SourceRegistry(
                    context = context,
                    scope = scope,
                    dao = db.library(),
                    secrets = fakeSecrets,
                    httpProvider = { http },
                    onlineHttpProvider = { http },
                    dlsiteDiagnosticsProvider = { DlsiteDiagnostics(context) },
                )
            val tempDir = File(context.cacheDir, "asmr-failover-cas-${System.nanoTime()}")
            val media =
                MediaSourceRouting(
                    context = context,
                    scope = scope,
                    sources = sources,
                    headersFor = { emptyMap() },
                    storageChanged = {},
                    streamingCacheMiBUpdates = flowOf(64),
                    wifiOnlyDownloadsUpdates = flowOf(false),
                    messages = messages,
                )
            val library =
                LibraryStore(
                    context = context,
                    scope = scope,
                    database = db,
                    sources = sources,
                    media = media,
                    offlineDir = File(tempDir, "offline"),
                    customArtworkDir = File(tempDir, "artwork"),
                    storageChanged = {},
                )
            val images =
                WhispImages(
                    context = context,
                    scope = scope,
                    dao = db.library(),
                    sources = sources,
                    offlineDir = File(tempDir, "offline"),
                    customArtworkDir = File(tempDir, "artwork"),
                    streamAsset = { _, _, _ -> 0L },
                    streamingCacheBytes = { 0L },
                    downloadCacheBytes = { 0L },
                    storageChanged = {},
                )
            val offline = OfflineStore(context, library, media, images) {}
            val sync =
                LibrarySync(
                    context = context,
                    library = library,
                    sources = sources,
                    media = media,
                    offline = offline,
                    images = images,
                    messages = messages,
                    detachTracks = {},
                )
            MockWebServer().use { primary ->
                MockWebServer().use { backup ->
                    MockWebServer().use { custom ->
                        primary.start()
                        backup.start()
                        custom.start()
                        try {
                            // 1. Direct unit check of switchAsmrMirrorIfUnchanged atomic CAS &
                            // cluster guard.
                            val officialSrcId =
                                library.addAsmrOne("ASMR.ONE", "https://api.asmr.one/")
                            db.library()
                                .putSource(
                                    db.library()
                                        .source(officialSrcId)!!
                                        .copy(
                                            username = "official-user",
                                            secret = fakeSecrets.encrypt("official-jwt"),
                                        ),
                                )
                            assertFalse(
                                "Stale expectedRoot must not switch mirror",
                                library.switchAsmrMirrorIfUnchanged(
                                    officialSrcId,
                                    "https://api.asmr-100.com/",
                                    "https://api.asmr-200.com/",
                                ),
                            )
                            assertFalse(
                                "Cross-cluster target must not switch via mirror failover",
                                library.switchAsmrMirrorIfUnchanged(
                                    officialSrcId,
                                    "https://api.asmr.one/",
                                    "https://custom.kikoeru.example/",
                                ),
                            )
                            assertTrue(
                                library.switchAsmrMirrorIfUnchanged(
                                    officialSrcId,
                                    "https://api.asmr.one/",
                                    "https://api.asmr-200.com/",
                                ),
                            )
                            val afterCas = db.library().source(officialSrcId)!!
                            assertEquals("https://api.asmr-200.com/", afterCas.root)
                            assertEquals("official-user", afterCas.username)
                            assertEquals("enc:official-jwt", afterCas.secret)

                            // 2. Concurrent custom server save during probeMirrors must NOT be
                            // rolled back or have its credentials erased.
                            val primaryRoot = primary.url("/").toString()
                            val backupRoot = backup.url("/").toString()
                            val customRoot = custom.url("/").toString()
                            sync.officialMirrorCandidates = listOf(primaryRoot, backupRoot)
                            val srcId = library.addAsmrOne("ASMR.ONE", primaryRoot)

                            val probeStarted = CountDownLatch(1)
                            val allowProbeFinish = CountDownLatch(1)
                            primary.enqueue(MockResponse.Builder().code(503).body("Down").build())
                            backup.dispatcher =
                                object : Dispatcher() {
                                    override fun dispatch(request: RecordedRequest): MockResponse {
                                        probeStarted.countDown()
                                        assertTrue(allowProbeFinish.await(5, TimeUnit.SECONDS))
                                        return MockResponse.Builder().code(200).body("OK").build()
                                    }
                                }
                            custom.enqueue(
                                MockResponse.Builder()
                                    .code(200)
                                    .body(
                                        """{"works":[{"id":7,"source_id":"RJ00000007","title":"自建服作品","vas":[{"name":"声优"}]}],"pagination":{"totalCount":1}}""",
                                    )
                                    .build(),
                            )

                            val emittedMessages = mutableListOf<String>()
                            val collector = scope.launch {
                                messages.collect { emittedMessages += it }
                            }
                            yield()

                            val pageJob =
                                launch(Dispatchers.IO) {
                                    val page = sync.asmrPage(AsmrQuery(sourceId = srcId), 1)
                                    assertEquals(listOf(7L), page.works.map { it.id })
                                }
                            assertTrue(
                                "Mirror probe should start after primary 503",
                                probeStarted.await(5, TimeUnit.SECONDS),
                            )

                            // User switches to custom Kikoeru server with token mid-probe.
                            assertFalse(
                                library.updateAsmrOneConfig(
                                    srcId,
                                    "My Kikoeru",
                                    customRoot,
                                    token = "custom-jwt",
                                ),
                            )
                            allowProbeFinish.countDown()
                            pageJob.join()
                            delay(50)

                            val saved = db.library().source(srcId)!!
                            assertEquals(customRoot, saved.root)
                            assertEquals("enc:custom-jwt", saved.secret)
                            assertTrue(
                                "Must not emit failover toast when user changed server mid-probe",
                                emittedMessages.none { it.contains("当前节点不可达") },
                            )
                            collector.cancel()
                        } finally {
                            scope.cancel()
                            db.close()
                            tempDir.deleteRecursively()
                        }
                    }
                }
            }
        }
}
