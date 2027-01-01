// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okio.Buffer
import okio.BufferedSink

/**
 * Single registry owning protocol clients (Local/SMB/NFS/WebDAV/ASMR.ONE/DLsite), DLsite account
 * sessions, credential-aware HTTP headers, asset byte reading, and lazy Media3 DataSource creation.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class SourceRegistry(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dao: LibraryDao,
    val secrets: SecretStore,
    private val httpProvider: () -> OkHttpClient,
    private val onlineHttpProvider: () -> OkHttpClient,
    private val dlsiteDiagnosticsProvider: () -> DlsiteDiagnostics,
) {
    val http: OkHttpClient
        get() = httpProvider()

    val onlineHttp: OkHttpClient
        get() = onlineHttpProvider()

    val dlsiteDiagnostics: DlsiteDiagnostics
        get() = dlsiteDiagnosticsProvider()

    val dav: WebDavClient by lazy { WebDavClient(http) }
    val smb: SmbClient by lazy { SmbClient { Log.i("WhispScan", it) } }
    // Align NFS idle pool TTL with WhispLoadControl's 180s streaming burst window.
    val nfs: NfsClient by lazy {
        NfsClient(poolIdleTimeoutMs = 210_000L, report = { Log.i("WhispScan", it) })
    }
    val dlsite: DlsiteClient by lazy { DlsiteClient(onlineHttp) }
    internal val dlsiteClients = ConcurrentHashMap<String, DlsiteAccountClient>()
    internal val dlsiteCookieWrites = Mutex()
    private val dlsitePersistLock = Any()

    private data class CachedAsmrClient(
        val root: String,
        val secret: String,
        val client: AsmrOneClient,
    )

    private val asmrClients = ConcurrentHashMap<String, CachedAsmrClient>()

    private val asmrMediaHttp: OkHttpClient by lazy {
        onlineHttp
            .newBuilder()
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (
                    !(url.hasNoUserInfo() &&
                        (url.scheme == "https" || isCleartextLoopbackAllowed(url.host)))
                ) {
                    throw IOException("文件地址须使用 HTTPS")
                }
                chain.proceed(chain.request())
            }
            .build()
    }

    private val webDavMediaHttp: OkHttpClient by lazy {
        http
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val initial = chain.request()
                val rootHeader = initial.header(WEBDAV_ROOT_HEADER)
                val rootUrl = rootHeader?.toHttpUrlOrNull()
                var currentReq =
                    if (rootHeader != null) {
                        initial.newBuilder().removeHeader(WEBDAV_ROOT_HEADER).build()
                    } else initial
                var response = chain.proceed(currentReq)
                var hops = 0
                while (response.isRedirect && rootUrl != null && hops < 5) {
                    val location = response.header("Location")?.trim() ?: break
                    val nextUrl = currentReq.url.resolve(location)
                    if (nextUrl == null || !WebDavClient.insideRoot(nextUrl, rootUrl)) {
                        response.close()
                        throw IOException("文件重定向超出来源根目录")
                    }
                    response.close()
                    currentReq = currentReq.newBuilder().url(nextUrl).build()
                    response = chain.proceed(currentReq)
                    hops++
                }
                response
            }
            .build()
    }

    fun asmrClient(source: SourceEntity): AsmrOneClient {
        require(source.kindType == SourceKind.ASMRONE) { "来源类型不匹配" }
        asmrClients[source.id]
            ?.takeIf { it.root == source.root && it.secret == source.secret }
            ?.let {
                return it.client
            }
        val token = if (source.secret.isNotBlank()) secrets.decryptCached(source) else ""
        val created =
            AsmrOneClient(onlineHttp, source.root.toHttpUrlOrNull() ?: error("来源地址无效"), token)
        asmrClients[source.id] = CachedAsmrClient(source.root, source.secret, created)
        return created
    }

    suspend fun dlsiteAccount(sourceId: String): DlsiteAccountClient = dlsiteCookieWrites.withLock {
        dlsiteClients[sourceId]?.let {
            return@withLock it
        }
        val source = dao.source(sourceId) ?: throw IOException("来源已移除")
        require(source.kindType == SourceKind.DLSITE) { "来源类型不匹配" }
        if (source.secret.isBlank()) throw DlsiteLoginRequired()
        lateinit var session: DlsiteSession
        var persistJob: kotlinx.coroutines.Job? = null
        session =
            try {
                DlsiteSession(secrets.decryptCached(source)) { _ ->
                    synchronized(dlsitePersistLock) {
                        persistJob?.cancel()
                        persistJob = scope.launch {
                            kotlinx.coroutines.delay(300L)
                            dlsiteCookieWrites.withLock {
                                dao.source(sourceId)
                                    ?.takeIf {
                                        it.kindType == SourceKind.DLSITE &&
                                            dlsiteClients[sourceId]?.session === session
                                    }
                                    ?.let {
                                        val latestSnapshot = session.encodeIfOpen() ?: return@let
                                        runCatching {
                                            dao.updateSourceSecret(
                                                it.id,
                                                secrets.encrypt(latestSnapshot),
                                            )
                                            secrets.evict(it.id)
                                        }
                                            .onFailure { err ->
                                                Log.w(
                                                    "WhispDlsite",
                                                    "Cookie persist deferred: ${err.javaClass.simpleName}",
                                                )
                                            }
                                    }
                            }
                        }
                    }
                }
            } catch (e: kotlinx.serialization.SerializationException) {
                throw DlsiteLoginRequired().apply { initCause(e) }
            } catch (e: IllegalArgumentException) {
                throw DlsiteLoginRequired().apply { initCause(e) }
            }
        val created = DlsiteAccountClient(session, http, diagnostic = dlsiteDiagnostics::record)
        dlsiteClients.putIfAbsent(sourceId, created) ?: created
    }

    fun requireDlsiteClient(sourceId: String, client: DlsiteAccountClient) {
        if (dlsiteClients[sourceId] !== client) throw CancellationException("DLsite 会话已更新")
    }

    fun evictAsmrClient(sourceId: String) {
        asmrClients.remove(sourceId)
    }

    /** Clears in-memory decrypted sessions/tokens when App Lock engages. */
    fun clearSensitiveCaches() {
        asmrClients.clear()
        val clientsToClose = ArrayList<DlsiteAccountClient>()
        dlsiteClients.keys.toList().forEach { id ->
            dlsiteClients.remove(id)?.let(clientsToClose::add)
        }
        clientsToClose.forEach {
            try {
                it.close()
            } catch (_: Exception) {}
        }
        scope.launch(Dispatchers.IO) {
            try {
                smb.closeIdle()
            } catch (_: Exception) {}
        }
    }

    suspend fun evictSource(sourceId: String) {
        smb.evict(sourceId)
        nfs.evict(sourceId)
        asmrClients.remove(sourceId)
        dlsiteCookieWrites.withLock {
            dlsiteClients.remove(sourceId)?.close()
            secrets.evict(sourceId)
        }
    }

    suspend fun acceptDlsiteLogin(snapshot: String, expectedSource: String? = null): String {
        val session = DlsiteSession(snapshot)
        val verifier = DlsiteAccountClient(session, http, diagnostic = dlsiteDiagnostics::record)
        val account =
            try {
                verifier.authorize()
            } finally {
                verifier.http.dispatcher.executorService.shutdown()
            }
        val id = account.id
        require(expectedSource == null || expectedSource == id) { "请登录该来源对应的账号" }
        dlsiteCookieWrites.withLock {
            val previous = dao.source(id)
            dlsiteClients.remove(id)?.close()
            secrets.evict(id)
            val number = dao.sources().count { it.kindType == SourceKind.DLSITE }
            dao.putSource(
                (previous
                        ?: SourceEntity(
                            id,
                            if (number == 0) "DLsite" else "DLsite ${number + 1}",
                            SourceKind.DLSITE.raw,
                            "https://play.dlsite.com/",
                        ))
                    .copy(secret = secrets.encrypt(session.encode()), error = null),
            )
        }
        return id
    }

    private suspend fun dlsiteResource(sourceId: String, assetId: String): DlsiteMediaResource {
        val rawUri =
            dao.track(assetId)?.uri ?: dao.attachment(assetId)?.uri ?: throw IOException("文件已移除")
        val uri = rawUri.toUri()
        require(uri.scheme == "dlsite-resource") { "DLsite 文件标识无效" }
        return DlsiteMediaResource(
            dlsiteAccount(sourceId),
            uri.authority ?: error("作品编号无效"),
            uri.path.orEmpty().removePrefix("/"),
        )
    }

    suspend fun walk(source: SourceEntity): List<FileEntry> =
        when (source.kindType) {
            SourceKind.LOCAL -> LocalDirectory(context).walk(source.root)
            SourceKind.SMB -> smb.walk(source, secrets.decryptCached(source))
            SourceKind.NFS -> nfs.walk(source)
            SourceKind.WEBDAV -> dav.walk(source, secrets.decryptCached(source))
            else -> error("不支持的来源类型")
        }

    fun headersFor(uri: String, knownSources: List<SourceEntity>): Map<String, String> {
        val url = uri.toHttpUrlOrNull() ?: return emptyMap()
        if (isDlsiteHost(url.host)) return mapOf("Referer" to "https://www.dlsite.com/")
        val sources = knownSources.ifEmpty { runBlockingIoInterruptible { dao.sources() } }
        val source =
            sources
                .asSequence()
                .filter { it.kindType == SourceKind.WEBDAV }
                .mapNotNull { candidate ->
                    val root =
                        (candidate.root.trimEnd('/') + "/").toHttpUrlOrNull()
                            ?: return@mapNotNull null
                    if (WebDavClient.insideRoot(url, root)) candidate to root.encodedPath.length
                    else null
                }
                .maxByOrNull { it.second }
                ?.first ?: return emptyMap()
        if (source.username.isBlank()) return emptyMap()
        return mapOf(
            "Authorization" to
                Credentials.basic(source.username, secrets.decryptCached(source), Charsets.UTF_8),
        )
    }

    suspend fun fetchDlsiteBytes(url: String, limit: Int = 16 * 1024 * 1024): ByteArray =
        Buffer().also { streamDlsiteToSink(url, it, limit) }.readByteArray()

    suspend fun streamDlsiteToSink(
        url: String,
        sink: BufferedSink,
        limit: Int = 16 * 1024 * 1024,
    ): Long = dlsite.copyToSink(url, sink, limit)

    suspend fun fetchCatalogBytes(
        url: String,
        sourceId: String,
        limit: Int = 16 * 1024 * 1024,
    ): ByteArray = Buffer().also { streamCatalogToSink(url, sourceId, it, limit) }.readByteArray()

    suspend fun streamCatalogToSink(
        url: String,
        sourceId: String,
        sink: BufferedSink,
        limit: Int = 16 * 1024 * 1024,
    ): Long {
        val source = dao.source(sourceId) ?: error("来源已移除")
        return if (source.kindType == SourceKind.DLSITE) streamDlsiteToSink(url, sink, limit)
        else asmrClient(source).copyToSink(url, sink, limit)
    }

    /**
     * Resolves an online/WebDAV asset URI into source-scoped scheme routing (whisp-asmr /
     * whisp-dlsite / whisp-webdav / raw).
     */
    suspend fun routeUri(sourceId: String?, assetId: String, rawUri: String): String {
        if (sourceId == null || rawUri.isBlank()) throw IOException("文件已移动或来源已移除")
        val kind = dao.source(sourceId)?.kindType ?: throw IOException("来源已移除")
        return routeUriForKind(kind, sourceId, assetId, rawUri)
    }

    fun routeUriForKind(
        kind: SourceKind,
        sourceId: String,
        assetId: String,
        rawUri: String,
    ): String =
        when (kind) {
            SourceKind.ASMRONE -> "whisp-asmr://$sourceId/$assetId"
            SourceKind.DLSITE -> "whisp-dlsite://$sourceId/$assetId"
            SourceKind.WEBDAV -> "whisp-webdav://$sourceId/$assetId"
            else -> rawUri
        }

    suspend fun readRemoteBytes(
        sourceId: String?,
        assetId: String,
        rawUri: String,
        limit: Int,
    ): ByteArray =
        Buffer().also { streamRemoteToSink(sourceId, assetId, rawUri, it, limit) }.readByteArray()

    suspend fun streamRemoteToSink(
        sourceId: String?,
        assetId: String,
        rawUri: String,
        sink: BufferedSink,
        limit: Int,
    ): Long {
        val parsed = rawUri.toUri()
        if (parsed.scheme == "content" || parsed.scheme == "file") {
            return context.contentResolver.openInputStream(parsed)?.use {
                copyBounded(it, sink, limit)
            } ?: throw IOException("文件不可读")
        }
        val source = sourceId?.let { dao.source(it) } ?: throw IOException("来源已移除")
        return when (source.kindType) {
            SourceKind.ASMRONE -> asmrClient(source).copyToSink(rawUri, sink, limit)
            SourceKind.DLSITE -> {
                val res = dlsiteResource(source.id, assetId)
                res.client.resourceToSink(res.workno, res.path, sink, limit)
            }
            SourceKind.SMB ->
                smb.open(source, secrets.decryptCached(source), rawUri).use {
                    it.copyToSink(sink, limit)
                }
            SourceKind.NFS ->
                nfs.open(source, rawUri).use { it.copyToSink(sink, limit, "NFS 文件读取中断") }
            SourceKind.WEBDAV ->
                dav.copyToSinkCancellable(
                    rawUri,
                    source,
                    secrets.decryptCached(source),
                    sink,
                    limit,
                )
            else -> throw IOException("不支持的来源类型")
        }
    }

    /** Lazily instantiates only the single DataSource matching [scheme] on DataSource.open(). */
    fun createDataSourceForScheme(
        scheme: String?,
        headersProvider: (String) -> Map<String, String>,
    ): DataSource =
        when (scheme) {
            "whisp-smb" ->
                RemoteFileDataSource("SMB") { uri ->
                    val source = loadSource(uri, SourceKind.SMB)
                    smb.open(source, secrets.decryptCached(source), uri)
                }
            "whisp-nfs" ->
                RemoteFileDataSource("NFS") { uri ->
                    val source = loadSource(uri, SourceKind.NFS)
                    nfs.open(source, uri)
                }
            "whisp-asmr" ->
                ResolvingDataSource.Factory(
                        OkHttpDataSource.Factory(asmrMediaHttp)
                            .setDefaultRequestProperties(AsmrOneClient.MEDIA_HEADERS),
                    ) { spec ->
                        resolveAssetSpec(spec, SourceKind.ASMRONE) { source, raw ->
                            val root = source.root.toHttpUrlOrNull() ?: throw IOException("来源地址无效")
                            val rawParsed =
                                raw.toHttpUrlOrNull()
                                    ?: root.resolve(raw)
                                    ?: throw IOException("文件地址无效")
                            val parsed = AsmrOneClient.rewriteOfficialMirror(rawParsed, root)
                            val localTest = isLoopbackHost(root.host) && parsed.host == root.host
                            if (
                                !((parsed.scheme == "https" || localTest) && parsed.hasNoUserInfo())
                            ) {
                                throw IOException("文件地址须使用 HTTPS")
                            }
                            val auth =
                                if (
                                    source.secret.isNotBlank() &&
                                        parsed.scheme == root.scheme &&
                                        parsed.host == root.host &&
                                        parsed.port == root.port
                                ) {
                                    "Bearer ${secrets.decryptCached(source)}"
                                } else null
                            Triple(parsed.toString(), auth, null)
                        }
                    }
                    .createDataSource()
            "whisp-webdav" ->
                ResolvingDataSource.Factory(OkHttpDataSource.Factory(webDavMediaHttp)) { spec ->
                        resolveAssetSpec(spec, SourceKind.WEBDAV) { source, raw ->
                            val root =
                                (source.root.trimEnd('/') + "/").toHttpUrlOrNull()
                                    ?: throw IOException("来源地址无效")
                            val target = raw.toHttpUrlOrNull() ?: throw IOException("文件地址无效")
                            if (!WebDavClient.insideRoot(target, root)) {
                                throw IOException("文件地址不属于此来源")
                            }
                            val auth =
                                if (source.username.isNotBlank()) {
                                    Credentials.basic(
                                        source.username,
                                        secrets.decryptCached(source),
                                        Charsets.UTF_8,
                                    )
                                } else null
                            Triple(raw, auth, root.toString())
                        }
                    }
                    .createDataSource()
            "whisp-dlsite" ->
                DlsiteDataSource(::dlsiteResource) { sourceId, client ->
                    scope.launch {
                        dlsiteCookieWrites.withLock {
                            val current = dlsiteClients[sourceId]
                            val source = dao.source(sourceId)
                            if (
                                source?.kindType == SourceKind.DLSITE &&
                                    (client != null && current === client ||
                                        client == null &&
                                            current == null &&
                                            source.secret.isBlank())
                            ) {
                                dao.updateSourceError(sourceId, "请重新登录 DLsite")
                            }
                        }
                    }
                }
            else -> {
                val safeFallbackHttp = fallbackMediaHttp(headersProvider)
                ResolvingDataSource.Factory(
                        DefaultDataSource.Factory(
                            context,
                            OkHttpDataSource.Factory(safeFallbackHttp),
                        ),
                    ) { spec ->
                        spec.withRequestHeaders(
                            spec.httpRequestHeaders + headersProvider(spec.uri.toString()),
                        )
                    }
                    .createDataSource()
            }
        }

    @Volatile private var cachedFallbackHeadersProvider: ((String) -> Map<String, String>)? = null
    @Volatile private var cachedFallbackHttp: OkHttpClient? = null

    private fun fallbackMediaHttp(headersProvider: (String) -> Map<String, String>): OkHttpClient {
        cachedFallbackHttp?.let { existing ->
            if (cachedFallbackHeadersProvider === headersProvider) return existing
        }
        return synchronized(this) {
            cachedFallbackHttp?.let { existing ->
                if (cachedFallbackHeadersProvider === headersProvider) return existing
            }
            val built =
                http
                    .newBuilder()
                    .addNetworkInterceptor { chain ->
                        val req = chain.request()
                        val sentAuth = req.header("Authorization")
                        if (
                            sentAuth != null &&
                                headersProvider(req.url.toString())["Authorization"] != sentAuth
                        ) {
                            throw IOException("文件重定向超出来源根目录")
                        }
                        chain.proceed(req)
                    }
                    .build()
            cachedFallbackHeadersProvider = headersProvider
            cachedFallbackHttp = built
            built
        }
    }

    private fun resolveAssetSpec(
        spec: androidx.media3.datasource.DataSpec,
        expected: SourceKind,
        resolve: (SourceEntity, String) -> Triple<String, String?, String?>,
    ): androidx.media3.datasource.DataSpec {
        val asset = spec.uri.lastPathSegment ?: throw IOException("文件标识无效")
        val sourceId = spec.uri.authority ?: throw IOException("来源未关联")
        val (targetUri, authHeader, davRoot) =
            try {
                runBlockingIoInterruptible {
                    val source = dao.source(sourceId) ?: throw IOException("来源已移除")
                    if (source.kindType != expected) throw IOException("来源类型不匹配")
                    val raw =
                        dao.track(asset)?.uri
                            ?: dao.attachment(asset)?.uri
                            ?: throw IOException("文件已移除")
                    resolve(source, raw)
                }
            } catch (e: IOException) {
                throw e
            } catch (e: CancellationException) {
                throw java.io.InterruptedIOException("音频资源加载已取消").apply { initCause(e) }
            } catch (e: Exception) {
                throw IOException(e.message ?: "音频资源解析失败", e)
            }
        val next = spec.withUri(targetUri.toUri())
        val extraHeaders = buildMap {
            if (authHeader != null) put("Authorization", authHeader)
            if (davRoot != null) put(WEBDAV_ROOT_HEADER, davRoot)
        }
        return if (extraHeaders.isNotEmpty()) {
            next.withRequestHeaders(spec.httpRequestHeaders + extraHeaders)
        } else next
    }

    private fun loadSource(uri: String, expected: SourceKind): SourceEntity {
        val sourceId = uri.toUri().authority ?: throw IOException("来源未关联")
        val source =
            runBlockingIoInterruptible { dao.source(sourceId) } ?: throw IOException("来源已移除")
        require(source.kindType == expected) { "来源类型不匹配" }
        return source
    }

    companion object {
        private const val WEBDAV_ROOT_HEADER = "X-Whisp-Internal-WebDav-Root"
    }
}
