// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class WebDavClientTest {
    private fun response(href: String, collection: Boolean = false) =
        """<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>${if (collection) "<d:collection/>" else ""}</d:resourcetype><d:getcontentlength>100</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

    @Test
    fun decodesUnicodeNamesAndSkipsCrossOriginEntries() {
        val body =
            """<d:multistatus xmlns:d="DAV:">${response("/ASMR/%E7%A4%BA%E4%BE%8B%E9%9F%B3%E8%BD%A8.mp3")}${response("https://other.example/private.mp3")}</d:multistatus>"""
        val entries =
            WebDavClient.parse(body.toByteArray(), "https://nas.example/ASMR/".toHttpUrl())
        assertEquals(1, entries.size)
        assertEquals("示例音轨.mp3", entries.single().name)
        assertEquals(100L, entries.single().size)
    }

    @Test
    fun usesDepthOneAndUtf8Credentials() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .body(
                        """<d:multistatus xmlns:d="DAV:">${response("/ASMR/", true)}</d:multistatus>""",
                    )
                    .build(),
            )
            val source = SourceEntity("a", "NAS", "webdav", server.url("/ASMR/").toString(), "听者")
            WebDavClient(OkHttpClient()).list(server.url("/ASMR/"), source, "密码")
            val request = server.takeRequest()
            assertEquals("PROPFIND", request.method)
            assertEquals("1", request.headers["Depth"])
            assertEquals(
                Credentials.basic("听者", "密码", Charsets.UTF_8),
                request.headers["Authorization"],
            )
        }
    }

    @Test
    fun directoryPrefixIsNotEnoughToMatchSource() {
        val root = "https://nas.example/ASMR/".toHttpUrl()
        assertTrue(WebDavClient.insideRoot("https://nas.example/ASMR/track.mp3".toHttpUrl(), root))
        assertFalse(
            WebDavClient.insideRoot("https://nas.example/ASMR-other/track.mp3".toHttpUrl(), root),
        )
        assertFalse(
            WebDavClient.insideRoot("https://nas.example:8443/ASMR/track.mp3".toHttpUrl(), root),
        )
        assertFalse(
            WebDavClient.insideRoot(
                "https://nas.example/ASMR-other/track.mp3".toHttpUrl(),
                "https://nas.example/ASMR".toHttpUrl(),
            ),
        )
    }

    @Test
    fun cancellingScanStopsTheDirectoryRequestBeforeItsBodyArrives() = runBlocking {
        withMockServer { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .body("""<d:multistatus xmlns:d="DAV:"/>""")
                    .bodyDelay(3, TimeUnit.SECONDS)
                    .build(),
            )
            val source = SourceEntity("source", "示例 NAS", "webdav", server.url("/ASMR/").toString())
            val scan = launch(Dispatchers.Default) { WebDavClient(OkHttpClient()).walk(source, "") }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(2000) { scan.cancelAndJoin() }
            assertTrue(scan.isCancelled)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDoctype() {
        WebDavClient.parse(
            "<!DOCTYPE foo [<!ENTITY x SYSTEM 'file:///secret'>]><foo/>".toByteArray(),
            "https://nas.example/".toHttpUrl(),
        )
    }

    @Test
    fun walksNestedDirectoriesConcurrentlyAndKeepsAllFiles() = runBlocking {
        withMockServer { server ->
            server.dispatcher =
                object : mockwebserver3.Dispatcher() {
                    override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                        val body =
                            when (request.url.encodedPath) {
                                "/ASMR/" ->
                                    """<d:multistatus xmlns:d="DAV:">${response("/ASMR/", true)}${response("/ASMR/a/", true)}${response("/ASMR/b/", true)}</d:multistatus>"""
                                "/ASMR/a/" ->
                                    """<d:multistatus xmlns:d="DAV:">${response("/ASMR/a/", true)}${response("/ASMR/a/01.flac")}</d:multistatus>"""
                                "/ASMR/b/" ->
                                    """<d:multistatus xmlns:d="DAV:">${response("/ASMR/b/", true)}${response("/ASMR/b/02.wav")}</d:multistatus>"""
                                else -> """<d:multistatus xmlns:d="DAV:"/>"""
                            }
                        return MockResponse.Builder().code(207).body(body).build()
                    }
                }
            val source = SourceEntity("src", "NAS", "webdav", server.url("/ASMR/").toString())
            val entries = WebDavClient(OkHttpClient()).walk(source, "")
            val paths = entries.filterNot { it.directory }.map { it.path }.sorted()
            assertEquals(listOf("a/01.flac", "b/02.wav"), paths)
        }
    }

    @Test
    fun parsesMultiPropstatSkips404AndExtractsLastModified() {
        val body =
            """
            <D:multistatus xmlns:D="DAV:" xmlns:x="urn:example">
              <D:response>
                <D:href>/ASMR/track01.flac</D:href>
                <D:propstat>
                  <D:prop>
                    <D:displayname>Ignored 404 Display</D:displayname>
                    <D:resourcetype><D:collection/></D:resourcetype>
                    <D:getcontentlength>999999</D:getcontentlength>
                  </D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <x:custom>nested</x:custom>
                    <D:getcontentlength>4096</D:getcontentlength>
                    <D:getlastmodified>Wed, 21 Oct 2015 07:28:00 GMT</D:getlastmodified>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/ASMR/folder/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:displayname>Custom Folder</D:displayname>
                    <D:resourcetype><D:collection/></D:resourcetype>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
            """
                .trimIndent()
        val entries =
            WebDavClient.parse(body.toByteArray(), "https://nas.example/ASMR/".toHttpUrl())
        assertEquals(2, entries.size)
        val item = entries[0]
        assertFalse(item.directory)
        assertEquals("track01.flac", item.name)
        assertEquals(4096L, item.size)
        assertEquals(1445412480000L, item.modified)
        assertTrue(entries[1].directory)
        assertEquals("Custom Folder", entries[1].name)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDoctypeWithNulBytesAndMixedCase() {
        val payload = "<\u0000!\u0000d\u0000O\u0000c\u0000T\u0000y\u0000P\u0000e\u0000 x><d/>"
        WebDavClient.parse(
            payload.toByteArray(Charsets.ISO_8859_1),
            "https://nas.example/".toHttpUrl(),
        )
    }

    @Test(expected = java.io.IOException::class)
    fun rejectsMalformedXmlWithIoException() {
        WebDavClient.parse(
            "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/ASMR/a.mp3".toByteArray(),
            "https://nas.example/ASMR/".toHttpUrl(),
        )
    }

    @Test
    fun parsesHrefAfterPropstatAndStreamsLargeDirectory() {
        val reordered =
            """
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:propstat>
                  <d:prop>
                    <d:getcontentlength>512</d:getcontentlength>
                  </d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
                <d:href>/ASMR/reordered.wav</d:href>
              </d:response>
            </d:multistatus>
            """
                .trimIndent()
        val parsed =
            WebDavClient.parse(reordered.toByteArray(), "https://nas.example/ASMR/".toHttpUrl())
        assertEquals(1, parsed.size)
        assertEquals("reordered.wav", parsed.single().name)
        assertEquals(512L, parsed.single().size)

        val largeBody = buildString {
            append("""<d:multistatus xmlns:d="DAV:">""")
            for (i in 1..400) {
                append(response("/ASMR/track_$i.flac"))
            }
            append("</d:multistatus>")
        }
        val many =
            WebDavClient.parse(largeBody.toByteArray(), "https://nas.example/ASMR/".toHttpUrl())
        assertEquals(400, many.size)
        assertEquals("track_1.flac", many.first().name)
        assertEquals("track_400.flac", many.last().name)
    }

    @Test
    fun insideRootAcceptsLowercasePercentEncodedNonAsciiPaths() {
        val root = "https://dav.example/音声/库/".toHttpUrl()
        val lowercaseHref = root.resolve("/%e9%9f%b3%e5%a3%b0/%e5%ba%93/RJ000001/01.mp3")!!
        assertTrue(
            "Lowercase %xx server href must remain inside non-ASCII WebDAV root",
            WebDavClient.insideRoot(lowercaseHref, root),
        )
        val outside = root.resolve("/%e9%9f%b3%e5%a3%b0/other/01.mp3")!!
        assertFalse(WebDavClient.insideRoot(outside, root))
    }

    @Test
    fun rejectsOutsideRootRedirectAndDepthCycles() = runBlocking {
        withMockServer { server ->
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
            val dav = WebDavClient(OkHttpClient())
            val source =
                SourceEntity("s1", "NAS", SourceKind.WEBDAV.raw, server.url("/dav/").toString())

            try {
                dav.bytes(server.url("/dav/escape.mp3").toString(), source, "")
                fail("Expected outside-root redirect to fail")
            } catch (_: IOException) {}

            val listed = dav.list(server.url("/dav/dir"), source, "")
            assertTrue(listed.any { it.name == "01.mp3" })

            val loopSource =
                SourceEntity("s2", "Loop", SourceKind.WEBDAV.raw, server.url("/loop/").toString())
            val walked = dav.walk(loopSource, "")
            assertTrue(walked.size in 30..35)
        }
    }

    @Test
    fun rejectsEncodedSlashTraversalAndResolvesRelativeHrefsAgainstFinalRedirectUrl() =
        runBlocking {
            val root = "https://nas.example/dav/".toHttpUrl()
            assertFalse(
                WebDavClient.insideRoot(
                    "https://nas.example/dav/..%2F..%2Fother/secret.mp3".toHttpUrl(),
                    root,
                ),
            )
            assertFalse(
                WebDavClient.insideRoot(
                    "https://nas.example/dav/..%5Cother/secret.mp3".toHttpUrl(),
                    root,
                ),
            )

            withMockServer { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            return when (request.url.encodedPath) {
                                "/dav/alias" ->
                                    MockResponse.Builder()
                                        .code(302)
                                        .setHeader("Location", "/dav/real/")
                                        .build()
                                "/dav/real/" ->
                                    MockResponse.Builder()
                                        .code(207)
                                        .body(
                                            """
                                            <d:multistatus xmlns:d="DAV:">
                                              <d:response>
                                                <d:href>/dav/real/</d:href>
                                                <d:propstat>
                                                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                                                  <d:status>HTTP/1.1 200 OK</d:status>
                                                </d:propstat>
                                              </d:response>
                                              <d:response>
                                                <d:href>01.mp3</d:href>
                                                <d:propstat>
                                                  <d:prop><d:displayname/><d:getcontentlength>42</d:getcontentlength></d:prop>
                                                  <d:status>HTTP/1.1 200 OK</d:status>
                                                </d:propstat>
                                              </d:response>
                                            </d:multistatus>
                                            """
                                                .trimIndent(),
                                        )
                                        .build()
                                else -> MockResponse.Builder().code(404).build()
                            }
                        }
                    }
                val dav = WebDavClient(OkHttpClient())
                val source =
                    SourceEntity("s1", "NAS", SourceKind.WEBDAV.raw, server.url("/dav/").toString())
                val entries = dav.list(server.url("/dav/alias"), source, "")
                val track = entries.first { !it.directory }
                assertEquals("01.mp3", track.name)
                assertEquals("/dav/real/01.mp3", track.url.encodedPath)
            }
        }
}
