// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import app.whisp.ui.AsmrCatalogController
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import org.junit.Assert.*
import org.junit.Test

class AsmrOneClientTest {
    private val work =
        """{"id":1,"source_id":"RJ00000001","title":"示例作品","vas":[{"name":"示例声优"}],"mainCoverUrl":"https://media.example/cover.jpg"}"""

    private fun response(body: String) = MockResponse.Builder().body(body).build()

    @Test
    fun videoNodesUseActualContainerDurationAndSharedSubtitleMatching() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                response(
                    """[
                {"type":"video","title":"01. 示例画面","mediaStreamUrl":"https://media.example/clip.mkv?revision=1","duration":40.5},
                {"type":"text","title":"01. 示例画面.srt","mediaStreamUrl":"https://media.example/caption.srt"},
                {"type":"audio","title":"02. 示例声音.wav","mediaStreamUrl":"https://media.example/audio.wav"}
            ]""",
                ),
            )
            val result =
                AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"))
                    .index(AsmrWork(1, "示例作品", "RJ00000001", "", null), "source")
            assertEquals(2, result.tracks.size)
            val video = result.tracks.first()
            assertTrue(video.isVideo)
            assertEquals("01. 示例画面.mkv", video.fileName)
            assertEquals(40500L, video.durationMs)
            assertNotNull(video.subtitleId)
            assertFalse(result.tracks.last().isVideo)
        }
    }

    @Test
    fun sharedUrlsKeepDistinctTrackIdsAndEmbeddedUrisAcrossWorks() {
        val result =
            LibraryIndexer.index(
                listOf(
                    FileEntry(
                        "RJ00000001/01_示例.wav",
                        "https://media.example/shared.wav",
                        false,
                        100,
                    ),
                    FileEntry(
                        "RJ00000001/02_示例.wav",
                        "https://media.example/shared.wav",
                        false,
                        100,
                    ),
                    FileEntry(
                        "RJ00000002/01_示例.wav",
                        "https://media.example/shared.wav",
                        false,
                        100,
                    ),
                ),
                "source",
            )
        assertEquals(3, result.tracks.map { it.id }.distinct().size)
        assertTrue(result.tracks.all { it.uri == "https://media.example/shared.wav" })
    }

    @Test
    fun catalogUsesEncodedSearchFixedPagesFiltersAndPublicHeaders() = runBlocking {
        withMockServer { server ->
            server.enqueue(response("""{"works":[$work],"pagination":{"totalCount":41}}"""))
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"))
            val page = client.catalog(2, "示例/声优", "dl_count", true)
            val request = server.takeRequest()
            assertEquals("示例/声优", request.url.pathSegments.last())
            assertTrue(request.url.encodedPath.contains("%2F"))
            assertEquals("2", request.url.queryParameter("page"))
            assertEquals("20", request.url.queryParameter("pageSize"))
            assertEquals("dl_count", request.url.queryParameter("order"))
            assertEquals("1", request.url.queryParameter("subtitle"))
            assertEquals("https://asmr.one/", request.headers["Referer"])
            assertNull(request.headers["Authorization"])
            assertTrue(page.hasMore)
            assertEquals("RJ00000001", page.works.single().rj)
            assertEquals("示例声优", page.works.single().artist)
        }
    }

    @Test
    fun metadataUsesCaseSensitiveEndpointAndCanonicalEightDigitCode() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                response("""{"id":1000001,"title":"示例作品","circle":{"name":"示例社团"},"vas":null}"""),
            )
            val result = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/")).work(1000001)
            assertEquals("/api/workInfo/1000001", server.takeRequest().url.encodedPath)
            assertEquals("RJ01000001", result.rj)
            assertEquals("示例社团", result.artist)
            assertNull(result.coverId)
        }
    }

    @Test
    fun indexingPreservesVariantsSubtitlesBonusDurationsAndStableIdentity() = runBlocking {
        withMockServer { server ->
            val tree =
                """[
                {"type":"folder","title":"MP3","children":[
                    {"type":"audio","title":"01_示例.mp3","mediaStreamUrl":"https://media.example/a?revision=1","duration":1.234,"size":100},
                    {"type":"text","title":"01_示例.mp3.vtt","mediaStreamUrl":"https://media.example/sub.vtt"}]},
                {"type":"folder","title":"WAV","children":[{"type":"audio","title":"01_示例.wav","mediaStreamUrl":"https://media.example/b","duration":2,"size":200}]},
                {"type":"folder","title":"特典 RJ00000002","children":[{"type":"audio","title":"02_附赠.mp3","mediaStreamUrl":"https://media.example/c","size":300}]}
            ]"""
            server.enqueue(response(tree))
            server.enqueue(response(tree.replace("revision=1", "revision=2")))
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"))
            val info = AsmrWork(1, "示例作品", "RJ00000001", "示例声优", "https://media.example/cover.jpg")
            val first = client.index(info, "source")
            val refreshed = client.index(info.copy(title = "更新标题"), "source")
            assertEquals(1, first.works.size)
            assertEquals(info.workIdFor("source"), first.works.single().id)
            assertEquals(3, first.tracks.size)
            val mp3 = first.tracks.first { it.relativePath == "MP3/01_示例.mp3" }
            assertEquals(1234L, mp3.durationMs)
            assertNotNull(mp3.subtitleId)
            assertTrue(first.tracks.single { it.relativePath.startsWith("特典") }.bonus)
            assertEquals(first.tracks.map { it.id }, refreshed.tracks.map { it.id })
            assertEquals(info.coverIdFor("source"), first.works.single().coverId)
            assertEquals(
                info.coverIdFor("source"),
                first.attachments.single { it.relativePath == "_asmr-cover/main.jpg" }.id,
            )
            assertTrue(refreshed.tracks.any { it.uri.endsWith("revision=2") })
        }
    }

    @Test
    fun audioTitlesWithPunctuationKeepTheActualMediaFormat() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                response(
                    """[
                    {"type":"audio","title":"01. 示例","mediaStreamUrl":"https://media.example/audio.wav?download=1"},
                    {"type":"audio","title":"02_示例.ver2","mediaStreamUrl":"https://media.example/opaque"},
                    {"type":"audio","title":"03_示例.FLAC","mediaStreamUrl":"https://media.example/opaque"}
                    ]""",
                ),
            )
            val result =
                AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"))
                    .index(AsmrWork(1, "示例作品", "RJ00000001", "", null), "source")
            assertEquals(
                listOf("01. 示例.wav", "02_示例.ver2.mp3", "03_示例.FLAC"),
                result.tracks.map { it.relativePath },
            )
            assertEquals(3, result.tracks.count { it.uri.isNotBlank() })
        }
    }

    @Test
    fun resourceUrlsRequireHttpsAndSeparateCredentials() = runBlocking {
        withMockServer { server ->
            for (url in
                listOf(
                    "http://media.example/cover.jpg",
                    "https://listener:test@media.example/cover.jpg",
                )) {
                server.enqueue(response(work.replace("https://media.example/cover.jpg", url)))
                try {
                    AsmrOneClient(okhttp3.OkHttpClient(), server.url("/")).work(1)
                    fail("Unsafe media URL accepted")
                } catch (_: IOException) {}
            }
        }
    }

    @Test
    fun catalogControllerRetriesErrorsAppendsPagesAndDeduplicates() = runBlocking {
        withMockServer { server ->
            server.enqueue(MockResponse.Builder().code(503).body("unavailable").build())
            server.enqueue(response("""{"works":[$work],"pagination":{"totalCount":21}}"""))
            server.enqueue(
                response(
                    """{"works":[${work.replace("\"id\":1", "\"id\":2").replace("RJ00000001", "RJ00000002")}],"pagination":{"totalCount":21}}""",
                ),
            )
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"))
            val controller =
                AsmrCatalogController(
                    scope = this,
                    fetchPage = { _, page -> client.catalog(page) },
                )
            controller.submit(AsmrQuery("source"))
            val failed = controller.state.first { !it.refreshing && it.refreshError != null }
            assertTrue(failed.items.isEmpty())
            controller.refresh()
            val page1 = controller.state.first { !it.refreshing && it.items.size == 1 }
            assertTrue(page1.hasMore)
            controller.loadNextPage()
            val page2 = controller.state.first { !it.appending && it.items.size == 2 }
            assertFalse(page2.hasMore)
            assertEquals(listOf(1L, 2L), page2.items.map { it.id })
        }
    }

    @Test
    fun cancellationStopsTheNetworkRequest() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                MockResponse.Builder()
                    .body("""{"works":[]}""")
                    .bodyDelay(3, TimeUnit.SECONDS)
                    .build(),
            )
            val job =
                launch(Dispatchers.Default) {
                    AsmrOneClient(okhttp3.OkHttpClient(), server.url("/")).catalog(1)
                }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(2000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
    }

    @Test
    fun loginVerifySessionAnd401AuthMappingBehaveCorrectly() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                response(
                    """{"token":"jwt-demo-token","user":{"loggedIn":true,"name":"listener@example.com","group":"user"}}""",
                ),
            )
            server.enqueue(
                response(
                    """{"auth":true,"user":{"loggedIn":true,"name":"listener@example.com","group":"user"}}""",
                ),
            )
            server.enqueue(
                MockResponse.Builder().code(401).body("""{"error":"账号或密码错误"}""").build(),
            )
            server.enqueue(MockResponse.Builder().code(401).body("Unauthorized").build())

            val anonymousClient = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"))
            val session = anonymousClient.login("listener@example.com", "demo-pass")
            assertEquals("jwt-demo-token", session.token)
            assertEquals("listener@example.com", session.username)
            assertEquals("user", session.group)

            val loginReq = server.takeRequest()
            assertEquals("POST", loginReq.method)
            assertEquals("/api/auth/me", loginReq.url.encodedPath)
            // Custom non-official host omits Origin: https://asmr.one on /api/auth/*
            assertNull(loginReq.headers["Origin"])

            val authedClient = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), session.token)
            val verified = authedClient.verifySession()
            assertEquals("jwt-demo-token", verified.token)
            assertEquals("listener@example.com", verified.username)
            val verifyReq = server.takeRequest()
            assertEquals("GET", verifyReq.method)
            assertEquals("Bearer jwt-demo-token", verifyReq.headers["Authorization"])

            try {
                anonymousClient.login("listener@example.com", "wrong-pass")
                fail("Expected 401 login failure")
            } catch (e: IOException) {
                assertEquals("账号或密码错误", e.message)
            }
            server.takeRequest()

            try {
                authedClient.reviews(1)
                fail("Expected AsmrAuthRequiredException")
            } catch (_: AsmrAuthRequiredException) {}
        }
    }

    @Test
    fun probeMirrorsSortsReachableFastestFirstAndFallsBackWhenHealth404() = runBlocking {
        withMockServer { slowServer ->
            withMockServer { fallbackServer ->
                slowServer.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .body("OK")
                        .bodyDelay(250, TimeUnit.MILLISECONDS)
                        .build(),
                )
                fallbackServer.enqueue(MockResponse.Builder().code(404).body("Not Found").build())
                fallbackServer.enqueue(response("""{"works":[$work]}"""))

                val deadUrl = "http://127.0.0.1:1/"
                val results =
                    AsmrOneClient.probeMirrors(
                        baseHttp = okhttp3.OkHttpClient(),
                        roots =
                            listOf(
                                deadUrl,
                                slowServer.url("/").toString(),
                                fallbackServer.url("/").toString(),
                            ),
                        timeoutMs = 1_500L,
                    )
                assertEquals(3, results.size)
                assertTrue(results[0].reachable)
                assertTrue(results[1].reachable)
                assertFalse(results[2].reachable)
                assertEquals(fallbackServer.url("/").toString(), results[0].root)
                assertEquals("/api/health", fallbackServer.takeRequest().url.encodedPath)
                assertEquals("/api/works", fallbackServer.takeRequest().url.encodedPath)
            }
        }
    }

    @Test
    fun reviewsWorkStateMutationsPlaylistsAndCatalogInPlaceUpdateWork() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                response(
                    """{"works":[{
                        "id":1,
                        "source_id":"RJ00000001",
                        "title":"示例作品",
                        "vas":[{"name":"示例声优"}],
                        "progress":"marked",
                        "userRating":5,
                        "review_text":"睡前常听",
                        "updated_at":"2026-12-02"
                    }],"pagination":{"totalCount":1}}""",
                ),
            )
            server.enqueue(
                response(
                    """{"id":1,"title":"示例作品","progress":"listening","userRating":4,"review_text":"已更新"}""",
                ),
            )
            server.enqueue(response("""{"message":"更新成功"}"""))
            server.enqueue(response("""{"message":"删除成功"}"""))
            server.enqueue(
                response(
                    """{"playlists":[{"id":"pl-1","name":"__SYS_PLAYLIST_MARKED","works_count":3}]}""",
                ),
            )
            server.enqueue(response("""{"works":[$work],"pagination":{"totalCount":1}}"""))

            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-demo")
            val reviewPage = client.reviews(page = 1, filter = AsmrReviewProgress.MARKED)
            val reviewReq = server.takeRequest()
            assertEquals("/api/review", reviewReq.url.encodedPath)
            assertEquals("marked", reviewReq.url.queryParameter("filter"))
            val item = reviewPage.works.single()
            assertEquals("想听", item.review?.progressLabel)
            assertEquals(5, item.review?.rating)

            val workState = client.workReviewState(1L)
            val workStateReq = server.takeRequest()
            assertEquals("/api/work/1", workStateReq.url.encodedPath)
            assertEquals("2", workStateReq.url.queryParameter("v"))
            assertEquals("listening", workState.progress)
            assertEquals(4, workState.rating)

            client.submitReview(
                workId = 1L,
                progress = AsmrReviewProgress.LISTENED,
                rating = null,
                reviewText = "",
                previousRating = null,
                userName = "listener@example.com",
            )
            val putReq = server.takeRequest()
            assertEquals("PUT", putReq.method)
            assertEquals("true", putReq.url.queryParameter("progressOnly"))
            assertTrue(putReq.body?.utf8().orEmpty().contains("\"progress\":\"listened\""))

            client.deleteReview(1L)
            val delReq = server.takeRequest()
            assertEquals("DELETE", delReq.method)
            assertEquals("1", delReq.url.queryParameter("work_id"))

            val playlists = client.playlists()
            assertEquals("我的标记歌单", playlists.single().displayName)
            server.takeRequest()

            val plWorks = client.playlistWorks("pl-1", page = 1)
            assertEquals(1, plWorks.works.size)
            server.takeRequest()

            // Verify AsmrCatalogController in-place update & filtered eviction
            val controller =
                AsmrCatalogController(
                    scope = this,
                    fetchPage = { _, _ -> reviewPage },
                )
            controller.submit(
                AsmrQuery(
                    sourceId = "s1",
                    mode = AsmrQueryMode.REVIEWS,
                    reviewFilter = AsmrReviewProgress.MARKED,
                ),
            )
            val loaded = controller.state.first { !it.refreshing && it.items.size == 1 }
            assertEquals(1, loaded.items.size)
            // Updating rating while keeping "marked" keeps item in place
            controller.updateWorkReview(
                1L,
                AsmrReviewState(progress = AsmrReviewProgress.MARKED, rating = 4),
            )
            assertEquals(4, controller.state.value.items.single().review?.rating)
            // Changing progress to "listened" removes it from the "marked"-filtered view
            controller.updateWorkReview(
                1L,
                AsmrReviewState(progress = AsmrReviewProgress.LISTENED, rating = 4),
            )
            assertTrue(controller.state.value.items.isEmpty())
        }
    }

    @Test
    fun trustClusterAndOfficialMirrorUrlRewriteProtectCredentials() {
        assertTrue(AsmrOneClient.sameTrustCluster("api.asmr.one", "api.asmr-200.com"))
        assertTrue(AsmrOneClient.sameTrustCluster("api.asmr-100.com", "api.asmr-300.com"))
        assertFalse(AsmrOneClient.sameTrustCluster("api.asmr-200.com", "kikoeru.example.com"))
        assertFalse(AsmrOneClient.sameTrustCluster("a.kikoeru.example", "b.kikoeru.example"))

        val root200 = AsmrOneClient.normalizeRootUrl("https://api.asmr-200.com")
        val oldOfficialStream =
            okhttp3.HttpUrl.Companion.run {
                "https://api.asmr.one/api/media/stream/1/0".toHttpUrl()
            }
        val externalCdnStream =
            okhttp3.HttpUrl.Companion.run { "https://media.example/audio.mp3".toHttpUrl() }

        assertEquals(
            "https://api.asmr-200.com/api/media/stream/1/0",
            AsmrOneClient.rewriteOfficialMirror(oldOfficialStream, root200).toString(),
        )
        assertEquals(
            "https://media.example/audio.mp3",
            AsmrOneClient.rewriteOfficialMirror(externalCdnStream, root200).toString(),
        )
    }

    @Test
    fun clearingExistingReviewTextUsesFullPutInsteadOfProgressOnlyOrClearStarShortcut() =
        runBlocking {
            withMockServer { server ->
                repeat(4) { server.enqueue(response("""{"message":"ok"}""")) }
                val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-demo")

                // 1. Existing note + progress without rating: clearing note sends full PUT with
                // empty review_text.
                client.submitReview(
                    workId = 10L,
                    progress = AsmrReviewProgress.MARKED,
                    rating = null,
                    reviewText = "   ",
                    previousRating = null,
                    previousReviewText = "睡前常听",
                    userName = "listener@example.com",
                )
                val clearNoteReq = server.takeRequest()
                assertEquals("PUT", clearNoteReq.method)
                assertEquals("false", clearNoteReq.url.queryParameter("starOnly"))
                assertEquals("false", clearNoteReq.url.queryParameter("progressOnly"))
                val clearNoteBody = clearNoteReq.body?.utf8().orEmpty()
                assertTrue(clearNoteBody.contains("\"progress\":\"marked\""))
                assertTrue(clearNoteBody.contains("\"review_text\":\"\""))

                // 2. No previous note: updating progress alone still uses lightweight progressOnly.
                client.submitReview(
                    workId = 10L,
                    progress = AsmrReviewProgress.LISTENED,
                    rating = null,
                    reviewText = "",
                    previousRating = null,
                    previousReviewText = "",
                    userName = "listener@example.com",
                )
                val progressOnlyReq = server.takeRequest()
                assertEquals("true", progressOnlyReq.url.queryParameter("progressOnly"))
                assertEquals("false", progressOnlyReq.url.queryParameter("starOnly"))

                // 3. Clearing both rating and review_text without progress still sends second PUT
                // to clear review_text.
                client.submitReview(
                    workId = 10L,
                    progress = null,
                    rating = null,
                    reviewText = "",
                    previousRating = 5,
                    previousReviewText = "旧备注",
                )
                val unstarReq = server.takeRequest()
                assertEquals("true", unstarReq.url.queryParameter("starOnly"))
                assertTrue(unstarReq.body?.utf8().orEmpty().contains("\"rating\":null"))

                val finalClearReq = server.takeRequest()
                assertEquals("false", finalClearReq.url.queryParameter("starOnly"))
                assertEquals("false", finalClearReq.url.queryParameter("progressOnly"))
                val finalBody = finalClearReq.body?.utf8().orEmpty()
                assertTrue(finalBody.contains("\"review_text\":\"\""))
                assertTrue(
                    "Clearing progress must send explicit null to clear server status",
                    finalBody.contains("\"progress\":null"),
                )
            }
        }

    @Test
    fun allPlaylistsPaginatesDeduplicatesAndStopsOnLegacyOrStagnantPages() = runBlocking {
        fun playlistJson(range: IntRange, totalCount: Int? = null): String {
            val items =
                range.joinToString(",") { idx ->
                    """{"id":"pl-$idx","name":"歌单 $idx","works_count":$idx}"""
                }
            val pagination = totalCount?.let { ""","pagination":{"totalCount":$it}""" }.orEmpty()
            return """{"playlists":[$items]$pagination}"""
        }

        // 1. Multi-page with pagination.totalCount = 65 (50 + 15)
        withMockServer { server ->
            server.enqueue(response(playlistJson(1..50, totalCount = 65)))
            server.enqueue(response(playlistJson(51..65, totalCount = 65)))
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-demo")
            val all = client.allPlaylists()
            assertEquals(65, all.size)
            assertEquals("pl-1", all.first().id)
            assertEquals("pl-65", all.last().id)
            assertEquals(2, server.requestCount)
            val req1 = server.takeRequest()
            val req2 = server.takeRequest()
            assertEquals("1", req1.url.queryParameter("page"))
            assertEquals("2", req2.url.queryParameter("page"))
        }

        // 2. Legacy 404 fallback to /api/playlists stops after one fetch even with 50 items
        withMockServer { server ->
            server.enqueue(MockResponse.Builder().code(404).body("Not Found").build())
            server.enqueue(response(playlistJson(1..50)))
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-demo")
            val all = client.allPlaylists()
            assertEquals(50, all.size)
            assertEquals(2, server.requestCount)
            assertEquals("/api/playlist/get-playlists", server.takeRequest().url.encodedPath)
            assertEquals("/api/playlists", server.takeRequest().url.encodedPath)
        }

        // 3. Server ignoring page parameter and repeating page 1 IDs terminates without looping
        withMockServer { server ->
            server.enqueue(response(playlistJson(1..50, totalCount = 120)))
            server.enqueue(response(playlistJson(1..50, totalCount = 120)))
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-demo")
            val all = client.allPlaylists()
            assertEquals(50, all.size)
            assertEquals(2, server.requestCount)
        }

        // 4. Missing pagination object stops when short page (< pageSize) is returned
        withMockServer { server ->
            server.enqueue(response(playlistJson(1..50, totalCount = null)))
            server.enqueue(response(playlistJson(51..62, totalCount = null)))
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-demo")
            val all = client.allPlaylists()
            assertEquals(62, all.size)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun sendsBearerTokenToCustomKikoeruServer() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .body("""{"works":[],"pagination":{"totalCount":0}}""")
                    .build(),
            )
            val client =
                AsmrOneClient(
                    baseHttp = okhttp3.OkHttpClient(),
                    root = server.url("/"),
                    bearerToken = "kikoeru-secret-token",
                )
            val page = client.catalog(page = 1)
            assertTrue(page.works.isEmpty())
            val recorded = server.takeRequest()
            assertEquals("Bearer kikoeru-secret-token", recorded.headers["Authorization"])
        }
    }

    @Test
    fun refusesCrossOriginRedirectsOnAuthApiAndMedia() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Location", "https://attacker.example/steal")
                    .build(),
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Location", "https://attacker.example/steal")
                    .build(),
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(302)
                    .addHeader("Location", "http://evil.example/payload")
                    .build(),
            )
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "secret-token")
            try {
                client.login("user", "secret")
                fail("Login must refuse HTTP 307 redirects")
            } catch (_: IOException) {}
            try {
                client.verifySession()
                fail("GET API decode() must refuse HTTP 307 redirects")
            } catch (_: IOException) {}
            try {
                client.bytes(server.url("/media.mp3").toString(), 1024)
                fail("Expected AsmrOneClient to block cleartext off-origin redirect")
            } catch (_: IOException) {}
        }
    }

    @Test
    fun handlesNullDefaultsObjectErrorsRelativeUrlsAndPerSourceWorkIds() = runBlocking {
        // Bug #19: default official source preserves legacy ID while custom sources are isolated.
        assertEquals(stableId("asmr.one|work|42"), asmrWorkId(DEFAULT_ASMR_SOURCE_ID, 42L))
        assertNotEquals(asmrWorkId("custom-a", 42L), asmrWorkId("custom-b", 42L))
        assertNotEquals(asmrWorkId(DEFAULT_ASMR_SOURCE_ID, 42L), asmrWorkId("custom-a", 42L))

        withMockServer { server ->
            // Bug #33: structured JSON object error on 401 maps to AsmrAuthRequiredException, and
            // on 400 extracts the nested message without throwing IllegalArgumentException.
            server.enqueue(
                MockResponse.Builder()
                    .code(401)
                    .body("""{"error":{"message":"Token expired"}}""")
                    .build(),
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(400)
                    .body("""{"error":{"message":"Invalid field"}}""")
                    .build(),
            )
            // Bug #34 + #35: explicit JSON nulls on default fields + relative media/cover URLs.
            server.enqueue(
                response(
                    """{"works":[{"id":7,"source_id":null,"title":"相对路径作品","mainCoverUrl":"/api/cover/7.jpg","circle":null,"vas":null}],"pagination":{"totalCount":1}}""",
                ),
            )
            server.enqueue(
                response(
                    """[{"type":"audio","title":"01_track.mp3","mediaStreamUrl":"/api/stream/7/01.mp3","mediaDownloadUrl":null,"duration":10}]""",
                ),
            )
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "token")
            try {
                client.submitReview(
                    7L,
                    progress = AsmrReviewProgress.MARKED,
                    rating = null,
                    reviewText = null,
                )
                fail("Expected AsmrAuthRequiredException for structured 401 error")
            } catch (_: AsmrAuthRequiredException) {}
            try {
                client.submitReview(
                    7L,
                    progress = AsmrReviewProgress.MARKED,
                    rating = null,
                    reviewText = null,
                )
                fail("Expected IOException for structured 400 error")
            } catch (e: IOException) {
                assertEquals("Invalid field", e.message)
            }

            val page = client.catalog(1)
            val item = page.works.single()
            assertEquals("RJ000007", item.rj)
            assertEquals(server.url("/api/cover/7.jpg").toString(), item.coverUrl)

            val indexed = client.index(item, "custom-src")
            assertEquals(
                server.url("/api/stream/7/01.mp3").toString(),
                indexed.tracks.single().uri,
            )
        }
    }

    @Test
    fun rejectsDotPathSegmentsAndIgnoresUpdatedAtOnlyReviewDto() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                response(
                    """{"works":[{"id":9,"source_id":"RJ000009","title":"Demo","vas":[{"name":"VA"}],"updated_at":"2026-12-01"}],"pagination":{"totalCount":1}}""",
                ),
            )
            val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "jwt-token")
            try {
                client.catalog(page = 1, query = "..")
                fail("Expected IllegalArgumentException for '..' query")
            } catch (_: IllegalArgumentException) {}
            try {
                client.catalog(page = 1, query = ".")
                fail("Expected IllegalArgumentException for '.' query")
            } catch (_: IllegalArgumentException) {}
            try {
                client.playlistWorks(playlistId = "..")
                fail("Expected IllegalArgumentException for '..' playlistId")
            } catch (_: IllegalArgumentException) {}

            val page = client.catalog(page = 1)
            assertNull(
                "DTO with only updated_at must produce null review so AsmrReviewSheet hydrates from remote",
                page.works.single().review,
            )
        }
    }
}
