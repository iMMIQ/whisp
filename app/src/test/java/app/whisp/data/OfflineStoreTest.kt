// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import app.whisp.testing.TestWhispEnv
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OfflineStoreTest {
    @Test
    fun pointLookupsReturnPersistedTrackStateWithoutCollector() =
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

                assertFalse(File(env.library.offlineDir, "t1").exists())
                assertFalse(File(env.library.offlineDir, "att1").exists())
                assertFalse(File(env.library.offlineDir, "cov1").exists())
                assertTrue(File(env.library.offlineDir, "ext1").exists())
                assertFalse(env.library.dao.work("w1")!!.offlineAttachments)
            } finally {
                env.close()
            }
        }

    @Test
    fun removeSourcePrunesUndownloadedTracksAndDeletesAttachmentOnlyGhostWorks() {
        val testScope = CoroutineScope(Dispatchers.IO)
        val env = TestWhispEnv.create(testScope)
        try {
            runBlocking(Dispatchers.IO) {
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
                    runBlocking(Dispatchers.IO) { env.sync.removeSource("s1") }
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

            runBlocking(Dispatchers.IO) {
                assertNull(env.library.dao.work("w-ghost"))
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
    fun downloadWorkRejectsDeletedAndDetachedWorksAndFullyOfflineWorkIdsReflectsRealCompletion() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val dao = env.library.dao
                dao.putSource(SourceEntity("s1", "NAS", "smb", "smb://nas/share/"))
                dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-partial",
                            rj = "RJ200001",
                            title = "Partial",
                            originalTitle = "Partial",
                            offlineAttachments = true,
                            sourceId = "s1",
                        ),
                        WorkEntity(
                            id = "w-full",
                            rj = "RJ200002",
                            title = "Full",
                            originalTitle = "Full",
                            offlineAttachments = true,
                            sourceId = "s1",
                        ),
                        WorkEntity(
                            id = "w-orphan",
                            rj = "RJ200003",
                            title = "Orphan",
                            originalTitle = "Orphan",
                            offlineAttachments = false,
                            sourceId = null,
                        ),
                    ),
                )
                dao.putTracks(
                    listOf(
                        TrackEntity("t-p1", "w-partial", "T1", "01.mp3", "01.mp3", 1, 10_000L),
                        TrackEntity("t-p2", "w-partial", "T2", "02.mp3", "02.mp3", 2, 10_000L),
                        TrackEntity("t-f1", "w-full", "T1", "01.mp3", "01.mp3", 1, 10_000L),
                        TrackEntity("t-o1", "w-orphan", "T1", "01.mp3", "01.mp3", 1, 10_000L),
                    ),
                )

                // Missing work must throw instead of silently returning success.
                try {
                    env.offline.downloadWork("w-missing")
                    fail("downloadWork must throw when work does not exist")
                } catch (_: IllegalStateException) {}

                // Detached orphan work (sourceId == null) must throw instead of enqueuing
                // attachments.
                try {
                    env.offline.downloadWork("w-orphan")
                    fail("downloadWork must throw for detached orphan work without source")
                } catch (_: IllegalArgumentException) {}
                try {
                    env.offline.retryAttachments("w-orphan")
                    fail("retryAttachments must throw for detached orphan work without source")
                } catch (_: IllegalArgumentException) {}
                try {
                    env.offline.retryAttachments("w-missing")
                    fail("retryAttachments must throw when work does not exist")
                } catch (_: IllegalStateException) {}

                // Mark only 1 of 2 tracks for w-partial, all tracks for w-full and w-orphan.
                env.media.completedDownloads.value = setOf("t-p1", "t-f1", "t-o1")
                val collected = mutableListOf<Set<String>>()
                val collectJob =
                    backgroundScope.launch(Dispatchers.Unconfined) {
                        env.library.fullyOfflineWorkIds.collect { collected += it }
                    }
                val deadline = System.currentTimeMillis() + 3_000L
                while (
                    "w-full" !in env.library.fullyOfflineWorkIds.value &&
                        System.currentTimeMillis() < deadline
                ) {
                    runCurrent()
                    Thread.sleep(10)
                }
                val offlineReady = env.library.fullyOfflineWorkIds.value
                assertFalse(
                    "Partial work with offlineAttachments=true must not be marked fully offline",
                    "w-partial" in offlineReady,
                )
                assertTrue("Fully downloaded work must be marked offline", "w-full" in offlineReady)
                assertTrue(
                    "Detached orphan work with all surviving tracks offline must be marked offline",
                    "w-orphan" in offlineReady,
                )
                collectJob.cancel()
            } finally {
                env.close()
            }
        }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun pendingDownloadOpsSurviveDuplicateRemovalsAndRestartingTransitionsWithoutLeaking() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val daemonExecutor =
                    java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                        Thread(r, "test-wm-ops").apply { isDaemon = true }
                    }
                try {
                    androidx.work.WorkManager.initialize(
                        env.context,
                        androidx.work.Configuration.Builder().setExecutor(daemonExecutor).build(),
                    )
                } catch (_: IllegalStateException) {}
                env.library.dao.putSource(SourceEntity("s1", "NAS", "smb", "smb://nas/share/"))
                env.library.dao.putWorks(
                    listOf(WorkEntity("w-r", "RJ999999", "W", "W", sourceId = "s1")),
                )
                env.library.dao.putTracks(
                    listOf(
                        TrackEntity(
                            "t-dup",
                            "w-r",
                            "T0",
                            "00.mp3",
                            "00.mp3",
                            0,
                            10_000L,
                            uri = "https://example.invalid/00.mp3",
                        ),
                        TrackEntity(
                            "t-restart",
                            "w-r",
                            "T1",
                            "01.mp3",
                            "01.mp3",
                            1,
                            10_000L,
                            uri = "https://example.invalid/01.mp3",
                        ),
                    ),
                )

                // Path B: duplicate removeTrackDownload calls while a download is pending/stored
                // must collapse idempotently and clear on a single onDownloadRemoved callback.
                env.offline.downloadTracks("w-r", listOf("t-dup"))
                assertTrue("t-dup" in env.offline.pendingAddedSnapshot())
                env.offline.removeTrackDownload("t-dup")
                env.offline.removeTrackDownload("t-dup")
                assertTrue("t-dup" in env.offline.pendingRemovedSnapshot())
                env.offline.onDownloadRemoved("t-dup")
                assertFalse(
                    "Single onDownloadRemoved must clear duplicate remove requests",
                    "t-dup" in env.offline.pendingRemovedSnapshot(),
                )

                // Path A: remove -> re-add transitions STATE_REMOVING -> STATE_RESTARTING without
                // ever firing onDownloadRemoved; onDownloadChanged(STATE_RESTARTING) must clear
                // pendingAdded without leaking either map.
                env.offline.downloadTracks("w-r", listOf("t-restart"))
                env.offline.removeTrackDownload("t-restart")
                assertTrue("t-restart" in env.offline.pendingRemovedSnapshot())
                env.offline.downloadTracks("w-r", listOf("t-restart"))
                assertFalse("t-restart" in env.offline.pendingRemovedSnapshot())
                assertTrue("t-restart" in env.offline.pendingAddedSnapshot())

                env.offline.onDownloadChanged(
                    "t-restart",
                    androidx.media3.exoplayer.offline.Download.STATE_REMOVING,
                )
                assertTrue(
                    "STATE_REMOVING must not prematurely clear pending ADDING",
                    "t-restart" in env.offline.pendingAddedSnapshot(),
                )
                env.offline.onDownloadChanged(
                    "t-restart",
                    androidx.media3.exoplayer.offline.Download.STATE_RESTARTING,
                )
                assertFalse(
                    "STATE_RESTARTING must clear pending ADDING without waiting for onDownloadRemoved",
                    "t-restart" in env.offline.pendingAddedSnapshot(),
                )
                assertFalse("t-restart" in env.offline.pendingRemovedSnapshot())
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            } finally {
                env.close()
            }
        }
}
