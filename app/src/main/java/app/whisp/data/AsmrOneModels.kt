// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import java.text.Normalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
data class AsmrFacet(val kind: String, val name: String) {
    init {
        require(kind in setOf("va", "circle", "tagw"))
        require(name.isNotBlank() && name.length <= 160 && '$' !in name)
    }

    val label
        get() =
            when (kind) {
                "va" -> "声优"
                "circle" -> "社团"
                else -> "标签"
            }

    val token
        get() = "$$kind:$name$"
}

object AsmrQueryMode {
    const val CATALOG = "catalog"
    const val REVIEWS = "reviews"
    const val PLAYLIST = "playlist"
}

object AsmrReviewProgress {
    const val MARKED = "marked"
    const val LISTENING = "listening"
    const val LISTENED = "listened"
    const val REPLAY = "replay"
    const val POSTPONED = "postponed"

    val ALL_FILTERS: List<Pair<String, String>> =
        listOf(
            "" to "全部",
            MARKED to "想听",
            LISTENING to "在听",
            LISTENED to "听过",
            REPLAY to "重听",
            POSTPONED to "搁置",
        )

    val STATUS_OPTIONS: List<Pair<String, String>> = ALL_FILTERS.drop(1)

    val VALID: Set<String> = STATUS_OPTIONS.mapTo(LinkedHashSet()) { it.first }

    fun labelOf(progress: String?): String? =
        when (progress?.trim()) {
            MARKED -> "想听"
            LISTENING -> "在听"
            LISTENED -> "听过"
            REPLAY -> "重听"
            POSTPONED -> "搁置"
            else -> null
        }
}

@Serializable
data class AsmrQuery(
    val sourceId: String,
    val text: String = "",
    val order: String = "create_date",
    val subtitlesOnly: Boolean = false,
    val facets: List<AsmrFacet> = emptyList(),
    val mode: String = AsmrQueryMode.CATALOG,
    val reviewFilter: String = "",
    val playlistId: String = "",
    val playlistName: String = "",
) {
    val isReviews: Boolean
        get() = mode == AsmrQueryMode.REVIEWS

    val isPlaylist: Boolean
        get() = mode == AsmrQueryMode.PLAYLIST && playlistId.isNotBlank()

    val searching: Boolean
        get() =
            mode == AsmrQueryMode.CATALOG &&
                (text.isNotBlank() || facets.isNotEmpty() || subtitlesOnly)

    val serverText: String
        get() =
            (listOf(normalizedAsmrInput(text)) + facets.distinct().map { it.token })
                .filter(String::isNotBlank)
                .joinToString(" ")
}

fun normalizedAsmrInput(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFKC).trim()

fun asmrWorkNumber(input: String): Long? {
    val text = normalizedAsmrInput(input)
    val rj = Regex("(?i)RJ([0-9]{6,8})")
    rj.matchEntire(text)?.let {
        return it.groupValues[1].toLongOrNull()?.takeIf { id -> id > 0 }
    }
    val url = text.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    val host = url.host
    if (host == "asmr.one" || host.endsWith(".asmr.one")) {
        val segments = url.pathSegments.filter(String::isNotEmpty)
        if (segments.size == 2 && segments[0].equals("work", ignoreCase = true)) {
            val cleaned = segments[1].replaceFirst(Regex("(?i)^RJ"), "")
            return cleaned.toLongOrNull()?.takeIf { it > 0 }
        }
    }
    if (host == "dlsite.com" || host.endsWith(".dlsite.com")) {
        val match = Regex("(?i)/product_id/(RJ[0-9]{6,8})\\.html/?$").find(url.encodedPath)
        return match?.groupValues?.get(1)?.let(::asmrWorkNumber)
    }
    return null
}

internal val asmrJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

internal fun encodeAsmrQuery(query: AsmrQuery): String = asmrJson.encodeToString(query)

internal fun decodeAsmrQuery(data: String?): AsmrQuery? = data?.let {
    runCatching { asmrJson.decodeFromString<AsmrQuery>(it) }.getOrNull()
}

class AsmrAuthRequiredException(
    message: String = "ASMR.ONE 登录已过期或尚未登录，请重新登录",
    cause: Throwable? = null,
) : IOException(message, cause)

data class AsmrSession(
    val token: String,
    val username: String,
    val group: String = "",
)

data class AsmrMirrorProbe(
    val root: String,
    val reachable: Boolean,
    val latencyMs: Long? = null,
    val error: String? = null,
) {
    val host: String
        get() = root.toHttpUrlOrNull()?.host ?: root.removePrefix("https://").trimEnd('/')
}

data class AsmrReviewState(
    val progress: String? = null,
    val rating: Int? = null,
    val reviewText: String = "",
    val updatedAt: String = "",
) {
    val progressLabel: String?
        get() = AsmrReviewProgress.labelOf(progress)

    val hasAny: Boolean
        get() =
            progressLabel != null || (rating != null && rating in 1..5) || reviewText.isNotBlank()
}

data class AsmrPlaylist(
    val id: String,
    val rawName: String,
    val description: String = "",
    val privacy: Int = 0,
    val userName: String = "",
    val worksCount: Int = 0,
    val coverUrl: String? = null,
    val updatedAt: String = "",
) {
    val isSystemLiked: Boolean
        get() = rawName == "__SYS_PLAYLIST_LIKED"

    val isSystemMarked: Boolean
        get() = rawName == "__SYS_PLAYLIST_MARKED"

    val isSystem: Boolean
        get() = isSystemLiked || isSystemMarked

    val displayName: String
        get() =
            when {
                isSystemLiked -> "我喜欢的"
                isSystemMarked -> "我的标记歌单"
                rawName.isBlank() -> "未命名歌单"
                else -> rawName
            }
}

internal val DEFAULT_ASMR_SOURCE_ID: String = stableId("asmr.one")

fun asmrWorkId(sourceId: String?, id: Long): String =
    if (sourceId.isNullOrBlank() || sourceId == DEFAULT_ASMR_SOURCE_ID)
        stableId("asmr.one|work|$id")
    else stableId("asmr.one|$sourceId|work|$id")

data class AsmrWork(
    val id: Long,
    val title: String,
    val rj: String,
    val artist: String,
    val coverUrl: String?,
    val coverPath: String = "_asmr-cover/main.jpg",
    val series: String? = null,
    val facets: List<AsmrFacet> = emptyList(),
    val review: AsmrReviewState? = null,
) {
    fun workIdFor(sourceId: String?): String = asmrWorkId(sourceId, id)

    fun coverIdFor(sourceId: String?): String? = coverUrl?.let {
        stableId("${workIdFor(sourceId)}|$coverPath")
    }

    val workId
        get() = workIdFor(null)

    val coverId
        get() = coverIdFor(null)

    fun entity(sourceId: String? = null): WorkEntity {
        val wid = workIdFor(sourceId)
        return WorkEntity(
            id = wid,
            rj = rj,
            title = title,
            originalTitle = title,
            artist = artist,
            originalArtist = artist,
            coverUrl = coverUrl.takeIf { coverPath.startsWith("_dlsite-cover/") },
            series = series,
            coverId = coverIdFor(sourceId),
            origin = SourceKind.ASMRONE.raw,
            sourceId = sourceId,
        )
    }
}

data class AsmrPage(val works: List<AsmrWork>, val hasMore: Boolean, val totalCount: Int? = null)

data class AsmrPreview(
    val sourceId: String,
    val catalogArtist: String,
    val work: AsmrWork,
    val indexed: IndexedLibrary,
    val metadata: DlsiteDetails? = null,
    val officialFetched: Boolean = false,
) {
    val details
        get() = WorkDetails(indexed.works.single(), indexed.tracks, indexed.attachments)
}
