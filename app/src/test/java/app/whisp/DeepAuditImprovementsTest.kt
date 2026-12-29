// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.whisp.data.*
import app.whisp.playback.WhispAudioProcessor
import app.whisp.testing.FakeClock
import app.whisp.testing.TestWhispEnv
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class DeepAuditImprovementsTest {

    @Test
    fun libraryStorePointLookupsReturnPersistedTrackStateWithoutCollector() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                env.library.dao.putSource(SourceEntity("s1", "Local", "local", "content://local"))
                env.library.dao.putWorks(
                    listOf(WorkEntity("w1", "RJ012345", "Work", "Work", "VA", sourceId = "s1")),
                )
                env.library.dao.putTracks(
                    listOf(TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L)),
                )
                env.library.rememberTrackPosition("t1", 18_500L)
                env.library.setTrackSubtitleOffset("t1", -750L)
                env.library.setTrackSubtitleSelection(
                    "t1",
                    TrackSubtitleSelection("sub-a", "sub-b"),
                )

                assertEquals(18_500L, env.library.loadSavedTrackPosition("t1"))
                assertEquals(-750L, env.library.loadSubtitleOffset("t1"))
                assertEquals(
                    TrackSubtitleSelection("sub-a", "sub-b"),
                    env.library.loadSubtitleSelection("t1"),
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun pureNumericSearchFallsBackToLikeForRjSubstrings() {
        assertNull(buildFtsQueryOrNull("012345"))
        assertNull(buildFtsQueryOrNull("12345678"))
        assertEquals("rj012345*", buildFtsQueryOrNull("RJ012345"))
    }

    @Test
    fun secretStoreGenerationPreventsClearCacheRaceRepopulation() {
        val enteredDecrypt = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val decryptCalls = AtomicInteger(0)
        val store =
            object : SecretStore() {
                override fun encrypt(value: String): String = "enc:$value"

                override fun decrypt(value: String): String {
                    val call = decryptCalls.incrementAndGet()
                    if (call == 1) {
                        enteredDecrypt.countDown()
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                    }
                    return value.removePrefix("enc:")
                }
            }
        val source = SourceEntity("s1", "NAS", "smb", "smb://nas/share/", "u", "enc:secret-pw")
        val worker = Thread { assertEquals("secret-pw", store.decryptCached(source)) }
        worker.start()
        assertTrue(enteredDecrypt.await(5, TimeUnit.SECONDS))
        store.clearCache()
        allowFinish.countDown()
        worker.join(5_000)

        // Because clearCache() ran while decrypt #1 was in flight, cache must remain empty so the
        // next decryptCached() invokes decrypt() again.
        assertEquals("secret-pw", store.decryptCached(source))
        assertEquals(2, decryptCalls.get())
    }

    @Test
    fun sourceRegistryEvictsAsmrAndSensitiveCachesOnLogoutOrLock() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                val id = env.library.addAsmrOne("ASMR", "https://api.asmr.one/", "secret-token")
                val source = env.library.dao.source(id)!!
                val firstClient = env.sources.asmrClient(source)

                env.library.logoutAsmrOne(id)
                val loggedOutSource = env.library.dao.source(id)!!
                assertTrue(loggedOutSource.secret.isEmpty())
                val secondClient = env.sources.asmrClient(loggedOutSource)
                assertNotSame(firstClient, secondClient)

                env.sources.clearSensitiveCaches()
                val thirdClient = env.sources.asmrClient(loggedOutSource)
                assertNotSame(secondClient, thirdClient)
            } finally {
                env.close()
            }
        }

    @Test
    fun removeTrackOfflineCleansAttachmentsAndCoverForActiveSourceWork() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                env.library.dao.putSource(SourceEntity("s1", "NAS", "smb", "smb://nas/share/"))
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w1",
                            rj = "RJ012345",
                            title = "Work",
                            originalTitle = "Work",
                            artist = "VA",
                            coverId = "cov1",
                            offlineAttachments = true,
                            sourceId = "s1",
                        ),
                    ),
                )
                env.library.dao.putTracks(
                    listOf(TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L)),
                )
                env.library.dao.putAttachments(
                    listOf(
                        AttachmentEntity(
                            "att1",
                            "w1",
                            "book",
                            "book.pdf",
                            "book.pdf",
                            "pdf",
                            "",
                            10,
                        ),
                        AttachmentEntity(
                            "ext1",
                            "w1",
                            "ext",
                            "ext.vtt",
                            "_external/ext.vtt",
                            "subtitle",
                            "",
                            10,
                        ),
                    ),
                )
                File(env.library.offlineDir, "t1").writeBytes(byteArrayOf(1, 2))
                File(env.library.offlineDir, "att1").writeBytes(byteArrayOf(3, 4))
                File(env.library.offlineDir, "ext1").writeBytes(byteArrayOf(5, 6))
                File(env.library.offlineDir, "cov1").writeBytes(byteArrayOf(7, 8))

                env.offline.removeTrackOffline("w1", "t1")

                assertFalse(
                    "Offline track file removed",
                    File(env.library.offlineDir, "t1").exists(),
                )
                assertFalse(
                    "Active-source offline attachment must be cleaned when last track removed",
                    File(env.library.offlineDir, "att1").exists(),
                )
                assertFalse(
                    "Active-source offline cover must be cleaned when unreferenced",
                    File(env.library.offlineDir, "cov1").exists(),
                )
                assertTrue(
                    "User-imported external subtitle must remain preserved",
                    File(env.library.offlineDir, "ext1").exists(),
                )
                assertFalse(env.library.dao.work("w1")!!.offlineAttachments)
            } finally {
                env.close()
            }
        }

    @Test
    fun removeSourcePrunesUndownloadedTracksAndDeletesAttachmentOnlyGhostWorks() {
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val env = TestWhispEnv.create(testScope)
        try {
            runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                env.library.dao.putSource(SourceEntity("s1", "NAS", "smb", "smb://nas/share/"))
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-partial",
                            rj = "RJ100001",
                            title = "Partial",
                            originalTitle = "Partial",
                            artist = "VA",
                            offlineAttachments = true,
                            sourceId = "s1",
                        ),
                        WorkEntity(
                            id = "w-ghost",
                            rj = "RJ100002",
                            title = "Ghost",
                            originalTitle = "Ghost",
                            artist = "VA",
                            offlineAttachments = true,
                            sourceId = "s1",
                        ),
                    ),
                )
                env.library.dao.putTracks(
                    listOf(
                        TrackEntity("t-off", "w-partial", "Off", "01.mp3", "01.mp3", 1, 10_000L),
                        TrackEntity("t-rem", "w-partial", "Rem", "02.mp3", "02.mp3", 2, 10_000L),
                        TrackEntity("t-ghost", "w-ghost", "G", "01.mp3", "01.mp3", 1, 10_000L),
                    ),
                )
            }
            File(env.library.offlineDir, "t-off").writeBytes(byteArrayOf(1, 2, 3))

            val daemonExecutor =
                java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                    Thread(r, "test-wm").apply { isDaemon = true }
                }
            try {
                androidx.work.WorkManager.initialize(
                    env.context,
                    androidx.work.Configuration.Builder().setExecutor(daemonExecutor).build(),
                )
            } catch (_: IllegalStateException) {}
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    runBlocking(kotlinx.coroutines.Dispatchers.IO) { env.sync.removeSource("s1") }
                } catch (t: Throwable) {
                    failure.set(t)
                } finally {
                    done.set(true)
                }
            }
            worker.start()
            val deadline = System.currentTimeMillis() + 10_000L
            while (!done.get() && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            assertTrue("removeSource timed out", done.get())
            failure.get()?.let { throw it }

            runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                assertNull(
                    "Attachment-only 0-track ghost work must be deleted",
                    env.library.dao.work("w-ghost"),
                )
                val partial = env.library.dao.details("w-partial")
                assertNotNull(partial)
                assertNull(partial!!.work.sourceId)
                assertEquals(listOf("t-off"), partial.tracks.map { it.id })
            }
        } finally {
            env.close()
        }
    }

    @Test
    fun smbAndNfsWalkSkipControlCharFilenamesLikeMacOsIcon() = runBlocking {
        val smbSource = SourceEntity("s1", "SMB", "smb", "smb://nas.example/share/")
        val smb =
            SmbClient(
                connect = { _, _, _ ->
                    object : SmbSession {
                        override fun list(path: String): List<SmbEntry> =
                            listOf(
                                SmbEntry("Icon\r", false, 0L, 0L),
                                SmbEntry("01_track.mp3", false, 1024L, 100L),
                            )

                        override fun open(path: String): RemoteReadHandle =
                            throw UnsupportedOperationException()

                        override fun close() = Unit
                    }
                },
            )
        val smbEntries = smb.walk(smbSource, "")
        assertEquals(listOf("01_track.mp3"), smbEntries.map { it.path })

        val nfsSource = SourceEntity("s2", "NFS", "nfs", "nfs://nas.example/export")
        val nfs =
            NfsClient(
                connect = {
                    object : NfsSession {
                        override fun list(path: String): List<NfsEntry> =
                            listOf(
                                NfsEntry("Icon\r", 1, 0L, 0L),
                                NfsEntry("02_track.flac", 1, 2048L, 200L),
                            )

                        override fun open(path: String): RemoteReadHandle =
                            throw UnsupportedOperationException()

                        override fun close() = Unit
                    }
                },
            )
        val nfsEntries = nfs.walk(nfsSource)
        assertEquals(listOf("02_track.flac"), nfsEntries.map { it.path })
    }

    @Test
    fun pooledFsClientDoesNotResurrectEvictedSourceOnReconnect() {
        val closedSessions = AtomicInteger(0)
        val connects = AtomicInteger(0)
        data class TestPoolKey(override val sourceId: String, val root: String) : PoolKeyWithSource
        class FakeSession : java.io.Closeable {
            private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

            override fun close() {
                if (closed.compareAndSet(false, true)) closedSessions.incrementAndGet()
            }
        }
        val pool =
            PooledFsClient<TestPoolKey, FakeSession>(
                protocol = "TEST",
                threadName = "test-pool",
                idleTimeoutMs = 60_000L,
                maxIdlePerSource = 4,
                report = {},
                openFile = { _, _ ->
                    object : RemoteReadHandle {
                        override val length: Long = 16L

                        override fun read(
                            buffer: ByteArray,
                            offset: Long,
                            bufferOffset: Int,
                            count: Int,
                        ): Int = throw IOException("connection reset")

                        override fun close() = Unit
                    }
                },
            )
        try {
            val handle =
                pool.open(TestPoolKey("s1", "root"), "file.mp3") {
                    connects.incrementAndGet()
                    FakeSession()
                }
            // Evict source before the in-flight handle encounters a reset.
            pool.evict("s1")
            try {
                handle.read(ByteArray(8), 0L, 0, 8)
                fail("Expected IOException")
            } catch (_: IOException) {
                // Expected
            } finally {
                handle.close()
            }
            assertEquals("Evicted handle must not reconnect with stale closure", 1, connects.get())
            assertEquals(1, closedSessions.get())
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun playbackCoordinatorReportErrorDoesNotDuplicateMessageAndIdleReleaseWorksWithoutController() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                env.recordedMessages.clear()
                env.playback.reportError("单次提示")
                runCurrent()
                assertEquals("单次提示", env.playback.error.value)
                assertTrue(
                    "reportError must not duplicate into messages flow",
                    env.recordedMessages.isEmpty(),
                )

                // Even with controllerFuture == null (external MediaSession start), idle release
                // returns true so PlaybackService.stopSelf() can terminate the idle service.
                assertTrue(env.playback.releaseControllerIfIdle(requireNoActiveUi = true))
            } finally {
                env.close()
            }
        }

    @Test
    fun playbackRuntimeUsesMonotonicProgressTimestampsAndClearsSmartRewindOnManualSeek() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(wallMs = 1_700_000_000_000L, elapsedMs = 10_000L)
            val env = TestWhispEnv.create(this, clock = clock)
            try {
                env.library.dao.putSource(SourceEntity("s1", "Local", "local", "content://local"))
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity("w1", "RJ1", "W1", "W1", "VA", sourceId = "s1"),
                        WorkEntity("w2", "RJ2", "W2", "W2", "VA", sourceId = "s1"),
                    ),
                )
                env.library.dao.putTracks(
                    listOf(
                        TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L),
                        TrackEntity("t2", "w2", "T2", "02.mp3", "02.mp3", 1, 60_000L),
                    ),
                )
                val item1 =
                    MediaItem.Builder()
                        .setMediaId("t1")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(android.os.Bundle().apply { putString("workId", "w1") })
                                .build(),
                        )
                        .build()
                val item2 =
                    MediaItem.Builder()
                        .setMediaId("t2")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(android.os.Bundle().apply { putString("workId", "w2") })
                                .build(),
                        )
                        .build()
                env.fakePlayer.setMediaItems(mutableListOf(item1, item2), 0, 20_000L)
                env.fakePlayer.prepare()
                env.fakePlayer.play()
                runCurrent()

                // Pause for 10 minutes, then manually seek to 40s and resume: smart-rewind must NOT
                // jump back to 37s because the user explicitly sought while paused.
                env.fakePlayer.pause()
                runCurrent()
                clock.advanceBy(600_000L)
                env.fakePlayer.seekTo(40_000L)
                runCurrent()
                env.fakePlayer.play()
                runCurrent()
                assertEquals(40_000L, env.fakePlayer.currentPosition)

                // Transition to work 2 at the exact same wall-clock ms: work 2 must get a strictly
                // larger updatedAt than work 1.
                env.fakePlayer.seekTo(1, 5_000L)
                runCurrent()
                env.library.flushPlaybackProgress()
                val p1 = env.library.progress("w1")!!
                val p2 = env.library.progress("w2")!!
                assertTrue(
                    "New work updatedAt (${p2.updatedAt}) must exceed old work (${p1.updatedAt})",
                    p2.updatedAt > p1.updatedAt,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun whispAudioProcessorHandlesExtremeFloatMonoAndTierSwitchWithoutPoisoning() {
        val processor = WhispAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.monoAudio = true
        processor.highPassFilter = true
        processor.nightDynamics = true
        processor.nightDynamicsStrength = 1

        val input =
            ByteBuffer.allocateDirect(8 * 8).order(ByteOrder.nativeOrder()).apply {
                putFloat(Float.MAX_VALUE)
                putFloat(Float.MAX_VALUE)
                putFloat(-Float.MAX_VALUE)
                putFloat(-Float.MAX_VALUE)
                repeat(6) {
                    putFloat(0.2f)
                    putFloat(-0.2f)
                }
                flip()
            }
        processor.queueInput(input)
        val out = processor.output
        while (out.hasRemaining()) {
            assertTrue(out.float.isFinite())
        }

        // Switching nightDynamicsStrength while active should stay finite and valid.
        processor.nightDynamicsStrength = 3
        val input2 =
            ByteBuffer.allocateDirect(8 * 8).order(ByteOrder.nativeOrder()).apply {
                repeat(8) {
                    putFloat(0.15f)
                    putFloat(0.15f)
                }
                flip()
            }
        processor.queueInput(input2)
        val out2 = processor.output
        while (out2.hasRemaining()) {
            assertTrue(out2.float.isFinite())
        }
    }

    @Test
    fun backupRestoreAvoidsBookmarkCollisionAndDuplicatePlaylistItemIdCollision() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                env.library.dao.putSource(SourceEntity("s1", "Local", "local", "content://local"))
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity("w1", "RJ100", "Title 1", "Title 1", "VA", sourceId = "s1"),
                        WorkEntity("w2", "RJ200", "Title 2", "Title 2", "VA", sourceId = "s1"),
                    ),
                )
                env.library.dao.putTracks(
                    listOf(
                        TrackEntity("t1", "w1", "T1", "01.mp3", "01.mp3", 1, 60_000L),
                        TrackEntity("t2", "w2", "T2", "01.mp3", "01.mp3", 1, 60_000L),
                    ),
                )
                // Existing bookmark owned by w1 with id="shared-bm".
                env.library.saveBookmark(BookmarkEntity("shared-bm", "w1", "t1", 1000L, "Original"))

                val snapshot =
                    WhispBackupSnapshot(
                        works =
                            listOf(
                                BackupWorkCustomization(
                                    workId = "w1",
                                    rj = "RJ100",
                                    title = "Title 1",
                                    originalTitle = "Title 1",
                                    artist = "VA",
                                    originalArtist = "VA",
                                    favorite = false,
                                ),
                            ),
                        bookmarks =
                            listOf(
                                BackupBookmark(
                                    id = "shared-bm",
                                    workId = "w2",
                                    rj = "RJ200",
                                    trackId = "t2",
                                    positionMs = 5000L,
                                    title = "Imported on w2",
                                ),
                            ),
                        playlists =
                            listOf(
                                BackupPlaylist(
                                    id = "pl1",
                                    name = "Clips",
                                    items =
                                        listOf(
                                            BackupPlaylistItem(
                                                id = "",
                                                workId = "w1",
                                                trackId = "t1",
                                                position = 0,
                                                startMs = 1000L,
                                                endMs = 2000L,
                                            ),
                                            BackupPlaylistItem(
                                                id = "",
                                                workId = "w1",
                                                trackId = "t1",
                                                position = 0,
                                                startMs = 1000L,
                                                endMs = 2000L,
                                            ),
                                        ),
                                ),
                            ),
                    )
                val summary = LibraryBackup.importSnapshot(snapshot, env.library, env.settings)

                // w1 had no actual diff so restoredWorks must be 0.
                assertEquals(0, summary.restoredWorks)
                // Original w1 bookmark must NOT be overwritten by w2's bookmark.
                assertEquals(2, env.library.dao.allBookmarks().size)
                assertEquals(
                    "w1",
                    env.library.dao.allBookmarks().first { it.id == "shared-bm" }.workId,
                )
                // Both duplicate playlist items with empty id must be preserved with distinct IDs.
                assertEquals(2, env.library.dao.playlistItems("pl1").size)
            } finally {
                env.close()
            }
        }

    @Test
    fun extraFolderIsConsistentlyMarkedBonusAcrossIndexerAndSections() {
        val entries =
            listOf(
                FileEntry("RJ012345 Work/Main/01.mp3", "content://1", false, 100L),
                FileEntry("RJ012345 Work/Extra/02.mp3", "content://2", false, 100L),
            )
        val indexed = LibraryIndexer.index(entries, "s1")
        val mainTrack = indexed.tracks.first { it.fileName == "01.mp3" }
        val extraTrack = indexed.tracks.first { it.fileName == "02.mp3" }
        assertFalse(mainTrack.bonus)
        assertTrue(extraTrack.bonus)
    }
}
