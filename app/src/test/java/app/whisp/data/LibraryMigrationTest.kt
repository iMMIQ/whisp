// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LibraryMigrationTest {
    private val v1BaseDdl =
        listOf(
            "CREATE TABLE IF NOT EXISTS `sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `kind` TEXT NOT NULL, `root` TEXT NOT NULL, `username` TEXT NOT NULL, `secret` TEXT NOT NULL, `lastScan` INTEGER NOT NULL, `error` TEXT, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `works` (`id` TEXT NOT NULL, `rj` TEXT, `title` TEXT NOT NULL, `originalTitle` TEXT NOT NULL, `artist` TEXT NOT NULL, `series` TEXT, `coverId` TEXT, `favorite` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, `offlineAttachments` INTEGER NOT NULL, `originalArtist` TEXT NOT NULL, `coverUrl` TEXT, `origin` TEXT NOT NULL, `sourceId` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`sourceId`) REFERENCES `sources`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )",
            "CREATE INDEX IF NOT EXISTS `index_works_sourceId` ON `works` (`sourceId`)",
            "CREATE INDEX IF NOT EXISTS `index_works_coverId` ON `works` (`coverId`)",
            "CREATE INDEX IF NOT EXISTS `index_works_addedAt` ON `works` (`addedAt`)",
            "CREATE VIRTUAL TABLE IF NOT EXISTS `works_fts` USING FTS4(`title` TEXT NOT NULL, `rj` TEXT, `artist` TEXT NOT NULL, `originalTitle` TEXT NOT NULL, tokenize=unicode61 `separators=_-./()[]【】「」『』`, content=`works`)",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_BEFORE_UPDATE BEFORE UPDATE ON `works` BEGIN DELETE FROM `works_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_BEFORE_DELETE BEFORE DELETE ON `works` BEGIN DELETE FROM `works_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_AFTER_UPDATE AFTER UPDATE ON `works` BEGIN INSERT INTO `works_fts`(`docid`, `title`, `rj`, `artist`, `originalTitle`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`rj`, NEW.`artist`, NEW.`originalTitle`); END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_AFTER_INSERT AFTER INSERT ON `works` BEGIN INSERT INTO `works_fts`(`docid`, `title`, `rj`, `artist`, `originalTitle`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`rj`, NEW.`artist`, NEW.`originalTitle`); END",
            "CREATE TABLE IF NOT EXISTS `tracks` (`id` TEXT NOT NULL, `workId` TEXT NOT NULL, `title` TEXT NOT NULL, `fileName` TEXT NOT NULL, `relativePath` TEXT NOT NULL, `order` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `subtitleId` TEXT, `scriptId` TEXT, `bonus` INTEGER NOT NULL, `uri` TEXT NOT NULL, `size` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`workId`) REFERENCES `works`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_tracks_workId_order_id` ON `tracks` (`workId`, `order`, `id`)",
            "CREATE VIRTUAL TABLE IF NOT EXISTS `tracks_fts` USING FTS4(`title` TEXT NOT NULL, `fileName` TEXT NOT NULL, tokenize=unicode61 `separators=_-./()[]【】「」『』`, content=`tracks`)",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_tracks_fts_BEFORE_UPDATE BEFORE UPDATE ON `tracks` BEGIN DELETE FROM `tracks_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_tracks_fts_BEFORE_DELETE BEFORE DELETE ON `tracks` BEGIN DELETE FROM `tracks_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_tracks_fts_AFTER_UPDATE AFTER UPDATE ON `tracks` BEGIN INSERT INTO `tracks_fts`(`docid`, `title`, `fileName`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`fileName`); END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_tracks_fts_AFTER_INSERT AFTER INSERT ON `tracks` BEGIN INSERT INTO `tracks_fts`(`docid`, `title`, `fileName`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`fileName`); END",
            "CREATE TABLE IF NOT EXISTS `track_state` (`trackId` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `subtitleOffsetMs` INTEGER NOT NULL, `primarySubtitleId` TEXT, `secondarySubtitleId` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`trackId`), FOREIGN KEY(`trackId`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE TABLE IF NOT EXISTS `attachments` (`id` TEXT NOT NULL, `workId` TEXT NOT NULL, `title` TEXT NOT NULL, `fileName` TEXT NOT NULL, `relativePath` TEXT NOT NULL, `kind` TEXT NOT NULL, `uri` TEXT NOT NULL, `size` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`workId`) REFERENCES `works`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_attachments_workId` ON `attachments` (`workId`)",
            "CREATE VIRTUAL TABLE IF NOT EXISTS `attachments_fts` USING FTS4(`fileName` TEXT NOT NULL, tokenize=unicode61 `separators=_-./()[]【】「」『』`, content=`attachments`)",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_attachments_fts_BEFORE_UPDATE BEFORE UPDATE ON `attachments` BEGIN DELETE FROM `attachments_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_attachments_fts_BEFORE_DELETE BEFORE DELETE ON `attachments` BEGIN DELETE FROM `attachments_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_attachments_fts_AFTER_UPDATE AFTER UPDATE ON `attachments` BEGIN INSERT INTO `attachments_fts`(`docid`, `fileName`) VALUES (NEW.`rowid`, NEW.`fileName`); END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_attachments_fts_AFTER_INSERT AFTER INSERT ON `attachments` BEGIN INSERT INTO `attachments_fts`(`docid`, `fileName`) VALUES (NEW.`rowid`, NEW.`fileName`); END",
            "CREATE TABLE IF NOT EXISTS `progress` (`workId` TEXT NOT NULL, `trackId` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`workId`), FOREIGN KEY(`workId`) REFERENCES `works`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_progress_updatedAt` ON `progress` (`updatedAt`)",
            "CREATE TABLE IF NOT EXISTS `bookmarks` (`id` TEXT NOT NULL, `workId` TEXT NOT NULL, `trackId` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `title` TEXT NOT NULL, `endMs` INTEGER, PRIMARY KEY(`id`), FOREIGN KEY(`workId`) REFERENCES `works`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_bookmarks_workId` ON `bookmarks` (`workId`)",
            "CREATE INDEX IF NOT EXISTS `index_bookmarks_positionMs` ON `bookmarks` (`positionMs`)",
            "CREATE TABLE IF NOT EXISTS `dlsite_metadata` (`workId` TEXT NOT NULL, `snapshot` TEXT NOT NULL, PRIMARY KEY(`workId`), FOREIGN KEY(`workId`) REFERENCES `works`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE TABLE IF NOT EXISTS `dlsite_purchases` (`sourceId` TEXT NOT NULL, `workno` TEXT NOT NULL, `purchasedAt` INTEGER NOT NULL, `snapshot` TEXT NOT NULL, PRIMARY KEY(`sourceId`, `workno`), FOREIGN KEY(`sourceId`) REFERENCES `sources`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_dlsite_purchases_sourceId` ON `dlsite_purchases` (`sourceId`)",
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '361f6548c18ca147c4f9ac40a3eba5f3')",
        )

    @Test
    fun migratesRc6V1DatabaseToV2PreservingDataAndRebuildingFts() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration-rc6-to-v2.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            v1BaseDdl.forEach(sqlite::execSQL)
            sqlite.execSQL(
                "INSERT INTO sources VALUES('s1','本地','local','content://test','','',100,NULL)",
            )
            sqlite.execSQL(
                "INSERT INTO works VALUES('w1','RJ01234567','Whisper Sleep','Whisper Sleep','Voice Artist',NULL,NULL,1,200,0,'Voice Artist',NULL,'local','s1')",
            )
            sqlite.execSQL(
                "INSERT INTO tracks VALUES('t1','w1','Track 1','01.wav','01.wav',1,60000,NULL,NULL,0,'content://t1',1024)",
            )
            sqlite.execSQL("INSERT INTO progress VALUES('w1','t1',12000,300)")
            sqlite.execSQL("INSERT INTO bookmarks VALUES('b1','w1','t1',5000,'Sweet spot',9000)")
            sqlite.version = 1
        }

        // Deliberately omit fallbackToDestructiveMigration so any schema mismatch fails loudly.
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
            assertEquals("Whisper Sleep", work!!.title)
            assertEquals("", work.searchMetadata)
            assertEquals("", work.userTags)
            assertEquals(0f, work.volumeOffsetDb, 0.0001f)
            assertEquals(12_000L, dao.progress("w1")?.positionMs)
            assertEquals(listOf("b1"), dao.allBookmarks().map { it.id })
            assertEquals(listOf("w1"), dao.searchWorkIdsFts("whisper*"))

            dao.updateWorkTags("w1", "助眠, 耳语")
            dao.updateWorkVolumeOffset("w1", -3.5f)
            assertEquals(listOf("w1"), dao.searchWorkIdsFts("rj01234567*"))
            assertEquals(-3.5f, dao.work("w1")!!.volumeOffsetDb, 0.001f)

            dao.putPlaylist(PlaylistEntity("p1", "睡前", 1L, 1L))
            dao.putPlaylistItems(listOf(PlaylistItemEntity("pi1", "p1", "w1", "t1", 0)))
            assertEquals(1, dao.playlistItems("p1").size)
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migratesFreshRc7V1DatabaseIdempotentlyToV2() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration-rc7-to-v2.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Create a v2 DB first, populate new columns/tables, then rewind user_version to 1 to
        // mirror a fresh v0.5.0-rc.7 install.
        val seed =
            Room.databaseBuilder(context, LibraryDatabase::class.java, dbName)
                .allowMainThreadQueries()
                .build()
        val seedDao = seed.library()
        seedDao.putSource(SourceEntity("s1", "本地", "local", "content://test"))
        seedDao.putWorks(
            listOf(
                WorkEntity(
                    id = "w1",
                    rj = "RJ999999",
                    title = "Night Rain",
                    originalTitle = "Night Rain",
                    artist = "VA",
                    originalArtist = "VA",
                    sourceId = "s1",
                    userTags = "rain",
                    volumeOffsetDb = 2.5f,
                ),
            ),
        )
        seedDao.putTracks(
            listOf(TrackEntity("t1", "w1", "Rain", "rain.mp3", "rain.mp3", 1, 30_000L)),
        )
        seedDao.putPlaylist(PlaylistEntity("p1", "Rain List", 10L, 10L))
        seedDao.putPlaylistItems(listOf(PlaylistItemEntity("pi1", "p1", "w1", "t1", 0)))
        seed.close()

        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { sqlite
            ->
            sqlite.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '49a524a50bbb4baf99a7946ee4f16737')",
            )
            sqlite.version = 1
        }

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
            val work = dao.work("w1")!!
            assertEquals("rain", work.userTags)
            assertEquals(2.5f, work.volumeOffsetDb, 0.001f)
            assertEquals(listOf("w1"), dao.searchWorkIdsFts("rain*"))
            assertEquals(listOf("p1"), dao.allPlaylists().map { it.id })
            assertEquals(listOf("pi1"), dao.playlistItems("p1").map { it.id })
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun exportedV2SchemaMigratesCleanlyToV6NormalizingRjAndPurgingDanglingProgress() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "schema-v2-to-v6.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val schemaStream =
            requireNotNull(
                javaClass.classLoader?.getResourceAsStream("app.whisp.data.LibraryDatabase/2.json"),
            )
        val root =
            Json.parseToJsonElement(schemaStream.bufferedReader().use { it.readText() }).jsonObject
        val dbObj = root.getValue("database").jsonObject
        val identityHash = dbObj.getValue("identityHash").jsonPrimitive.content
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            for (entityEl in dbObj.getValue("entities").jsonArray) {
                val entity = entityEl.jsonObject
                val tableName = entity.getValue("tableName").jsonPrimitive.content
                val sql =
                    entity
                        .getValue("createSql")
                        .jsonPrimitive
                        .content
                        .replace("\${TABLE_NAME}", tableName)
                sqlite.execSQL(sql)
                entity["indices"]?.jsonArray?.forEach { idxEl ->
                    val idxSql =
                        idxEl.jsonObject
                            .getValue("createSql")
                            .jsonPrimitive
                            .content
                            .replace("\${TABLE_NAME}", tableName)
                    sqlite.execSQL(idxSql)
                }
                entity["contentSyncTriggers"]?.jsonArray?.forEach { t ->
                    sqlite.execSQL(t.jsonPrimitive.content)
                }
            }
            dbObj["setupQueries"]?.jsonArray?.forEach { q ->
                sqlite.execSQL(q.jsonPrimitive.content)
            }
            sqlite.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, '$identityHash')",
            )
            sqlite.execSQL(
                "INSERT INTO sources VALUES('s1','Local','local','content://x','','',1,NULL)",
            )
            sqlite.execSQL(
                "INSERT INTO works VALUES('w1','rj012345','Title','Title','VA','Series1',NULL,0,10,0,'VA',NULL,'local','s1','','',0.0)",
            )
            sqlite.execSQL("INSERT INTO progress VALUES('w1','missing-track',5000,100)")
            sqlite.execSQL(
                "INSERT INTO bookmarks VALUES('b1','w1','missing-track',2000,'Bad',NULL)",
            )
            sqlite.version = 2
        }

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
            val indices = buildSet {
                migrated.openHelper.readableDatabase
                    .query("SELECT name FROM sqlite_master WHERE type = 'index'")
                    .use { cursor -> while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            assertTrue("index_progress_trackId" in indices)
            assertTrue("index_bookmarks_trackId" in indices)
            assertTrue("index_dlsite_purchases_sourceId_purchasedAt_workno" in indices)
            assertFalse("index_attachments_workId" in indices)
            val dao = migrated.library()
            assertEquals("RJ012345", dao.work("w1")?.rj)
            assertNotNull(dao.workByRj("rj012345"))
            assertNull("Dangling track progress must be purged on v3 migration", dao.progress("w1"))
            assertTrue(
                "Dangling track bookmarks must be purged on v3 migration",
                dao.allBookmarks().isEmpty(),
            )
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }
}
