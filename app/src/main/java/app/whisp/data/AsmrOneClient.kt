// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable private data class AsmrNamedDto(val name: String = "")

@Serializable private data class AsmrPaginationDto(val totalCount: Long? = null)

@Serializable
private data class AsmrWorkDto(
    val id: Long? = null,
    @SerialName("source_id") val sourceId: String = "",
    val title: String = "",
    val name: String = "",
    val vas: List<AsmrNamedDto>? = null,
    val circle: AsmrNamedDto? = null,
    val tags: List<AsmrNamedDto>? = null,
    val mainCoverUrl: String = "",
    val samCoverUrl: String = "",
    val progress: String? = null,
    val userRating: Int? = null,
    @SerialName("user_rating") val userRatingAlt: Int? = null,
    @SerialName("review_text") val reviewText: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
private data class AsmrCatalogDto(
    val works: List<AsmrWorkDto>? = null,
    val pagination: AsmrPaginationDto? = null,
)

@Serializable
private data class AsmrTreeNodeDto(
    val type: String = "",
    val title: String = "",
    val mediaStreamUrl: String = "",
    val mediaDownloadUrl: String = "",
    val size: Long? = null,
    val duration: Double? = null,
    val children: List<AsmrTreeNodeDto>? = null,
)

@Serializable
private data class AsmrUserDto(
    val loggedIn: Boolean? = null,
    val name: String = "",
    val group: String = "",
)

@Serializable
private data class AsmrAuthDto(
    val token: String = "",
    val accessToken: String = "",
    @SerialName("access_token") val accessTokenSnake: String = "",
    val user: AsmrUserDto? = null,
)

@Serializable
private data class AsmrPlaylistDto(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val privacy: Int = 0,
    @SerialName("user_name") val userName: String = "",
    @SerialName("works_count") val worksCount: Int? = null,
    val mainCoverUrl: String = "",
    @SerialName("latestWorkID") val latestWorkId: Long? = null,
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
private data class AsmrPlaylistPageDto(
    val playlists: List<AsmrPlaylistDto>? = null,
    val pagination: AsmrPaginationDto? = null,
)

private data class PlaylistPageResult(
    val items: List<AsmrPlaylist>,
    val rawCount: Int,
    val totalCount: Long?,
    val isLegacyRest: Boolean,
)

private class AsmrApiHttpException(
    val code: Int,
    val serverMessage: String? = null,
) : IOException(serverMessage ?: "请求失败（$code）")

class AsmrOneClient(
    baseHttp: OkHttpClient,
    private val root: HttpUrl = API_ROOT.toHttpUrl(),
    private val bearerToken: String = "",
) {
    private val http: OkHttpClient =
        baseHttp
            .newBuilder()
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                resourceUrl(chain.request().url.toString())
                chain.proceed(chain.request())
            }
            .build()

    // API & auth requests never follow cross-origin redirects so credentials/tokens cannot be
    // replayed to third-party hosts via HTTP 307/308.
    private val apiHttp: OkHttpClient =
        http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    companion object {
        const val API_ROOT = "https://api.asmr.one/"
        val MIRROR_PRESETS =
            listOf(
                "https://api.asmr.one/",
                "https://api.asmr-100.com/",
                "https://api.asmr-200.com/",
                "https://api.asmr-300.com/",
            )
        val OFFICIAL_MIRROR_HOSTS =
            setOf(
                "api.asmr.one",
                "api.asmr-100.com",
                "api.asmr-200.com",
                "api.asmr-300.com",
            )
        val MEDIA_HEADERS = mapOf("Origin" to "https://asmr.one", "Referer" to "https://asmr.one/")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val illegalPathChars = Regex("[\\\\/\\u0000]")

        fun isOfficialMirrorHost(host: String): Boolean =
            host.lowercase(Locale.ROOT) in OFFICIAL_MIRROR_HOSTS

        fun sameTrustCluster(hostA: String, hostB: String): Boolean {
            val a = hostA.lowercase(Locale.ROOT)
            val b = hostB.lowercase(Locale.ROOT)
            return a == b || (a in OFFICIAL_MIRROR_HOSTS && b in OFFICIAL_MIRROR_HOSTS)
        }

        fun rewriteOfficialMirror(target: HttpUrl, configuredRoot: HttpUrl): HttpUrl =
            if (
                isOfficialMirrorHost(configuredRoot.host) &&
                    isOfficialMirrorHost(target.host) &&
                    (target.host != configuredRoot.host || target.port != configuredRoot.port)
            ) {
                target.newBuilder().host(configuredRoot.host).port(configuredRoot.port).build()
            } else {
                target
            }

        fun normalizeRootUrl(raw: String): HttpUrl {
            val url = raw.trim().toHttpUrlOrNull() ?: error("请输入有效的 Kikoeru / ASMR.ONE 地址")
            require(url.scheme == "https" || isLoopbackHost(url.host)) { "在线目录地址须使用 HTTPS" }
            require(url.hasNoUserInfo() && url.query == null && url.fragment == null) {
                "地址不能包含凭据或查询参数"
            }
            return url.newBuilder()
                .apply { if (!url.encodedPath.endsWith('/')) addPathSegment("") }
                .build()
        }

        suspend fun probeMirrors(
            baseHttp: OkHttpClient,
            roots: List<String> = MIRROR_PRESETS,
            timeoutMs: Long = 5_000L,
        ): List<AsmrMirrorProbe> {
            val distinctRoots =
                roots
                    .mapNotNull { raw ->
                        runCatching { normalizeRootUrl(raw).toString() }.getOrNull()
                    }
                    .distinct()
            if (distinctRoots.isEmpty()) return emptyList()
            val probeHttp =
                baseHttp
                    .newBuilder()
                    .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            return coroutineScope {
                distinctRoots
                    .map { candidate ->
                        async(Dispatchers.IO) { probeSingleMirror(probeHttp, candidate) }
                    }
                    .awaitAll()
                    .sortedWith(
                        compareByDescending<AsmrMirrorProbe> { it.reachable }
                            .thenBy { it.latencyMs ?: Long.MAX_VALUE },
                    )
            }
        }

        private suspend fun probeSingleMirror(
            probeHttp: OkHttpClient,
            normalizedRoot: String,
        ): AsmrMirrorProbe {
            val rootUrl =
                normalizedRoot.toHttpUrlOrNull()
                    ?: return AsmrMirrorProbe(normalizedRoot, false, error = "地址无效")
            val client = AsmrOneClient(probeHttp, rootUrl)
            var startNs = System.nanoTime()
            return try {
                val healthUrl = rootUrl.newBuilder().addPathSegments("api/health").build()
                try {
                    client.http.onlineBytes(client.request(healthUrl), 64 * 1024)
                } catch (e: OnlineHttpException) {
                    if (e.code != 404) throw e
                    startNs = System.nanoTime()
                    val fallbackUrl =
                        rootUrl
                            .newBuilder()
                            .addPathSegments("api/works")
                            .addQueryParameter("page", "1")
                            .addQueryParameter("pageSize", "1")
                            .build()
                    client.http.onlineBytes(client.request(fallbackUrl), 256 * 1024)
                }
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                AsmrMirrorProbe(normalizedRoot, reachable = true, latencyMs = elapsedMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OnlineHttpException) {
                AsmrMirrorProbe(normalizedRoot, reachable = false, error = "HTTP ${e.code}")
            } catch (e: Exception) {
                AsmrMirrorProbe(
                    normalizedRoot,
                    reachable = false,
                    error = e.message?.take(48) ?: "连接超时",
                )
            }
        }
    }

    private fun requireAuth(message: String = "请先登录 ASMR.ONE 账号") {
        if (bearerToken.isBlank()) throw AsmrAuthRequiredException(message)
    }

    private fun apiUrl(
        path: String,
        segment: String? = null,
        vararg query: Pair<String, String?>,
    ): HttpUrl =
        root
            .newBuilder()
            .addPathSegments(path)
            .apply {
                if (segment != null) addPathSegment(segment)
                for ((k, v) in query) if (v != null) addQueryParameter(k, v)
            }
            .build()

    suspend fun login(name: String, password: String): AsmrSession {
        val cleanName = name.trim()
        require(cleanName.isNotBlank() && password.isNotEmpty()) { "请输入账号和密码" }
        val payload = buildJsonObject {
            put("name", JsonPrimitive(cleanName))
            put("password", JsonPrimitive(password))
        }
        val raw =
            try {
                sendJson(apiUrl("api/auth/me"), "POST", payload, authEndpoint = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AsmrApiHttpException) {
                val msg =
                    when {
                        !e.serverMessage.isNullOrBlank() -> e.serverMessage
                        e.code in setOf(401, 403, 422) -> "账号或密码错误"
                        e.code == 429 -> "登录请求过于频繁，请稍后再试"
                        else -> "登录失败（HTTP ${e.code}）"
                    }
                throw IOException(msg, OnlineHttpException(e.code))
            }
        val dto =
            withContext(Dispatchers.Default) {
                runCatching { asmrJson.decodeFromString<AsmrAuthDto>(raw) }
                    .getOrElse { throw IOException("登录响应格式错误", it) }
            }
        val resolvedToken =
            dto.token.ifBlank { dto.accessToken }.ifBlank { dto.accessTokenSnake }.trim()
        if (resolvedToken.isEmpty()) throw IOException("登录响应未包含访问令牌")
        val resolvedUser = dto.user?.name?.trim().orEmpty().ifBlank { cleanName }
        return AsmrSession(
            token = resolvedToken,
            username = resolvedUser,
            group = dto.user?.group?.trim().orEmpty(),
        )
    }

    suspend fun verifySession(): AsmrSession {
        requireAuth("尚未登录 ASMR.ONE")
        val dto = decode<AsmrAuthDto>(apiUrl("api/auth/me"), authEndpoint = true)
        if (dto.user?.loggedIn == false) {
            throw AsmrAuthRequiredException("ASMR.ONE 登录已失效，请重新登录")
        }
        return AsmrSession(
            token = bearerToken,
            username = dto.user?.name?.trim().orEmpty(),
            group = dto.user?.group?.trim().orEmpty(),
        )
    }

    suspend fun catalog(
        page: Int,
        query: String = "",
        order: String = "create_date",
        subtitlesOnly: Boolean = false,
    ): AsmrPage {
        require(page > 0 && order in setOf("create_date", "dl_count"))
        val url =
            apiUrl(
                path = if (query.isBlank()) "api/works" else "api/search",
                segment = query.trim().takeIf(String::isNotEmpty),
                "page" to page.toString(),
                "pageSize" to "20",
                "order" to order,
                "sort" to "desc",
                "subtitle" to if (subtitlesOnly) "1" else "0",
            )
        return parseCatalogPage(decode<AsmrCatalogDto>(url), page, 20)
    }

    suspend fun reviews(
        page: Int,
        filter: String = "",
        order: String = "updated_at",
        sort: String = "desc",
    ): AsmrPage {
        requireAuth()
        require(page > 0)
        val cleanFilter = filter.trim()
        require(cleanFilter.isEmpty() || cleanFilter in AsmrReviewProgress.VALID) { "无效的筛选状态" }
        val url =
            apiUrl(
                "api/review",
                null,
                "page" to page.toString(),
                "pageSize" to "20",
                "order" to order,
                "sort" to sort,
                "filter" to cleanFilter.takeIf(String::isNotEmpty),
            )
        return parseCatalogPage(decode<AsmrCatalogDto>(url), page, 20)
    }

    suspend fun work(id: Long): AsmrWork {
        require(id > 0)
        return toWork(decode<AsmrWorkDto>(apiUrl("api/workInfo", id.toString())))
    }

    suspend fun workReviewState(id: Long): AsmrReviewState {
        requireAuth()
        require(id > 0)
        val url = apiUrl("api/work", id.toString(), "v" to "2")
        return toReviewState(decode<AsmrWorkDto>(url)) ?: AsmrReviewState()
    }

    suspend fun updateReviewProgress(workId: Long, progress: String?, userName: String = "") {
        requireAuth()
        require(workId > 0)
        val cleanProgress = progress?.trim()?.takeIf(String::isNotEmpty)
        require(cleanProgress == null || cleanProgress in AsmrReviewProgress.VALID) { "无效的标记状态" }
        val payload = buildJsonObject {
            put("work_id", JsonPrimitive(workId))
            put("progress", cleanProgress?.let(::JsonPrimitive) ?: JsonNull)
            if (userName.isNotBlank()) put("user_name", JsonPrimitive(userName.trim()))
        }
        executeMutation(
            apiUrl("api/review", null, "starOnly" to "false", "progressOnly" to "true"),
            "PUT",
            payload,
        )
    }

    suspend fun submitReview(
        workId: Long,
        progress: String?,
        rating: Int?,
        reviewText: String?,
        previousRating: Int? = null,
        previousReviewText: String? = null,
        userName: String = "",
    ) {
        requireAuth()
        require(workId > 0)
        val cleanProgress = progress?.trim()?.takeIf(String::isNotEmpty)
        require(cleanProgress == null || cleanProgress in AsmrReviewProgress.VALID) { "无效的标记状态" }
        require(rating == null || rating in 1..5) { "评分须在 1 到 5 星之间" }
        val cleanText = reviewText?.trim().orEmpty()
        val hadReviewText = !previousReviewText.isNullOrBlank()
        if (
            rating == null &&
                cleanText.isEmpty() &&
                previousRating == null &&
                !hadReviewText &&
                cleanProgress != null
        ) {
            updateReviewProgress(workId, cleanProgress, userName)
            return
        }
        if (previousRating != null && rating == null) {
            val clearPayload = buildJsonObject {
                put("work_id", JsonPrimitive(workId))
                put("rating", JsonNull)
            }
            executeMutation(
                apiUrl("api/review", null, "starOnly" to "true", "progressOnly" to "false"),
                "PUT",
                clearPayload,
            )
            if (cleanProgress == null && cleanText.isEmpty() && !hadReviewText) return
        }
        val payload = buildJsonObject {
            put("work_id", JsonPrimitive(workId))
            if (cleanProgress != null) put("progress", JsonPrimitive(cleanProgress))
            if (rating != null) put("rating", JsonPrimitive(rating))
            put("review_text", JsonPrimitive(cleanText))
            if (userName.isNotBlank()) put("user_name", JsonPrimitive(userName.trim()))
        }
        executeMutation(
            apiUrl("api/review", null, "starOnly" to "false", "progressOnly" to "false"),
            "PUT",
            payload,
        )
    }

    suspend fun deleteReview(workId: Long) {
        requireAuth()
        require(workId > 0)
        executeMutation(apiUrl("api/review", null, "work_id" to workId.toString()), "DELETE", null)
    }

    suspend fun playlists(
        page: Int = 1,
        pageSize: Int = 50,
        filterBy: String = "all",
    ): List<AsmrPlaylist> = fetchPlaylistPage(page, pageSize, filterBy).items

    suspend fun allPlaylists(
        pageSize: Int = 50,
        filterBy: String = "all",
        maxPages: Int = 20,
    ): List<AsmrPlaylist> {
        requireAuth()
        require(pageSize in 1..100 && maxPages > 0)
        val merged = LinkedHashMap<String, AsmrPlaylist>()
        for (page in 1..maxPages) {
            currentCoroutineContext().ensureActive()
            val result = fetchPlaylistPage(page, pageSize, filterBy)
            val before = merged.size
            for (item in result.items) merged.putIfAbsent(item.id, item)
            if (result.isLegacyRest || result.rawCount == 0 || merged.size == before) break
            val total = result.totalCount
            if (total != null) {
                if (page.toLong() * pageSize >= total) break
            } else if (result.rawCount < pageSize) {
                break
            }
        }
        return merged.values.toList()
    }

    private suspend fun fetchPlaylistPage(
        page: Int,
        pageSize: Int,
        filterBy: String,
    ): PlaylistPageResult {
        requireAuth()
        require(page > 0 && pageSize in 1..100)
        val rpcUrl =
            apiUrl(
                "api/playlist/get-playlists",
                null,
                "page" to page.toString(),
                "pageSize" to pageSize.toString(),
                "filterBy" to filterBy,
            )
        var isLegacyRest = false
        val dto =
            try {
                decode<AsmrPlaylistPageDto>(rpcUrl)
            } catch (e: IOException) {
                if ((e.cause as? OnlineHttpException)?.code != 404) throw e
                isLegacyRest = true
                if (page > 1) return PlaylistPageResult(emptyList(), 0, 0L, isLegacyRest = true)
                decode<AsmrPlaylistPageDto>(apiUrl("api/playlists"))
            }
        val rawPlaylists = dto.playlists.orEmpty()
        val items =
            rawPlaylists
                .filter { it.id.isNotBlank() }
                .map { item ->
                    val rawCover =
                        item.mainCoverUrl.ifBlank {
                            item.latestWorkId
                                ?.takeIf { it > 0 }
                                ?.let { apiUrl("api/cover", "$it.jpg").toString() }
                                .orEmpty()
                        }
                    val validCover =
                        rawCover
                            .takeIf { it.isNotBlank() && !it.contains("no-image") }
                            ?.let { runCatching { resourceUrl(it).toString() }.getOrNull() }
                    AsmrPlaylist(
                        id = item.id,
                        rawName = item.name,
                        description = item.description.trim(),
                        privacy = item.privacy,
                        userName = item.userName,
                        worksCount = (item.worksCount ?: 0).coerceAtLeast(0),
                        coverUrl = validCover,
                        updatedAt = item.updatedAt.take(19),
                    )
                }
        return PlaylistPageResult(
            items,
            rawPlaylists.size,
            dto.pagination?.totalCount,
            isLegacyRest,
        )
    }

    suspend fun playlistWorks(
        playlistId: String,
        page: Int = 1,
        pageSize: Int = 20,
    ): AsmrPage {
        requireAuth()
        require(playlistId.isNotBlank() && page > 0 && pageSize in 1..50)
        val rpcUrl =
            apiUrl(
                "api/playlist/get-playlist-works",
                null,
                "id" to playlistId,
                "page" to page.toString(),
                "pageSize" to pageSize.toString(),
            )
        return try {
            parseCatalogPage(decode<AsmrCatalogDto>(rpcUrl), page, pageSize)
        } catch (e: IOException) {
            if ((e.cause as? OnlineHttpException)?.code != 404) throw e
            if (page > 1) return AsmrPage(emptyList(), false, 0)
            val full = decode<AsmrCatalogDto>(apiUrl("api/playlists", playlistId))
            val works =
                full.works.orEmpty().map { toWork(it, strictCover = false) }.distinctBy { it.id }
            AsmrPage(works, hasMore = false, totalCount = works.size)
        }
    }

    suspend fun addWorksToRemotePlaylist(playlistId: String, rjCodes: List<String>) {
        requireAuth()
        require(playlistId.isNotBlank() && rjCodes.isNotEmpty())
        val payload = buildJsonObject {
            put("id", JsonPrimitive(playlistId))
            put("works", JsonArray(rjCodes.map { JsonPrimitive(it.trim().uppercase()) }))
        }
        executeMutation(apiUrl("api/playlist/add-works-to-playlist"), "POST", payload)
    }

    suspend fun removeWorksFromRemotePlaylist(playlistId: String, workIds: List<Long>) {
        requireAuth()
        require(playlistId.isNotBlank() && workIds.isNotEmpty())
        val payload = buildJsonObject {
            put("id", JsonPrimitive(playlistId))
            put("works", JsonArray(workIds.map { JsonPrimitive(it) }))
        }
        executeMutation(apiUrl("api/playlist/remove-works-from-playlist"), "POST", payload)
    }

    suspend fun index(work: AsmrWork, sourceId: String): IndexedLibrary {
        val tree = decode<List<AsmrTreeNodeDto>>(apiUrl("api/tracks", work.id.toString()))
        val files = mutableListOf<FileEntry>()
        val durations = mutableMapOf<String, Long>()
        val paths = mutableSetOf<String>()
        var visited = 0
        fun walk(nodes: List<AsmrTreeNodeDto>, parent: String, depth: Int) {
            require(depth <= 32) { "作品目录层级过多" }
            for (node in nodes) {
                require(++visited <= 20_000) { "作品文件数量过多" }
                val name = node.title.replace(illegalPathChars, "_").trim()
                if (name.isEmpty() || name in setOf(".", "..")) continue
                val path = "$parent/$name"
                if (node.type == "folder") {
                    node.children?.let { walk(it, path, depth + 1) }
                    continue
                }
                val raw = node.mediaStreamUrl.ifBlank { node.mediaDownloadUrl }
                if (raw.isBlank()) continue
                val media = node.type in setOf("audio", "video")
                val resource =
                    if (media) resourceUrl(raw)
                    else runCatching { resourceUrl(raw) }.getOrNull() ?: continue
                val extensions =
                    if (node.type == "video") MediaFormats.video else MediaFormats.audio
                val filePath =
                    if (media && name.substringAfterLast('.', "").lowercase() !in extensions) {
                        val ext =
                            resource.pathSegments
                                .lastOrNull()
                                ?.substringAfterLast('.', "")
                                ?.lowercase()
                                ?.takeIf { it in extensions }
                                ?: if (node.type == "video") "mp4" else "mp3"
                        "$path.$ext"
                    } else path
                var uniquePath = filePath
                if (!paths.add(uniquePath)) {
                    val dir = filePath.substringBeforeLast('/', "")
                    val fileName = filePath.substringAfterLast('/')
                    val dot = fileName.lastIndexOf('.')
                    val base = if (dot > 0) fileName.substring(0, dot) else fileName
                    val extSuffix = if (dot > 0) fileName.substring(dot) else ""
                    var suffix = 2
                    do {
                        val nextName = "${base}_$suffix$extSuffix"
                        uniquePath = if (dir.isEmpty()) nextName else "$dir/$nextName"
                        suffix++
                    } while (!paths.add(uniquePath))
                }
                files +=
                    FileEntry(
                        uniquePath,
                        resource.toString(),
                        false,
                        (node.size ?: 0L).coerceAtLeast(0),
                    )
                if (media) {
                    val seconds = node.duration ?: 0.0
                    if (seconds.isFinite() && seconds > 0)
                        durations[uniquePath.removePrefix("${work.rj}/")] =
                            (seconds * 1000).toLong()
                }
            }
        }
        walk(tree, work.rj, 0)
        work.coverUrl?.let {
            files += FileEntry("${work.rj}/${work.coverPath}", resourceUrl(it).toString(), false)
        }
        val indexed = LibraryIndexer.index(files, sourceId, work.entity(sourceId))
        require(indexed.tracks.isNotEmpty()) { "作品暂无可播放音轨" }
        return indexed.copy(
            attachments =
                indexed.attachments.map {
                    if (it.relativePath == work.coverPath) it.copy(kind = "cover") else it
                },
            tracks = indexed.tracks.map { it.copy(durationMs = durations[it.relativePath] ?: 0) },
        )
    }

    suspend fun bytes(url: String, limit: Int): ByteArray =
        http.onlineBytes(request(rewriteOfficialMirror(resourceUrl(url), root)), limit)

    suspend fun copyToSink(url: String, sink: okio.BufferedSink, limit: Int): Long =
        http.onlineCopyToSink(request(rewriteOfficialMirror(resourceUrl(url), root)), sink, limit)

    private fun parseCatalogPage(body: AsmrCatalogDto, page: Int, pageSize: Int): AsmrPage {
        val works = body.works ?: throw IOException("作品列表格式错误")
        val items = works.map { toWork(it, strictCover = false) }.distinctBy { it.id }
        val total = body.pagination?.totalCount
        return AsmrPage(
            works = items,
            hasMore =
                works.isNotEmpty() &&
                    (total?.let { page.toLong() * pageSize < it } ?: (works.size == pageSize)),
            totalCount = total?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
        )
    }

    private suspend inline fun <reified T> decode(
        url: HttpUrl,
        authEndpoint: Boolean = false,
    ): T =
        try {
            val bytes =
                apiHttp.onlineBytes(request(url, authEndpoint = authEndpoint), 4 * 1024 * 1024)
            withContext(Dispatchers.Default) {
                asmrJson.decodeFromString<T>(bytes.toString(Charsets.UTF_8))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OnlineHttpException) {
            if (e.code == 401) throw AsmrAuthRequiredException(cause = e)
            throw IOException("ASMR.ONE 读取失败", e)
        } catch (e: AsmrAuthRequiredException) {
            throw e
        } catch (e: Exception) {
            throw IOException("ASMR.ONE 读取失败", e)
        }

    private suspend fun executeMutation(
        url: HttpUrl,
        method: String,
        payload: JsonElement?,
    ) {
        try {
            sendJson(url, method, payload, authEndpoint = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AsmrApiHttpException) {
            if (e.code == 401) throw AsmrAuthRequiredException(cause = OnlineHttpException(401))
            val message = e.serverMessage?.takeIf(String::isNotBlank) ?: "操作失败（HTTP ${e.code}）"
            throw IOException(message, OnlineHttpException(e.code))
        }
    }

    private suspend fun sendJson(
        url: HttpUrl,
        method: String,
        payload: JsonElement?,
        authEndpoint: Boolean,
    ): String {
        val body = payload?.toString()?.toRequestBody(JSON_MEDIA_TYPE)
        val req =
            requestBuilder(url, authEndpoint = authEndpoint)
                .header("Accept", "application/json")
                .method(method, body)
                .build()
        return apiHttp.executeCancellable(req) { res ->
            val raw = boundedRead(res.body.byteStream(), 1024 * 1024).toString(Charsets.UTF_8)
            if (res.isRedirect) throw IOException("服务器返回了不受支持的重定向（HTTP ${res.code}）")
            if (!res.isSuccessful) throw AsmrApiHttpException(res.code, extractServerError(raw))
            raw
        }
    }

    private fun extractServerError(raw: String): String? {
        if (raw.isBlank()) return null
        val obj = runCatching { asmrJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val msg =
            obj?.get("error")?.jsonPrimitive?.contentOrNull
                ?: obj?.get("message")?.jsonPrimitive?.contentOrNull
        return msg?.trim()?.takeIf(String::isNotEmpty)?.take(120)
    }

    private fun resourceUrl(value: String): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IOException("文件地址无效")
        val localTest = isLoopbackHost(root.host) && url.host == root.host
        if (!((url.scheme == "https" || localTest) && url.hasNoUserInfo())) {
            throw IOException("文件地址须使用 HTTPS")
        }
        return url
    }

    private fun request(url: HttpUrl, authEndpoint: Boolean = false): Request =
        requestBuilder(url, authEndpoint).build()

    private fun requestBuilder(url: HttpUrl, authEndpoint: Boolean = false): Request.Builder =
        Request.Builder().url(url).apply {
            if (isDlsiteHost(url.host)) {
                header("Referer", "https://www.dlsite.com/")
            } else {
                val skipSiteHeaders = authEndpoint && !isOfficialMirrorHost(root.host)
                if (!skipSiteHeaders) MEDIA_HEADERS.forEach { (k, v) -> header(k, v) }
                if (
                    bearerToken.isNotBlank() &&
                        url.scheme == root.scheme &&
                        url.host == root.host &&
                        url.port == root.port
                ) {
                    header("Authorization", "Bearer $bearerToken")
                }
            }
        }

    private fun toReviewState(dto: AsmrWorkDto): AsmrReviewState? {
        val cleanProgress = dto.progress?.trim()?.takeIf { it in AsmrReviewProgress.VALID }
        val cleanRating = (dto.userRating ?: dto.userRatingAlt)?.takeIf { it in 1..5 }
        val cleanText = dto.reviewText?.trim().orEmpty()
        val cleanUpdated = dto.updatedAt?.trim().orEmpty()
        if (
            cleanProgress == null &&
                cleanRating == null &&
                cleanText.isEmpty() &&
                cleanUpdated.isEmpty()
        ) {
            return null
        }
        return AsmrReviewState(
            progress = cleanProgress,
            rating = cleanRating,
            reviewText = cleanText,
            updatedAt = cleanUpdated,
        )
    }

    private fun toWork(dto: AsmrWorkDto, strictCover: Boolean = true): AsmrWork {
        val id = dto.id ?: throw IOException("作品编号无效")
        require(id > 0) { "作品编号无效" }
        val rawSourceId = dto.sourceId.uppercase()
        val rj =
            rawSourceId.takeIf { it.startsWith("RJ") && it.drop(2).toLongOrNull() == id }
                ?: "RJ" + id.toString().padStart(if (id >= 1_000_000) 8 else 6, '0')
        val voices = dto.vas.orEmpty().mapNotNull { it.name.takeIf(String::isNotBlank) }
        val circleName = dto.circle?.name?.takeIf(String::isNotBlank) ?: dto.name.trim()
        val artist = voices.joinToString(" / ").ifBlank { circleName }
        val cover =
            dto.mainCoverUrl
                .ifBlank { dto.samCoverUrl }
                .takeIf(String::isNotBlank)
                ?.let {
                    if (strictCover) resourceUrl(it).toString()
                    else runCatching { resourceUrl(it).toString() }.getOrNull()
                }
        val facets = mutableListOf<AsmrFacet>()
        fun add(kind: String, name: String) {
            if (name.isNotBlank() && name.length <= 160 && '$' !in name)
                facets += AsmrFacet(kind, name)
        }
        voices.forEach { add("va", it) }
        add("circle", circleName)
        dto.tags.orEmpty().forEach { add("tagw", it.name) }
        return AsmrWork(
            id = id,
            title = dto.title.ifBlank { rj },
            rj = rj,
            artist = artist,
            coverUrl = cover,
            facets = facets.distinct(),
            review = toReviewState(dto),
        )
    }
}
