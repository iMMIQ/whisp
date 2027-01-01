// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import okio.ByteString.Companion.encodeUtf8

data class FileEntry(
    val path: String,
    val uri: String,
    val directory: Boolean,
    val size: Long = 0,
    val modified: Long = 0,
)

data class IndexedLibrary(
    val works: List<WorkEntity>,
    val tracks: List<TrackEntity>,
    val attachments: List<AttachmentEntity>,
)

fun stableId(value: String): String = value.encodeUtf8().sha256().substring(0, 16).hex()

object SubtitleLang {
    const val AUTO = "auto"
    const val NONE = "none"
    const val ZH = "zh"
    const val JA = "ja"
    const val EN = "en"
    const val KO = "ko"

    val primaryOptions = listOf(AUTO, ZH, JA, EN, KO)
    val secondaryOptions = listOf(NONE, ZH, JA, EN, KO)

    fun label(code: String): String =
        when (code) {
            AUTO -> "自动"
            NONE -> "关闭"
            ZH -> "中文"
            JA -> "日语"
            EN -> "英语"
            KO -> "韩语"
            else -> code
        }
}

object LibraryIndexer {
    private val workCodePattern = Regex("(?:RJ|VJ|BJ)\\d{6,8}", RegexOption.IGNORE_CASE)
    private val images = setOf("jpg", "jpeg", "png", "webp")
    private val resourceExtensions = images + MediaFormats.subtitles + setOf("txt", "pdf")
    private val codePrefix = Regex("^[A-Za-z]\\d+[_-]")
    private val leadingNumber = Regex("^(\\d+)")
    private val leadingNumberSep = Regex("^\\d+[_ .-]*")
    private val bonusPattern = TrackSections.bonusFolder
    private val bracketPattern = Regex("【[^】]*】|\\[[^]]*]")
    private val seriesFrame = Regex("^[「『]|[」』]系列$")

    fun cleanWorkTitle(rawName: String): String =
        rawName.replace(workCodePattern, "").replace(bracketPattern, "").trim().ifBlank { rawName }

    fun isDefaultIndexedTitle(title: String, originalTitle: String): Boolean =
        title == originalTitle || title == cleanWorkTitle(originalTitle)

    internal fun uniqueRelativePath(
        parent: String,
        fileName: String,
        seen: MutableSet<String>,
    ): Pair<String, String> {
        val initialPath = if (parent.isEmpty()) fileName else "$parent/$fileName"
        if (seen.add(initialPath)) return initialPath to fileName
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extSuffix = if (dot > 0) fileName.substring(dot) else ""
        var suffix = 2
        while (true) {
            val nextName = "${base}_$suffix$extSuffix"
            val nextPath = if (parent.isEmpty()) nextName else "$parent/$nextName"
            if (seen.add(nextPath)) return nextPath to nextName
            suffix++
        }
    }

    private fun String.extension() = substringAfterLast('.', "").lowercase()

    private fun String.basename() = substringAfterLast('/')

    private val subtitleSuffix =
        Regex("\\.(${MediaFormats.subtitles.joinToString("|")})$", RegexOption.IGNORE_CASE)
    private val languageSuffix =
        Regex(
            "[._-](?:zh(?:[-_](?:cn|tw|hk|hans|hant))?|chs|cht|cn|sc|tc|ja|jp|jpn|en|eng|ko|kr|kor|bilingual|dual|sub|cc)$",
            RegexOption.IGNORE_CASE,
        )
    private val resourceSuffix =
        Regex(
            "\\.(${(MediaFormats.playable + setOf("txt", "jpg", "jpeg", "png", "webp", "pdf")).joinToString("|")})$",
            RegexOption.IGNORE_CASE,
        )

    private val zhToken =
        Regex(
            "(?:[._\\-\\[【(/\\s]|^)(?:zh(?:[-_](?:cn|tw|hk|hans|hant))?|chs|cht|cn|sc|tc)(?:[._\\-\\]】)/\\s]|$)|中文|简中|繁中|简体|繁体|汉化|機翻|机翻",
            RegexOption.IGNORE_CASE,
        )
    private val jaToken =
        Regex(
            "(?:[._\\-\\[【(/\\s]|^)(?:ja|jp|jpn)(?:[._\\-\\]】)/\\s]|$)|日语|日文|日本語|原文",
            RegexOption.IGNORE_CASE,
        )
    private val enToken =
        Regex(
            "(?:[._\\-\\[【(/\\s]|^)(?:en|eng)(?:[._\\-\\]】)/\\s]|$)|英文|英语|english",
            RegexOption.IGNORE_CASE,
        )
    private val koToken =
        Regex(
            "(?:[._\\-\\[【(/\\s]|^)(?:ko|kr|kor)(?:[._\\-\\]】)/\\s]|$)|韩语|韩文|한국어",
            RegexOption.IGNORE_CASE,
        )

    private fun stem(name: String) = name.replace(subtitleSuffix, "").replace(resourceSuffix, "")

    private fun subtitleBaseStemFromStem(initialStem: String): String {
        var current = initialStem
        while (true) {
            var next = current.replace(languageSuffix, "")
            if (next.isBlank()) next = current
            val withoutResource = next.replace(resourceSuffix, "")
            if (withoutResource.isNotBlank()) next = withoutResource
            if (next == current) break
            current = next
        }
        return current
    }

    internal fun subtitleBaseStem(name: String): String = subtitleBaseStemFromStem(stem(name))

    private fun detectLanguage(text: String): String? =
        when {
            zhToken.containsMatchIn(text) -> SubtitleLang.ZH
            jaToken.containsMatchIn(text) -> SubtitleLang.JA
            enToken.containsMatchIn(text) -> SubtitleLang.EN
            koToken.containsMatchIn(text) -> SubtitleLang.KO
            else -> null
        }

    /** Detects a coarse subtitle language code (`zh`, `ja`, `en`, `ko`) from file/path hints. */
    fun subtitleLanguage(fileName: String, relativePath: String = fileName): String? {
        val baseName = fileName.substringAfterLast('/')
        detectLanguage(baseName)?.let {
            return it
        }
        val dirPath = relativePath.substringBeforeLast('/', "")
        if (dirPath.isNotEmpty()) {
            detectLanguage(dirPath)?.let {
                return it
            }
        }
        val fileDir = fileName.substringBeforeLast('/', "")
        if (fileDir.isNotEmpty() && fileDir != dirPath) {
            detectLanguage(fileDir)?.let {
                return it
            }
        }
        return if (relativePath != fileName) detectLanguage(relativePath) else null
    }

    /**
     * Returns matching subtitle attachments for [track] sorted by match quality, followed by
     * remaining work subtitles.
     */
    fun subtitleCandidates(
        track: TrackEntity,
        attachments: List<AttachmentEntity>,
    ): List<AttachmentEntity> {
        val allSubtitles = attachments.filter { it.kind == "subtitle" }
        if (allSubtitles.isEmpty()) return emptyList()
        val trackDir = track.relativePath.substringBeforeLast('/', "")
        val exactStem = stem(track.fileName).lowercase()
        val baseStem = subtitleBaseStem(track.fileName).lowercase()
        return allSubtitles.sortedWith(
            compareBy<AttachmentEntity> {
                    when {
                        it.id == track.subtitleId -> 0
                        stem(it.fileName).lowercase() == exactStem -> 1
                        subtitleBaseStem(it.fileName).lowercase() == baseStem -> 2
                        number(it.fileName) == track.order && track.order < 9999 -> 3
                        else -> 4
                    }
                }
                .thenBy {
                    if (it.relativePath.substringBeforeLast('/', "") == trackDir) 0 else 1
                }
                .thenBy { if (it.fileName.extension() == "vtt") 0 else 1 }
                .thenBy { it.relativePath },
        )
    }

    /**
     * Automatically selects primary and optional secondary subtitles for [track] based on preferred
     * language settings, restricted to subtitles that genuinely match [track].
     */
    fun pickAutoSubtitles(
        track: TrackEntity,
        attachments: List<AttachmentEntity>,
        primaryLang: String = SubtitleLang.AUTO,
        secondaryLang: String = SubtitleLang.NONE,
    ): Pair<String?, String?> {
        if (primaryLang == SubtitleLang.AUTO && secondaryLang == SubtitleLang.NONE) {
            return track.subtitleId to null
        }
        val exactStem = stem(track.fileName).lowercase()
        val baseStem = subtitleBaseStem(track.fileName).lowercase()
        val matching =
            subtitleCandidates(track, attachments).filter { candidate ->
                candidate.id == track.subtitleId ||
                    stem(candidate.fileName).lowercase() == exactStem ||
                    subtitleBaseStem(candidate.fileName).lowercase() == baseStem ||
                    (track.order < 9999 && number(candidate.fileName) == track.order)
            }
        if (matching.isEmpty()) return track.subtitleId to null
        val primary =
            if (primaryLang == SubtitleLang.AUTO) {
                matching.firstOrNull { it.id == track.subtitleId } ?: matching.first()
            } else {
                matching.firstOrNull {
                    subtitleLanguage(it.fileName, it.relativePath) == primaryLang
                } ?: matching.firstOrNull { it.id == track.subtitleId } ?: matching.first()
            }
        val actualPrimaryLang = subtitleLanguage(primary.fileName, primary.relativePath)
        val secondary =
            if (
                secondaryLang == SubtitleLang.NONE ||
                    secondaryLang == primaryLang ||
                    secondaryLang == actualPrimaryLang
            ) {
                null
            } else {
                matching.firstOrNull { candidate ->
                    candidate.id != primary.id &&
                        subtitleLanguage(candidate.fileName, candidate.relativePath) ==
                            secondaryLang
                }
            }
        return primary.id to secondary?.id
    }

    fun number(name: String): Int =
        leadingNumber.find(name.replace(codePrefix, ""))?.groupValues?.get(1)?.toIntOrNull() ?: 9999

    private fun trackTitleFromStem(stemValue: String): String =
        stemValue.replace(codePrefix, "").replace(leadingNumberSep, "").trim().ifBlank {
            stemValue
        }

    fun trackTitle(name: String): String = trackTitleFromStem(stem(name))

    private fun rootOf(path: String): String {
        val dirs = path.split('/').dropLast(1)
        val matches = dirs.mapIndexedNotNull { index, name ->
            workCodePattern.find(name)?.value?.uppercase()?.let { index to it }
        }
        if (matches.isEmpty()) return dirs.joinToString("/")
        val lastId = matches.last().second
        val index =
            matches
                .lastOrNull { it.second != lastId }
                ?.first
                ?.let { previous ->
                    matches.first { it.first > previous && it.second == lastId }.first
                } ?: matches.first().first
        return dirs.take(index + 1).joinToString("/")
    }

    private class IndexedResource(
        val entry: FileEntry,
        val attachment: AttachmentEntity,
        val dir: String,
        val ext: String,
        val exactStem: String,
        val baseStem: String,
    )

    private class IndexedTrack(
        val entry: FileEntry,
        val fileName: String,
        val relative: String,
        val dir: String,
        val exactStem: String,
        val baseStem: String,
        val order: Int,
        val title: String,
    )

    fun index(
        files: List<FileEntry>,
        sourceId: String,
        workOverride: WorkEntity? = null,
        origin: String = SourceKind.LOCAL.raw,
    ): IndexedLibrary {
        val fileGroups =
            files.filterNot { it.directory }.groupBy { workOverride?.rj ?: rootOf(it.path) }
        val works = mutableListOf<WorkEntity>()
        val tracks = mutableListOf<TrackEntity>()
        val attachments = mutableListOf<AttachmentEntity>()
        fileGroups.toSortedMap().forEach { (root, inWork) ->
            val playable = ArrayList<FileEntry>()
            val resourceEntries = ArrayList<Pair<FileEntry, String>>()
            for (file in inWork) {
                val ext = file.path.extension()
                when {
                    ext in MediaFormats.playable -> playable.add(file)
                    ext in resourceExtensions -> resourceEntries.add(file to ext)
                }
            }
            if (playable.isEmpty()) return@forEach
            val name = root.basename().ifBlank { "未命名作品" }
            val rj = workCodePattern.find(name)?.value?.uppercase()
            // Per-source directory identity stays stable automatically when tracks are
            // added/removed.
            val workId = workOverride?.id ?: stableId("$sourceId|$root")
            val rootPrefix = "$root/"
            val resources =
                ArrayList<IndexedResource>(resourceEntries.size).apply {
                    for ((file, ext) in resourceEntries) {
                        val relative = file.path.removePrefix(rootPrefix)
                        val fileName = file.path.basename()
                        val dir = file.path.substringBeforeLast('/', "")
                        val stemVal = stem(fileName)
                        val exactStem = stemVal.lowercase()
                        val baseStem = subtitleBaseStemFromStem(stemVal).lowercase()
                        val kind =
                            when (ext) {
                                in MediaFormats.subtitles -> "subtitle"
                                "txt" ->
                                    if (
                                        bonusPattern.containsMatchIn(
                                            relative.substringBeforeLast('/', ""),
                                        )
                                    )
                                        "extra-text"
                                    else "script"
                                in images -> "image"
                                else -> "document"
                            }
                        val attachment =
                            AttachmentEntity(
                                id = stableId("$workId|$relative"),
                                workId = workId,
                                title = trackTitleFromStem(stemVal),
                                fileName = fileName,
                                relativePath = relative,
                                kind = kind,
                                uri = file.uri,
                                size = file.size,
                            )
                        add(IndexedResource(file, attachment, dir, ext, exactStem, baseStem))
                    }
                }
            val cover =
                resources
                    .filter { it.attachment.kind == "image" }
                    .maxByOrNull {
                        val n = it.entry.path.lowercase()
                        when {
                            ("封面" in n || "cover" in n || "folder" in n) &&
                                "介绍" !in n &&
                                "back" !in n -> 100
                            "main" in n -> 70
                            "插画" in n -> 30
                            "角色" in n -> 0
                            else -> 10
                        }
                    }
                    ?.attachment
                    ?.id
            val title = cleanWorkTitle(name)
            val series =
                root
                    .split('/')
                    .dropLast(1)
                    .lastOrNull()
                    ?.takeUnless { workCodePattern.containsMatchIn(it) }
                    ?.replace(seriesFrame, "")
            works +=
                workOverride?.copy(
                    coverId = workOverride.coverId ?: cover,
                    sourceId = workOverride.sourceId ?: sourceId,
                )
                    ?: WorkEntity(
                        id = workId,
                        rj = rj,
                        title = title,
                        originalTitle = title,
                        series = series,
                        coverId = cover,
                        origin = origin,
                        sourceId = sourceId,
                    )
            for (res in resources) attachments.add(res.attachment)
            val resourcesByStem = resources.groupBy { it.exactStem }
            val subtitlesByBaseStem =
                resources.filter { it.attachment.kind == "subtitle" }.groupBy { it.baseStem }
            val indexedTracks =
                playable
                    .map { file ->
                        val fileName = file.path.basename()
                        val relative = file.path.removePrefix(rootPrefix)
                        val stemVal = stem(fileName)
                        IndexedTrack(
                            entry = file,
                            fileName = fileName,
                            relative = relative,
                            dir = file.path.substringBeforeLast('/', ""),
                            exactStem = stemVal.lowercase(),
                            baseStem = subtitleBaseStemFromStem(stemVal).lowercase(),
                            order = number(fileName),
                            title = trackTitleFromStem(stemVal),
                        )
                    }
                    .sortedWith(compareBy<IndexedTrack> { it.order }.thenBy { it.entry.path })
            for (track in indexedTracks) {
                val sameName = resourcesByStem[track.exactStem].orEmpty()
                val scriptId =
                    sameName
                        .filter { it.attachment.kind == "script" }
                        .minByOrNull { if (it.dir == track.dir) 0 else 1 }
                        ?.attachment
                        ?.id
                val exactSubtitles = sameName.filter { it.attachment.kind == "subtitle" }
                val candidateSubtitles = exactSubtitles.ifEmpty {
                    subtitlesByBaseStem[track.baseStem].orEmpty()
                }
                val subtitle =
                    candidateSubtitles
                        .minWithOrNull(
                            compareBy<IndexedResource> { if (it.dir == track.dir) 0 else 1 }
                                .thenBy { if (it.ext == "vtt") 0 else 1 }
                                .thenBy { it.entry.path },
                        )
                        ?.attachment
                        ?.id
                tracks +=
                    TrackEntity(
                        id = stableId("$workId|${track.relative}"),
                        workId = workId,
                        title = track.title,
                        fileName = track.fileName,
                        relativePath = track.relative,
                        order = track.order,
                        subtitleId = subtitle,
                        scriptId = scriptId,
                        bonus = bonusPattern.containsMatchIn(track.relative),
                        uri = track.entry.uri,
                        size = track.entry.size,
                    )
            }
        }
        return IndexedLibrary(works, tracks, attachments)
    }
}
