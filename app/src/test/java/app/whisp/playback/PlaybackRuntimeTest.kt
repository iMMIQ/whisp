// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import app.whisp.data.Cue
import app.whisp.data.DlsiteLoginRequired
import app.whisp.data.SettingsStore
import app.whisp.data.SourceEntity
import app.whisp.data.TrackEntity
import app.whisp.data.WorkEntity
import app.whisp.testing.FakeAudioOutputPort
import app.whisp.testing.FakeClock
import app.whisp.testing.FakePlaybackPlayerHost
import app.whisp.testing.FakePlayer
import app.whisp.testing.FakeSleepAlarmScheduler
import app.whisp.testing.TestWhispEnv
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackRuntimeTest {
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

                repeat(4) {
                    env.fakePlayer.play()
                    runCurrent()
                    advanceTimeBy(24L)
                    runCurrent()
                    env.fakePlayer.pause()
                    runCurrent()
                }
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

        player.removeMediaItem(0)
        loop.onTimelineChanged()
        assertEquals(listOf(1, 0), scheduledIndices)
    }

    @Test
    fun coordinatorReportErrorDoesNotDuplicateMessageAndIdleReleaseWorksWithoutController() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                env.recordedMessages.clear()
                env.playback.reportError("单次提示")
                runCurrent()
                assertEquals("单次提示", env.playback.error.value)
                assertTrue(env.recordedMessages.isEmpty())
                assertTrue(env.playback.releaseControllerIfIdle(requireNoActiveUi = true))
            } finally {
                env.close()
            }
        }

    @Test
    fun runtimeUsesMonotonicProgressTimestampsAndClearsSmartRewindOnManualSeek() =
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
                                .setExtras(Bundle().apply { putString("workId", "w1") })
                                .build(),
                        )
                        .build()
                val item2 =
                    MediaItem.Builder()
                        .setMediaId("t2")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(Bundle().apply { putString("workId", "w2") })
                                .build(),
                        )
                        .build()
                env.fakePlayer.setMediaItems(mutableListOf(item1, item2), 0, 20_000L)
                env.fakePlayer.prepare()
                env.fakePlayer.play()
                runCurrent()

                env.fakePlayer.pause()
                runCurrent()
                clock.advanceBy(600_000L)
                env.fakePlayer.seekTo(40_000L)
                runCurrent()
                env.fakePlayer.play()
                runCurrent()
                assertEquals(40_000L, env.fakePlayer.currentPosition)

                env.fakePlayer.seekTo(1, 5_000L)
                runCurrent()
                env.library.flushPlaybackProgress()
                val p1 = env.library.progress("w1")!!
                val p2 = env.library.progress("w2")!!
                assertTrue(p2.updatedAt > p1.updatedAt)
            } finally {
                env.close()
            }
        }

    @Test
    fun errorFormatterClassifiesCommonFailureModes() {
        val dlsiteError =
            PlaybackException(
                "expired",
                DlsiteLoginRequired(),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            )
        val dlsiteInfo = PlaybackErrorFormatter.describe(dlsiteError, "whisp-dlsite")
        assertTrue(dlsiteInfo.requiresDlsiteLogin)
        assertFalse(dlsiteInfo.canRetry)

        val asmrHttp403 =
            HttpDataSource.InvalidResponseCodeException(
                403,
                "Forbidden",
                null,
                emptyMap(),
                DataSpec(Uri.parse("https://asmr.one/test.mp3")),
                ByteArray(0),
            )
        val asmrInfo =
            PlaybackErrorFormatter.describe(
                PlaybackException(
                    "403",
                    asmrHttp403,
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                ),
                "whisp-asmr",
            )
        assertTrue(asmrInfo.canRefreshSource)
        assertTrue(asmrInfo.canRetry)

        val codecError =
            PlaybackException("decode", null, PlaybackException.ERROR_CODE_DECODING_FAILED)
        val codecInfo = PlaybackErrorFormatter.describe(codecError, "file")
        assertFalse(codecInfo.canRetry)
        assertTrue(codecInfo.message.contains("编码"))
    }

    @Test
    fun runtimeDisablesUnusedRenderersTracksSleepStopAndAdaptsCheckpointInterval() =
        runTest(StandardTestDispatcher()) {
            val dir = createTempDirectory("whisp-runtime-test").toFile()
            try {
                val clock = FakeClock(elapsedMs = 50_000L, wallMs = 1_700_000_000_000L)
                val settings =
                    SettingsStore.createIsolatedForTest(File(dir, "settings.json"), backgroundScope)
                val player = FakePlayer()
                val host = FakePlaybackPlayerHost(player)
                val alarm = FakeSleepAlarmScheduler(allowAlarm = true)
                var uiActive = false
                var savedCount = 0
                var surfaceRefreshCount = 0
                var hideArtworkCalls = 0
                val sleepStopHistory = mutableListOf<Boolean>()
                val runtime =
                    PlaybackRuntime(
                        host = host,
                        scope = backgroundScope,
                        ioScope = backgroundScope,
                        audioProcessor = WhispAudioProcessor(),
                        settingsStore = settings,
                        audioDevices = FakeAudioOutputPort(),
                        isTrackDownloaded = { true },
                        observeWorkVolumeDb = { flowOf(0f) },
                        onSaveProgress = { _, _ -> savedCount++ },
                        onRememberTrackPosition = { _, _ -> },
                        onUpdateDuration = { _, _ -> },
                        onPlaybackError = {},
                        onClearPlaybackError = {},
                        onPublishSessionExtras = { _, _, _, _ -> },
                        onSkipMsChanged = {},
                        onHideArtworkChanged = { hideArtworkCalls++ },
                        onShakeDetectorActiveChanged = {},
                        onSleepAutoStoppedChanged = { sleepStopHistory += it },
                        isUiActive = { uiActive },
                        onControllerStateChanged = {},
                        onRefreshSystemSurfaces = { surfaceRefreshCount++ },
                        onCloseIdlePools = {},
                        onMessage = {},
                        clock = clock,
                        sdkInt = 35,
                        alarmContext = null,
                        alarmScheduler = alarm,
                    )
                runtime.start()
                runCurrent()

                val disabled = player.trackSelectionParameters.disabledTrackTypes
                assertTrue(C.TRACK_TYPE_METADATA in disabled)
                assertTrue(C.TRACK_TYPE_IMAGE in disabled)
                assertTrue(C.TRACK_TYPE_CAMERA_MOTION in disabled)
                assertEquals(0, hideArtworkCalls)

                val item =
                    MediaItem.Builder()
                        .setMediaId("t1")
                        .setUri("file:///tmp/t1.mp3")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(Bundle().apply { putString("workId", "w1") })
                                .build(),
                        )
                        .build()
                player.setMediaItems(mutableListOf(item), 0, 10_000L)
                player.setTrackDuration("t1", 300_000L)
                player.prepare()
                player.play()
                runCurrent()

                val refreshesBeforeLoop = surfaceRefreshCount
                runtime.loop.set(5_000L, 20_000L)
                runCurrent()
                assertEquals(refreshesBeforeLoop, surfaceRefreshCount)

                val savesBeforeWait = savedCount
                clock.advanceBy(20_000L)
                advanceTimeBy(20_000L)
                runCurrent()
                assertEquals(savesBeforeWait, savedCount)

                clock.advanceBy(30_000L)
                advanceTimeBy(30_000L)
                runCurrent()
                assertEquals(savesBeforeWait + 1, savedCount)

                runtime.loop.clear()
                runtime.timer.setStopAfterTrack(true)
                runCurrent()
                player.simulateEndOfMediaItem()
                runCurrent()
                assertEquals(true, sleepStopHistory.lastOrNull())

                player.play()
                runCurrent()
                assertEquals(false, sleepStopHistory.lastOrNull())

                runtime.release()
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun timelinePollDelayTargetsExactCueBoundariesAndAdaptsWithoutCues() {
        val cues =
            listOf(
                Cue(startMs = 2_000L, endMs = 4_500L, text = "Line 1"),
                Cue(startMs = 4_200L, endMs = 8_000L, text = "Overlapping Line 2"),
                Cue(startMs = 15_000L, endMs = 18_000L, text = "Line 3"),
            )
        assertEquals(
            150L,
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 1_850L,
                durationMs = 600_000L,
                speed = 1.0f,
                cues = cues,
                subtitleOffsetMs = 0L,
            ),
        )
        assertEquals(4_200L, PlaybackCoordinator.nextCueBoundaryMs(cues, 4_050L))
        assertEquals(4_500L, PlaybackCoordinator.nextCueBoundaryMs(cues, 4_300L))
        assertEquals(
            500L,
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 9_000L,
                durationMs = 600_000L,
                speed = 1.0f,
                cues = cues,
                subtitleOffsetMs = 0L,
            ),
        )
        assertEquals(
            200L,
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 1_600L,
                durationMs = 600_000L,
                speed = 2.0f,
                cues = cues,
                subtitleOffsetMs = 0L,
            ),
        )
        assertEquals(
            150L,
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 2_350L,
                durationMs = 600_000L,
                speed = 1.0f,
                cues = cues,
                subtitleOffsetMs = 500L,
            ),
        )
        assertEquals(
            500L,
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 10_000L,
                durationMs = 1_200_000L,
                speed = 1.0f,
                cues = emptyList(),
                subtitleOffsetMs = 0L,
            ),
        )
        assertEquals(
            250L,
            PlaybackCoordinator.computeTimelinePollDelayMs(
                positionMs = 10_000L,
                durationMs = 120_000L,
                speed = 1.0f,
                cues = emptyList(),
                subtitleOffsetMs = 0L,
            ),
        )
    }

    @Test
    fun coordinatorCurrentPositionFallsBackSafelyOffApplicationLooper() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val fake = FakePlayer()
                fake.setMediaItems(
                    mutableListOf(
                        MediaItem.Builder().setMediaId("t1").setUri("content://t1").build(),
                    ),
                    0,
                    12_345L,
                )
                fake.prepare()
                val mainLooper = Looper.getMainLooper()
                val strictPlayer =
                    object : ForwardingPlayer(fake) {
                        override fun getApplicationLooper(): Looper = mainLooper

                        override fun getCurrentPosition(): Long {
                            check(Looper.myLooper() == mainLooper) {
                                "Player is accessed on the wrong thread."
                            }
                            return super.getCurrentPosition()
                        }
                    }
                env.playback.attach(
                    player = strictPlayer,
                    loop = env.runtime.loop,
                    timer = env.runtime.timer,
                    setVideoEnabled = {},
                )
                assertEquals(12_345L, env.playback.currentPosition())

                val bgResult = AtomicReference<Result<Long>>()
                val latch = CountDownLatch(1)
                Thread {
                    bgResult.set(runCatching { env.playback.currentPosition() })
                    latch.countDown()
                }
                    .start()
                assertTrue(latch.await(5, TimeUnit.SECONDS))
                assertEquals(12_345L, bgResult.get().getOrThrow())
            } finally {
                env.close()
            }
        }

    @Test
    fun disconnectedSleepTimerUsesElapsedRealtimeAndClearsMutuallyExclusivePendingFlags() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                // Simulate disconnected service (no activeTimer attached)
                env.playback.detach(env.fakePlayer)
                env.playback.setStopAfterTrack(true)
                assertTrue(env.playback.state.value.timerStopAfterTrack)
                assertEquals(0L, env.playback.state.value.timerEnd)

                // Extending timer clears pendingStopAfterTrack and uses elapsedRealtime (not wall
                // clock)
                val beforeElapsed = android.os.SystemClock.elapsedRealtime()
                env.playback.extendTimer(15)
                val afterElapsed = android.os.SystemClock.elapsedRealtime()
                val deadline = env.playback.state.value.timerEnd
                assertFalse(env.playback.state.value.timerStopAfterTrack)
                assertTrue(
                    "Deadline $deadline must be based on elapsedRealtime (~$beforeElapsed), not wall clock",
                    deadline in (beforeElapsed + 14 * 60_000L)..(afterElapsed + 16 * 60_000L),
                )

                // Canceling via setTimer(0) clears both timerEnd and stopAfterTrack
                env.playback.setStopAfterTrack(true)
                env.playback.setTimer(0)
                assertEquals(0L, env.playback.state.value.timerEnd)
                assertFalse(env.playback.state.value.timerStopAfterTrack)
            } finally {
                env.close()
            }
        }

    @Test
    fun firstQueueWindowIndexRespectsShuffleOrder() {
        val fake = FakePlayer()
        fake.setMediaItems(
            mutableListOf(
                MediaItem.Builder().setMediaId("a").setUri("content://a").build(),
                MediaItem.Builder().setMediaId("b").setUri("content://b").build(),
                MediaItem.Builder().setMediaId("c").setUri("content://c").build(),
            ),
            0,
            0L,
        )
        fake.setShuffleOrderIndices(intArrayOf(2, 0, 1))
        fake.shuffleModeEnabled = false
        assertEquals(0, firstQueueWindowIndex(fake))
        fake.shuffleModeEnabled = true
        assertEquals(2, firstQueueWindowIndex(fake))
    }

    @Test
    fun appGraphPlaybackInitDoesNotReenterDoubleInstance() {
        val ctx =
            androidx.test.core.app.ApplicationProvider.getApplicationContext<
                android.content.Context,
            >()
        val graph = app.whisp.AppGraph(ctx)
        var observerInstance: PlaybackCoordinator? = null
        val job =
            graph.mainScope.launch {
                graph.playbackInitialized.first { it }
                observerInstance = graph.playback
            }
        try {
            val primaryInstance = graph.playback
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertSame(
                "Synchronous playbackInitialized observer must receive the same PlaybackCoordinator instance",
                primaryInstance,
                observerInstance,
            )
            assertSame(primaryInstance, graph.playbackOrNull())
        } finally {
            job.cancel()
        }
    }

    @Test
    fun playerErrorPausesPlayWhenReadyAndSurfacesRetryLabel() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                env.fakePlayer.setMediaItems(
                    mutableListOf(
                        MediaItem.Builder().setMediaId("t-err").setUri("content://t-err").build(),
                    ),
                    0,
                    0L,
                )
                env.fakePlayer.prepare()
                env.fakePlayer.play()
                assertTrue(env.fakePlayer.playWhenReady)
                env.fakePlayer.simulatePlayerError(
                    PlaybackException(
                        "network fail",
                        null,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    ),
                )
                runCurrent()
                assertFalse(
                    "PlaybackException must clear playWhenReady",
                    env.fakePlayer.playWhenReady,
                )
                assertTrue(env.playback.state.value.failed)
                assertEquals("重试播放", app.whisp.ui.playControlLabel(env.playback.state.value))
            } finally {
                env.close()
            }
        }

    @Test
    fun markLoopStartClearsActiveAbLoop() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                env.fakePlayer.setMediaItems(
                    mutableListOf(
                        MediaItem.Builder().setMediaId("t-loop").setUri("content://t-loop").build(),
                    ),
                    0,
                    15_000L,
                )
                env.fakePlayer.setTrackDuration("t-loop", 60_000L)
                env.fakePlayer.prepare()
                env.playback.setLoop(10_000L, 20_000L)
                assertTrue(env.runtime.loop.active)

                env.playback.markLoopStart()
                assertFalse("markLoopStart must clear prior active loop", env.runtime.loop.active)
                assertEquals(15_000L, env.playback.loopDraftStart.value)
            } finally {
                env.close()
            }
        }

    @Test
    fun jumpToTimerStartAnchorPreservesAnchorWhenBlockedBySpeakerGuard() =
        runTest(StandardTestDispatcher()) {
            val env =
                TestWhispEnv.create(
                    scope = backgroundScope,
                    initialOutput = FakeAudioOutputPort(),
                )
            try {
                env.settings.update { it.copy(speakerGuard = true) }
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-anchor",
                            rj = null,
                            title = "Anchor Work",
                            originalTitle = "Anchor Work",
                            artist = "VA",
                            originalArtist = "VA",
                            sourceId = null,
                        ),
                    ),
                )
                env.library.dao.putTracks(
                    listOf(
                        TrackEntity(
                            id = "t-anchor",
                            workId = "w-anchor",
                            title = "Track",
                            fileName = "01.mp3",
                            relativePath = "01.mp3",
                            order = 1,
                            durationMs = 60_000L,
                            uri = "file:///tmp/t-anchor.mp3",
                        ),
                    ),
                )
                val saved =
                    app.whisp.data.PersistedSleepAnchor(
                        workId = "w-anchor",
                        trackId = "t-anchor",
                        positionMs = 12_000L,
                    )
                env.settings.saveSleepStartAnchor(saved)
                env.playback.jumpToTimerStartAnchor()
                val deadline = System.currentTimeMillis() + 3_000L
                while (
                    env.playback.speakerGuardPrompt.value == null &&
                        System.currentTimeMillis() < deadline
                ) {
                    runCurrent()
                    Thread.sleep(10)
                }
                assertNotNull(env.playback.speakerGuardPrompt.value)
                assertEquals(
                    "Anchor must remain preserved until Speaker Guard is confirmed",
                    saved,
                    env.settings.sleepStartAnchor.value,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun privateSessionMetadataStripsEmbeddedArtistAlbumAndArtwork() {
        val meta = privateSessionMetadata()
        assertEquals("正在收听", meta.title)
        assertEquals("正在收听", meta.displayTitle)
        assertNull(meta.artist)
        assertNull(meta.albumTitle)
        assertNull(meta.artworkData)
        assertNull(meta.artworkUri)
    }

    @Test
    fun abLoopClearAndTrackTransitionResetLastClearedBySeekWhenInactive() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                env.fakePlayer.setMediaItems(
                    mutableListOf(
                        MediaItem.Builder().setMediaId("t1").setUri("file:///tmp/t1.mp3").build(),
                        MediaItem.Builder().setMediaId("t2").setUri("file:///tmp/t2.mp3").build(),
                    ),
                    0,
                    15_000L,
                )
                env.fakePlayer.setTrackDuration("t1", 60_000L)
                env.fakePlayer.setTrackDuration("t2", 60_000L)
                env.fakePlayer.prepare()
                runCurrent()

                // 1. Seek outside active loop sets lastClearedLoop while loop becomes inactive.
                env.playback.setLoop(10_000L, 20_000L)
                assertTrue(env.runtime.loop.active)
                env.fakePlayer.seekTo(0, 35_000L)
                runCurrent()
                assertFalse(env.runtime.loop.active)
                assertEquals(LoopState(10_000L, 20_000L), env.playback.lastClearedLoop.value)

                // 2. markLoopStart() while inactive must clear lastClearedLoop so inline bar won't
                // pop up and clearLoop() won't resurrect the old banner.
                env.playback.markLoopStart()
                runCurrent()
                assertNull(env.playback.lastClearedLoop.value)
                assertEquals(35_000L, env.playback.loopDraftStart.value)

                // 3. Explicit clearLoop() after a seek-clear must also clear lastClearedLoop.
                env.playback.setLoop(5_000L, 12_000L)
                env.fakePlayer.seekTo(0, 25_000L)
                runCurrent()
                assertEquals(LoopState(5_000L, 12_000L), env.playback.lastClearedLoop.value)
                env.playback.clearLoop()
                runCurrent()
                assertNull(env.playback.lastClearedLoop.value)

                // 4. setLoopDraftStart() after a seek-clear must also clear lastClearedLoop.
                env.playback.setLoop(5_000L, 12_000L)
                env.fakePlayer.seekTo(0, 25_000L)
                runCurrent()
                assertEquals(LoopState(5_000L, 12_000L), env.playback.lastClearedLoop.value)
                env.playback.setLoopDraftStart(30_000L)
                runCurrent()
                assertNull(env.playback.lastClearedLoop.value)

                // 5. Track transition while inactive with lastClearedLoop must also clear it.
                env.playback.setLoop(5_000L, 12_000L)
                env.fakePlayer.seekTo(0, 25_000L)
                runCurrent()
                assertEquals(LoopState(5_000L, 12_000L), env.playback.lastClearedLoop.value)
                env.fakePlayer.seekTo(1, 0L)
                runCurrent()
                assertNull(env.playback.lastClearedLoop.value)
            } finally {
                env.close()
            }
        }

    @Test
    fun sleepTimerExpiredDuringDeepSleepDiscardsOnIdleAndNextPlayWithoutPausing() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val item =
                    MediaItem.Builder()
                        .setMediaId("t1")
                        .setUri("file:///tmp/t1.mp3")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(Bundle().apply { putString("workId", "w1") })
                                .build(),
                        )
                        .build()
                env.fakePlayer.setMediaItems(mutableListOf(item), 0, 5_000L)
                env.fakePlayer.setTrackDuration("t1", 300_000L)
                env.fakePlayer.prepare()
                runCurrent()

                // Set 1m timer while paused, then simulate deep sleep advancing elapsedRealtime
                // past the deadline while coroutine delay stays frozen.
                env.runtime.timer.setMinutes(1)
                assertTrue(env.runtime.timer.hasActiveTimer())
                env.clock.advanceBy(10 * 60_000L)

                // Idle check must clear the stale expired timer and allow service shutdown.
                assertFalse(env.runtime.timer.hasActiveTimer())
                assertEquals(0L, env.runtime.timer.deadlineMs)

                // Repeat: set timer, sleep past deadline, then user hits Play -> must NOT pause.
                env.runtime.timer.setMinutes(1)
                env.clock.advanceBy(10 * 60_000L)
                env.fakePlayer.play()
                runCurrent()
                assertEquals(0L, env.runtime.timer.deadlineMs)
                assertTrue(
                    "User play after deep-sleep expiry must keep playing",
                    env.fakePlayer.isPlaying,
                )
                assertFalse(env.playback.sleepAutoStopped.value)
            } finally {
                env.close()
            }
        }

    @Test
    fun jumpToTimerStartAnchorMatchesLaterClipInMultiClipPlaylistWithoutReplacingQueue() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(backgroundScope)
            try {
                val clip0 =
                    MediaItem.Builder()
                        .setMediaId("t1")
                        .setUri("file:///tmp/t1.mp3")
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(60_000L)
                                .setEndPositionMs(120_000L)
                                .build(),
                        )
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(Bundle().apply { putString("workId", "w1") })
                                .build(),
                        )
                        .build()
                val clip1 =
                    MediaItem.Builder()
                        .setMediaId("t1")
                        .setUri("file:///tmp/t1.mp3")
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(300_000L)
                                .setEndPositionMs(360_000L)
                                .build(),
                        )
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setExtras(Bundle().apply { putString("workId", "w1") })
                                .build(),
                        )
                        .build()
                env.fakePlayer.setMediaItems(mutableListOf(clip0, clip1), 1, 30_000L)
                env.fakePlayer.prepare()
                env.runtime.timer.setMinutes(15)
                // Advance to clip0 before jumping back to anchor recorded in clip1 (330_000ms).
                env.fakePlayer.seekTo(0, 10_000L)
                runCurrent()

                env.playback.jumpToTimerStartAnchor()
                runCurrent()

                assertEquals(2, env.fakePlayer.mediaItemCount)
                assertEquals(1, env.fakePlayer.currentMediaItemIndex)
                assertEquals(30_000L, env.fakePlayer.currentPosition)
            } finally {
                env.close()
            }
        }

    @Test
    fun privateSessionTimelineStripsExternalFilenameMediaIdAndUri() {
        val secretItem =
            MediaItem.Builder()
                .setMediaId("external|content://downloads/secret_whisper_private.flac")
                .setUri("content://downloads/secret_whisper_private.flac")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Secret Whisper")
                        .setExtras(
                            Bundle().apply {
                                putString("externalTitle", "secret_whisper_private.flac")
                                putString("workId", "w-secret")
                            },
                        )
                        .build(),
                )
                .build()
        val fake = FakePlayer()
        fake.setMediaItems(mutableListOf(secretItem), 0, 0L)
        val sanitized = PrivateSessionTimeline(fake.currentTimeline)
        val window = androidx.media3.common.Timeline.Window()
        sanitized.getWindow(0, window)

        assertEquals("正在收听", window.mediaItem.mediaMetadata.title)
        assertNull(window.mediaItem.mediaMetadata.extras)
        assertNull(window.mediaItem.localConfiguration)
        assertFalse(window.mediaItem.mediaId.contains("secret_whisper"))
        assertFalse(window.mediaItem.mediaId.startsWith("external|"))
    }
}
