// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.ArrayDeque
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import org.xml.sax.SAXException

class LocalDirectory(private val context: Context) {
    suspend fun walk(root: String): List<FileEntry> =
        withContext(Dispatchers.IO) {
            val tree = root.toUri()
            val files = mutableListOf<FileEntry>()
            val seen = mutableSetOf<String>()
            val queue =
                ArrayDeque<Triple<String, String, Int>>().apply {
                    add(Triple(DocumentsContract.getTreeDocumentId(tree), "", 0))
                }
            val projection =
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                )
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (id, prefix, depth) = queue.removeFirst()
                check(seen.size < 100_000) { "目录过大" }
                if (!seen.add(id)) continue
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
                val cursor =
                    context.contentResolver.query(children, projection, null, null, null)
                        ?: if (depth == 0) throw IOException("无法读取目录") else continue
                cursor.use {
                    while (it.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        check(files.size < 100_000) { "目录过大" }
                        val docId = it.getString(0)?.takeIf(String::isNotBlank) ?: continue
                        val name = it.getString(1)?.takeIf(String::isNotBlank) ?: continue
                        val path = if (prefix.isBlank()) name else "$prefix/$name"
                        val directory = it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                        files +=
                            FileEntry(
                                path,
                                DocumentsContract.buildDocumentUriUsingTree(tree, docId).toString(),
                                directory,
                                if (it.isNull(3)) 0 else it.getLong(3),
                                if (it.isNull(4)) 0 else it.getLong(4),
                            )
                        if (directory && depth < 32) queue.addLast(Triple(docId, path, depth + 1))
                    }
                }
            }
            files
        }
}

data class DavEntry(
    val url: HttpUrl,
    val name: String,
    val directory: Boolean,
    val size: Long,
    val modified: Long,
)

class WebDavClient(private val http: OkHttpClient) {
    companion object {
        private const val DAV_NS = "DAV:"
        private val redirectCodes = setOf(301, 302, 303, 307, 308)
        private val status2xxPattern = Regex("\\s2\\d\\d\\s")
        private val propfindBodyBytes =
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""
                .toByteArray(Charsets.UTF_8)
        private val xmlMediaType = "application/xml; charset=utf-8".toMediaType()

        fun sameOrigin(a: HttpUrl, b: HttpUrl) =
            a.scheme == b.scheme && a.host == b.host && a.port == b.port

        private fun decodedSegments(url: HttpUrl): List<String> =
            url.pathSegments.dropLastWhile { it.isEmpty() }

        fun insideRoot(url: HttpUrl, root: HttpUrl): Boolean {
            if (!sameOrigin(url, root)) return false
            val rootSegs = decodedSegments(root)
            val urlSegs = decodedSegments(url)
            if (urlSegs.size < rootSegs.size) return false
            for (i in rootSegs.indices) {
                if (urlSegs[i] != rootSegs[i]) return false
            }
            return true
        }

        private fun hasDoctypeMarker(bytes: ByteArray): Boolean {
            val target = "<!doctype"
            var matched = 0
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                if (c == 0) continue
                val lower = if (c in 'A'.code..'Z'.code) c + 32 else c
                matched =
                    if (lower == target[matched].code) matched + 1
                    else if (lower == '<'.code) 1 else 0
                if (matched == target.length) return true
            }
            return false
        }

        private fun Element.davChildren(localName: String): List<Element> = buildList {
            var child: Node? = firstChild
            while (child != null) {
                if (
                    child is Element && child.namespaceURI == DAV_NS && child.localName == localName
                ) {
                    add(child)
                }
                child = child.nextSibling
            }
        }

        private fun Element.davText(localName: String): String? =
            davChildren(localName).firstOrNull()?.textContent?.trim()

        fun parse(bytes: ByteArray, requested: HttpUrl): List<DavEntry> {
            require(!hasDoctypeMarker(bytes)) { "不支持 DTD" }
            val factory =
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                    isExpandEntityReferences = false
                    runCatching {
                        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    }
                    runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                    runCatching {
                        setFeature("http://xml.org/sax/features/external-general-entities", false)
                    }
                    runCatching {
                        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                    }
                    runCatching {
                        setFeature(
                            "http://apache.org/xml/features/nonvalidating/load-external-dtd",
                            false,
                        )
                    }
                }
            val builder =
                factory.newDocumentBuilder().apply {
                    setEntityResolver(
                        EntityResolver { _, _ -> throw IllegalArgumentException("不支持 DTD") },
                    )
                }
            val doc =
                try {
                    builder.parse(ByteArrayInputStream(bytes))
                } catch (e: IllegalArgumentException) {
                    throw e
                } catch (e: SAXException) {
                    if (e.message?.contains("DOCTYPE", ignoreCase = true) == true) {
                        throw IllegalArgumentException("不支持 DTD", e)
                    }
                    throw IOException("WebDAV 目录格式错误", e)
                }
            require(doc.doctype == null) { "不支持 DTD" }
            val responses = doc.getElementsByTagNameNS(DAV_NS, "response")
            return buildList {
                for (i in 0 until responses.length) {
                    val resp = responses.item(i) as? Element ?: continue
                    val rawHref = resp.davText("href") ?: continue
                    val url = requested.resolve(rawHref) ?: continue
                    if (!sameOrigin(url, requested)) continue
                    var validPropstat = false
                    var displayName: String? = null
                    var length: String? = null
                    var modified: String? = null
                    var collection = false
                    for (propstat in resp.davChildren("propstat")) {
                        val status = propstat.davText("status").orEmpty()
                        if (!status2xxPattern.containsMatchIn("$status ")) continue
                        validPropstat = true
                        for (prop in propstat.davChildren("prop")) {
                            if (displayName == null) displayName = prop.davText("displayname")
                            if (length == null) length = prop.davText("getcontentlength")
                            if (modified == null) modified = prop.davText("getlastmodified")
                            if (
                                !collection &&
                                    prop.davChildren("resourcetype").any {
                                        it.davChildren("collection").isNotEmpty()
                                    }
                            ) {
                                collection = true
                            }
                        }
                    }
                    if (!validPropstat) continue
                    add(
                        DavEntry(
                            url,
                            displayName
                                ?: url.pathSegments.lastOrNull { it.isNotEmpty() }.orEmpty(),
                            collection,
                            length?.toLongOrNull() ?: 0L,
                            modified?.let(::parseRfc1123Millis) ?: 0L,
                        ),
                    )
                }
            }
        }
    }

    private val davHttp: OkHttpClient =
        http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    private fun nextRedirect(current: Request, response: Response, root: HttpUrl): Request? {
        if (response.code !in redirectCodes) return null
        val nextUrl = response.header("Location")?.let { current.url.resolve(it) }
        if (nextUrl == null || !insideRoot(nextUrl, root)) {
            throw IOException("文件地址不属于此来源")
        }
        val nextBuilder = current.newBuilder().url(nextUrl)
        if (response.code == 303 && current.method != "GET" && current.method != "HEAD") {
            nextBuilder.get()
        }
        return nextBuilder.build()
    }

    private fun executeInsideRoot(initial: Request, root: HttpUrl): Response {
        var current = initial
        repeat(6) {
            val response = davHttp.newCall(current).execute()
            val redirect =
                try {
                    nextRedirect(current, response, root)
                } catch (e: Exception) {
                    response.close()
                    throw e
                }
            if (redirect == null) return response
            response.close()
            current = redirect
        }
        throw IOException("WebDAV 重定向次数过多")
    }

    private suspend fun bytesInsideRoot(
        initial: Request,
        root: HttpUrl,
        limit: Int,
    ): ByteArray {
        var current = initial
        repeat(6) {
            val result =
                davHttp.executeCancellable(current) { response ->
                    val redirect = nextRedirect(current, response, root)
                    if (redirect != null) {
                        redirect to null
                    } else {
                        if (!response.isSuccessful) throw OnlineHttpException(response.code)
                        null to boundedRead(response.body.byteStream(), limit)
                    }
                }
            result.second?.let {
                return it
            }
            current = result.first!!
        }
        throw IOException("WebDAV 重定向次数过多")
    }

    private fun authHeader(source: SourceEntity, password: String): String? =
        if (source.username.isNotEmpty())
            Credentials.basic(source.username, password, Charsets.UTF_8)
        else null

    private fun listRequest(url: HttpUrl, authorization: String?): Request =
        Request.Builder()
            .url(url)
            .header("Depth", "1")
            .apply { if (authorization != null) header("Authorization", authorization) }
            .method("PROPFIND", propfindBodyBytes.toRequestBody(xmlMediaType))
            .build()

    fun list(url: HttpUrl, source: SourceEntity, password: String): List<DavEntry> {
        val root = (source.root.trimEnd('/') + "/").toHttpUrl()
        require(insideRoot(url, root)) { "文件地址不属于此来源" }
        executeInsideRoot(listRequest(url, authHeader(source, password)), root).use { response ->
            if (!response.isSuccessful) throw IOException("目录访问失败（${response.code}）")
            return parse(boundedRead(response.body.byteStream(), 8 * 1024 * 1024), url)
        }
    }

    suspend fun walk(source: SourceEntity, password: String): List<FileEntry> =
        withContext(Dispatchers.IO) {
            val root = (source.root.trimEnd('/') + "/").toHttpUrl()
            val authorization = authHeader(source, password)
            val seen = mutableSetOf(decodedSegments(root))
            val files = mutableListOf<FileEntry>()
            val rootDepth = decodedSegments(root).size
            walkTreeConcurrent(
                root = root,
                concurrency = 4,
                listOne = { _, directory ->
                    parse(
                        bytesInsideRoot(
                            listRequest(directory, authorization),
                            root,
                            8 * 1024 * 1024,
                        ),
                        directory,
                    )
                },
                onDirectory = { directory, entries, enqueue ->
                    val dirSegs = decodedSegments(directory)
                    entries.forEach { entry ->
                        if (!insideRoot(entry.url, root)) return@forEach
                        val entrySegs = decodedSegments(entry.url)
                        if (entrySegs == dirSegs) return@forEach
                        val segments = entrySegs.drop(rootDepth).filter { it.isNotEmpty() }
                        val path = segments.joinToString("/")
                        if (path.isBlank() || segments.any { it == ".." }) return@forEach
                        files +=
                            FileEntry(
                                path,
                                entry.url.toString(),
                                entry.directory,
                                entry.size,
                                entry.modified,
                            )
                        check(files.size < 100_000) { "目录过大" }
                        if (entry.directory && segments.size <= 32) {
                            val nextDir =
                                entry.url
                                    .newBuilder()
                                    .apply {
                                        if (!entry.url.encodedPath.endsWith('/')) addPathSegment("")
                                    }
                                    .build()
                            if (seen.add(entrySegs)) {
                                check(seen.size < 10_000) { "目录过大" }
                                enqueue(nextDir)
                            }
                        }
                    }
                },
            )
            files.distinctBy { it.uri }
        }

    fun bytes(
        url: String,
        source: SourceEntity,
        password: String,
        limit: Int = 8 * 1024 * 1024,
    ): ByteArray = Buffer().also { copyToSink(url, source, password, it, limit) }.readByteArray()

    fun copyToSink(
        url: String,
        source: SourceEntity,
        password: String,
        sink: BufferedSink,
        limit: Int = 8 * 1024 * 1024,
    ): Long {
        val root = (source.root.trimEnd('/') + "/").toHttpUrl()
        require(insideRoot(url.toHttpUrl(), root)) { "文件地址不属于此来源" }
        val authorization = authHeader(source, password)
        val request =
            Request.Builder()
                .url(url)
                .apply { if (authorization != null) header("Authorization", authorization) }
                .build()
        executeInsideRoot(request, root).use { response ->
            if (!response.isSuccessful) throw IOException("文件读取失败（${response.code}）")
            return copyBounded(response.body.byteStream(), sink, limit)
        }
    }

    suspend fun copyToSinkCancellable(
        url: String,
        source: SourceEntity,
        password: String,
        sink: BufferedSink,
        limit: Int = 8 * 1024 * 1024,
    ): Long {
        val root = (source.root.trimEnd('/') + "/").toHttpUrl()
        require(insideRoot(url.toHttpUrl(), root)) { "文件地址不属于此来源" }
        val authorization = authHeader(source, password)
        var current =
            Request.Builder()
                .url(url)
                .apply { if (authorization != null) header("Authorization", authorization) }
                .build()
        repeat(6) {
            val result =
                davHttp.executeCancellable(current) { response ->
                    val redirect = nextRedirect(current, response, root)
                    if (redirect != null) {
                        redirect to null
                    } else {
                        if (!response.isSuccessful) throw IOException("文件读取失败（${response.code}）")
                        null to copyBounded(response.body.byteStream(), sink, limit)
                    }
                }
            result.second?.let {
                return it
            }
            current = result.first!!
        }
        throw IOException("WebDAV 重定向次数过多")
    }
}
