// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.paging.PagingSource
import androidx.room.Room
import app.whisp.data.*
import app.whisp.playback.AbLoopController
import app.whisp.playback.LoopMessageScheduler
import app.whisp.playback.SleepTimerController
import app.whisp.playback.WhispAudioProcessor
import app.whisp.system.ExternalIntentParser
import app.whisp.system.ExternalLaunchAction
import app.whisp.testing.FakeClock
import app.whisp.testing.FakePlayer
import app.whisp.testing.FakeSleepAlarmScheduler
import app.whisp.testing.TestWhispEnv
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class AuditImprovementsRegressionTest {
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

            // LIKE escaping treats '%' and '_' as literals instead of wildcards.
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
    fun webDavInsideRootAcceptsLowercasePercentEncodedNonAsciiPaths() {
        val root = "https://dav.example/音声/库/".toHttpUrl()
        val lowercaseHref = root.resolve("/%e9%9f%b3%e5%a3%b0/%e5%ba%93/RJ000001/01.mp3")!!
        assertTrue(
            "Lowercase %xx server href must remain inside non-ASCII WebDAV root",
            WebDavClient.insideRoot(lowercaseHref, root),
        )
        val outside = root.resolve("/%e9%9f%b3%e5%a3%b0/other/01.mp3")!!
        assertFalse(WebDavClient.insideRoot(outside, root))
    }

    @Test
    fun lrcParserHandlesHourTimestampsAbove60Minutes() {
        val lrc =
            """
            [00:59:58.50]Almost one hour
            [01:02:03.25]Past one hour
            [01:02:10.00]
            """
                .trimIndent()
        val cues = SubtitleTimeline.lrc(lrc)
        assertEquals(2, cues.size)
        assertEquals(3_598_500L, cues[0].startMs)
        assertEquals(3_723_250L, cues[1].startMs)
        assertEquals(3_730_000L, cues[1].endMs)
        assertEquals("Past one hour", cues[1].text)
    }

    @Test
    fun dlsiteFileTreeDisambiguatesDuplicateFilenamesWithoutCrashing() {
        val fixture =
            """{
              "tree":[{"type":"folder","name":"本編","children":[
                {"type":"file","name":"01.wav","hashname":"a1"},
                {"type":"file","name":"01.wav","hashname":"a2"}
              ]}],
              "playfile":{
                "a1":{"type":"audio","audio":{"optimized":{"name":"audio1.mp3","duration":10.0,"length":1000}}},
                "a2":{"type":"audio","audio":{"optimized":{"name":"audio2.mp3","duration":12.0,"length":1200}}}
              }
            }"""
        val indexed =
            DlsiteFileTree.index(
                DlsiteOwnedWork("RJ00000009", "Duplicate Test"),
                "acc-1",
                Json.parseToJsonElement(fixture).jsonObject,
            )
        assertEquals(2, indexed.tracks.size)
        assertEquals(2, indexed.tracks.map { it.relativePath }.distinct().size)
    }

    @Test
    fun whispAudioProcessorSanitizesNonFiniteFloatsAndSupportsMultichannelSwap() {
        val processor = WhispAudioProcessor()
        val floatStereo = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(floatStereo, processor.configure(floatStereo))
        processor.nightDynamics = true
        processor.highPassFilter = true
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val bad =
            ByteBuffer.allocateDirect(4 * 2 * 4).order(ByteOrder.nativeOrder()).apply {
                putFloat(Float.NaN)
                putFloat(Float.POSITIVE_INFINITY)
                putFloat(Float.NEGATIVE_INFINITY)
                putFloat(0.25f)
                putFloat(0.1f)
                putFloat(-0.1f)
                putFloat(0.05f)
                putFloat(-0.05f)
                flip()
            }
        processor.queueInput(bad)
        val out = processor.output
        while (out.remaining() >= 4) {
            val s = out.float
            assertTrue("Expected finite DSP sample, got $s", s.isFinite())
        }

        // Multichannel (4ch) swap + balance affects FL/FR without crashing.
        val quad = AudioProcessor.AudioFormat(44100, 4, C.ENCODING_PCM_16BIT)
        assertEquals(quad, processor.configure(quad))
        processor.nightDynamics = false
        processor.highPassFilter = false
        processor.swapChannels = true
        processor.stereoBalance = 0f
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val quadIn =
            ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).apply {
                putShort(1000)
                putShort(2000)
                putShort(3000)
                putShort(4000)
                flip()
            }
        processor.queueInput(quadIn)
        val quadOut = processor.output
        assertEquals(2000, quadOut.short.toInt())
        assertEquals(1000, quadOut.short.toInt())
        assertEquals(3000, quadOut.short.toInt())
        assertEquals(4000, quadOut.short.toInt())
    }

    @Test
    fun externalLaunchActionBundleRoundTripsAllVariants() {
        val cases =
            listOf(
                ExternalLaunchAction.OpenPlayer,
                ExternalLaunchAction.OpenStorage,
                ExternalLaunchAction.StartSleepTimer(45),
                ExternalLaunchAction.OpenWorkCode("RJ01234567", 1234567L),
                ExternalLaunchAction.SearchQuery("whisper"),
                ExternalLaunchAction.PlayExternalMedia(
                    Uri.parse("content://example/track.mp3"),
                    "audio/mpeg",
                ),
            )
        for (action in cases) {
            val bundle = Bundle()
            ExternalIntentParser.saveToBundle(action, bundle, "pending")
            val restored = ExternalIntentParser.restoreFromBundle(bundle, "pending")
            assertEquals(action, restored)
        }
    }

    @Test
    fun rapidPauseDuringSoftResumeFadeDoesNotPermanentlyMutePlayback() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                env.settings.update { it.copy(softFadePause = true, volumeGain = 0.8f) }
                runCurrent()
                env.fakePlayer.setMediaItems(
                    mutableListOf(MediaItem.Builder().setMediaId("t1").build()),
                    0,
                    0L,
                )
                env.fakePlayer.prepare()

                // Rapidly toggle play -> pause mid-fade 4 times.
                repeat(4) {
                    env.fakePlayer.play()
                    runCurrent()
                    advanceTimeBy(24L)
                    runCurrent()
                    env.fakePlayer.pause()
                    runCurrent()
                }
                // Final play completes fade and restores configured 0.8f gain cleanly.
                env.fakePlayer.play()
                runCurrent()
                advanceTimeBy(300L)
                runCurrent()
                assertEquals(0.8f, env.fakePlayer.volume, 0.02f)
            } finally {
                env.close()
            }
        }

    @Test
    fun sleepTimerIgnoresPrematureWakeAndReschedulesAlarm() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 10_000L)
            val alarm = FakeSleepAlarmScheduler(allowAlarm = true)
            var expired = false
            val controller =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = { expired = true },
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = alarm,
                )
            controller.register()
            controller.setMinutes(30)
            // Fire a stale/premature alarm right after setting a 30-minute timer.
            alarm.fireWake()
            runCurrent()
            assertFalse("Premature wake must not enter fading", controller.fading)
            assertFalse("Premature wake must not expire timer", expired)
            assertNotNull("Alarm must be rescheduled for real deadline", alarm.scheduledTriggerMs)
            controller.release()
        }

    @Test
    fun abLoopReschedulesPlayerMessageWhenQueueIndexShifts() {
        val player = FakePlayer()
        val scheduledIndices = mutableListOf<Int>()
        val scheduler =
            object : LoopMessageScheduler {
                override fun scheduleAt(
                    windowIndex: Int,
                    positionMs: Long,
                    onReached: () -> Unit,
                ): () -> Unit {
                    scheduledIndices += windowIndex
                    return {}
                }
            }
        val loop = AbLoopController(player, scheduler) {}
        player.setMediaItems(
            mutableListOf(
                MediaItem.Builder().setMediaId("t1").build(),
                MediaItem.Builder().setMediaId("t2").build(),
            ),
            1,
            1_000L,
        )
        player.setTrackDuration("t2", 60_000L)
        loop.set(1_000L, 5_000L)
        assertEquals(listOf(1), scheduledIndices)

        // Remove preceding item t1 -> t2 moves from index 1 to index 0 while staying active.
        player.removeMediaItem(0)
        loop.onTimelineChanged()
        assertEquals(listOf(1, 0), scheduledIndices)
    }

    @Test
    fun exportedV2SchemaMigratesCleanlyToV3NormalizingRjAndPurgingDanglingProgress() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "schema-v2-to-v3.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val schemaStream =
            requireNotNull(
                javaClass.classLoader?.getResourceAsStream(
                    "app.whisp.data.LibraryDatabase/2.json",
                ),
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
            sqlite.execSQL(
                "INSERT INTO progress VALUES('w1','missing-track',5000,100)",
            )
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

    @Test
    fun backupRestorePreservesNewerTrackStateAndReplacesPlaylistItemsCleanly() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val src = SourceEntity("s1", "Local", "local", "content://local")
                val work = WorkEntity("w1", "RJ000777", "Work", "Work", sourceId = "s1")
                val t1 = TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L)
                val t2 = TrackEntity("t2", "w1", "T2", "02.mp3", "02.mp3", 2, 60_000L)
                env.library.dao.putSource(src)
                env.library.dao.putWorks(listOf(work))
                env.library.dao.putTracks(listOf(t1, t2))

                // Newer local track state (updatedAt = 5000).
                env.library.dao.upsertTrackStateIfValid("t1", 40_000L, 500L, null, null, 5000L)
                // Existing playlist with stale item pi-stale.
                env.library.dao.putPlaylist(PlaylistEntity("pl1", "Old", 1L, 1L))
                env.library.dao.putPlaylistItems(
                    listOf(PlaylistItemEntity("pi-stale", "pl1", "w1", "t2", 0)),
                )

                val olderBackup =
                    WhispBackupSnapshot(
                        version = 2,
                        trackStates =
                            listOf(
                                BackupTrackState(
                                    workId = "w1",
                                    rj = "RJ000777",
                                    trackId = "t1",
                                    trackRelativePath = "01.mp3",
                                    positionMs = 10_000L,
                                    subtitleOffsetMs = -200L,
                                    updatedAt = 1000L,
                                ),
                            ),
                        playlists =
                            listOf(
                                BackupPlaylist(
                                    id = "pl1",
                                    name = "Restored",
                                    items =
                                        listOf(
                                            BackupPlaylistItem(
                                                id = "pi-new",
                                                workId = "w1",
                                                rj = "RJ000777",
                                                trackId = "t1",
                                                trackRelativePath = "01.mp3",
                                                position = 5,
                                            ),
                                        ),
                                ),
                            ),
                    )
                LibraryBackup.importSnapshot(olderBackup, env.library, env.settings)
                val state = env.library.dao.trackState("t1")!!
                assertEquals(40_000L, state.positionMs)
                assertEquals(500L, state.subtitleOffsetMs)

                val items = env.library.dao.playlistItems("pl1")
                assertEquals(listOf("pi-new"), items.map { it.id })
                assertEquals(listOf(0), items.map { it.position })
            } finally {
                env.close()
            }
        }

    @Test
    fun trackStatePartialUpsertMergesFieldsWithoutUpsertSyntaxAndSkipsMissingTracks() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val dao = env.library.dao
                dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
                dao.putWorks(
                    listOf(WorkEntity("w1", "RJ000888", "W", "W", "VA", "VA", sourceId = "s1")),
                )
                dao.putTracks(
                    listOf(
                        TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L),
                    ),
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
    fun backupRestoreIsFavoriteIdempotentAndRemapsSleepAnchor() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val dao = env.library.dao
                dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
                dao.putWorks(
                    listOf(
                        WorkEntity("w-local", "RJ000999", "W", "W", "VA", "VA", sourceId = "s1"),
                    ),
                )
                dao.putTracks(
                    listOf(
                        TrackEntity("t-local", "w-local", "T1", "01.mp3", "01.mp3", 1, 60_000L),
                    ),
                )
                val snapshot =
                    WhispBackupSnapshot(
                        version = 2,
                        exportedAt = 5000L,
                        settings =
                            Settings(
                                playbackSpeed = Float.NaN,
                                volumeGain = Float.POSITIVE_INFINITY,
                            ),
                        sleepStartAnchor =
                            PersistedSleepAnchor("w-local", "t-local", 9_000L, 5000L),
                        works =
                            listOf(
                                BackupWorkCustomization(
                                    workId = "w-local",
                                    rj = "RJ000999",
                                    title = "W",
                                    originalTitle = "W",
                                    artist = "VA",
                                    originalArtist = "VA",
                                    favorite = true,
                                ),
                                BackupWorkCustomization(
                                    workId = "other-device-id",
                                    rj = "RJ000999",
                                    title = "W",
                                    originalTitle = "W",
                                    artist = "VA",
                                    originalArtist = "VA",
                                    favorite = true,
                                ),
                            ),
                    )
                LibraryBackup.importSnapshot(snapshot, env.library, env.settings)
                assertTrue(
                    "Duplicate backup entries for the same work must never toggle favorite off",
                    dao.work("w-local")!!.favorite,
                )
                assertEquals("w-local", env.settings.currentSleepStartAnchor()?.workId)
                val normalized = env.settings.settings.value.normalized()
                assertEquals(1f, normalized.playbackSpeed, 0.001f)
                assertEquals(1f, normalized.volumeGain, 0.001f)
            } finally {
                env.close()
            }
        }

    @Test
    fun securityHardeningBlocksScoBypassLegacyHideRecentsNonFiniteAndRedirectedLogin() =
        runBlocking {
            // 1. Bluetooth SCO (smartwatch HFP) must not disable built-in speaker guard.
            val scoOnly =
                app.whisp.system.AudioDeviceMonitor.resolveSnapshot(
                    listOf(
                        app.whisp.system.AudioDeviceDescriptor(
                            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                            "SmartWatch",
                        ),
                    ),
                )
            assertTrue(scoOnly.isBuiltInSpeakerOnly)

            // 2. API 28-32 hideRecents enforces FLAG_SECURE.
            val legacyPrivacy =
                app.whisp.ui.WindowExperiencePolicy.resolveActivity(
                    app.whisp.ui.WindowExperiencePolicy.ActivityInput(
                        sdkInt = 31,
                        activityResumed = true,
                        appLockEnabled = false,
                        appLocked = false,
                        hideRecents = true,
                        hideArtwork = false,
                        hasVideo = false,
                        videoPlaying = false,
                        audioOnly = false,
                        videoOutputActive = false,
                    ),
                )
            assertTrue(legacyPrivacy.flagSecure)

            // 3. WhispAudioProcessor rejects invalid zero channel/sampleRate formats.
            val dsp = WhispAudioProcessor()
            assertEquals(
                AudioProcessor.AudioFormat.NOT_SET,
                dsp.configure(AudioProcessor.AudioFormat(44_100, 0, C.ENCODING_PCM_16BIT)),
            )
            assertEquals(
                AudioProcessor.AudioFormat.NOT_SET,
                dsp.configure(AudioProcessor.AudioFormat(0, 2, C.ENCODING_PCM_16BIT)),
            )

            // 4. ExternalIntentParser handles trailing slash and non-ASCII numeral locales.
            val originalLocale = java.util.Locale.getDefault()
            try {
                java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
                val action =
                    ExternalIntentParser.parseTextPayload("https://asmr.one/work/123456/")
                        as ExternalLaunchAction.OpenWorkCode
                assertEquals("RJ123456", action.code)
                assertEquals(123456L, action.asmrId)
            } finally {
                java.util.Locale.setDefault(originalLocale)
            }

            // 5. SubtitleTimeline rejects NaN/Infinity timestamps.
            assertTrue(SubtitleTimeline.lrc("[00:NaN]bad\n[00:Infinity]bad").isEmpty())

            // 6. AsmrOneClient.login and decode() both refuse 307 redirects so credentials/headers
            // cannot be forwarded to third-party origins.
            mockwebserver3.MockWebServer().use { server ->
                server.start()
                server.enqueue(
                    mockwebserver3.MockResponse.Builder()
                        .code(307)
                        .addHeader("Location", "https://attacker.example/steal")
                        .build(),
                )
                server.enqueue(
                    mockwebserver3.MockResponse.Builder()
                        .code(307)
                        .addHeader("Location", "https://attacker.example/steal")
                        .build(),
                )
                val client = AsmrOneClient(okhttp3.OkHttpClient(), server.url("/"), "secret-token")
                try {
                    client.login("user", "secret")
                    fail("Login must refuse HTTP 307 redirects")
                } catch (_: java.io.IOException) {}
                try {
                    client.verifySession()
                    fail("GET API decode() must refuse HTTP 307 redirects")
                } catch (_: java.io.IOException) {}
            }
        }

    @Test
    fun progressWriterAllowsSamePositionRetryAfterMaxConsecutiveFailures() =
        runTest(StandardTestDispatcher()) {
            var remainingFailures = 5
            var written: ProgressEntity? = null
            val writer =
                ProgressWriter(
                    scope = backgroundScope,
                    write = { entity ->
                        if (remainingFailures > 0) {
                            remainingFailures--
                            throw java.io.IOException("transient db lock")
                        }
                        written = entity
                    },
                )
            val progress = ProgressEntity("w1", "t1", 42_000L, 100L)
            writer.save(progress)
            repeat(5) {
                assertTrue(runCatching { writer.flush() }.isFailure)
            }
            assertNull(written)
            // After 5 failures dropped the entry, a subsequent save of the exact same position must
            // NOT be suppressed by a stale `latest`.
            writer.saveImmediate(progress)
            writer.flush()
            assertEquals(progress, written)
        }

    @Test
    fun dlsiteSessionSkipsRedundantCallbackAndSleepTimerReconcilesAfterDoze() =
        runTest(StandardTestDispatcher()) {
            var callbackCount = 0
            val session = DlsiteSession("[]") { callbackCount++ }
            val url = "https://play.dlsite.com/api/me".toHttpUrl()
            val cookie =
                okhttp3.Cookie.Builder()
                    .name("sid")
                    .value("abc")
                    .domain("dlsite.com")
                    .path("/")
                    .expiresAt(System.currentTimeMillis() + 3_600_000L)
                    .build()
            session.saveFromResponse(url, listOf(cookie))
            assertEquals(1, callbackCount)
            // Identical Set-Cookie must not trigger redundant Keystore encryption & Room writes.
            session.saveFromResponse(url, listOf(cookie))
            assertEquals(1, callbackCount)

            // SleepTimerController.reconcileOnResume() expires promptly if elapsedRealtime passed
            // while paused in Doze on the coroutine fallback path.
            val clock = FakeClock(elapsedMs = 1_000L)
            var expired = false
            val timer =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = { expired = true },
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = null,
                )
            timer.setMinutes(1)
            assertFalse(expired)
            clock.advanceBy(65_000L)
            timer.reconcileOnResume()
            assertTrue(expired)
        }

    @Test
    fun settingsPrivateExternalMetadataAndStaleOrphanCacheClearedOnStartup() =
        runTest(StandardTestDispatcher()) {
            assertFalse(
                Settings(hideArtwork = false, appLockEnabled = false).isPrivateExternalMetadata,
            )
            assertTrue(
                Settings(hideArtwork = true, appLockEnabled = false).isPrivateExternalMetadata,
            )
            assertTrue(
                Settings(hideArtwork = false, appLockEnabled = true).isPrivateExternalMetadata,
            )

            val env = TestWhispEnv.create(backgroundScope)
            try {
                // Simulate a stale orphan_offline_cache row left over from a prior process session.
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-stale-orphan",
                            rj = null,
                            title = "Stale Orphan",
                            originalTitle = "Stale Orphan",
                            artist = "",
                            sourceId = null,
                            offlineAttachments = false,
                        ),
                    ),
                )
                env.library.dao.putOrphanOfflineCache(
                    listOf(OrphanOfflineCacheEntity("w-stale-orphan")),
                )
                val count = env.library.visibleWorkCount.first()
                assertEquals(
                    "First query after startup must clear stale orphan_offline_cache rows",
                    0,
                    count,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun pooledFsClientNeverRepoolsClosedOrBrokenSession() {
        var nextId = 0
        val created = mutableListOf<Int>()
        val closed = mutableSetOf<Int>()
        data class FakeKey(override val sourceId: String) : PoolKeyWithSource
        class FakeSession(val id: Int) : PoolableSession {
            override val isAlive: Boolean
                get() = id !in closed

            override fun close() {
                closed += id
            }
        }
        val pool =
            PooledFsClient<FakeKey, FakeSession>(
                protocol = "SMB",
                threadName = "test-pool",
                idleTimeoutMs = 60_000L,
                maxIdlePerSource = 2,
                report = {},
                openFile = { session, _ ->
                    object : RemoteReadHandle {
                        override val length: Long = 16L

                        override fun read(
                            buffer: ByteArray,
                            offset: Long,
                            bufferOffset: Int,
                            count: Int,
                        ): Int {
                            if (session.id == 1) throw java.io.IOException("reset")
                            return 4
                        }

                        override fun close() = Unit
                    }
                },
            )
        val key = FakeKey("s1")
        // Open handle with session #1, force read failure where reconnect also fails, then close.
        var connectCalls = 0
        val handle =
            pool.open(key, "a.mp3") {
                connectCalls++
                if (connectCalls == 1) {
                    val id = ++nextId
                    created += id
                    FakeSession(id)
                } else {
                    throw java.io.IOException("offline")
                }
            }
        try {
            handle.read(ByteArray(4), 0L, 0, 4)
            fail("Expected read failure")
        } catch (_: java.io.IOException) {}
        handle.close()
        assertTrue("Broken session #1 must be closed", 1 in closed)

        // Subsequent open must allocate a fresh session #2, never reusing closed session #1.
        val handle2 =
            pool.open(key, "a.mp3") {
                val id = ++nextId
                created += id
                FakeSession(id)
            }
        assertEquals(4, handle2.read(ByteArray(4), 0L, 0, 4))
        handle2.close()
        assertEquals(listOf(1, 2), created)
        pool.closeIdle()
    }
}
