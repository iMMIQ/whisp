// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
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
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

class LocalDirectory(private val context: Context) {
    suspend fun walk(root: String): List<FileEntry> =
        withContext(Dispatchers.IO) {
            val tree = root.toUri()
            val rootDocId = DocumentsContract.getTreeDocumentId(tree)
            val files = mutableListOf<FileEntry>()
            val seen = mutableSetOf(rootDocId)
            val projection =
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                )
            walkTreeConcurrent(
                root = Triple(rootDocId, "", 0),
                concurrency = 3,
                listOne = { _, (id, prefix, depth) ->
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
                    val cursor =
                        context.contentResolver.query(children, projection, null, null, null)
                            ?: if (depth == 0) throw IOException("无法读取目录")
                            else return@walkTreeConcurrent emptyList()
                    val batch = mutableListOf<Pair<FileEntry, String?>>()
                    cursor.use {
                        val docIdCol =
                            it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameCol =
                            it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        val sizeCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        val modifiedCol =
                            it.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        if (docIdCol < 0 || nameCol < 0) return@use
                        while (it.moveToNext()) {
                            currentCoroutineContext().ensureActive()
                            check(batch.size < 100_000) { "目录过大" }
                            val docId =
                                if (it.isNull(docIdCol)) null
                                else it.getString(docIdCol)?.takeIf(String::isNotBlank)
                            if (docId == null) continue
                            val name =
                                if (it.isNull(nameCol)) null
                                else it.getString(nameCol)?.takeIf(String::isNotBlank)
                            if (name == null) continue
                            val path = if (prefix.isBlank()) name else "$prefix/$name"
                            val mime =
                                if (mimeCol >= 0 && !it.isNull(mimeCol)) it.getString(mimeCol)
                                else null
                            val directory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                            val entry =
                                FileEntry(
                                    path,
                                    DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                                        .toString(),
                                    directory,
                                    if (sizeCol >= 0 && !it.isNull(sizeCol)) it.getLong(sizeCol)
                                    else 0L,
                                    if (modifiedCol >= 0 && !it.isNull(modifiedCol))
                                        it.getLong(modifiedCol)
                                    else 0L,
                                )
                            batch += entry to if (directory && depth < 32) docId else null
                        }
                    }
                    batch
                },
                onDirectory = { (_, _, depth), batch, enqueue ->
                    for ((entry, childDocId) in batch) {
                        check(files.size < 100_000) { "目录过大" }
                        files += entry
                        if (childDocId != null && seen.add(childDocId)) {
                            check(seen.size < 100_000) { "目录过大" }
                            enqueue(Triple(childDocId, entry.path, depth + 1))
                        }
                    }
                },
            )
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
        private const val FIELD_NONE = 0
        private const val FIELD_HREF = 1
        private const val FIELD_STATUS = 2
        private const val FIELD_DISPLAYNAME = 3
        private const val FIELD_LENGTH = 4
        private const val FIELD_MODIFIED = 5

        private val saxFactory: SAXParserFactory =
            SAXParserFactory.newInstance().apply {
                isNamespaceAware = true
                isValidating = false
                fun tryFeature(name: String, value: Boolean) {
                    try {
                        setFeature(name, value)
                    } catch (_: Exception) {}
                }
                tryFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                tryFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                tryFeature("http://xml.org/sax/features/external-general-entities", false)
                tryFeature("http://xml.org/sax/features/external-parameter-entities", false)
                tryFeature(
                    "http://apache.org/xml/features/nonvalidating/load-external-dtd",
                    false,
                )
            }

        fun sameOrigin(a: HttpUrl, b: HttpUrl) =
            a.scheme == b.scheme && a.host == b.host && a.port == b.port

        private fun decodedSegments(url: HttpUrl): List<String> =
            url.pathSegments.dropLastWhile { it.isEmpty() }

        private fun hasUnsafePathSegment(segments: List<String>): Boolean = segments.any { seg ->
            seg == "." || seg == ".." || '/' in seg || '\\' in seg || '\u0000' in seg
        }

        fun insideRoot(url: HttpUrl, root: HttpUrl): Boolean {
            if (!sameOrigin(url, root)) return false
            val rootSegs = decodedSegments(root)
            val urlSegs = decodedSegments(url)
            if (hasUnsafePathSegment(rootSegs) || hasUnsafePathSegment(urlSegs)) return false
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

        fun parse(bytes: ByteArray, requested: HttpUrl): List<DavEntry> {
            require(!hasDoctypeMarker(bytes)) { "不支持 DTD" }
            val entries = mutableListOf<DavEntry>()
            val handler =
                object : DefaultHandler() {
                    private var depth = 0
                    private var responseDepth = -1
                    private var propstatDepth = -1
                    private var propDepth = -1
                    private var resourceTypeDepth = -1
                    private var captureField = FIELD_NONE
                    private var captureDepth = -1
                    private val textBuf = StringBuilder(128)

                    private var href: String? = null
                    private var validPropstat = false
                    private var displayName: String? = null
                    private var length: String? = null
                    private var modified: String? = null
                    private var collection = false

                    private var psStatus: String? = null
                    private var psDisplayName: String? = null
                    private var psLength: String? = null
                    private var psModified: String? = null
                    private var psCollection = false

                    override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                        throw IllegalArgumentException("不支持 DTD")
                    }

                    override fun notationDecl(name: String?, publicId: String?, systemId: String?) {
                        throw IllegalArgumentException("不支持 DTD")
                    }

                    override fun unparsedEntityDecl(
                        name: String?,
                        publicId: String?,
                        systemId: String?,
                        notationName: String?,
                    ) {
                        throw IllegalArgumentException("不支持 DTD")
                    }

                    private fun startCapture(field: Int) {
                        captureField = field
                        captureDepth = depth
                        textBuf.setLength(0)
                    }

                    override fun startElement(
                        uri: String?,
                        localName: String?,
                        qName: String?,
                        attributes: Attributes?,
                    ) {
                        depth++
                        if (uri != DAV_NS) return
                        val name = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
                        if (responseDepth < 0) {
                            if (name == "response") {
                                responseDepth = depth
                                href = null
                                validPropstat = false
                                displayName = null
                                length = null
                                modified = null
                                collection = false
                            }
                            return
                        }
                        if (depth == responseDepth + 1) {
                            when (name) {
                                "href" -> if (href == null) startCapture(FIELD_HREF)
                                "propstat" -> {
                                    propstatDepth = depth
                                    psStatus = null
                                    psDisplayName = null
                                    psLength = null
                                    psModified = null
                                    psCollection = false
                                }
                            }
                        } else if (propstatDepth >= 0 && depth == propstatDepth + 1) {
                            when (name) {
                                "status" -> if (psStatus == null) startCapture(FIELD_STATUS)
                                "prop" -> propDepth = depth
                            }
                        } else if (propDepth >= 0 && depth == propDepth + 1) {
                            when (name) {
                                "displayname" ->
                                    if (psDisplayName == null) startCapture(FIELD_DISPLAYNAME)
                                "getcontentlength" ->
                                    if (psLength == null) startCapture(FIELD_LENGTH)
                                "getlastmodified" ->
                                    if (psModified == null) startCapture(FIELD_MODIFIED)
                                "resourcetype" -> resourceTypeDepth = depth
                            }
                        } else if (
                            resourceTypeDepth >= 0 &&
                                depth == resourceTypeDepth + 1 &&
                                name == "collection"
                        ) {
                            psCollection = true
                        }
                    }

                    override fun characters(ch: CharArray, start: Int, length: Int) {
                        if (captureField != FIELD_NONE) {
                            textBuf.append(ch, start, length)
                        }
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        if (captureField != FIELD_NONE && depth == captureDepth) {
                            val value = textBuf.toString().trim()
                            when (captureField) {
                                FIELD_HREF -> href = value
                                FIELD_STATUS -> psStatus = value
                                FIELD_DISPLAYNAME -> psDisplayName = value.ifBlank { null }
                                FIELD_LENGTH -> psLength = value
                                FIELD_MODIFIED -> psModified = value
                            }
                            captureField = FIELD_NONE
                            captureDepth = -1
                            textBuf.setLength(0)
                        }
                        if (depth == resourceTypeDepth) {
                            resourceTypeDepth = -1
                        }
                        if (depth == propDepth) {
                            propDepth = -1
                        }
                        if (depth == propstatDepth) {
                            val status = psStatus.orEmpty()
                            if (status2xxPattern.containsMatchIn("$status ")) {
                                validPropstat = true
                                if (displayName.isNullOrBlank() && !psDisplayName.isNullOrBlank())
                                    displayName = psDisplayName
                                if (length == null) length = psLength
                                if (modified == null) modified = psModified
                                if (!collection && psCollection) collection = true
                            }
                            propstatDepth = -1
                        }
                        if (depth == responseDepth) {
                            val rawHref = href
                            if (validPropstat && rawHref != null) {
                                val url = requested.resolve(rawHref)
                                if (url != null && sameOrigin(url, requested)) {
                                    entries +=
                                        DavEntry(
                                            url,
                                            displayName?.takeIf(String::isNotBlank)
                                                ?: url.pathSegments
                                                    .lastOrNull { it.isNotEmpty() }
                                                    .orEmpty(),
                                            collection,
                                            length?.toLongOrNull() ?: 0L,
                                            modified?.let(::parseRfc1123Millis) ?: 0L,
                                        )
                                }
                            }
                            responseDepth = -1
                        }
                        depth--
                    }
                }
            val parser = synchronized(saxFactory) { saxFactory.newSAXParser() }
            try {
                parser.parse(ByteArrayInputStream(bytes), handler)
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: SAXException) {
                if (e.message?.contains("DOCTYPE", ignoreCase = true) == true) {
                    throw IllegalArgumentException("不支持 DTD", e)
                }
                throw IOException("WebDAV 目录格式错误", e)
            }
            return entries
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
    ): Pair<HttpUrl, ByteArray> {
        var current = initial
        repeat(6) {
            val result =
                davHttp.executeCancellable(current) { response ->
                    val redirect = nextRedirect(current, response, root)
                    if (redirect != null) {
                        redirect to null
                    } else {
                        if (!response.isSuccessful) throw OnlineHttpException(response.code)
                        null to
                            (response.request.url to boundedRead(response.body.byteStream(), limit))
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
            return parse(
                boundedRead(response.body.byteStream(), 8 * 1024 * 1024),
                response.request.url,
            )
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
                    val (resolvedUrl, bodyBytes) =
                        bytesInsideRoot(
                            listRequest(directory, authorization),
                            root,
                            8 * 1024 * 1024,
                        )
                    listOf(resolvedUrl to parse(bodyBytes, resolvedUrl))
                },
                onDirectory = { directory, batches, enqueue ->
                    val dirSegs = decodedSegments(directory)
                    val (resolvedUrl, entries) = batches.single()
                    val resolvedDirSegs = decodedSegments(resolvedUrl)
                    seen.add(resolvedDirSegs)
                    entries.forEach { entry ->
                        if (!insideRoot(entry.url, root)) return@forEach
                        val entrySegs = decodedSegments(entry.url)
                        if (entrySegs == dirSegs || entrySegs == resolvedDirSegs) return@forEach
                        val segments = entrySegs.drop(rootDepth).filter { it.isNotEmpty() }
                        val path = segments.joinToString("/")
                        if (path.isBlank() || hasUnsafePathSegment(segments)) return@forEach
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
