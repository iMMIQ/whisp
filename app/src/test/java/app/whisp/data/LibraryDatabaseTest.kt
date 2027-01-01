// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.paging.PagingSource
import androidx.room.Room
import app.whisp.testing.TestWhispEnv
import app.whisp.ui.workProgressFraction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryDatabaseTest {
    @Test
    fun buildFtsQueryHandlesNumericSingleCharAndCjkFallbacks() {
        assertEquals("whisper*", buildFtsQueryOrNull("whisper"))
        assertEquals("track* intro*", buildFtsQueryOrNull("Track Intro"))
        assertEquals("rj012345*", buildFtsQueryOrNull("RJ012345"))
        assertNull(buildFtsQueryOrNull("012345"))
        assertNull(buildFtsQueryOrNull("12345678"))
        assertNull(buildFtsQueryOrNull("Track 1"))
        assertNull(buildFtsQueryOrNull("RJ01234567 2"))
        assertNull(buildFtsQueryOrNull("耳かき"))
    }

    @Test
    fun ftsBooleanKeywordsAndLikeWildcardsExecuteSafelyInPagingWorks() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db =
            Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("s1", "Local", "local", "content://test"))
            dao.putWorks(
                listOf(
                    WorkEntity(
                        id = "w-or",
                        rj = "RJ001001",
                        title = "Rain OR Whisper NOT Loud",
                        originalTitle = "Rain OR Whisper NOT Loud",
                        artist = "100%_VA",
                        sourceId = "s1",
                    ),
                    WorkEntity(
                        id = "w-other",
                        rj = "RJ001002",
                        title = "Plain Title",
                        originalTitle = "Plain Title",
                        artist = "1000XVA",
                        sourceId = "s1",
                    ),
                ),
            )

            for (raw in listOf("OR", "AND", "NOT", "NEAR", "Rain OR Whisper NOT")) {
                val fts = buildFtsQueryOrNull(raw)
                assertNotNull("Expected safe lowercase FTS query for '$raw'", fts)
                val page =
                    dao.pagingWorks(
                            hasOrphanOffline = false,
                            orphanOfflineIds = listOf(""),
                            favoriteOnly = false,
                            offlineOnly = false,
                            series = null,
                            ftsQuery = fts,
                            sort = LibrarySort.ADDED_DESC,
                        )
                        .load(PagingSource.LoadParams.Refresh(null, 20, false))
                        as PagingSource.LoadResult.Page
                if (raw == "OR" || raw == "NOT" || raw == "Rain OR Whisper NOT") {
                    assertEquals(listOf("w-or"), page.data.map { it.id })
                }
            }

            val escapedArtist = escapeLikePattern("100%_VA")
            val artistPage =
                dao.pagingWorks(
                        hasOrphanOffline = false,
                        orphanOfflineIds = listOf(""),
                        favoriteOnly = false,
                        offlineOnly = false,
                        series = null,
                        artistFilter = escapedArtist,
                        sort = LibrarySort.ADDED_DESC,
                    )
                    .load(PagingSource.LoadParams.Refresh(null, 20, false))
                    as PagingSource.LoadResult.Page
            assertEquals(listOf("w-or"), artistPage.data.map { it.id })
        } finally {
            db.close()
        }
    }

    @Test
    fun trackStatePartialUpsertMergesFieldsAndSkipsMissingTracks() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val dao = env.library.dao
                dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
                dao.putWorks(
                    listOf(WorkEntity("w1", "RJ000888", "W", "W", "VA", "VA", sourceId = "s1")),
                )
                dao.putTracks(
                    listOf(TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L)),
                )
                dao.upsertTrackPosition("missing-track", 5_000L, 100L)
                assertNull(dao.trackState("missing-track"))

                dao.upsertTrackPosition("t1", 12_000L, 100L)
                dao.upsertTrackSubtitleOffset("t1", -350L, 200L)
                dao.upsertTrackSubtitleSelection("t1", "sub-a", "sub-b", 300L)
                val merged = dao.trackState("t1")!!
                assertEquals(12_000L, merged.positionMs)
                assertEquals(-350L, merged.subtitleOffsetMs)
                assertEquals("sub-a", merged.primarySubtitleId)
                assertEquals("sub-b", merged.secondarySubtitleId)
                assertEquals(300L, merged.updatedAt)
            } finally {
                env.close()
            }
        }

    @Test
    fun sqlSearchMultiDimFiltersPlaylistsAndBackupRoundtripWork() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("s1", "NAS", "smb", "smb://nas.example/audio/"))
            dao.putWorks(
                listOf(
                    WorkEntity(
                        id = "w1",
                        rj = "RJ100001",
                        title = "雨夜耳语",
                        originalTitle = "雨夜耳语",
                        artist = "花泽",
                        originalArtist = "花泽",
                        sourceId = "s1",
                        searchMetadata = "星月社团 掏耳 催眠",
                        userTags = "助眠, 最爱",
                        volumeOffsetDb = 3f,
                    ),
                    WorkEntity(
                        id = "w2",
                        rj = "VJ200002",
                        title = "午后咖啡馆",
                        originalTitle = "午后咖啡馆",
                        artist = "悠木",
                        originalArtist = "悠木",
                        sourceId = "s1",
                        searchMetadata = "白昼社团 日常",
                    ),
                ),
            )
            dao.putTracks(
                listOf(
                    TrackEntity(
                        id = "t1",
                        workId = "w1",
                        title = "序幕",
                        fileName = "01.flac",
                        relativePath = "01.flac",
                        order = 1,
                        durationMs = 60_000L,
                        uri = "content://t1",
                    ),
                    TrackEntity(
                        id = "t2",
                        workId = "w2",
                        title = "开场",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 60_000L,
                        uri = "content://t2",
                    ),
                ),
            )
            dao.putAttachments(
                listOf(
                    AttachmentEntity(
                        id = "a1",
                        workId = "w1",
                        title = "01",
                        fileName = "01.zh.ass",
                        relativePath = "01.zh.ass",
                        kind = "subtitle",
                        uri = "content://a1",
                    ),
                ),
            )
            dao.saveProgressIfValid("w1", "t1", 60_000L, 1000L)

            suspend fun loadIds(
                likePattern: String? = null,
                tagFilter: String? = null,
                hasSubtitlesOnly: Boolean = false,
                listenFilter: String = ListenFilter.ALL,
            ): List<String> {
                val page =
                    dao.pagingWorks(
                            hasOrphanOffline = false,
                            orphanOfflineIds = listOf(""),
                            favoriteOnly = false,
                            offlineOnly = false,
                            series = null,
                            tagFilter = tagFilter,
                            hasSubtitlesOnly = hasSubtitlesOnly,
                            listenFilter = listenFilter,
                            likePattern = likePattern,
                            sort = LibrarySort.ADDED_DESC,
                        )
                        .load(PagingSource.LoadParams.Refresh(null, 20, false))
                        as PagingSource.LoadResult.Page
                return page.data.map { it.id }
            }

            assertEquals(listOf("w1"), loadIds(likePattern = "%星月社团%"))
            assertEquals(listOf("w1"), loadIds(tagFilter = "%助眠%"))
            assertEquals(listOf("w1"), loadIds(hasSubtitlesOnly = true))
            assertEquals(listOf("w1"), loadIds(listenFilter = ListenFilter.FINISHED))
            assertEquals(listOf("w2"), loadIds(listenFilter = ListenFilter.UNPLAYED))

            dao.putPlaylist(PlaylistEntity("pl1", "睡前合集", 100L, 200L))
            dao.putPlaylistItems(
                listOf(
                    PlaylistItemEntity(
                        id = "pi1",
                        playlistId = "pl1",
                        workId = "w1",
                        trackId = "t1",
                        position = 0,
                        startMs = 5_000L,
                        endMs = 20_000L,
                        label = "温柔耳语段",
                    ),
                ),
            )
            val summaries = dao.observePlaylistSummaries().first()
            assertEquals(1, summaries.size)
            assertEquals("睡前合集", summaries.single().name)
            assertEquals(1, summaries.single().itemCount)

            val settingsStore = SettingsStore(context, scope)
            val anchor = PersistedSleepAnchor("w1", "t1", 12_345L, 999L)
            settingsStore.saveSleepStartAnchor(anchor)
            assertEquals(anchor, settingsStore.sleepStartAnchor.first { it != null })

            val snapshot =
                WhispBackupSnapshot(
                    works =
                        listOf(
                            BackupWorkCustomization(
                                workId = "w1",
                                rj = "RJ100001",
                                title = "雨夜耳语",
                                originalTitle = "雨夜耳语",
                                artist = "花泽",
                                originalArtist = "花泽",
                                favorite = true,
                                userTags = "助眠",
                                volumeOffsetDb = 3f,
                            ),
                        ),
                    sleepStartAnchor = anchor,
                    playlists =
                        listOf(
                            BackupPlaylist(
                                id = "pl1",
                                name = "睡前合集",
                                items =
                                    listOf(
                                        BackupPlaylistItem(
                                            id = "pi1",
                                            workId = "w1",
                                            rj = "RJ100001",
                                            trackId = "t1",
                                            trackRelativePath = "01.flac",
                                            position = 0,
                                            startMs = 5_000L,
                                            endMs = 20_000L,
                                            label = "温柔耳语段",
                                        ),
                                    ),
                            ),
                        ),
                )
            val roundtripped = LibraryBackup.decode(LibraryBackup.encode(snapshot))
            assertEquals(anchor, roundtripped.sleepStartAnchor)
            assertEquals(3f, roundtripped.works.single().volumeOffsetDb, 0.001f)
            assertEquals("助眠", roundtripped.works.single().userTags)
            assertEquals(1, roundtripped.playlists.size)
            assertEquals("温柔耳语段", roundtripped.playlists.single().items.single().label)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun ftsSearchProgressSummariesIndexesAndTrackStateCascadeWork() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
            dao.putWorks(
                listOf(
                    WorkEntity(
                        id = "w1",
                        rj = "RJ111111",
                        title = "Rainy Night",
                        originalTitle = "Rainy Night",
                        artist = "Voice A",
                        originalArtist = "Voice A",
                        sourceId = "s1",
                    ),
                    WorkEntity(
                        id = "w2",
                        rj = "RJ222222",
                        title = "Sunny Day",
                        originalTitle = "Sunny Day",
                        artist = "Voice B",
                        originalArtist = "Voice B",
                        sourceId = "s1",
                    ),
                ),
            )
            val tracks =
                listOf(
                    TrackEntity(
                        id = "t1",
                        workId = "w1",
                        title = "Whisper Intro",
                        fileName = "01_whisper.flac",
                        relativePath = "01.flac",
                        order = 1,
                        durationMs = 60_000L,
                        uri = "content://1",
                    ),
                    TrackEntity(
                        id = "t1b",
                        workId = "w1",
                        title = "Soft Rain",
                        fileName = "02_rain.flac",
                        relativePath = "02.flac",
                        order = 2,
                        durationMs = 60_000L,
                        uri = "content://1b",
                    ),
                    TrackEntity(
                        id = "t2",
                        workId = "w2",
                        title = "Whisper Bonus",
                        fileName = "02_rainy.flac",
                        relativePath = "02.flac",
                        order = 1,
                        durationMs = 2000L,
                        uri = "content://2",
                    ),
                )
            dao.putTracks(tracks)
            dao.putAttachments(
                listOf(
                    AttachmentEntity(
                        id = "a1",
                        workId = "w1",
                        title = "whisper_script.txt",
                        fileName = "whisper_script.txt",
                        relativePath = "whisper_script.txt",
                        kind = "script",
                        uri = "content://a1",
                    ),
                ),
            )

            assertEquals("whisper*", buildFtsQueryOrNull("whisper"))
            assertNull(buildFtsQueryOrNull("耳かき"))
            assertEquals(listOf("w1", "w2"), dao.searchWorkIdsFts("whisper*").sorted())
            assertEquals(listOf("w1", "w2"), dao.searchWorkIdsFts("rainy*").sorted())
            assertEquals(listOf("w2"), dao.searchWorkIdsFts("sunny*"))
            assertEquals(listOf("w1", "w2"), dao.searchWorkIds("%whisper%").sorted())

            dao.saveProgressIfValid("missing", "t1", 500L, 100L)
            dao.saveProgressIfValid("w1", "t2", 500L, 100L)
            assertNull(dao.progress("w1"))

            dao.saveProgressIfValid("w1", "t1b", 30_000L, 200L)
            val saved = dao.progress("w1")
            assertNotNull(saved)
            assertEquals("t1b", saved!!.trackId)
            assertEquals(30_000L, saved.positionMs)

            val summaries = dao.observeWorkProgressSummaries().first()
            assertEquals(1, summaries.size)
            val sqlFraction = summaries.single().fraction()!!
            val expectedFraction =
                workProgressFraction(
                    tracks
                        .filter { it.workId == "w1" }
                        .map { TrackSummary(it.id, it.workId, it.order, it.durationMs) },
                    saved,
                )!!
            assertEquals(expectedFraction, sqlFraction, 0.0001f)

            dao.upsertTrackPosition("t1", 12_000L, 500L)
            dao.upsertTrackSubtitleOffset("t1", 750L, 501L)
            dao.upsertTrackSubtitleSelection("t1", "sub-1", "sub-2", 502L)
            val state = dao.trackState("t1")
            assertNotNull(state)
            assertEquals(12_000L, state!!.positionMs)
            assertEquals(750L, state.subtitleOffsetMs)
            assertEquals("sub-1", state.primarySubtitleId)
            assertEquals("sub-2", state.secondarySubtitleId)

            val indexes = mutableSetOf<String>()
            db.openHelper.readableDatabase
                .query("SELECT name FROM sqlite_master WHERE type = 'index'")
                .use { cursor -> while (cursor.moveToNext()) indexes += cursor.getString(0) }
            assertTrue("index_works_coverId" in indexes)
            assertTrue("index_works_addedAt" in indexes)
            assertTrue("index_works_sourceId_addedAt" in indexes)
            assertTrue("index_works_favorite_addedAt" in indexes)
            assertTrue("index_works_offlineAttachments_addedAt" in indexes)
            assertFalse("index_works_sourceId" in indexes)
            assertTrue("index_tracks_workId_order_id" in indexes)
            assertTrue("index_tracks_workId_bonus_parentDir_order" in indexes)
            assertFalse("index_tracks_workId" in indexes)
            assertTrue("index_attachments_kind_workId" in indexes)
            assertTrue("index_progress_updatedAt" in indexes)
            assertTrue("index_bookmarks_positionMs" in indexes)

            fun explainPlan(sql: String): String = buildString {
                db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql").use { c ->
                    while (c.moveToNext()) {
                        append(c.getString(c.columnCount - 1)).append('\n')
                    }
                }
            }
            assertTrue(
                explainPlan("SELECT id FROM works WHERE favorite = 1 ORDER BY addedAt DESC")
                    .contains("index_works_favorite_addedAt"),
            )
            assertTrue(
                explainPlan("SELECT id FROM works WHERE sourceId = 's1' ORDER BY addedAt DESC")
                    .contains("index_works_sourceId_addedAt"),
            )

            assertEquals(0f, dao.observeWorkVolumeOffset("w1").first()!!, 0.0001f)
            dao.updateWorkVolumeOffset("w1", -2.5f)
            assertEquals(-2.5f, dao.observeWorkVolumeOffset("w1").first()!!, 0.0001f)

            assertFalse(dao.work("w1")!!.favorite)
            assertFalse(dao.work("w2")!!.favorite)
            dao.toggleFavorites(listOf("w1", "w2"))
            assertTrue(dao.work("w1")!!.favorite)
            assertTrue(dao.work("w2")!!.favorite)
            dao.toggleFavorites(listOf("w1"))
            assertFalse(dao.work("w1")!!.favorite)

            dao.upsertTrackPosition("missing-track", 999L, 600L)
            assertNull(dao.trackState("missing-track"))
            val batchStates = dao.trackStatesByIds(listOf("t1", "t2"))
            assertEquals(listOf("t1"), batchStates.map { it.trackId })
            assertEquals(12_000L, batchStates.single().positionMs)
            assertEquals(750L, batchStates.single().subtitleOffsetMs)
            assertEquals("sub-1", batchStates.single().primarySubtitleId)
            assertEquals("sub-2", batchStates.single().secondarySubtitleId)

            assertFalse(dao.hasOrphanOfflineCache())
            dao.putOrphanOfflineCache(listOf(OrphanOfflineCacheEntity("w-orphan")))
            assertTrue(dao.hasOrphanOfflineCache())
            dao.clearOrphanOfflineCache()
            assertFalse(dao.hasOrphanOfflineCache())

            assertEquals("", trackParentDir("01.flac", "01.flac"))
            assertEquals("disc1/", trackParentDir("disc1/01.flac", "01.flac"))
            assertEquals("a/b/", trackParentDir("a/b/01.flac", "01.flac"))

            val pagingSource =
                dao.pagingWorks(
                    hasOrphanOffline = false,
                    orphanOfflineIds = listOf(""),
                    favoriteOnly = false,
                    offlineOnly = false,
                    series = null,
                    sort = LibrarySort.TITLE_DESC,
                )
            val loaded =
                pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = null,
                        loadSize = 20,
                        placeholdersEnabled = false,
                    ),
                ) as PagingSource.LoadResult.Page
            assertEquals(listOf("w2", "w1"), loaded.data.map { it.id })

            dao.deleteWork("w1")
            assertNull(dao.trackState("t1"))
        } finally {
            db.close()
        }
    }

    @Test
    fun saveProgressAndTrackPositionWritesAtomicallyAndPreservesSubtitleOffset() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
            dao.putWorks(
                listOf(
                    WorkEntity(
                        id = "w1",
                        rj = null,
                        title = "Calm Rain",
                        originalTitle = "Calm Rain",
                        artist = "VA",
                        originalArtist = "VA",
                        origin = "local",
                        sourceId = "s1",
                    ),
                ),
            )
            dao.putTracks(
                listOf(
                    TrackEntity(
                        id = "t1",
                        workId = "w1",
                        title = "01",
                        fileName = "01.flac",
                        relativePath = "01.flac",
                        uri = "content://t1",
                        order = 1,
                    ),
                ),
            )
            dao.upsertTrackSubtitleOffset("t1", -250L, 1_000L)

            dao.saveProgressAndTrackPosition("w1", "t1", 42_000L, 2_000L)
            val progress = dao.progress("w1")
            val state = dao.trackState("t1")
            assertEquals(42_000L, progress?.positionMs)
            assertEquals(42_000L, state?.positionMs)
            assertEquals(-250L, state?.subtitleOffsetMs)

            dao.saveProgressAndTrackPosition("w1", "t1", 0L, 3_000L)
            assertEquals(0L, dao.progress("w1")?.positionMs)
            assertEquals(42_000L, dao.trackState("t1")?.positionMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun latestProgressSkipsGhostWorksWithoutTracks() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("src1", "Local", "local", "content://root"))
            dao.putWorks(
                listOf(
                    WorkEntity("w1", "RJ000001", "Work 1", "Work 1", "VA", sourceId = "src1"),
                    WorkEntity("ghost", null, "Ghost", "Ghost", "", sourceId = "src1"),
                ),
            )
            dao.putTracks(
                listOf(
                    TrackEntity(
                        "t1",
                        "w1",
                        "Track 1",
                        "01.mp3",
                        "01.mp3",
                        1,
                        60_000L,
                        uri = "content://root/01.mp3",
                    ),
                ),
            )
            dao.saveProgress(ProgressEntity("w1", "t1", 5_000L, 100L))
            dao.saveProgress(ProgressEntity("ghost", "missing", 9_000L, 999L))

            val latest = dao.latestProgress()
            assertNotNull(latest)
            assertEquals("w1", latest!!.workId)
        } finally {
            db.close()
        }
    }

    @Test
    fun cjkAsciiContiguousSearchMatchesAndShortZeroPosTrackNotFinished() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("src1", "Local", "local", "content://root"))
            dao.putWorks(
                listOf(
                    WorkEntity("w-cjk", null, "耳かきASMR作品", "耳かきASMR作品", "VA", sourceId = "src1"),
                    WorkEntity("w-short", null, "Short", "Short", "VA", sourceId = "src1"),
                ),
            )
            dao.putTracks(
                listOf(
                    TrackEntity("t-cjk", "w-cjk", "Track", "01.mp3", "01.mp3", 1, 60_000L),
                    TrackEntity("t-short", "w-short", "Short", "01.mp3", "01.mp3", 1, 300L),
                ),
            )
            dao.saveProgress(ProgressEntity("w-short", "t-short", 0L, 100L))

            val searchPage =
                dao.pagingWorksWithoutProgress(
                        hasOrphanOffline = false,
                        orphanOfflineIds = listOf(""),
                        favoriteOnly = false,
                        offlineOnly = false,
                        series = null,
                        ftsQuery = buildFtsQueryOrNull("asmr"),
                        likePattern = escapeLikePattern("asmr"),
                        sort = LibrarySort.ADDED_DESC,
                    )
                    .load(androidx.paging.PagingSource.LoadParams.Refresh(null, 20, false))
                    as androidx.paging.PagingSource.LoadResult.Page
            assertEquals(listOf("w-cjk"), searchPage.data.map { it.id })

            val finishedPage =
                dao.pagingWorks(
                        hasOrphanOffline = false,
                        orphanOfflineIds = listOf(""),
                        favoriteOnly = false,
                        offlineOnly = false,
                        series = null,
                        listenFilter = ListenFilter.FINISHED,
                        sort = LibrarySort.ADDED_DESC,
                    )
                    .load(androidx.paging.PagingSource.LoadParams.Refresh(null, 20, false))
                    as androidx.paging.PagingSource.LoadResult.Page
            assertTrue(
                "Track with duration <= 500ms at positionMs == 0 must not be classified as finished",
                finishedPage.data.none { it.id == "w-short" },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun offlineWorksIncludesOrphanWorksWithTracksEvenWhenOfflineAttachmentsFalse() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            dao.putSource(SourceEntity("src1", "Local", "local", "content://root"))
            dao.putWorks(
                listOf(
                    WorkEntity(
                        id = "w-full",
                        rj = "RJ000001",
                        title = "Full Offline",
                        originalTitle = "Full Offline",
                        artist = "VA",
                        originalArtist = "VA",
                        sourceId = "src1",
                        offlineAttachments = true,
                        addedAt = 100L,
                    ),
                    WorkEntity(
                        id = "w-orphan-partial",
                        rj = "RJ000002",
                        title = "Orphan Partial Offline",
                        originalTitle = "Orphan Partial Offline",
                        artist = "VA",
                        originalArtist = "VA",
                        sourceId = null,
                        offlineAttachments = false,
                        addedAt = 200L,
                    ),
                    WorkEntity(
                        id = "w-orphan-empty",
                        rj = "RJ000003",
                        title = "Orphan No Tracks",
                        originalTitle = "Orphan No Tracks",
                        artist = "VA",
                        originalArtist = "VA",
                        sourceId = null,
                        offlineAttachments = false,
                        addedAt = 300L,
                    ),
                    WorkEntity(
                        id = "w-online",
                        rj = "RJ000004",
                        title = "Online Only",
                        originalTitle = "Online Only",
                        artist = "VA",
                        originalArtist = "VA",
                        sourceId = "src1",
                        offlineAttachments = false,
                        addedAt = 400L,
                    ),
                ),
            )
            dao.putTracks(
                listOf(
                    TrackEntity("t-full", "w-full", "01", "01.mp3", "01.mp3", 1, 60_000L),
                    TrackEntity(
                        "t-orphan",
                        "w-orphan-partial",
                        "01",
                        "01.mp3",
                        "01.mp3",
                        1,
                        60_000L,
                    ),
                    TrackEntity("t-online", "w-online", "01", "01.mp3", "01.mp3", 1, 60_000L),
                ),
            )

            val offline = dao.offlineWorks(10).map { it.id }
            assertEquals(listOf("w-orphan-partial", "w-full"), offline)
        } finally {
            db.close()
        }
    }
}
