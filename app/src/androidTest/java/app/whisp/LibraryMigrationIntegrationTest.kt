// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.whisp.data.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryMigrationIntegrationTest {
    @get:Rule
    val migrationHelper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            LibraryDatabase::class.java,
        )

    @Test
    fun migrateV1ToV2ToV3PreservesDataAndSupportsFtsAndTrackState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".smoketest"))
        val name = "v1-to-v3-migration-test.db"
        context.deleteDatabase(name)
        migrationHelper.createDatabase(name, 1).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, name, kind, root, username, secret, lastScan, error) " +
                    "VALUES ('s1', '本地', 'local', 'content://test', '', '', 0, NULL)",
            )
            db.execSQL(
                "INSERT INTO works (id, rj, title, originalTitle, artist, originalArtist, series, " +
                    "coverId, coverUrl, sourceId, addedAt, favorite, offlineAttachments, searchMetadata) " +
                    "VALUES ('w1', 'RJ00000001', 'Whisper Demo', 'Whisper Demo', 'Demo VA', 'Demo VA', " +
                    "NULL, NULL, NULL, 's1', 100, 1, 1, '')",
            )
            db.execSQL(
                "INSERT INTO tracks (id, workId, title, fileName, relativePath, `order`, durationMs, " +
                    "uri, size, subtitleId, scriptId) " +
                    "VALUES ('t1', 'w1', 'Intro', '01_intro.wav', '01_intro.wav', 1, 40000, " +
                    "'content://test/01_intro.wav', 1024, NULL, NULL)",
            )
            db.execSQL(
                "INSERT INTO progress (workId, trackId, positionMs, updatedAt) " +
                    "VALUES ('w1', 't1', 10000, 123)",
            )
            db.execSQL(
                "INSERT INTO bookmarks (id, workId, trackId, positionMs, title) " +
                    "VALUES ('b1', 'w1', 't1', 2000, '示例书签')",
            )
        }
        migrationHelper
            .runMigrationsAndValidate(
                name,
                6,
                true,
                LibraryDatabase.MIGRATION_1_2,
                LibraryDatabase.MIGRATION_2_3,
                LibraryDatabase.MIGRATION_3_4,
                LibraryDatabase.MIGRATION_4_5,
                LibraryDatabase.MIGRATION_5_6,
            )
            .close()
        val database =
            Room.databaseBuilder(context, LibraryDatabase::class.java, name)
                .addMigrations(
                    LibraryDatabase.MIGRATION_1_2,
                    LibraryDatabase.MIGRATION_2_3,
                    LibraryDatabase.MIGRATION_3_4,
                    LibraryDatabase.MIGRATION_4_5,
                    LibraryDatabase.MIGRATION_5_6,
                )
                .build()
        try {
            val dao = database.library()
            assertEquals(6, database.openHelper.readableDatabase.version)
            assertEquals("Whisper Demo", dao.work("w1")?.title)
            assertEquals(listOf("w1"), dao.searchWorkIdsFts("whisper*"))
            dao.upsertTrackPosition("t1", 10_000L, 123L)
            dao.upsertTrackSubtitleOffset("t1", 500L, 124L)
            val summary = dao.observeWorkProgressSummaries().first().single()
            assertEquals(0.25f, summary.fraction()!!, 0.001f)
            assertEquals(500L, dao.trackState("t1")?.subtitleOffsetMs)

            dao.deleteWork("w1")
            assertNull(dao.trackState("t1"))
        } finally {
            database.close()
        }
        context.deleteDatabase(name)
        Unit
    }
}
