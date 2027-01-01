// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.work.NetworkType
import app.whisp.testing.TestWhispEnv
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryBackupTest {
    @Test
    fun restorePreservesNewerTrackStateAndReplacesPlaylistItems() =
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

                env.library.dao.upsertTrackStateIfValid("t1", 40_000L, 500L, null, null, 5000L)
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
    fun restoreIsFavoriteIdempotentAndRemapsSleepAnchor() =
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
    fun restoreAvoidsBookmarkAndDuplicatePlaylistItemIdCollisions() =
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

                assertEquals(0, summary.restoredWorks)
                assertEquals(2, env.library.dao.allBookmarks().size)
                assertEquals(
                    "w1",
                    env.library.dao.allBookmarks().first { it.id == "shared-bm" }.workId,
                )
                assertEquals(2, env.library.dao.playlistItems("pl1").size)
            } finally {
                env.close()
            }
        }

    @Test
    fun workManagerConstraintsProtectBatteryStorageAndMeteredRadios() {
        val backup = LibraryBackup.autoBackupConstraints()
        assertTrue(backup.requiresBatteryNotLow())
        assertTrue(backup.requiresStorageNotLow())

        val remoteWifi =
            OfflineStore.attachmentWorkConstraints(isRemoteOrigin = true, wifiOnlyDownloads = true)
        assertEquals(NetworkType.UNMETERED, remoteWifi.requiredNetworkType)
        assertTrue(remoteWifi.requiresStorageNotLow())

        val remoteAny =
            OfflineStore.attachmentWorkConstraints(isRemoteOrigin = true, wifiOnlyDownloads = false)
        assertEquals(NetworkType.CONNECTED, remoteAny.requiredNetworkType)
        assertTrue(remoteAny.requiresStorageNotLow())

        val local =
            OfflineStore.attachmentWorkConstraints(isRemoteOrigin = false, wifiOnlyDownloads = true)
        assertEquals(NetworkType.NOT_REQUIRED, local.requiredNetworkType)
        assertTrue(local.requiresStorageNotLow())
    }

    @Test
    fun encodeAlwaysWritesVersionAndDecodeRejectsUnversionedJson() {
        val encoded = LibraryBackup.encode(WhispBackupSnapshot())
        assertTrue(
            "Encoded backup must always include explicit version",
            encoded.contains("\"version\":2"),
        )
        assertEquals(2, LibraryBackup.decode(encoded).version)

        for (invalid in
            listOf("{}", """{"foo":1}""", """{"version":1}""", """{"version":"2"}""", "[]")) {
            assertThrows(IllegalArgumentException::class.java) { LibraryBackup.decode(invalid) }
        }
    }

    @Test
    fun restoreDoesNotHijackExistingPlaylistItemOwnedByAnotherPlaylist() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val dao = env.library.dao
                dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
                dao.putWorks(
                    listOf(WorkEntity("w1", "RJ101", "Work 1", "Work 1", "VA", sourceId = "s1")),
                )
                dao.putTracks(
                    listOf(TrackEntity("t1", "w1", "Track 1", "01.mp3", "01.mp3", 1, 60_000L)),
                )
                dao.putPlaylist(PlaylistEntity("pl-local", "Local Playlist", 10L, 10L))
                dao.putPlaylistItems(
                    listOf(
                        PlaylistItemEntity(
                            id = "shared-item-id",
                            playlistId = "pl-local",
                            workId = "w1",
                            trackId = "t1",
                            position = 0,
                            addedAt = 10L,
                        ),
                    ),
                )
                val backup =
                    WhispBackupSnapshot(
                        version = 2,
                        exportedAt = 20L,
                        playlists =
                            listOf(
                                BackupPlaylist(
                                    id = "pl-imported",
                                    name = "Imported Playlist",
                                    createdAt = 20L,
                                    updatedAt = 20L,
                                    items =
                                        listOf(
                                            BackupPlaylistItem(
                                                id = "shared-item-id",
                                                workId = "w1",
                                                rj = "RJ101",
                                                trackId = "t1",
                                                trackRelativePath = "01.mp3",
                                                position = 0,
                                                addedAt = 20L,
                                            ),
                                        ),
                                ),
                            ),
                    )
                LibraryBackup.importSnapshot(backup, env.library, env.settings)

                val localItems = dao.playlistItems("pl-local")
                val importedItems = dao.playlistItems("pl-imported")
                assertEquals(1, localItems.size)
                assertEquals("shared-item-id", localItems.single().id)
                assertEquals(1, importedItems.size)
                assertNotEquals("shared-item-id", importedItems.single().id)
            } finally {
                env.close()
            }
        }

    @Test
    fun uneditedLocalWorkIsNotExportedAsCustomTitleAndLegacyBackupDoesNotClobberOfficialTitle() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val dao = env.library.dao
                dao.putSource(SourceEntity("s-local", "Local", "local", "content://root"))
                val indexed =
                    LibraryIndexer.index(
                        listOf(
                            FileEntry(
                                "RJ01234567 【中文版】本地目录名/01_开场.mp3",
                                "content://root/1",
                                false,
                                1024L,
                            ),
                        ),
                        sourceId = "s-local",
                    )
                val localWork = indexed.works.single()
                assertEquals("本地目录名", localWork.title)
                assertEquals("本地目录名", localWork.originalTitle)
                dao.putWorks(indexed.works)
                dao.putTracks(indexed.tracks)

                val exported = LibraryBackup.exportSnapshot(env.library, env.settings)
                assertTrue(
                    "Unedited indexed local work must not be exported as a customized work",
                    exported.works.isEmpty(),
                )

                // Unedited local work favorited & exported must NOT overwrite official title on
                // ASMR.ONE/DLsite when restored.
                dao.toggleFavorite(localWork.id)
                val exportedFavoritedLocal = LibraryBackup.exportSnapshot(env.library, env.settings)
                assertEquals(1, exportedFavoritedLocal.works.size)
                assertEquals(false, exportedFavoritedLocal.works.single().titleCustomized)
                dao.deleteWork(localWork.id)

                dao.putSource(
                    SourceEntity("s-asmr", "ASMR.ONE", "asmrone", "https://api.asmr.one/"),
                )
                dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-official",
                            rj = "RJ01234567",
                            title = "【バイノーラル】官方正式作品标题",
                            originalTitle = "【バイノーラル】官方正式作品标题",
                            artist = "官方社团",
                            originalArtist = "官方社团",
                            origin = SourceKind.ASMRONE.raw,
                            sourceId = "s-asmr",
                        ),
                    ),
                )
                LibraryBackup.importSnapshot(exportedFavoritedLocal, env.library, env.settings)
                val official = dao.work("w-official")!!
                assertEquals("【バイノーラル】官方正式作品标题", official.title)
                assertTrue(official.favorite)

                // User manually stripping brackets from an ASMR.ONE work OR DLsite-enriched local
                // work MUST survive export + restore.
                dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-dlsite-local",
                            rj = "RJ09876543",
                            title = "耳かき作品",
                            originalTitle = "【バイノーラル】耳かき作品",
                            artist = "社团",
                            originalArtist = "社团",
                            origin = SourceKind.LOCAL.raw,
                            sourceId = "s-local",
                        ),
                    ),
                )
                dao.updateWorkIdentity("w-official", "官方正式作品标题", "官方社团")
                val editedBackup = LibraryBackup.exportSnapshot(env.library, env.settings)
                val officialEntry = editedBackup.works.first { it.workId == "w-official" }
                val localEnrichedEntry = editedBackup.works.first { it.workId == "w-dlsite-local" }
                assertEquals(true, officialEntry.titleCustomized)
                assertEquals(true, localEnrichedEntry.titleCustomized)

                // Reset titles back to bracketed originals and restore from backup.
                dao.updateWorkIdentity("w-official", "【バイノーラル】官方正式作品标题", "官方社团")
                dao.updateWorkIdentity("w-dlsite-local", "【バイノーラル】耳かき作品", "社团")
                LibraryBackup.importSnapshot(editedBackup, env.library, env.settings)
                assertEquals("官方正式作品标题", dao.work("w-official")!!.title)
                assertEquals("耳かき作品", dao.work("w-dlsite-local")!!.title)
            } finally {
                env.close()
            }
        }
}
