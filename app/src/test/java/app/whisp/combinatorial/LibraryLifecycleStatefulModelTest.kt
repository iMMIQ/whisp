// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.media3.common.util.UnstableApi
import androidx.paging.PagingSource
import app.whisp.data.*
import app.whisp.testing.*
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Stateful model-based lifecycle test interleaving source rescans, work customizations, offline
 * track/attachment pinning, partial offline removals, source removals, playlists, external
 * subtitles, and backup export/import—checking database, visibility, offline survival, and privacy
 * invariants after every step.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryLifecycleStatefulModelTest {
    private val seedCount: Int
        get() = System.getProperty("whisp.stressSeeds")?.toIntOrNull()?.coerceIn(1, 500) ?: 20

    private val stepsPerSeed = 22

    private data class ExpectedCustomization(
        var title: String,
        var artist: String,
        var favorite: Boolean = false,
        var userTags: String = "",
        var volumeOffsetDb: Float = 0f,
        val externalSubIds: MutableSet<String> = mutableSetOf(),
    )

    @Test
    fun randomInterleavedLibraryLifecycleMutationsPreserveAllInvariants() {
        for (seed in 1..seedCount) {
            runSeed(seed.toLong())
        }
    }

    private fun runSeed(seed: Long) =
        runTest(StandardTestDispatcher()) {
            val rng = Random(seed)
            val env =
                TestWhispEnv.create(
                    scope = backgroundScope,
                    initialOutput = FakeAudioOutputPort().apply { setWired() },
                )
            val merger = LibraryWorkMerger(env.library, env.media, env.offline)
            val trace = mutableListOf<String>()
            val expectedCustoms = mutableMapOf<String, ExpectedCustomization>()

            try {
                val srcA =
                    SourceEntity(
                        "src-a",
                        "NAS-A",
                        "smb",
                        "smb://nas.example/a/",
                        "u",
                        "enc:secret-pw",
                    )
                val srcB = SourceEntity("src-b", "Local-B", "local", "content://b")
                env.library.dao.putSource(srcA)
                env.library.dao.putSource(srcB)

                val workIds = listOf("w-a1", "w-a2", "w-b1")
                val sourceForWork = mapOf("w-a1" to srcA.id, "w-a2" to srcA.id, "w-b1" to srcB.id)
                val rjForWork =
                    mapOf("w-a1" to "RJ111111", "w-a2" to "RJ222222", "w-b1" to "RJ111111")

                suspend fun seedInitialWork(workId: String) {
                    val srcId = sourceForWork.getValue(workId)
                    val work =
                        WorkEntity(
                            id = workId,
                            rj = rjForWork[workId],
                            title = "Orig $workId",
                            originalTitle = "Orig $workId",
                            artist = "OrigVA",
                            originalArtist = "OrigVA",
                            sourceId = srcId,
                            origin =
                                if (srcId == srcA.id) SourceKind.SMB.raw else SourceKind.LOCAL.raw,
                        )
                    val tracks =
                        (1..2).map { idx ->
                            TrackEntity(
                                id = "$workId-t$idx",
                                workId = workId,
                                title = "Track $idx",
                                fileName = "0$idx.mp3",
                                relativePath = "MP3/0$idx.mp3",
                                order = idx,
                                durationMs = 45_000L,
                                uri = "file:///tmp/$workId-t$idx.mp3",
                            )
                        }
                    env.library.dao.putWorks(listOf(work))
                    env.library.dao.putTracks(tracks)
                    tracks.forEach { env.fakePlayer.setTrackDuration(it.id, it.durationMs) }
                    expectedCustoms[workId] = ExpectedCustomization(work.title, work.artist)
                }

                workIds.forEach { seedInitialWork(it) }
                val plId = env.library.createPlaylist("Mix")
                env.library.addToPlaylist(plId, "w-a1", "w-a1-t1")

                for (step in 1..stepsPerSeed) {
                    val wid = workIds[rng.nextInt(workIds.size)]
                    val existing = env.library.dao.details(wid)
                    val action = rng.nextInt(11)
                    val label =
                        when (action) {
                            0 -> {
                                // Rescan work through real LibraryWorkMerger with mutated remote
                                // tracks.
                                if (existing != null && existing.work.sourceId != null) {
                                    val freshTracks =
                                        listOf(
                                            TrackEntity(
                                                id = "$wid-t1",
                                                workId = wid,
                                                title = "Track 1",
                                                fileName = "01.mp3",
                                                relativePath = "MP3/01.mp3",
                                                order = 1,
                                                uri = "file:///tmp/$wid-t1.mp3",
                                            ),
                                            TrackEntity(
                                                id = "$wid-t${2 + (step % 2)}",
                                                workId = wid,
                                                title = "Track Extra",
                                                fileName = "0${2 + (step % 2)}.mp3",
                                                relativePath = "MP3/0${2 + (step % 2)}.mp3",
                                                order = 2 + (step % 2),
                                                uri = "file:///tmp/$wid-t-extra.mp3",
                                            ),
                                        )
                                    val freshWork =
                                        existing.work.copy(
                                            title = "RemoteTitle-$step",
                                            originalTitle = "RemoteTitle-$step",
                                            artist = "RemoteVA-$step",
                                            originalArtist = "RemoteVA-$step",
                                        )
                                    merger.mergeWorkInTransaction(
                                        freshWork = freshWork,
                                        tracks = freshTracks,
                                        attachments = emptyList(),
                                        preserveAnyLocalTitle = true,
                                    )
                                    "RescanMerge($wid)"
                                } else "RescanMerge($wid, skipped)"
                            }
                            1 -> {
                                if (existing != null) {
                                    val newTitle = "Custom-$wid-$step"
                                    val newArtist = "VA-$step"
                                    env.library.editWorkIdentity(wid, newTitle, newArtist)
                                    expectedCustoms.getValue(wid).apply {
                                        title = newTitle
                                        artist = newArtist
                                    }
                                    "EditIdentity($wid)"
                                } else "EditIdentity($wid, skipped)"
                            }
                            2 -> {
                                if (existing != null) {
                                    env.library.toggleFavorite(wid)
                                    expectedCustoms.getValue(wid).let { it.favorite = !it.favorite }
                                    "ToggleFavorite($wid)"
                                } else "ToggleFavorite($wid, skipped)"
                            }
                            3 -> {
                                if (existing != null) {
                                    val tags = "助眠, tag$step"
                                    env.library.updateWorkTags(wid, tags)
                                    expectedCustoms.getValue(wid).userTags = normalizeUserTags(tags)
                                    "UpdateTags($wid)"
                                } else "UpdateTags($wid, skipped)"
                            }
                            4 -> {
                                if (existing != null) {
                                    val db = listOf(-4f, 0f, 3.5f)[rng.nextInt(3)]
                                    env.library.updateWorkVolumeOffset(wid, db)
                                    expectedCustoms.getValue(wid).volumeOffsetDb = db
                                    "UpdateVolumeOffset($wid, $db)"
                                } else "UpdateVolumeOffset($wid, skipped)"
                            }
                            5 -> {
                                // Pin a random track offline on disk.
                                val track = existing?.tracks?.randomOrNull(rng)
                                if (track != null) {
                                    env.writeOfflineAsset(track.id)
                                    "PinTrackOffline(${track.id})"
                                } else "PinTrackOffline(skipped)"
                            }
                            6 -> {
                                // Attach an external subtitle file and register in DB.
                                if (existing != null) {
                                    val extId = stableId("$wid|_external/sub_$step.vtt")
                                    env.writeOfflineAsset(
                                        extId,
                                        "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nLine $step\n"
                                            .toByteArray(),
                                    )
                                    env.library.dao.putAttachments(
                                        listOf(
                                            AttachmentEntity(
                                                id = extId,
                                                workId = wid,
                                                title = "Ext $step",
                                                fileName = "sub_$step.vtt",
                                                relativePath = "_external/sub_$step.vtt",
                                                kind = "subtitle",
                                                uri =
                                                    File(env.library.offlineDir, extId)
                                                        .toURI()
                                                        .toString(),
                                            ),
                                        ),
                                    )
                                    expectedCustoms.getValue(wid).externalSubIds += extId
                                    "ImportExtSub($wid)"
                                } else "ImportExtSub(skipped)"
                            }
                            7 -> {
                                // Remove a single track offline.
                                val track = existing?.tracks?.randomOrNull(rng)
                                if (track != null) {
                                    env.offline.removeTrackOffline(wid, track.id)
                                    "RemoveTrackOffline($wid, ${track.id})"
                                } else "RemoveTrackOffline(skipped)"
                            }
                            8 -> {
                                // Add track to playlist and attempt playback.
                                val track = existing?.tracks?.randomOrNull(rng)
                                if (track != null) {
                                    env.library.addToPlaylist(plId, wid, track.id)
                                    env.playback.playPlaylist(plId)
                                    "PlaylistAddAndPlay(${track.id})"
                                } else "PlaylistAddAndPlay(skipped)"
                            }
                            9 -> {
                                // Export privacy-preserving backup & assert zero secrets leak.
                                val snapshot =
                                    LibraryBackup.exportSnapshot(env.library, env.settings)
                                val json = LibraryBackup.encode(snapshot)
                                assertFalse(
                                    "Backup leaked secret at seed=$seed step=$step",
                                    json.contains("secret-pw"),
                                )
                                assertFalse(
                                    "Backup leaked encrypted secret at seed=$seed step=$step",
                                    json.contains("enc:secret-pw"),
                                )
                                val decoded = LibraryBackup.decode(json)
                                assertEquals(2, decoded.version)
                                "ExportBackup(works=${decoded.works.size}, playlists=${decoded.playlists.size})"
                            }
                            else -> {
                                // Remove src-a once partway through to exercise orphan offline
                                // survival!
                                if (env.library.dao.source(srcA.id) != null && step >= 6) {
                                    // Mirrors LibrarySync.removeSource without WorkManager
                                    // dependency.
                                    val offlineFiles =
                                        env.library.offlineDir.list()?.toHashSet().orEmpty()
                                    val worksInSource = env.library.dao.sourceWorks(srcA.id)
                                    val toDetach = mutableSetOf<String>()
                                    for (w in worksInSource) {
                                        val wTracks = env.library.dao.tracksForWork(w.id)
                                        wTracks.forEach { t ->
                                            if (t.id !in offlineFiles) toDetach += t.id
                                        }
                                        val hasPinned = wTracks.any { it.id in offlineFiles }
                                        if (!hasPinned && !w.offlineAttachments) {
                                            env.library.dao.deleteWork(w.id)
                                        }
                                    }
                                    if (toDetach.isNotEmpty()) env.playback.detachTracks(toDetach)
                                    env.library.dao.deleteSource(srcA.id)
                                    "RemoveSource(${srcA.id})"
                                } else "RemoveSource(noop)"
                            }
                        }
                    trace += "step $step: $label"
                    runCurrent()
                    assertLibraryInvariants(env, expectedCustoms, seed, step, trace)
                }
            } finally {
                env.close()
            }
        }

    private suspend fun assertLibraryInvariants(
        env: TestWhispEnv,
        expectedCustoms: Map<String, ExpectedCustomization>,
        seed: Long,
        step: Int,
        trace: List<String>,
    ) {
        val ctx = "seed=$seed step=$step\nTrace:\n${trace.joinToString("\n")}"
        val dao = env.library.dao
        val liveSourceIds = dao.sources().mapTo(HashSet()) { it.id }
        val offlineFiles = env.library.offlineDir.list()?.toHashSet().orEmpty()
        val allWorks = dao.allWorks()
        val allTracks = dao.tracksForWorks(allWorks.map { it.id }).groupBy { it.workId }
        val allAttachments = dao.attachmentsForWorks(allWorks.map { it.id }).groupBy { it.workId }

        val orphanOfflineIds =
            allWorks
                .filter { w ->
                    w.sourceId == null &&
                        !w.offlineAttachments &&
                        allTracks[w.id].orEmpty().any { it.id in offlineFiles }
                }
                .map { it.id }

        val visiblePage =
            dao.pagingWorks(
                    hasOrphanOffline = orphanOfflineIds.isNotEmpty(),
                    orphanOfflineIds = orphanOfflineIds.ifEmpty { listOf("") },
                    favoriteOnly = false,
                    offlineOnly = false,
                    series = null,
                    sort = LibrarySort.ADDED_DESC,
                )
                .load(PagingSource.LoadParams.Refresh(null, 50, false))
                as PagingSource.LoadResult.Page

        // Invariant 1: Every visible work has either a live source OR offlineAttachments OR an
        // offline track.
        for (w in visiblePage.data) {
            val hasLiveSource = w.sourceId != null && w.sourceId in liveSourceIds
            val hasOfflineTrack = allTracks[w.id].orEmpty().any { it.id in offlineFiles }
            assertTrue(
                "Ghost work ${w.id} appeared in visible pagingWorks at $ctx",
                hasLiveSource || w.offlineAttachments || hasOfflineTrack,
            )
        }

        // Invariant 2: Every surviving work preserves all user customizations & external subtitles.
        for (w in allWorks) {
            val expected = expectedCustoms[w.id] ?: continue
            assertEquals("Title reverted for ${w.id} at $ctx", expected.title, w.title)
            assertEquals("Artist reverted for ${w.id} at $ctx", expected.artist, w.artist)
            assertEquals("Favorite reverted for ${w.id} at $ctx", expected.favorite, w.favorite)
            assertEquals("Tags reverted for ${w.id} at $ctx", expected.userTags, w.userTags)
            assertEquals(
                "VolumeOffset reverted for ${w.id} at $ctx",
                expected.volumeOffsetDb,
                w.volumeOffsetDb,
                0.01f,
            )
            val attIds = allAttachments[w.id].orEmpty().mapTo(HashSet()) { it.id }
            for (extId in expected.externalSubIds) {
                assertTrue(
                    "External subtitle $extId lost for surviving work ${w.id} at $ctx",
                    extId in attIds,
                )
            }
        }

        // Invariant 3: All playlist items reference existing works and tracks.
        val validWorkIds = allWorks.mapTo(HashSet()) { it.id }
        val validTrackIds = allTracks.values.flatten().mapTo(HashSet()) { it.id }
        for (item in dao.allPlaylistItems()) {
            assertTrue(
                "Dangling playlist workId ${item.workId} at $ctx",
                item.workId in validWorkIds,
            )
            assertTrue(
                "Dangling playlist trackId ${item.trackId} at $ctx",
                item.trackId in validTrackIds,
            )
        }

        // Invariant 4: Currently queued player tracks never include detached unavailable tracks.
        val player = env.fakePlayer
        for (i in 0 until player.mediaItemCount) {
            val mediaId = player.getMediaItemAt(i).mediaId
            if (!mediaId.startsWith("external|")) {
                val track = dao.track(mediaId)
                if (track != null) {
                    val work = dao.work(track.workId)
                    assertNotNull("Player holds track of deleted work at $ctx", work)
                    val available =
                        (work!!.sourceId != null && work.sourceId in liveSourceIds) ||
                            track.id in offlineFiles
                    assertTrue(
                        "Player holds unavailable track $mediaId after source/offline removal at $ctx",
                        available,
                    )
                }
            }
        }
    }
}
