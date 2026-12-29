// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import java.io.File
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
}
