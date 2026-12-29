// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import android.database.sqlite.SQLiteDatabase
import androidx.paging.PagingSource
import androidx.room.Room
import app.whisp.data.*
import app.whisp.testing.TestWhispEnv
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Schema-JSON-driven Room migration matrix test reading the REAL exported schema snapshots from
 * `app/schemas/app.whisp.data.LibraryDatabase/{1,3,5}.json` to verify upgrades preserve all user
 * tables, FTS4 triggers, playlists, indexed `parentDir` backfill, and backup round-trips without
 * destructive fallback.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LibrarySchemaMigrationMatrixTest {
    private fun loadSchemaAsset(version: Int): String {
        val path = "app.whisp.data.LibraryDatabase/$version.json"
        val stream =
            requireNotNull(javaClass.classLoader?.getResourceAsStream(path)) {
                "Missing exported Room schema resource at $path"
            }
        return stream.bufferedReader().use { it.readText() }
    }

    private fun execSchemaVersion(sqlite: SQLiteDatabase, version: Int) {
        val root = Json.parseToJsonElement(loadSchemaAsset(version)).jsonObject
        val dbObj = root.getValue("database").jsonObject
        val identityHash = dbObj.getValue("identityHash").jsonPrimitive.content
        val entities = dbObj.getValue("entities").jsonArray
        for (entityEl in entities) {
            val entity = entityEl.jsonObject
            val tableName = entity.getValue("tableName").jsonPrimitive.content
            val createSql =
                entity
                    .getValue("createSql")
                    .jsonPrimitive
                    .content
                    .replace("\${TABLE_NAME}", tableName)
            sqlite.execSQL(createSql)
            entity["indices"]?.jsonArray?.forEach { idxEl ->
                val idxSql =
                    idxEl.jsonObject
                        .getValue("createSql")
                        .jsonPrimitive
                        .content
                        .replace("\${TABLE_NAME}", tableName)
                sqlite.execSQL(idxSql)
            }
            entity["contentSyncTriggers"]?.jsonArray?.forEach { triggerEl ->
                sqlite.execSQL(triggerEl.jsonPrimitive.content)
            }
        }
        dbObj["setupQueries"]?.jsonArray?.forEach { q -> sqlite.execSQL(q.jsonPrimitive.content) }
        sqlite.execSQL(
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, '$identityHash')",
        )
        sqlite.version = version
    }

    @Test
    fun exportedV1SchemaMigratesCleanlyToV2AndSupportsFtsPlaylistsAndBackup() =
        runTest(StandardTestDispatcher()) {
            val context = RuntimeEnvironment.getApplication()
            val dbName = "schema-matrix-v1-to-v2.db"
            context.deleteDatabase(dbName)
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()

            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
                execSchemaVersion(sqlite, version = 1)
                sqlite.execSQL(
                    "INSERT INTO sources VALUES('s1','NAS','smb','smb://nas.example/media/','u','enc:p',100,NULL)",
                )
                sqlite.execSQL(
                    "INSERT INTO works VALUES('w1','RJ01234567','Sleep Whisper','Sleep Whisper','Voice Actor','Series A','cov1',1,500,1,'Voice Actor',NULL,'smb','s1')",
                )
                sqlite.execSQL(
                    "INSERT INTO tracks VALUES('t1','w1','Intro','01.wav','MP3/01.wav',1,60000,'sub1',NULL,0,'whisp-smb://s1/t1',4096)",
                )
                sqlite.execSQL(
                    "INSERT INTO attachments VALUES('sub1','w1','01','01.zh.vtt','MP3/01.zh.vtt','subtitle','whisp-smb://s1/sub1',256)",
                )
                sqlite.execSQL("INSERT INTO track_state VALUES('t1',12000,300,'sub1',NULL,700)")
                sqlite.execSQL("INSERT INTO progress VALUES('w1','t1',12000,700)")
                sqlite.execSQL(
                    "INSERT INTO bookmarks VALUES('b1','w1','t1',5000,'Favorite line',9000)",
                )
                sqlite.execSQL("INSERT INTO dlsite_metadata VALUES('w1','{\"rj\":\"RJ01234567\"}')")
            }

            // Strictly omit fallbackToDestructiveMigration so Room validates exact v2 schema
            // identity.
            val migrated =
                Room.databaseBuilder(context, LibraryDatabase::class.java, dbName)
                    .addMigrations(
                        LibraryDatabase.MIGRATION_1_2,
                        LibraryDatabase.MIGRATION_2_3,
                        LibraryDatabase.MIGRATION_3_4,
                        LibraryDatabase.MIGRATION_4_5,
                        LibraryDatabase.MIGRATION_5_6,
                    )
                    .allowMainThreadQueries()
                    .build()
            try {
                assertEquals(6, migrated.openHelper.readableDatabase.version)
                val dao = migrated.library()
                val work = dao.work("w1")
                assertNotNull(work)
                assertEquals("Sleep Whisper", work!!.title)
                assertTrue(work.favorite)
                assertEquals("", work.userTags)
                assertEquals(0f, work.volumeOffsetDb, 0.0001f)
                assertEquals(12_000L, dao.progress("w1")?.positionMs)
                assertEquals(300L, dao.trackState("t1")?.subtitleOffsetMs)
                assertEquals("sub1", dao.trackState("t1")?.primarySubtitleId)
                assertEquals(listOf("b1"), dao.allBookmarks().map { it.id })

                // Rebuilt FTS4 works immediately on migrated rows AND newly updated v2 columns.
                assertEquals(listOf("w1"), dao.searchWorkIdsFts("whisper*"))
                dao.updateWorkTags("w1", "bedtime, soothing")
                dao.updateWorkSearchMetadata("w1", "StarlightCircle")
                assertEquals(listOf("w1"), dao.searchWorkIdsFts("bedtime*"))
                assertEquals(listOf("w1"), dao.searchWorkIdsFts("starlightcircle*"))

                // New v2 playlist tables enforce cascade & ordering.
                dao.putPlaylist(PlaylistEntity("pl1", "Bedtime", 10L, 20L))
                dao.putPlaylistItems(
                    listOf(PlaylistItemEntity("pi1", "pl1", "w1", "t1", 0, 1000L, 8000L, "Clip")),
                )
                assertEquals(1, dao.playlistItems("pl1").size)
                assertEquals(1, dao.allPlaylists().size)

                // Export from migrated DB & restore into a fresh v2 environment by RJ +
                // relativePath.
                val env = TestWhispEnv.create(backgroundScope)
                try {
                    val migratedWork = dao.work("w1")!!
                    val freshWork =
                        migratedWork.copy(
                            id = "w1-new-source",
                            favorite = false,
                            userTags = "",
                            volumeOffsetDb = 0f,
                            sourceId = "s2",
                        )
                    env.library.dao.putSource(SourceEntity("s2", "Local", "local", "content://new"))
                    env.library.dao.putWorks(listOf(freshWork))
                    env.library.dao.putTracks(
                        listOf(dao.track("t1")!!.copy(id = "t1-new", workId = freshWork.id)),
                    )
                    env.library.dao.putAttachments(
                        listOf(
                            dao.attachment("sub1")!!.copy(id = "sub1-new", workId = freshWork.id),
                        ),
                    )

                    val snapshot =
                        WhispBackupSnapshot(
                            version = 2,
                            works =
                                listOf(
                                    BackupWorkCustomization(
                                        workId = migratedWork.id,
                                        rj = migratedWork.rj,
                                        title = migratedWork.title,
                                        originalTitle = migratedWork.originalTitle,
                                        artist = migratedWork.artist,
                                        originalArtist = migratedWork.originalArtist,
                                        favorite = migratedWork.favorite,
                                        userTags = migratedWork.userTags,
                                        volumeOffsetDb = -2.5f,
                                    ),
                                ),
                            progress =
                                listOf(
                                    BackupProgress(
                                        workId = migratedWork.id,
                                        rj = migratedWork.rj,
                                        trackId = "t1",
                                        trackRelativePath = "MP3/01.wav",
                                        positionMs = 12_000L,
                                        updatedAt = 700L,
                                    ),
                                ),
                            bookmarks =
                                listOf(
                                    BackupBookmark(
                                        id = "b1",
                                        workId = migratedWork.id,
                                        rj = migratedWork.rj,
                                        trackId = "t1",
                                        trackRelativePath = "MP3/01.wav",
                                        positionMs = 5_000L,
                                        title = "Favorite line",
                                        endMs = 9_000L,
                                    ),
                                ),
                            trackStates =
                                listOf(
                                    BackupTrackState(
                                        workId = migratedWork.id,
                                        rj = migratedWork.rj,
                                        trackId = "t1",
                                        trackRelativePath = "MP3/01.wav",
                                        positionMs = 12_000L,
                                        subtitleOffsetMs = 300L,
                                        primarySubtitleId = "sub1",
                                        primarySubtitlePath = "MP3/01.zh.vtt",
                                        updatedAt = 700L,
                                    ),
                                ),
                            playlists =
                                listOf(
                                    BackupPlaylist(
                                        id = "pl1",
                                        name = "Bedtime",
                                        items =
                                            listOf(
                                                BackupPlaylistItem(
                                                    id = "pi1",
                                                    workId = migratedWork.id,
                                                    rj = migratedWork.rj,
                                                    trackId = "t1",
                                                    trackRelativePath = "MP3/01.wav",
                                                    position = 0,
                                                    startMs = 1_000L,
                                                    endMs = 8_000L,
                                                    label = "Clip",
                                                ),
                                            ),
                                    ),
                                ),
                        )
                    val summary = LibraryBackup.importSnapshot(snapshot, env.library, env.settings)
                    assertEquals(1, summary.restoredWorks)
                    assertEquals(1, summary.restoredProgress)
                    assertEquals(1, summary.restoredBookmarks)
                    assertEquals(1, summary.restoredPlaylists)

                    val restoredWork = env.library.dao.work(freshWork.id)!!
                    assertTrue(restoredWork.favorite)
                    assertEquals("bedtime, soothing", restoredWork.userTags)
                    assertEquals(-2.5f, restoredWork.volumeOffsetDb, 0.01f)
                    assertEquals(
                        "sub1-new",
                        env.library.dao.trackState("t1-new")?.primarySubtitleId,
                    )
                } finally {
                    env.close()
                }
            } finally {
                migrated.close()
                context.deleteDatabase(dbName)
            }
        }

    @Test
    fun exportedV3SchemaMigratesCleanlyToV4() =
        runTest(StandardTestDispatcher()) {
            val context = RuntimeEnvironment.getApplication()
            val dbName = "schema-matrix-v3-to-v4.db"
            context.deleteDatabase(dbName)
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()

            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
                execSchemaVersion(sqlite, version = 3)
                sqlite.execSQL(
                    "INSERT INTO sources VALUES('s1','NAS','smb','smb://nas.example/media/','u','enc:p',100,NULL)",
                )
                sqlite.execSQL(
                    "INSERT INTO works VALUES('w1','RJ09999999','Midnight Rain','Midnight Rain','Voice Actor','Series V3','cov1',1,500,1,'Voice Actor',NULL,'smb','s1','meta','sleep',-1.5)",
                )
                sqlite.execSQL(
                    "INSERT INTO tracks VALUES('t1','w1','Track 01','01.flac','01.flac',1,90000,NULL,NULL,0,'whisp-smb://s1/t1',8192)",
                )
                sqlite.execSQL("INSERT INTO progress VALUES('w1','t1',24000,800)")
                sqlite.execSQL(
                    "INSERT INTO bookmarks VALUES('b1','w1','t1',10000,'Whisper mark',15000)",
                )
            }

            val migrated =
                Room.databaseBuilder(context, LibraryDatabase::class.java, dbName)
                    .addMigrations(
                        LibraryDatabase.MIGRATION_3_4,
                        LibraryDatabase.MIGRATION_4_5,
                        LibraryDatabase.MIGRATION_5_6,
                    )
                    .allowMainThreadQueries()
                    .build()
            try {
                assertEquals(6, migrated.openHelper.readableDatabase.version)
                val dao = migrated.library()
                val work = dao.work("w1")
                assertNotNull(work)
                assertEquals("Midnight Rain", work!!.title)
                assertEquals("sleep", work.userTags)
                assertEquals(-1.5f, work.volumeOffsetDb, 0.001f)
                assertEquals(24_000L, dao.progress("w1")?.positionMs)
                assertEquals(listOf("b1"), dao.allBookmarks().map { it.id })
            } finally {
                migrated.close()
                context.deleteDatabase(dbName)
            }
        }

    @Test
    fun exportedV5SchemaFromRc9MigratesCleanlyToV6AndBackfillsParentDir() =
        runTest(StandardTestDispatcher()) {
            val context = RuntimeEnvironment.getApplication()
            val dbName = "schema-matrix-v5-to-v6.db"
            context.deleteDatabase(dbName)
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()

            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
                execSchemaVersion(sqlite, version = 5)
                sqlite.execSQL(
                    "INSERT INTO sources VALUES('s1','NAS','smb','smb://nas.example/media/','u','enc:p',100,NULL)",
                )
                sqlite.execSQL(
                    "INSERT INTO works VALUES('w1','RJ05000001','Starlight','Starlight','VA A','Series V5','cov1',1,500,0,'VA A',NULL,'smb','s1','meta','sleep',0.0)",
                )
                sqlite.execSQL(
                    "INSERT INTO works VALUES('w2','RJ05000002','Rainy Night','Rainy Night','VA B',NULL,NULL,0,600,0,'VA B',NULL,'smb','s1','','',0.0)",
                )
                // Nested edition folder (MP3/) + root-level file to verify parentDir backfill.
                sqlite.execSQL(
                    "INSERT INTO tracks VALUES('t1','w1','Track 1','01.mp3','MP3/01.mp3',1,60000,NULL,NULL,0,'whisp-smb://s1/t1',4096)",
                )
                sqlite.execSQL(
                    "INSERT INTO tracks VALUES('t2','w1','Track 2','02.mp3','MP3/02.mp3',2,60000,NULL,NULL,0,'whisp-smb://s1/t2',4096)",
                )
                sqlite.execSQL(
                    "INSERT INTO tracks VALUES('t3','w2','Solo','solo.wav','solo.wav',1,40000,NULL,NULL,0,'whisp-smb://s1/t3',8192)",
                )
                // w1 finished on t2; w2 halfway through t3.
                sqlite.execSQL("INSERT INTO progress VALUES('w1','t2',59800,900)")
                sqlite.execSQL("INSERT INTO progress VALUES('w2','t3',20000,950)")
            }

            val migrated =
                Room.databaseBuilder(context, LibraryDatabase::class.java, dbName)
                    .addMigrations(LibraryDatabase.MIGRATION_5_6)
                    .allowMainThreadQueries()
                    .build()
            try {
                assertEquals(6, migrated.openHelper.readableDatabase.version)
                val dao = migrated.library()
                assertEquals("MP3/", dao.track("t1")?.parentDir)
                assertEquals("MP3/", dao.track("t2")?.parentDir)
                assertEquals("", dao.track("t3")?.parentDir)

                val summaries = dao.observeWorkProgressSummaries().first().associateBy { it.workId }
                assertEquals(2, summaries["w1"]?.trackCount)
                assertEquals(1, summaries["w1"]?.trackIndex)
                assertEquals(1, summaries["w2"]?.trackCount)
                assertEquals(0.5f, summaries["w2"]!!.fraction()!!, 0.01f)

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
                        .load(PagingSource.LoadParams.Refresh(null, 20, false))
                val finishedIds = (finishedPage as PagingSource.LoadResult.Page).data.map { it.id }
                assertEquals(listOf("w1"), finishedIds)
            } finally {
                migrated.close()
                context.deleteDatabase(dbName)
            }
        }
}
