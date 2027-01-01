// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.whisp.data.*
import app.whisp.playback.*
import app.whisp.testing.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Targeted regression suite pinning every cross-feature combination defect uncovered across
 * playback, sleep timer, speaker guard, DSP, subtitles, playlists, offline cleanup, and backup.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class CombinationRegressionTest {
    private fun TestScope.createEnv(
        allowAlarm: Boolean = true,
        output: FakeAudioOutputPort = FakeAudioOutputPort(),
    ): TestWhispEnv =
        TestWhispEnv.create(
            scope = backgroundScope,
            allowAlarm = allowAlarm,
            initialOutput = output,
        )

    private suspend fun seedWork(
        env: TestWhispEnv,
        workId: String = "w1",
        sourceId: String? = "src1",
        rj: String? = "RJ010001",
        tracks: List<TrackEntity>? = null,
        attachments: List<AttachmentEntity> = emptyList(),
    ): WorkDetails {
        if (sourceId != null) {
            env.library.dao.putSource(SourceEntity(sourceId, "Local", "local", "content://root"))
        }
        val work =
            WorkEntity(
                id = workId,
                rj = rj,
                title = "Work $workId",
                originalTitle = "Work $workId",
                artist = "VA",
                originalArtist = "VA",
                sourceId = sourceId,
            )
        val actualTracks =
            tracks
                ?: listOf(
                    TrackEntity(
                        id = "$workId-t1",
                        workId = workId,
                        title = "Track 1",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 60_000L,
                        uri = "file:///tmp/$workId-t1.mp3",
                    ),
                    TrackEntity(
                        id = "$workId-t2",
                        workId = workId,
                        title = "Track 2",
                        fileName = "02.mp3",
                        relativePath = "02.mp3",
                        order = 2,
                        durationMs = 60_000L,
                        uri = "file:///tmp/$workId-t2.mp3",
                    ),
                )
        env.library.dao.putWorks(listOf(work))
        env.library.dao.putTracks(actualTracks)
        if (attachments.isNotEmpty()) env.library.dao.putAttachments(attachments)
        actualTracks.forEach { env.fakePlayer.setTrackDuration(it.id, it.durationMs) }
        return WorkDetails(work, actualTracks, attachments)
    }

    @Test
    fun sleepTimerExpiryThenVolumeGainChangeDoesNotRestoreStalePreSleepVolume() =
        runTest(StandardTestDispatcher()) {
            val env =
                createEnv(allowAlarm = true, output = FakeAudioOutputPort().apply { setWired() })
            try {
                val detail = seedWork(env)
                env.settings.update { it.copy(volumeGain = 0.8f, softFadePause = false) }
                runCurrent()
                env.playback.playWork(detail)
                runCurrent()
                assertEquals(0.8f, env.fakePlayer.volume, 0.01f)

                // Start 1-minute sleep timer and advance to wake window + expiry.
                env.playback.setTimer(1)
                runCurrent()
                val triggerAt = env.alarmScheduler.scheduledTriggerMs
                assertNotNull(triggerAt)
                env.clock.setElapsed(env.runtime.timer.deadlineMs - 100L)
                env.alarmScheduler.fireWake()
                runCurrent()
                assertFalse("Timer expiry must pause playback", env.fakePlayer.playWhenReady)
                assertEquals(0f, env.fakePlayer.volume, 0.001f)

                // While paused after sleep expiry, user lowers volume gain to 0.35 (or swaps
                // headset).
                env.settings.update { it.copy(volumeGain = 0.35f) }
                runCurrent()
                assertEquals(0.35f, env.fakePlayer.volume, 0.01f)

                // Resuming playback must keep 0.35f, NEVER revert to pre-sleep 0.8f!
                env.playback.togglePlay()
                runCurrent()
                assertTrue(env.fakePlayer.playWhenReady)
                assertEquals(0.35f, env.fakePlayer.volume, 0.01f)
            } finally {
                env.close()
            }
        }

    @Test
    fun softResumeFadeInterruptedBySleepTimerWakeUsesConfiguredGainNotFadeTrough() =
        runTest(StandardTestDispatcher()) {
            val env =
                createEnv(allowAlarm = true, output = FakeAudioOutputPort().apply { setWired() })
            try {
                val detail = seedWork(env)
                env.settings.update { it.copy(volumeGain = 0.9f, softFadePause = true) }
                runCurrent()
                env.playback.playWork(detail)
                runCurrent()
                env.fakePlayer.pause()
                runCurrent()

                // Arm 1-minute timer, resume playback (triggers 15% soft-fade trough), and wake
                // immediately.
                env.playback.setTimer(1)
                runCurrent()
                env.fakePlayer.play()
                // Still at soft-fade start (~0.135f).
                assertTrue(env.fakePlayer.volume < 0.3f)

                val deadline = env.runtime.timer.deadlineMs
                env.clock.setElapsed(deadline - 10_000L)
                env.alarmScheduler.fireWake()
                runCurrent()
                // Cancelling the sleep timer must restore configured 0.9f, not ~0.135f!
                env.playback.setTimer(0)
                runCurrent()
                assertEquals(0.9f, env.fakePlayer.volume, 0.02f)
            } finally {
                env.close()
            }
        }

    @Test
    fun speakerGuardDefersPlayBookmarkRepeatAndActivatesLoopAfterConfirmation() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort()) // Built-in speaker only!
            try {
                val detail = seedWork(env)
                env.settings.update { it.copy(speakerGuard = true) }
                runCurrent()
                val bookmark =
                    BookmarkEntity(
                        id = "bm1",
                        workId = detail.work.id,
                        trackId = detail.tracks.first().id,
                        positionMs = 10_000L,
                        title = "Sweet whisper",
                        endMs = 25_000L,
                    )

                env.playback.playBookmark(detail, bookmark, repeat = true)
                runCurrent()
                assertNotNull("Speaker guard must prompt", env.playback.speakerGuardPrompt.value)
                assertFalse(
                    "Playback must not start before confirmation",
                    env.fakePlayer.playWhenReady,
                )
                assertEquals(-1L, env.runtime.loop.startMs)

                env.playback.confirmSpeakerPlayback()
                runCurrent()
                assertNull(env.playback.speakerGuardPrompt.value)
                assertTrue(env.fakePlayer.playWhenReady)
                assertEquals(detail.tracks.first().id, env.fakePlayer.currentMediaItem?.mediaId)
                assertEquals(10_000L, env.fakePlayer.currentPosition)
                assertEquals(10_000L, env.runtime.loop.startMs)
                assertEquals(25_000L, env.runtime.loop.endMs)
            } finally {
                env.close()
            }
        }

    @Test
    fun speakerGuardBlocksSelectQueuedTrackAndRetryPlaybackUntilConfirmed() =
        runTest(StandardTestDispatcher()) {
            val output = FakeAudioOutputPort().apply { setWired() }
            val env = createEnv(output = output)
            try {
                val detail = seedWork(env)
                env.settings.update { it.copy(speakerGuard = true) }
                runCurrent()
                env.playback.playWork(detail)
                runCurrent()
                env.fakePlayer.pause()
                runCurrent()

                // Unplug headset -> now built-in speaker only.
                output.setSpeaker()
                runCurrent()

                env.playback.selectQueuedTrack(detail.tracks[1].id)
                runCurrent()
                assertNotNull(env.playback.speakerGuardPrompt.value)
                assertFalse(env.fakePlayer.playWhenReady)

                env.playback.dismissSpeakerGuard()
                env.playback.retryPlayback()
                runCurrent()
                assertNotNull(env.playback.speakerGuardPrompt.value)
                assertFalse(env.fakePlayer.playWhenReady)

                env.playback.confirmSpeakerPlayback()
                runCurrent()
                assertTrue(env.fakePlayer.playWhenReady)
            } finally {
                env.close()
            }
        }

    @Test
    fun playPlaylistFiltersUnavailableTracksAfterSourceRemovalAndPlaysOfflineRemainder() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val detail = seedWork(env, workId = "w-pl", sourceId = null)
                val offlineTrack = detail.tracks[1]
                env.writeOfflineAsset(offlineTrack.id)

                val plId = env.library.createPlaylist("Night Mix")
                env.library.addToPlaylist(plId, detail.work.id, detail.tracks[0].id)
                env.library.addToPlaylist(
                    plId,
                    detail.work.id,
                    offlineTrack.id,
                    startMs = 5_000L,
                    endMs = 15_000L,
                )

                env.playback.playPlaylist(plId)
                runCurrent()
                assertNull("Offline track should play without error", env.playback.error.value)
                assertEquals(1, env.fakePlayer.mediaItemCount)
                val item = env.fakePlayer.currentMediaItem!!
                assertEquals(offlineTrack.id, item.mediaId)
                assertEquals(5_000L, item.clippingConfiguration.startPositionMs)
                assertEquals(15_000L, item.clippingConfiguration.endPositionMs)
                assertEquals(-1L, env.runtime.loop.startMs)
            } finally {
                env.close()
            }
        }

    @Test
    fun resumeCatalogHonorsConfiguredEditionPreference() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val tracks =
                    listOf(
                        TrackEntity(
                            id = "mp3-1",
                            workId = "w-ed",
                            title = "01",
                            fileName = "01.mp3",
                            relativePath = "MP3/01.mp3",
                            order = 1,
                            durationMs = 60_000L,
                            uri = "file:///tmp/mp3-1.mp3",
                        ),
                        TrackEntity(
                            id = "wav-1",
                            workId = "w-ed",
                            title = "01",
                            fileName = "01.wav",
                            relativePath = "WAV/01.wav",
                            order = 1,
                            durationMs = 60_000L,
                            uri = "file:///tmp/wav-1.wav",
                        ),
                    )
                val detail = seedWork(env, workId = "w-ed", tracks = tracks)
                env.library.dao.toggleFavorite(detail.work.id)
                val catalog = ResumeCatalog(env.library, env.settings, env.playback)

                env.settings.update { it.copy(editionPreference = EditionPreference.COMPACT_MP3) }
                runCurrent()
                val mp3Items = catalog.childrenFor(ResumeCatalog.FAVORITES_ROOT)
                assertEquals(listOf("mp3-1"), mp3Items.map { it.mediaId })

                env.settings.update {
                    it.copy(editionPreference = EditionPreference.LOSSLESS_FIRST)
                }
                runCurrent()
                val wavItems = catalog.childrenFor(ResumeCatalog.FAVORITES_ROOT)
                assertEquals(listOf("wav-1"), wavItems.map { it.mediaId })
            } finally {
                env.close()
            }
        }

    @Test
    fun whispAudioProcessorAppliesHighPassFilterOnMonoAndMultichannelAudio() {
        for (channels in listOf(1, 2, 6)) {
            val processor = WhispAudioProcessor()
            val format = AudioProcessor.AudioFormat(44100, channels, C.ENCODING_PCM_16BIT)
            assertEquals(format, processor.configure(format))
            processor.highPassFilter = true
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

            val frames = 500
            val buf = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames * channels) { buf.putShort(10_000) }
            buf.flip()

            processor.queueInput(buf)
            val out = processor.output
            val tailSamples = mutableListOf<Int>()
            while (out.remaining() >= 2) {
                tailSamples += abs(out.short.toInt())
            }
            val finalFrameMax = tailSamples.takeLast(channels).max()
            assertTrue(
                "DC offset on ${channels}ch audio must decay below 600 with highPassFilter, got $finalFrameMax",
                finalFrameMax < 600,
            )
        }
    }

    @Test
    fun subtitleLoaderEvictsCachedAttachmentsWhenTrackIdIsDetached() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val subId = "att-sub-1"
                env.writeOfflineAsset(
                    subId,
                    "WEBVTT\n\n00:00:00.000 --> 00:00:05.000\nHello\n".toByteArray(),
                )
                val attachment =
                    AttachmentEntity(
                        id = subId,
                        workId = "w-sub",
                        title = "01",
                        fileName = "01.vtt",
                        relativePath = "01.vtt",
                        kind = "subtitle",
                        uri = "file:///tmp/01.vtt",
                    )
                val track =
                    TrackEntity(
                        id = "t-sub-1",
                        workId = "w-sub",
                        title = "01",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 30_000L,
                        subtitleId = subId,
                        uri = "file:///tmp/01.mp3",
                    )
                seedWork(
                    env,
                    workId = "w-sub",
                    tracks = listOf(track),
                    attachments = listOf(attachment),
                )

                env.playback.subtitles.load(track.id, force = true, allowDeferred = false)
                val cues = env.playback.subtitles.cues.first { it.isNotEmpty() }
                assertEquals("Hello", cues.single().text)
                assertTrue(env.playback.subtitles.isAttachmentCached(subId))

                env.playback.detachTracks(setOf(track.id))
                assertFalse(
                    "Detaching trackId must evict its bound subtitle attachment from cache",
                    env.playback.subtitles.isAttachmentCached(subId),
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun removeTrackOfflineCleansUpOrphanWorkAndDetachesWhenLastTrackDeleted() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val detail = seedWork(env, workId = "w-orphan", sourceId = null)
                val track = detail.tracks.first()
                env.writeOfflineAsset(track.id)
                env.library.dao.putTracks(listOf(track)) // single track

                env.offline.removeTrackOffline(detail.work.id, track.id)
                runCurrent()
                assertNull(
                    "Orphan work with no remaining offline tracks must be deleted",
                    env.library.dao.work(detail.work.id),
                )
                assertTrue(
                    "Detached batches must include removed orphan track",
                    env.detachedTrackBatches.any { track.id in it },
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun backupImportPreservesExistingSubtitleSelectionWhenBackupSubtitlesUnresolved() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val localSub =
                    AttachmentEntity(
                        id = "att-local-zh",
                        workId = "w-bk",
                        title = "01.zh",
                        fileName = "01.zh.vtt",
                        relativePath = "01.zh.vtt",
                        kind = "subtitle",
                        uri = "file:///tmp/01.zh.vtt",
                    )
                val detail =
                    seedWork(env, workId = "w-bk", rj = "RJ099999", attachments = listOf(localSub))
                val track = detail.tracks.first()
                env.library.setTrackSubtitleSelection(
                    track.id,
                    TrackSubtitleSelection(primaryId = localSub.id, secondaryId = null),
                )

                // Backup exported from another device referencing an _external subtitle absent
                // here.
                val snapshot =
                    WhispBackupSnapshot(
                        version = 2,
                        trackStates =
                            listOf(
                                BackupTrackState(
                                    workId = "other-work-id",
                                    rj = "RJ099999",
                                    trackId = "other-track-id",
                                    trackRelativePath = track.relativePath,
                                    positionMs = 12_345L,
                                    subtitleOffsetMs = 400L,
                                    primarySubtitleId = "missing-ext-sub",
                                    primarySubtitlePath = "_external/abc_custom.vtt",
                                    updatedAt = 999L,
                                ),
                            ),
                    )
                LibraryBackup.importSnapshot(snapshot, env.library, env.settings)
                val restored = env.library.dao.trackState(track.id)!!
                assertEquals(12_345L, restored.positionMs)
                assertEquals(400L, restored.subtitleOffsetMs)
                assertEquals(
                    "Unresolved external subtitle in backup must not wipe existing subtitle selection",
                    localSub.id,
                    restored.primarySubtitleId,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun switchingHeadphoneProfilesDoesNotWriteBackOrPolluteOtherDevices() =
        runTest(StandardTestDispatcher()) {
            val output = FakeAudioOutputPort()
            val env = createEnv(output = output)
            try {
                env.settings.update { it.copy(autoDeviceAudioProfile = true) }
                env.settings.saveDeviceAudioProfile(
                    "bluetooth|buds-a",
                    DeviceAudioProfile(swapChannels = true, volumeGain = 0.55f),
                )
                env.settings.saveDeviceAudioProfile(
                    "bluetooth|buds-b",
                    DeviceAudioProfile(monoAudio = true, nightDynamics = true, volumeGain = 0.75f),
                )
                runCurrent()

                // Rapidly switch A -> B -> A -> Speaker -> B.
                output.setBluetooth("Buds-A")
                advanceTimeBy(50L)
                runCurrent()
                assertTrue(env.settings.settings.value.swapChannels)
                assertEquals(0.55f, env.settings.settings.value.volumeGain, 0.01f)

                output.setBluetooth("Buds-B")
                advanceTimeBy(50L)
                runCurrent()
                assertFalse(env.settings.settings.value.swapChannels)
                assertTrue(env.settings.settings.value.monoAudio)
                assertEquals(0.75f, env.settings.settings.value.volumeGain, 0.01f)

                output.setBluetooth("Buds-A")
                advanceTimeBy(50L)
                runCurrent()
                assertTrue(env.settings.settings.value.swapChannels)
                assertFalse(env.settings.settings.value.monoAudio)

                // Verify neither saved profile was polluted by the other device's settings!
                val savedA = env.settings.deviceAudioProfileFor("bluetooth|buds-a")!!
                val savedB = env.settings.deviceAudioProfileFor("bluetooth|buds-b")!!
                assertTrue(savedA.swapChannels)
                assertFalse(savedA.monoAudio)
                assertEquals(0.55f, savedA.volumeGain, 0.01f)
                assertFalse(savedB.swapChannels)
                assertTrue(savedB.monoAudio)
                assertEquals(0.75f, savedB.volumeGain, 0.01f)
            } finally {
                env.close()
            }
        }

    @Test
    fun activeAbLoopClearedOnQueueReplacementAndPreservedOnEndedResume() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val detail = seedWork(env)
                env.playback.playWork(detail, trackId = detail.tracks.last().id)
                runCurrent()
                // Let the last track reach STATE_ENDED, then set an A-B loop and press play.
                env.fakePlayer.simulateEndOfMediaItem()
                runCurrent()
                assertEquals(
                    androidx.media3.common.Player.STATE_ENDED,
                    env.fakePlayer.playbackState,
                )
                env.playback.setLoop(10_000L, 25_000L)
                runCurrent()
                assertTrue(env.runtime.loop.active)

                env.playback.togglePlay()
                runCurrent()
                assertTrue("A-B loop must survive STATE_ENDED resume", env.runtime.loop.active)
                assertEquals(10_000L, env.fakePlayer.currentPosition)

                // Restarting the work (same track at index 0) must clear the old A-B loop.
                env.playback.playWork(detail, restart = true)
                runCurrent()
                assertFalse(
                    "Restarting work must clear stale A-B loop on index 0",
                    env.runtime.loop.active,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun openingWorkFromClippedPlaylistUnclipsAndPreservesAbsolutePosition() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val singleTrack =
                    listOf(
                        TrackEntity(
                            id = "w-clip-t1",
                            workId = "w-clip",
                            title = "Clip Track",
                            fileName = "01.mp3",
                            relativePath = "01.mp3",
                            order = 1,
                            durationMs = 900_000L,
                            uri = "file:///tmp/w-clip-t1.mp3",
                        ),
                    )
                val detail = seedWork(env, workId = "w-clip", tracks = singleTrack)
                val plId = env.library.createPlaylist("Clips")
                env.library.addToPlaylist(
                    playlistId = plId,
                    workId = detail.work.id,
                    trackId = singleTrack.single().id,
                    startMs = 600_000L,
                    endMs = 660_000L,
                    label = "Clip",
                )
                env.playback.playPlaylist(plId)
                runCurrent()
                assertEquals(
                    600_000L,
                    env.fakePlayer.currentMediaItem!!.clippingConfiguration.startPositionMs,
                )
                env.fakePlayer.seekTo(20_000L)
                runCurrent()

                // Bookmarking current loop adds clipStartMs (keep 20_000 inside [5_000, 25_000]).
                env.playback.setLoop(5_000L, 25_000L)
                runCurrent()
                val loopDraft =
                    app.whisp.ui.BookmarkDraft.forCurrentLoop(
                        workId = detail.work.id,
                        trackId = singleTrack.single().id,
                        state = env.playback.state.value,
                        cues = emptyList(),
                        offsetMs = 0L,
                    )
                assertEquals(605_000L, loopDraft.position)
                assertEquals(625_000L, loopDraft.end)

                // Opening the full work must unclip and resume at absolute 620_000ms (10:20).
                env.playback.playWork(detail)
                runCurrent()
                val fullClip = env.fakePlayer.currentMediaItem!!.clippingConfiguration
                assertEquals(0L, fullClip.startPositionMs)
                assertEquals(androidx.media3.common.C.TIME_END_OF_SOURCE, fullClip.endPositionMs)
                assertEquals(620_000L, env.fakePlayer.currentPosition)
            } finally {
                env.close()
            }
        }

    @Test
    fun singleTrackShuffleIsDisallowedAndToggleShuffleCanAlwaysTurnOff() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val singleTrack =
                    listOf(
                        TrackEntity(
                            id = "w-solo-t1",
                            workId = "w-solo",
                            title = "Solo",
                            fileName = "01.mp3",
                            relativePath = "01.mp3",
                            order = 1,
                            durationMs = 60_000L,
                            uri = "file:///tmp/w-solo-t1.mp3",
                        ),
                    )
                val detail = seedWork(env, workId = "w-solo", tracks = singleTrack)
                env.playback.playWork(detail, shuffle = true)
                runCurrent()
                assertFalse(
                    "Single-track work must not enable shuffleModeEnabled",
                    env.fakePlayer.shuffleModeEnabled,
                )

                // Even if shuffleModeEnabled became true on a 1-item queue, toggleShuffle can turn
                // it off.
                env.fakePlayer.shuffleModeEnabled = true
                env.playback.toggleShuffle()
                runCurrent()
                assertFalse(env.fakePlayer.shuffleModeEnabled)
            } finally {
                env.close()
            }
        }

    @Test
    fun subtitleLoaderReloadSameTrackPreservesLoadedCuesWithoutClearing() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val subFile = java.io.File(env.library.offlineDir, "att-sub-1")
                subFile.parentFile?.mkdirs()
                subFile.writeText("WEBVTT\n\n00:00:00.000 --> 00:00:05.000\nHello subtitle\n")
                val track =
                    TrackEntity(
                        id = "t-sub",
                        workId = "w-sub",
                        title = "Track 1",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 10_000L,
                        uri = "file:///tmp/01.mp3",
                        subtitleId = "att-sub-1",
                    )
                val att =
                    AttachmentEntity(
                        id = "att-sub-1",
                        workId = "w-sub",
                        title = "01.vtt",
                        fileName = "01.vtt",
                        relativePath = "01.vtt",
                        kind = "subtitle",
                        uri = "file:///tmp/01.vtt",
                    )
                seedWork(
                    env,
                    workId = "w-sub",
                    sourceId = null,
                    tracks = listOf(track),
                    attachments = listOf(att),
                )

                env.playback.subtitles.load("t-sub", allowDeferred = false)
                val deadline = System.currentTimeMillis() + 5_000L
                while (
                    env.playback.subtitles.cues.value.isEmpty() &&
                        System.currentTimeMillis() < deadline
                ) {
                    runCurrent()
                    Thread.sleep(10)
                }
                assertEquals(1, env.playback.subtitles.cues.value.size)

                // Re-calling load(sameId, force = false) must NOT clear already-loaded cues.
                env.playback.subtitles.load("t-sub", force = false)
                assertEquals(1, env.playback.subtitles.cues.value.size)
            } finally {
                env.close()
            }
        }

    @Test
    fun deletingAttachmentClearsTrackSubtitleAndScriptReferences() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val track =
                    TrackEntity(
                        id = "t-ref",
                        workId = "w-ref",
                        title = "Track 1",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 10_000L,
                        uri = "file:///tmp/01.mp3",
                        subtitleId = "att-sub",
                        scriptId = "att-script",
                    )
                seedWork(env, workId = "w-ref", sourceId = null, tracks = listOf(track))
                env.library.dao.clearTrackSubtitleRefs(listOf("att-sub"))
                env.library.dao.clearTrackScriptRefs(listOf("att-script"))
                val reloaded = env.library.dao.track("t-ref")!!
                assertNull(reloaded.subtitleId)
                assertNull(reloaded.scriptId)
            } finally {
                env.close()
            }
        }

    @Test
    fun dlsiteDetailsLoaderAcceptClearsStaleErrorsForFreshParts() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val loader =
                    app.whisp.ui.DlsiteDetailsLoader(
                        scope = backgroundScope,
                        library = env.library,
                        defaultClient =
                            DlsiteClient(
                                okhttp3.OkHttpClient(),
                                okhttp3.HttpUrl.Companion.run { "http://127.0.0.1:1/".toHttpUrl() },
                            ),
                    )
                val now = System.currentTimeMillis()
                // Force an error for "product"
                loader.load("w-err", "RJ01234567", part = "product", force = true)
                val deadline = System.currentTimeMillis() + 3_000L
                while (
                    loader.states.value["w-err"]?.errors?.containsKey("product") != true &&
                        System.currentTimeMillis() < deadline
                ) {
                    runCurrent()
                    Thread.sleep(10)
                }
                assertTrue(loader.states.value["w-err"]?.errors?.containsKey("product") == true)

                // Accepting a fresh complete snapshot must clear the stale "product" error
                loader.accept(
                    "w-err",
                    DlsiteDetails(
                        rj = "RJ01234567",
                        circle = "Fresh Circle",
                        productFetchedAt = now,
                        completeProduct = true,
                    ),
                )
                assertFalse(
                    "Fresh product details must clear stale product error",
                    loader.states.value["w-err"]?.errors?.containsKey("product") == true,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun dlsiteDetailsLoaderLoadWithFreshSeedAfterErrorKeepsSeedAndClearsError() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val loader =
                    app.whisp.ui.DlsiteDetailsLoader(
                        scope = backgroundScope,
                        library = env.library,
                        defaultClient =
                            DlsiteClient(
                                okhttp3.OkHttpClient(),
                                okhttp3.HttpUrl.Companion.run { "http://127.0.0.1:1/".toHttpUrl() },
                            ),
                    )
                val now = System.currentTimeMillis()
                loader.load("w-seed", "RJ01234568", part = "product", force = true)
                val deadline = System.currentTimeMillis() + 3_000L
                while (
                    loader.states.value["w-seed"]?.errors?.containsKey("product") != true &&
                        System.currentTimeMillis() < deadline
                ) {
                    runCurrent()
                    Thread.sleep(10)
                }
                assertTrue(loader.states.value["w-seed"]?.errors?.containsKey("product") == true)
                assertNull(loader.states.value["w-seed"]?.details)

                val seed =
                    DlsiteDetails(
                        rj = "RJ01234568",
                        circle = "Seed Circle",
                        productFetchedAt = now,
                        completeProduct = true,
                    )
                loader.load("w-seed", "RJ01234568", part = "product", seed = seed)
                val state = loader.states.value["w-seed"]!!
                assertEquals("Seed Circle", state.details?.circle)
                assertFalse(state.errors.containsKey("product"))
            } finally {
                env.close()
            }
        }

    @Test
    fun defaultAddAsmrOnePreservesExistingCustomMirrorAndCredentials() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val id = env.library.addAsmrOne()
                env.library.updateAsmrOneConfig(
                    sourceId = id,
                    name = "我的自建 Kikoeru",
                    root = "https://kikoeru.example.com/",
                    token = "secret-jwt-token",
                )
                val before = env.library.dao.source(id)!!
                assertEquals("我的自建 Kikoeru", before.name)
                assertEquals("https://kikoeru.example.com/", before.root)
                assertTrue(before.secret.isNotBlank())

                val returnedId = env.library.ensureDefaultAsmrOne()
                assertEquals(id, returnedId)
                val after = env.library.dao.source(id)!!
                assertEquals(before.name, after.name)
                assertEquals(before.root, after.root)
                assertEquals(before.secret, after.secret)
            } finally {
                env.close()
            }
        }

    @Test
    fun subtitleLoaderReloadsAutomaticallyWhenDefaultTrackSubtitleIdChanges() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val subFile = java.io.File(env.library.offlineDir, "att-new-sub")
                subFile.writeText("WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n新关联的字幕\n")
                val att =
                    AttachmentEntity(
                        id = "att-new-sub",
                        workId = "w-sub-live",
                        title = "01",
                        fileName = "01.vtt",
                        relativePath = "01.vtt",
                        kind = "subtitle",
                        uri = subFile.toURI().toString(),
                    )
                val track =
                    TrackEntity(
                        id = "t-sub-live",
                        workId = "w-sub-live",
                        title = "Track 1",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 60_000L,
                        uri = "file:///tmp/01.mp3",
                        subtitleId = null,
                    )
                seedWork(
                    env,
                    workId = "w-sub-live",
                    tracks = listOf(track),
                    attachments = listOf(att),
                )

                val loader =
                    app.whisp.ui.SubtitleLoader(
                        context = env.context,
                        scope = backgroundScope,
                        library = env.library,
                        settings = env.settings,
                    )
                loader.load(track.id, allowDeferred = false)
                runCurrent()
                assertTrue(loader.cues.value.isEmpty())
                assertNull(loader.activePrimaryId.value)

                // Link default subtitle on the currently active track.
                env.library.dao.updateTrackSubtitleId(track.id, att.id)
                val deadline = System.currentTimeMillis() + 3_000L
                while (loader.cues.value.isEmpty() && System.currentTimeMillis() < deadline) {
                    runCurrent()
                    Thread.sleep(10)
                }
                assertEquals(att.id, loader.activePrimaryId.value)
                assertEquals(1, loader.cues.value.size)
                assertEquals("新关联的字幕", loader.cues.value.single().text)
            } finally {
                env.close()
            }
        }

    @Test
    fun magneticBookmarkTargetIgnoresBookmarksOutsideVisibleWindow() {
        // Clip duration [0..60_000] with hidden bookmark at 61_000 must not snap when dragging near
        // 60_000.
        assertNull(
            app.whisp.ui.findMagneticBookmarkTarget(
                bookmarks = listOf(61_000L),
                rawNext = 59_800L,
                visibleStart = 0L,
                visibleEnd = 60_000L,
                snapThresholdMs = 2_000L,
            ),
        )
        // Fine window [20_000..40_000] must ignore bookmark at 19_500 and snap to visible 20_400.
        assertNull(
            app.whisp.ui.findMagneticBookmarkTarget(
                bookmarks = listOf(19_500L, 40_500L),
                rawNext = 20_000L,
                visibleStart = 20_000L,
                visibleEnd = 40_000L,
                snapThresholdMs = 900L,
            ),
        )
        assertEquals(
            20_400L,
            app.whisp.ui.findMagneticBookmarkTarget(
                bookmarks = listOf(19_500L, 20_400L),
                rawNext = 20_000L,
                visibleStart = 20_000L,
                visibleEnd = 40_000L,
                snapThresholdMs = 900L,
            ),
        )
    }

    @Test
    fun searchWorkSubtitlesPropagatesErrorWhenAllSubtitleFetchesFail() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val missingAtt =
                    AttachmentEntity(
                        id = "att-unreachable",
                        workId = "w-search-err",
                        title = "01",
                        fileName = "01.vtt",
                        relativePath = "01.vtt",
                        kind = "subtitle",
                        uri = "file:///nonexistent/whisp/missing-01.vtt",
                    )
                val track =
                    TrackEntity(
                        id = "t-search-err",
                        workId = "w-search-err",
                        title = "Track 1",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 60_000L,
                        uri = "file:///tmp/01.mp3",
                        subtitleId = missingAtt.id,
                    )
                val detail =
                    seedWork(
                        env,
                        workId = "w-search-err",
                        tracks = listOf(track),
                        attachments = listOf(missingAtt),
                    )
                val loader =
                    app.whisp.ui.SubtitleLoader(
                        context = env.context,
                        scope = backgroundScope,
                        library = env.library,
                        settings = env.settings,
                    )
                try {
                    loader.searchWorkSubtitles(detail, "台词")
                    fail("searchWorkSubtitles must throw when every subtitle attachment fails")
                } catch (_: Exception) {
                    // Expected: surfaces real fetch error instead of empty "no matches".
                }
            } finally {
                env.close()
            }
        }

    @Test
    fun computeTimelinePollDelayHonorsClipStartMsForCueBoundaries() {
        val cues =
            listOf(
                Cue(10_000L, 12_000L, "Early"),
                Cue(120_150L, 122_000L, "Clipped cue"),
            )
        // Relative position is 0ms with clipStartMs=120_000ms -> absolute position is 120_000ms,
        // so next cue boundary is 150ms away (not 500ms default / 10_000ms early cue).
        val delayMs =
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 0L,
                durationMs = 30_000L,
                speed = 1f,
                cues = cues,
                subtitleOffsetMs = 0L,
                clipStartMs = 120_000L,
            )
        assertEquals(150L, delayMs)
    }

    @Test
    fun switchingBetweenSameTrackPlaylistItemsClearsLoopDraftAndEmbeddedSubtitle() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val track =
                    TrackEntity(
                        id = "t-dup",
                        workId = "w-dup",
                        title = "Track 1",
                        fileName = "01.mp3",
                        relativePath = "01.mp3",
                        order = 1,
                        durationMs = 180_000L,
                        uri = "file:///tmp/t-dup.mp3",
                    )
                val detail = seedWork(env, workId = "w-dup", tracks = listOf(track))
                val plId = env.library.createPlaylist("Dup Clips")
                env.library.addToPlaylist(
                    plId,
                    detail.work.id,
                    track.id,
                    10_000L,
                    30_000L,
                    "Clip A",
                )
                env.library.addToPlaylist(
                    plId,
                    detail.work.id,
                    track.id,
                    60_000L,
                    90_000L,
                    "Clip B",
                )
                env.playback.playPlaylist(plId)
                runCurrent()
                assertEquals(2, env.fakePlayer.mediaItemCount)
                env.playback.setLoopDraftStart(15_000L)
                env.playback.embeddedSubtitle.value = "Old subtitle"
                assertEquals(15_000L, env.playback.loopDraftStart.value)

                // Move to second queue item sharing the same trackId.
                env.fakePlayer.seekTo(1, 0L)
                env.playback.refreshFromPlayer(env.fakePlayer)
                assertEquals(-1L, env.playback.loopDraftStart.value)
                assertEquals("", env.playback.embeddedSubtitle.value)
            } finally {
                env.close()
            }
        }

    @Test
    fun playbackRuntimeStartSchedulesIdleServiceTimeoutWhenNeverPlayed() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                // Never start playback and never send UI inactive events.
                advanceTimeBy(16 * 60_000L)
                runCurrent()
                assertTrue(
                    "PlaybackRuntime.start() must schedule idle service timeout for idle sessions",
                    env.idleServiceTimeoutCount >= 1,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun failedOpenResyncsOptimisticPlayWhenReadyFromActivePlayer() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv(output = FakeAudioOutputPort().apply { setWired() })
            try {
                val playingWork = seedWork(env, workId = "w-playing")
                env.playback.playWork(playingWork)
                runCurrent()
                assertTrue(env.fakePlayer.playWhenReady)
                assertTrue(env.playback.state.value.playWhenReady)

                // Start opening an unplayable detached work, toggle play optimistically while
                // opening, then let open fail.
                val brokenWork =
                    WorkDetails(
                        work =
                            WorkEntity(
                                id = "w-broken",
                                rj = null,
                                title = "Broken",
                                originalTitle = "Broken",
                                sourceId = null,
                            ),
                        tracks =
                            listOf(
                                TrackEntity(
                                    id = "t-broken",
                                    workId = "w-broken",
                                    title = "Missing",
                                    fileName = "01.mp3",
                                    relativePath = "01.mp3",
                                    order = 1,
                                    durationMs = 10_000L,
                                    uri = "file:///missing.mp3",
                                ),
                            ),
                        attachments = emptyList(),
                    )
                env.playback.playWork(brokenWork)
                // Toggle play while opening is in flight before coroutines drain.
                env.playback.togglePlay()
                assertFalse(env.playback.state.value.playWhenReady)

                runCurrent()
                assertTrue(
                    "Failed open must restore state.playWhenReady to live activePlayer.playWhenReady",
                    env.playback.state.value.playWhenReady,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun asmrCatalogControllerClearsFacetsWhenSwitchingSources() =
        runTest(StandardTestDispatcher()) {
            val controller =
                app.whisp.ui.AsmrCatalogController(
                    scope = backgroundScope,
                    fetchPage = { query, _ ->
                        if (query.sourceId == "s1") {
                            AsmrPage(
                                works =
                                    listOf(
                                        AsmrWork(
                                            id = 1L,
                                            title = "Work S1",
                                            rj = "RJ000001",
                                            artist = "Circle S1",
                                            coverUrl = null,
                                            facets =
                                                listOf(
                                                    AsmrFacet("circle", "Circle S1"),
                                                    AsmrFacet("va", "VA S1"),
                                                    AsmrFacet("tagw", "Tag S1"),
                                                ),
                                        ),
                                    ),
                                hasMore = false,
                                totalCount = 1,
                            )
                        } else {
                            AsmrPage(works = emptyList(), hasMore = false, totalCount = 0)
                        }
                    },
                    rememberSearch = {},
                )
            controller.submit(AsmrQuery("s1"))
            val deadline = System.currentTimeMillis() + 3_000L
            while (controller.facets.value.isEmpty() && System.currentTimeMillis() < deadline) {
                runCurrent()
                Thread.sleep(10)
            }
            assertTrue(controller.facets.value.any { it.name == "VA S1" })

            controller.submit(AsmrQuery("s2"))
            runCurrent()
            assertTrue(
                "Switching sources must clear previous source facets immediately",
                controller.facets.value.isEmpty(),
            )
        }

    @Test
    fun positiveSubtitleOffsetHidesZeroStartCueDuringLeadInAndSchedulesBoundary() {
        val cues = listOf(Cue(0L, 5_000L, "Opening line"))
        // With +3000ms offset, at playback position 1000ms adjusted time is -2000ms (not yet
        // active).
        assertEquals(-1, SubtitleTimeline.current(cues, 1_000L - 3_000L))
        // At 2850ms with +3000ms offset, adjusted time is -150ms -> boundary 0ms is 150ms away!
        val delayMs =
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 2_850L,
                durationMs = 60_000L,
                speed = 1f,
                cues = cues,
                subtitleOffsetMs = 3_000L,
            )
        assertEquals(150L, delayMs)
    }

    @Test
    fun rapidSubtitleOffsetUpdatesAlwaysPersistLatestValue() =
        runTest(StandardTestDispatcher()) {
            val env = createEnv()
            try {
                val detail = seedWork(env, workId = "w-off")
                val trackId = detail.tracks.first().id
                val j1 =
                    backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        env.library.setTrackSubtitleOffset(trackId, 250L)
                    }
                val j2 =
                    backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        env.library.setTrackSubtitleOffset(trackId, 500L)
                    }
                val j3 =
                    backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        env.library.setTrackSubtitleOffset(trackId, 750L)
                    }
                runCurrent()
                j1.join()
                j2.join()
                j3.join()
                assertEquals(750L, env.library.loadSubtitleOffset(trackId))
            } finally {
                env.close()
            }
        }
}
