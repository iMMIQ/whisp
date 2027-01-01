// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.paging.PagingSource
import androidx.room.Room
import app.whisp.data.*
import app.whisp.testing.PairwiseGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Differential oracle test comparing Room SQL [LibraryDao.pagingWorks] against an independent
 * pure-Kotlin reference filter/sorter across a Pairwise t=2 covering array of all 10 filter/sort
 * dimensions (including multi-edition works, partial-offline orphan works, CJK/ASCII FTS/LIKE,
 * tags, DLsite metadata, and ghost works).
 */
@RunWith(RobolectricTestRunner::class)
class LibraryQueryOracleTest {
    private data class Corpus(
        val works: List<WorkEntity>,
        val tracks: List<TrackEntity>,
        val attachments: List<AttachmentEntity>,
        val progress: List<ProgressEntity>,
        val orphanOfflineIds: Set<String>,
    )

    private fun buildCorpus(): Corpus {
        val works =
            listOf(
                // 1. Multi-edition work (MP3 + WAV): user finished MP3 edition -> MUST count as
                // FINISHED!
                WorkEntity(
                    id = "w-multi-fin",
                    rj = "RJ100001",
                    title = "雨夜耳语多版本",
                    originalTitle = "雨夜耳语多版本",
                    artist = "花泽",
                    series = "催眠系列",
                    favorite = true,
                    addedAt = 100L,
                    offlineAttachments = true,
                    sourceId = "src-smb",
                    searchMetadata = "星月社团 掏耳 催眠",
                    userTags = "助眠, 精选",
                ),
                // 2. Multi-edition work still in progress on track 1 of MP3 edition.
                WorkEntity(
                    id = "w-multi-prog",
                    rj = "RJ100002",
                    title = "午夜微风",
                    originalTitle = "午夜微风",
                    artist = "悠木",
                    series = "催眠系列",
                    favorite = false,
                    addedAt = 200L,
                    offlineAttachments = false,
                    sourceId = "src-smb",
                    searchMetadata = "星月社团 轻语",
                    userTags = "日常",
                ),
                // 3. Unplayed local work with ASCII title & subtitle.
                WorkEntity(
                    id = "w-local-unplayed",
                    rj = "VJ200003",
                    title = "Alpha Sleep Whisper",
                    originalTitle = "Alpha Sleep Whisper",
                    artist = "Hanazawa",
                    series = null,
                    favorite = true,
                    addedAt = 300L,
                    offlineAttachments = false,
                    sourceId = "src-local",
                    searchMetadata = "MoonCircle ASMR",
                    userTags = "助眠",
                ),
                // 4. Orphan work with full offline attachments (source removed).
                WorkEntity(
                    id = "w-orphan-full",
                    rj = "RJ100004",
                    title = "离线完整作品",
                    originalTitle = "离线完整作品",
                    artist = "花泽",
                    series = "催眠系列",
                    favorite = false,
                    addedAt = 400L,
                    offlineAttachments = true,
                    sourceId = null,
                    searchMetadata = "星月社团",
                    userTags = "助眠",
                ),
                // 5. Partial-offline orphan work (offlineAttachments = false, present in
                // orphanOfflineIds).
                WorkEntity(
                    id = "w-orphan-partial",
                    rj = "RJ100005",
                    title = "部分离线孤儿作品",
                    originalTitle = "部分离线孤儿作品",
                    artist = "花泽",
                    series = null,
                    favorite = true,
                    addedAt = 500L,
                    offlineAttachments = false,
                    sourceId = null,
                    searchMetadata = "离线单曲",
                    userTags = "精选",
                ),
                // 6. Ghost work (sourceId = null, offlineAttachments = false, NOT in
                // orphanOfflineIds) -> hidden!
                WorkEntity(
                    id = "w-ghost",
                    rj = "RJ100999",
                    title = "幽灵作品",
                    originalTitle = "幽灵作品",
                    artist = "花泽",
                    series = "催眠系列",
                    favorite = true,
                    addedAt = 999L,
                    offlineAttachments = false,
                    sourceId = null,
                    searchMetadata = "星月社团",
                    userTags = "助眠",
                ),
                // 7. Single-track finished work on local source, no subtitles.
                WorkEntity(
                    id = "w-single-fin",
                    rj = "RJ100007",
                    title = "Zeta Quiet",
                    originalTitle = "Zeta Quiet",
                    artist = "悠木",
                    series = null,
                    favorite = false,
                    addedAt = 600L,
                    offlineAttachments = false,
                    sourceId = "src-local",
                    searchMetadata = "白昼社团",
                    userTags = "",
                ),
            )
        val tracks =
            listOf(
                // Multi-edition work: MP3 (2 tracks) + WAV (2 tracks)
                TrackEntity("t-mf-m1", "w-multi-fin", "Intro", "01.mp3", "MP3/01.mp3", 1, 60_000L),
                TrackEntity("t-mf-m2", "w-multi-fin", "Outro", "02.mp3", "MP3/02.mp3", 2, 60_000L),
                TrackEntity("t-mf-w1", "w-multi-fin", "Intro", "01.wav", "WAV/01.wav", 1, 60_000L),
                TrackEntity("t-mf-w2", "w-multi-fin", "Outro", "02.wav", "WAV/02.wav", 2, 60_000L),
                // In progress work
                TrackEntity("t-mp-1", "w-multi-prog", "Part 1", "01.mp3", "MP3/01.mp3", 1, 60_000L),
                TrackEntity("t-mp-2", "w-multi-prog", "Part 2", "02.mp3", "MP3/02.mp3", 2, 60_000L),
                // Unplayed work
                TrackEntity(
                    "t-lu-1",
                    "w-local-unplayed",
                    "Track A",
                    "01.flac",
                    "01.flac",
                    1,
                    90_000L,
                ),
                // Orphan full
                TrackEntity("t-of-1", "w-orphan-full", "Offline 1", "01.mp3", "01.mp3", 1, 40_000L),
                // Orphan partial
                TrackEntity(
                    "t-op-1",
                    "w-orphan-partial",
                    "Saved 1",
                    "02.mp3",
                    "02.mp3",
                    2,
                    40_000L,
                ),
                // Ghost
                TrackEntity("t-gh-1", "w-ghost", "Ghost", "01.mp3", "01.mp3", 1, 40_000L),
                // Single finished
                TrackEntity("t-sf-1", "w-single-fin", "End", "01.mp3", "01.mp3", 1, 30_000L),
            )
        val attachments =
            listOf(
                AttachmentEntity(
                    "a-mf",
                    "w-multi-fin",
                    "01",
                    "01.zh.vtt",
                    "MP3/01.zh.vtt",
                    "subtitle",
                ),
                AttachmentEntity(
                    "a-lu",
                    "w-local-unplayed",
                    "01",
                    "01.en.srt",
                    "01.en.srt",
                    "subtitle",
                ),
                AttachmentEntity(
                    "a-of",
                    "w-orphan-full",
                    "01",
                    "01.ja.ass",
                    "01.ja.ass",
                    "subtitle",
                ),
                AttachmentEntity(
                    "a-mp",
                    "w-multi-prog",
                    "cover",
                    "cover.jpg",
                    "cover.jpg",
                    "image",
                ),
            )
        val progress =
            listOf(
                // Finished last track of MP3 edition (even though WAV tracks exist with higher
                // IDs!)
                ProgressEntity("w-multi-fin", "t-mf-m2", 59_800L, updatedAt = 5000L),
                // In progress on track 1 of 2 (even near end of track 1 -> still in_progress!)
                ProgressEntity("w-multi-prog", "t-mp-1", 59_800L, updatedAt = 7000L),
                // In progress mid-track on orphan partial
                ProgressEntity("w-orphan-partial", "t-op-1", 10_000L, updatedAt = 6000L),
                // Finished single track
                ProgressEntity("w-single-fin", "t-sf-1", 30_000L, updatedAt = 4000L),
            )
        return Corpus(
            works = works,
            tracks = tracks,
            attachments = attachments,
            progress = progress,
            orphanOfflineIds = setOf("w-orphan-partial"),
        )
    }

    private fun oracleQuery(
        corpus: Corpus,
        filter: LibraryQueryFilter,
        sort: String,
    ): List<String> {
        val tracksByWork = corpus.tracks.groupBy { it.workId }
        val attachmentsByWork = corpus.attachments.groupBy { it.workId }
        val progressByWork = corpus.progress.associateBy { it.workId }
        val trimmed = filter.query.trim()
        val ftsTokens =
            if (trimmed.isNotEmpty() && buildFtsQueryOrNull(trimmed) != null) {
                trimmed.lowercase().split(Regex("[\\s_-]+")).filter { it.length >= 2 }
            } else null

        fun isOfflineWork(w: WorkEntity): Boolean =
            w.offlineAttachments || w.id in corpus.orphanOfflineIds

        fun isFinished(w: WorkEntity): Boolean {
            val p = progressByWork[w.id] ?: return false
            val wTracks = tracksByWork[w.id].orEmpty()
            val cur = wTracks.firstOrNull { it.id == p.trackId } ?: return false
            if (cur.durationMs <= 0L || p.positionMs <= 0L || p.positionMs < cur.durationMs - 500L)
                return false
            val curDir = cur.relativePath.removeSuffix(cur.fileName)
            return wTracks.none { nt ->
                nt.bonus == cur.bonus &&
                    nt.relativePath.removeSuffix(nt.fileName) == curDir &&
                    (nt.order > cur.order ||
                        (nt.order == cur.order &&
                            (nt.relativePath > cur.relativePath ||
                                (nt.relativePath == cur.relativePath && nt.id > cur.id))))
            }
        }

        fun matchesFts(w: WorkEntity, tokens: List<String>): Boolean {
            val sep = Regex("[\\s_\\-./()\\[\\]【】「」『』,，、]+")
            fun textMatches(text: String?): Boolean {
                if (text.isNullOrBlank()) return false
                val words = text.lowercase().split(sep).filter(String::isNotBlank)
                return tokens.all { tok -> words.any { it.startsWith(tok) } }
            }
            val workBlob =
                listOfNotNull(
                        w.title,
                        w.rj,
                        w.artist,
                        w.originalTitle,
                        w.searchMetadata,
                        w.userTags,
                    )
                    .joinToString(" ")
            if (textMatches(workBlob)) return true
            if (tracksByWork[w.id].orEmpty().any { textMatches("${it.title} ${it.fileName}") }) {
                return true
            }
            return attachmentsByWork[w.id].orEmpty().any { textMatches(it.fileName) }
        }

        fun matchesLike(w: WorkEntity, needle: String): Boolean {
            val q = needle.lowercase()
            fun has(s: String?) = s?.lowercase()?.contains(q) == true
            return has(w.title) ||
                has(w.rj) ||
                has(w.artist) ||
                has(w.originalTitle) ||
                has(w.searchMetadata) ||
                has(w.userTags) ||
                tracksByWork[w.id].orEmpty().any { has(it.title) || has(it.fileName) } ||
                attachmentsByWork[w.id].orEmpty().any { has(it.fileName) }
        }

        val filtered =
            corpus.works.filter { w ->
                val visible = w.sourceId != null || isOfflineWork(w)
                if (!visible) return@filter false
                if (filter.favoriteOnly && !w.favorite) return@filter false
                if (filter.offlineOnly && !isOfflineWork(w)) return@filter false
                if (filter.series != null && w.series != filter.series) return@filter false
                if (filter.sourceId != null && w.sourceId != filter.sourceId) return@filter false
                if (filter.artist != null) {
                    val needle = filter.artist.lowercase()
                    if (
                        !w.artist.lowercase().contains(needle) &&
                            !w.searchMetadata.lowercase().contains(needle)
                    ) {
                        return@filter false
                    }
                }
                if (filter.tag != null) {
                    val needle = filter.tag.lowercase()
                    if (
                        !w.userTags.lowercase().contains(needle) &&
                            !w.searchMetadata.lowercase().contains(needle)
                    ) {
                        return@filter false
                    }
                }
                if (
                    filter.hasSubtitlesOnly &&
                        attachmentsByWork[w.id].orEmpty().none { it.kind == "subtitle" }
                ) {
                    return@filter false
                }
                val listenOk =
                    when (filter.listenFilter) {
                        ListenFilter.UNPLAYED -> progressByWork[w.id] == null
                        ListenFilter.FINISHED -> isFinished(w)
                        ListenFilter.IN_PROGRESS -> progressByWork[w.id] != null && !isFinished(w)
                        else -> true
                    }
                if (!listenOk) return@filter false
                if (ftsTokens != null && !matchesFts(w, ftsTokens)) return@filter false
                if (ftsTokens == null && trimmed.isNotEmpty() && !matchesLike(w, trimmed)) {
                    return@filter false
                }
                true
            }

        val sorted =
            when (sort) {
                LibrarySort.ADDED_ASC ->
                    filtered.sortedWith(
                        compareBy<WorkEntity> { it.addedAt }.thenByDescending { it.addedAt },
                    )
                LibrarySort.RECENT ->
                    filtered.sortedWith(
                        compareByDescending<WorkEntity> { progressByWork[it.id]?.updatedAt ?: 0L }
                            .thenByDescending { it.addedAt },
                    )
                LibrarySort.TITLE_ASC ->
                    filtered.sortedWith(
                        compareBy<WorkEntity> { it.title.lowercase() }
                            .thenByDescending { it.addedAt },
                    )
                LibrarySort.TITLE_DESC ->
                    filtered.sortedWith(
                        compareByDescending<WorkEntity> { it.title.lowercase() }
                            .thenByDescending { it.addedAt },
                    )
                LibrarySort.OFFLINE_FIRST ->
                    filtered.sortedWith(
                        compareByDescending<WorkEntity> { if (isOfflineWork(it)) 1 else 0 }
                            .thenByDescending { it.addedAt },
                    )
                else -> filtered.sortedByDescending { it.addedAt }
            }
        return sorted.map { it.id }
    }

    @Test
    fun pairwiseFilterAndSortMatrixMatchesReferenceOracleExactly() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db =
            Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("src-smb", "SMB", "smb", "smb://nas.example/audio/"))
            dao.putSource(SourceEntity("src-local", "Local", "local", "content://local"))
            val corpus = buildCorpus()
            dao.putWorks(corpus.works)
            dao.putTracks(corpus.tracks)
            dao.putAttachments(corpus.attachments)
            corpus.progress.forEach { dao.saveProgress(it) }

            val domains: List<List<Any?>> =
                listOf(
                    listOf(false, true), // favoriteOnly
                    listOf(false, true), // offlineOnly
                    listOf(null, "催眠系列"), // series
                    listOf(null, "src-smb", "src-local"), // sourceId
                    listOf(null, "花泽"), // artist
                    listOf(null, "助眠"), // tag
                    listOf(false, true), // hasSubtitlesOnly
                    ListenFilter.supported, // listenFilter (4)
                    listOf("", "RJ100", "耳语", "星月社团", "Alpha", "02.mp3"), // query (6)
                    LibrarySort.supported, // sort (6)
                )
            val matrix = PairwiseGenerator.generate(domains)
            PairwiseGenerator.assertFullPairwiseCoverage(domains, matrix)

            val orphanList = corpus.orphanOfflineIds.toList()
            for ((idx, row) in matrix.withIndex()) {
                val filter =
                    LibraryQueryFilter(
                        favoriteOnly = row[0] as Boolean,
                        offlineOnly = row[1] as Boolean,
                        series = row[2] as String?,
                        sourceId = row[3] as String?,
                        artist = row[4] as String?,
                        tag = row[5] as String?,
                        hasSubtitlesOnly = row[6] as Boolean,
                        listenFilter = row[7] as String,
                        query = row[8] as String,
                    )
                val sort = row[9] as String
                val trimmed = filter.query.trim()
                val fts = if (trimmed.isNotEmpty()) buildFtsQueryOrNull(trimmed) else null
                val like = if (trimmed.isNotEmpty() && fts == null) "%$trimmed%" else null
                val page =
                    dao.pagingWorks(
                            hasOrphanOffline = orphanList.isNotEmpty(),
                            orphanOfflineIds = orphanList,
                            favoriteOnly = filter.favoriteOnly,
                            offlineOnly = filter.offlineOnly,
                            series = filter.series,
                            sourceId = filter.sourceId,
                            artistFilter = filter.artist?.let { "%$it%" },
                            tagFilter = filter.tag?.let { "%$it%" },
                            hasSubtitlesOnly = filter.hasSubtitlesOnly,
                            listenFilter = filter.listenFilter,
                            ftsQuery = fts,
                            likePattern = like,
                            sort = sort,
                        )
                        .load(PagingSource.LoadParams.Refresh(null, 50, false))
                        as PagingSource.LoadResult.Page

                val actual = page.data.map { it.id }
                val expected = oracleQuery(corpus, filter, sort)
                assertEquals(
                    "Row #$idx mismatch for filter=$filter sort=$sort",
                    expected,
                    actual,
                )
            }
        } finally {
            db.close()
        }
    }
}
