// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import kotlinx.serialization.json.*

object DlsiteFileTree {
    private val safeNamePattern = Regex("[A-Za-z0-9_.-]{1,200}")
    private val illegalPathChars = Regex("[\\\\/\\u0000]")
    private val bonusPattern = Regex("特典|おまけ|omake|bonus|附赠", RegexOption.IGNORE_CASE)

    fun index(work: DlsiteOwnedWork, sourceId: String, tree: JsonObject): IndexedLibrary {
        val entity = work.entity(sourceId)
        val files = tree["playfile"] as? JsonObject ?: throw IOException("DLsite 文件目录格式错误")
        val nodes = tree["tree"] as? JsonArray ?: throw IOException("DLsite 文件目录格式错误")
        val tracks = mutableListOf<TrackEntity>()
        val attachments = linkedMapOf<String, AttachmentEntity>()
        val seen = mutableSetOf<String>()
        var visited = 0

        fun resourceInfo(optimized: JsonObject): Pair<String, Long> {
            val name = optimized.str("name")
            require(safeNamePattern.matches(name) && !name.contains("..")) { "DLsite 文件标识无效" }
            val size = optimized["length"]?.jsonPrimitive?.longOrNull?.coerceAtLeast(0) ?: 0L
            return "dlsite-resource://${work.workno}/optimized/$name" to size
        }

        fun recordAttachment(
            kind: String,
            hash: String,
            relative: String,
            optimized: JsonObject,
        ): String {
            val (uri, size) = resourceInfo(optimized)
            val id =
                stableId("${entity.id}|${if (kind == "subtitle") "subtitle" else "text"}|$hash")
            val fileName = relative.substringAfterLast('/')
            attachments[id] =
                AttachmentEntity(
                    id = id,
                    workId = entity.id,
                    title = LibraryIndexer.trackTitle(fileName),
                    fileName = fileName,
                    relativePath = relative,
                    kind = kind,
                    uri = uri,
                    size = size,
                )
            return id
        }

        fun subtitle(hash: String, relative: String): String? {
            val item = files[hash] as? JsonObject ?: return null
            val optimized =
                (item["text"] as? JsonObject)?.get("optimized") as? JsonObject ?: return null
            return recordAttachment("subtitle", hash, relative, optimized)
        }

        fun walk(children: JsonArray, parent: String, depth: Int) {
            require(depth <= 32) { "作品目录层级过多" }
            children.forEach { element ->
                require(++visited <= 20_000) { "作品文件数量过多" }
                val node = element as? JsonObject ?: return@forEach
                val name = node.str("name").replace(illegalPathChars, "_").trim()
                if (name.isBlank() || name in setOf(".", "..")) return@forEach
                val path = listOf(parent, name).filter(String::isNotBlank).joinToString("/")
                if (node.str("type") == "folder") {
                    (node["children"] as? JsonArray)?.let { walk(it, path, depth + 1) }
                    return@forEach
                }
                if (node.str("type") == "hidden") return@forEach
                val hash = node.str("hashname")
                val file = files[hash] as? JsonObject ?: return@forEach
                var uniquePath = path
                var uniqueName = name
                if (!seen.add(uniquePath)) {
                    val dot = name.lastIndexOf('.')
                    val base = if (dot > 0) name.substring(0, dot) else name
                    val extSuffix = if (dot > 0) name.substring(dot) else ""
                    var suffix = 2
                    do {
                        uniqueName = "${base}_$suffix$extSuffix"
                        uniquePath =
                            listOf(parent, uniqueName).filter(String::isNotBlank).joinToString("/")
                        suffix++
                    } while (!seen.add(uniquePath))
                }
                if (file.str("type") == "audio") {
                    val audio = file["audio"] as? JsonObject ?: return@forEach
                    val optimized = audio["optimized"] as? JsonObject ?: return@forEach
                    val extension = MediaFormats.extension(optimized.str("name"))
                    if (extension !in MediaFormats.audio) return@forEach
                    val (uri, size) = resourceInfo(optimized)
                    val stem = uniqueName.substringBeforeLast('.', uniqueName)
                    val relative =
                        listOf(parent, "$stem.$extension")
                            .filter(String::isNotBlank)
                            .joinToString("/")
                    val id = stableId("${entity.id}|$uniquePath|$hash")
                    val seconds = optimized["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    val subtitleId =
                        audio.str("vtt").takeIf(String::isNotBlank)?.let {
                            subtitle(
                                it,
                                listOf(parent, "$stem.vtt")
                                    .filter(String::isNotBlank)
                                    .joinToString("/"),
                            )
                        }
                    tracks +=
                        TrackEntity(
                            id = id,
                            workId = entity.id,
                            title = LibraryIndexer.trackTitle(uniqueName),
                            fileName = relative.substringAfterLast('/'),
                            relativePath = relative,
                            order = LibraryIndexer.number(uniqueName),
                            durationMs =
                                if (seconds.isFinite() && seconds > 0) (seconds * 1000).toLong()
                                else 0,
                            subtitleId = subtitleId,
                            bonus = bonusPattern.containsMatchIn(uniquePath),
                            uri = uri,
                            size = size,
                        )
                } else if (
                    file.str("type") == "text" && MediaFormats.extension(uniqueName) == "txt"
                ) {
                    val optimized =
                        (file["text"] as? JsonObject)?.get("optimized") as? JsonObject
                            ?: return@forEach
                    recordAttachment("script", hash, uniquePath, optimized)
                }
            }
        }
        walk(nodes, "", 0)
        if (tracks.isEmpty()) throw DlsiteNoPlayableAudioException("作品暂无可播放音轨")
        return IndexedLibrary(
            works = listOf(entity),
            tracks =
                tracks.sortedWith(compareBy<TrackEntity> { it.order }.thenBy { it.relativePath }),
            attachments = attachments.values.toList(),
        )
    }
}
