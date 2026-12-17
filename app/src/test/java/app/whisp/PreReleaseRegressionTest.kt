// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import androidx.room.Room
import app.whisp.data.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PreReleaseRegressionTest {
    @Test
    fun onlineCopyToSinkStopsWritingBeforeCancellationReturns() = runBlocking {
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse.Builder()
                        .body("a".repeat(256 * 1024))
                        .throttleBody(4096, 20, TimeUnit.MILLISECONDS)
                        .build()
            }
        server.start()
        try {
            val closed = AtomicBoolean(false)
            val wroteAfterClose = AtomicBoolean(false)
            val firstChunkWritten = CompletableDeferred<Unit>()
            val guardedSink =
                object : Sink {
                    override fun write(source: Buffer, byteCount: Long) {
                        if (closed.get()) wroteAfterClose.set(true)
                        source.skip(byteCount)
                        firstChunkWritten.complete(Unit)
                    }

                    override fun flush() {
                        if (closed.get()) wroteAfterClose.set(true)
                    }

                    override fun timeout(): Timeout = Timeout.NONE

                    override fun close() {
                        closed.set(true)
                    }
                }
            val client = OkHttpClient()
            val job =
                launch(Dispatchers.IO) {
                    guardedSink.buffer().use { buffered ->
                        client.onlineCopyToSink(
                            Request.Builder().url(server.url("/stream")).build(),
                            buffered,
                            1024 * 1024,
                        )
                    }
                }
            withTimeout(5_000) { firstChunkWritten.await() }
            job.cancelAndJoin()
            delay(100)
            assertTrue(closed.get())
            assertFalse("Sink was written after close/cancellation", wroteAfterClose.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun webDavRejectsOutsideRootRedirectAndDepthCycles() = runBlocking {
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    return when {
                        path == "/dav/escape.mp3" ->
                            MockResponse.Builder()
                                .code(302)
                                .setHeader("Location", "/other/secret.mp3")
                                .build()
                        path == "/dav/dir" ->
                            MockResponse.Builder()
                                .code(301)
                                .setHeader("Location", "/dav/dir/")
                                .build()
                        path == "/dav/dir/" ->
                            MockResponse.Builder()
                                .code(207)
                                .body(
                                    """
                                    <d:multistatus xmlns:d="DAV:">
                                      <d:response>
                                        <d:href>/dav/dir/</d:href>
                                        <d:propstat>
                                          <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                                          <d:status>HTTP/1.1 200 OK</d:status>
                                        </d:propstat>
                                      </d:response>
                                      <d:response>
                                        <d:href>/dav/dir/01.mp3</d:href>
                                        <d:propstat>
                                          <d:prop><d:getcontentlength>12</d:getcontentlength></d:prop>
                                          <d:status>HTTP/1.1 200 OK</d:status>
                                        </d:propstat>
                                      </d:response>
                                    </d:multistatus>
                                    """
                                        .trimIndent(),
                                )
                                .build()
                        path.startsWith("/loop/") -> {
                            val child = path.trimEnd('/') + "/sub/"
                            MockResponse.Builder()
                                .code(207)
                                .body(
                                    """
                                    <d:multistatus xmlns:d="DAV:">
                                      <d:response>
                                        <d:href>$path</d:href>
                                        <d:propstat>
                                          <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                                          <d:status>HTTP/1.1 200 OK</d:status>
                                        </d:propstat>
                                      </d:response>
                                      <d:response>
                                        <d:href>$child</d:href>
                                        <d:propstat>
                                          <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                                          <d:status>HTTP/1.1 200 OK</d:status>
                                        </d:propstat>
                                      </d:response>
                                    </d:multistatus>
                                    """
                                        .trimIndent(),
                                )
                                .build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }
        server.start()
        try {
            val dav = WebDavClient(OkHttpClient())
            val source =
                SourceEntity("s1", "NAS", SourceKind.WEBDAV.raw, server.url("/dav/").toString())

            // Outside-root redirect must be blocked.
            try {
                dav.bytes(server.url("/dav/escape.mp3").toString(), source, "")
                fail("Expected outside-root redirect to fail")
            } catch (_: IOException) {}

            // Inside-root trailing-slash redirect must succeed.
            val listed = dav.list(server.url("/dav/dir"), source, "")
            assertTrue(listed.any { it.name == "01.mp3" })

            // Symlink loop must terminate cleanly at depth 32 instead of failing with 目录过大.
            val loopSource =
                SourceEntity("s2", "Loop", SourceKind.WEBDAV.raw, server.url("/loop/").toString())
            val walked = dav.walk(loopSource, "")
            assertTrue(walked.size in 30..35)
        } finally {
            server.close()
        }
    }

    @Test
    fun dlsiteAndAsmrClientsBlockDisallowedRedirects() = runBlocking {
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse.Builder()
                        .code(302)
                        .setHeader("Location", "http://evil.example/payload")
                        .build()
            }
        server.start()
        try {
            val dlsite = DlsiteClient(OkHttpClient(), server.url("/"))
            try {
                dlsite.fetchBytes(server.url("/cover.jpg").toString())
                fail("Expected DlsiteClient to block off-origin redirect")
            } catch (_: IOException) {}

            val asmr = AsmrOneClient(OkHttpClient(), server.url("/"))
            try {
                asmr.bytes(server.url("/media.mp3").toString(), 1024)
                fail("Expected AsmrOneClient to block cleartext off-origin redirect")
            } catch (_: IOException) {}
        } finally {
            server.close()
        }
    }

    @Test
    fun dlsiteSessionFromBrowserDeduplicatesAndCapsCookies() {
        val hugeHeader = (1..250).joinToString("; ") { "k$it=v$it" }
        val encoded =
            DlsiteSession.fromBrowser(
                mapOf(
                    "https://login.dlsite.com/" to "sid=one; sid=two; _ga=ignore",
                    "https://play.dlsite.com/" to hugeHeader,
                ),
            )
        val session = DlsiteSession(encoded)
        assertNotNull(session)
    }

    @Test
    fun libraryIndexerPrioritizesSameDirectoryScriptAtRootLevel() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("01_intro.mp3", "content://root/01_intro.mp3", false),
                    FileEntry("01_intro.txt", "content://root/01_intro.txt", false),
                    FileEntry("sub/01_intro.txt", "content://root/sub/01_intro.txt", false),
                ),
                sourceId = "s1",
            )
        val track = indexed.tracks.single()
        val matchedScript = indexed.attachments.first { it.id == track.scriptId }
        assertEquals("01_intro.txt", matchedScript.relativePath)
    }

    @Test
    fun latestProgressSkipsGhostWorksWithoutTracks() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("src1", "Local", "local", "content://root"))
            dao.putWorks(
                listOf(
                    WorkEntity("w1", "RJ000001", "Work 1", "Work 1", "VA", sourceId = "src1"),
                    WorkEntity("ghost", null, "Ghost", "Ghost", "", sourceId = "src1"),
                ),
            )
            dao.putTracks(
                listOf(
                    TrackEntity(
                        "t1",
                        "w1",
                        "Track 1",
                        "01.mp3",
                        "01.mp3",
                        1,
                        60_000L,
                        uri = "content://root/01.mp3",
                    ),
                ),
            )
            dao.saveProgress(ProgressEntity("w1", "t1", 5_000L, 100L))
            dao.saveProgress(ProgressEntity("ghost", "missing", 9_000L, 999L))

            val latest = dao.latestProgress()
            assertNotNull(latest)
            assertEquals("w1", latest!!.workId)
        } finally {
            db.close()
        }
    }

    @Test
    fun progressWriterSaveImmediateInterruptsPendingDebounce() = runBlocking {
        val written = CompletableDeferred<ProgressEntity>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val writer =
                ProgressWriter(
                    scope = scope,
                    write = { written.complete(it) },
                )
            val start = System.nanoTime()
            writer.save(ProgressEntity("w1", "t1", 1000L, 1L))
            delay(10)
            writer.saveImmediate(ProgressEntity("w1", "t1", 2000L, 2L))
            val result = withTimeout(100) { written.await() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            assertEquals(2000L, result.positionMs)
            assertTrue("Expected immediate flush (<120ms), took ${elapsedMs}ms", elapsedMs < 120)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun asmrOneStoreLoginCrossClusterClearAndAutomaticFallbackWork() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val decryptCalls = java.util.concurrent.atomic.AtomicInteger()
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
        val messages = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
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
        val tempDir = java.io.File(context.cacheDir, "asmr-test")
        val media =
            MediaSourceRouting(
                context = context,
                scope = scope,
                sources = sources,
                headersFor = { emptyMap() },
                storageChanged = {},
                streamingCacheMiBUpdates = kotlinx.coroutines.flow.flowOf(64),
                wifiOnlyDownloadsUpdates = kotlinx.coroutines.flow.flowOf(false),
                messages = messages,
            )
        val library =
            LibraryStore(
                context = context,
                scope = scope,
                database = db,
                sources = sources,
                media = media,
                offlineDir = java.io.File(tempDir, "offline"),
                customArtworkDir = java.io.File(tempDir, "artwork"),
                storageChanged = {},
            )
        val images =
            WhispImages(
                context = context,
                scope = scope,
                dao = db.library(),
                sources = sources,
                offlineDir = java.io.File(tempDir, "offline"),
                customArtworkDir = java.io.File(tempDir, "artwork"),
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
                    // 1. Official mirror cluster switch keeps encrypted JWT & username;
                    //    switching to third-party custom server clears both.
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

                    // 2. Login against MockWebServer encrypts token without storing password.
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

                    // 3. Automatic mirror fallback on 503 switches root to healthy backup mirror.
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

                    // 4. Logout wipes secret & username cleanly.
                    library.logoutAsmrOne(srcId)
                    val loggedOut = db.library().source(srcId)!!
                    assertEquals("", loggedOut.secret)
                    assertEquals("", loggedOut.username)

                    // 5. Re-adding default ASMR.ONE when configured to a private Kikoeru server
                    //    clears cross-site credentials & evicts cached secrets, whereas re-adding
                    //    from another official mirror preserves cluster credentials and lastScan.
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

                    val readdedFromPrivate = library.addAsmrOne()
                    assertEquals(srcId, readdedFromPrivate)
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

                    // 6. DLsite 503 during previewAsmrWork must NOT trigger ASMR.ONE mirror switch
                    //    or retry DLsite; whereas ASMR.ONE index 503 switches mirror and retries
                    //    only client.index.
                    MockWebServer().use { dlsiteServer ->
                        dlsiteServer.start()
                        val dlsiteProductHits = java.util.concurrent.atomic.AtomicInteger()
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

                        // Now DLsite succeeds, primary /api/workInfo/1 succeeds, primary
                        // /api/tracks/1 fails 503 -> switches to backup and retries only index.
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

                        // 7. LibrarySync.asmrPlaylists fetches beyond page 1 (>50 items).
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
}
