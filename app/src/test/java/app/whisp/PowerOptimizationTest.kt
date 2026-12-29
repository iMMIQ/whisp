// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import androidx.work.NetworkType
import app.whisp.data.Cue
import app.whisp.data.LibraryBackup
import app.whisp.data.LibraryDatabase
import app.whisp.data.OfflineStore
import app.whisp.data.SettingsStore
import app.whisp.data.SourceEntity
import app.whisp.data.TrackEntity
import app.whisp.data.WorkEntity
import app.whisp.playback.PlaybackAudioPolicy
import app.whisp.playback.PlaybackCoordinator
import app.whisp.playback.PlaybackRuntime
import app.whisp.playback.SleepTimerController
import app.whisp.playback.WhispAudioProcessor
import app.whisp.testing.FakeAudioOutputPort
import app.whisp.testing.FakeClock
import app.whisp.testing.FakePlaybackPlayerHost
import app.whisp.testing.FakePlayer
import app.whisp.testing.FakeSleepAlarmScheduler
import app.whisp.testing.TestWhispEnv
import app.whisp.ui.WindowExperiencePolicy
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PowerOptimizationTest {
    @Test
    fun hybridSleepTimerUsesInexactCruiseThenHandsOffToPrecisionLandingWithoutExactPermission() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 1_000_000L)
            val alarm = FakeSleepAlarmScheduler(allowAlarm = false, allowInexactAlarm = true)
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
            controller.setMinutes(60)
            // Stage 1: inexact alarm scheduled ~12 min before fade window; offload stays enabled!
            assertTrue(
                "Long timer without exact perm must enter Stage 1 cruise",
                controller.handledByAlarm,
            )
            assertTrue(controller.inexactCruiseActive)
            assertNotNull(alarm.scheduledInexactTriggerMs)
            assertNull(alarm.scheduledTriggerMs)
            val cruiseDecision =
                PlaybackAudioPolicy.resolveSession(
                    PlaybackAudioPolicy.SessionInput(
                        sdkInt = 35,
                        timerDeadlineMs = controller.deadlineMs,
                        timerHandledByAlarm = controller.handledByAlarm,
                        timerFading = controller.fading,
                        playWhenReady = true,
                        playbackState = Player.STATE_READY,
                    ),
                )
            assertTrue(
                "Stage 1 cruise must keep hardware Audio Offload enabled",
                cruiseDecision.offloadEnabled,
            )

            // Simulate Doze delivering the inexact alarm 5 minutes after the cruise target (~7 min
            // left).
            val wakeAt = alarm.scheduledInexactTriggerMs!! + 5 * 60_000L
            clock.advanceBy(wakeAt - clock.elapsedRealtimeMs())
            alarm.fireWake()
            runCurrent()

            // Stage 2: precision coroutine landing before fade-out; no re-arming loop.
            assertFalse(
                "Stage 2 must transition to precision coroutine landing",
                controller.handledByAlarm,
            )
            assertFalse(controller.inexactCruiseActive)
            assertNull(alarm.scheduledInexactTriggerMs)
            assertFalse(expired)

            // Advance through remaining wait + fade window until deadline expires.
            val remainingMs = controller.deadlineMs - clock.elapsedRealtimeMs()
            val stepMs = 1_000L
            var elapsed = 0L
            while (elapsed < remainingMs + 5_000L) {
                clock.advanceBy(stepMs)
                advanceTimeBy(stepMs)
                runCurrent()
                elapsed += stepMs
            }
            assertTrue("Timer must expire cleanly at deadline after Stage 2 handoff", expired)
            controller.release()
        }

    @Test
    fun shortSleepTimerWithoutExactPermissionEntersPrecisionDirectly() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 10_000L)
            val alarm = FakeSleepAlarmScheduler(allowAlarm = false, allowInexactAlarm = true)
            val controller =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = {},
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = alarm,
                )
            controller.register()
            controller.setMinutes(10)
            assertFalse(controller.handledByAlarm)
            assertFalse(controller.inexactCruiseActive)
            assertNull(alarm.scheduledInexactTriggerMs)
            controller.release()
        }

    @Test
    fun bedsideDimModeReleasesKeepScreenOnAfterSleepTimerAutoStopWhileKeepingDimVeil() {
        val manualPause =
            WindowExperiencePolicy.resolvePlayerWindow(
                WindowExperiencePolicy.PlayerWindowInput(
                    bedsideDimMode = true,
                    bedsideSleepStopped = false,
                    videoActive = false,
                    videoPlaying = false,
                ),
            )
        assertTrue(manualPause.bedsideDimOverlayVisible)
        assertEquals(
            WindowExperiencePolicy.BEDSIDE_DIM_BRIGHTNESS,
            manualPause.screenBrightness!!,
            0.001f,
        )
        assertTrue("Manual pause in bedside dim keeps screen on", manualPause.keepScreenOn)

        val afterSleepStop =
            WindowExperiencePolicy.resolvePlayerWindow(
                WindowExperiencePolicy.PlayerWindowInput(
                    bedsideDimMode = true,
                    bedsideSleepStopped = true,
                    videoActive = false,
                    videoPlaying = false,
                ),
            )
        assertTrue(
            "Dim veil remains so screen does not flash bright before timeout",
            afterSleepStop.bedsideDimOverlayVisible,
        )
        assertEquals(
            WindowExperiencePolicy.BEDSIDE_DIM_BRIGHTNESS,
            afterSleepStop.screenBrightness!!,
            0.001f,
        )
        assertFalse(
            "Sleep timer expiry must release keepScreenOn so display sleeps",
            afterSleepStop.keepScreenOn,
        )
    }

    @Test
    fun playbackRuntimeDisablesImageCameraRenderersTracksSleepStopAndAdaptsCheckpointInterval() =
        runTest(StandardTestDispatcher()) {
            val dir = createTempDirectory("whisp-power-test").toFile()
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

                // Unused renderers must all be disabled so Media3 offload scheduling stays active.
                val disabled = player.trackSelectionParameters.disabledTrackTypes
                assertTrue(C.TRACK_TYPE_METADATA in disabled)
                assertTrue(C.TRACK_TYPE_IMAGE in disabled)
                assertTrue(C.TRACK_TYPE_CAMERA_MOTION in disabled)
                assertEquals(
                    "Cold start with hideArtwork=false must not redundantly rewrite session artwork",
                    0,
                    hideArtworkCalls,
                )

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

                // A-B loop edits must not trigger widget/shortcut surface refreshes.
                val refreshesBeforeLoop = surfaceRefreshCount
                runtime.loop.set(5_000L, 20_000L)
                runCurrent()
                assertEquals(refreshesBeforeLoop, surfaceRefreshCount)

                // Background checkpoint cadence must be 45s (not 15s) when UI is inactive.
                val savesBeforeWait = savedCount
                clock.advanceBy(20_000L)
                advanceTimeBy(20_000L)
                runCurrent()
                assertEquals(
                    "No 15s checkpoint while UI is in background",
                    savesBeforeWait,
                    savedCount,
                )

                clock.advanceBy(30_000L)
                advanceTimeBy(30_000L)
                runCurrent()
                assertEquals(
                    "Checkpoint fires at 45s in background",
                    savesBeforeWait + 1,
                    savedCount,
                )

                // Stop-after-track sets sleepAutoStopped = true, resuming clears it.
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
        // Before first cue (1850ms -> 2000ms = 150ms).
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
        // Overlapping cues: at 4050ms next start is 4200ms (150ms), end of cue 1 is 4500ms.
        assertEquals(
            4_200L,
            PlaybackCoordinator.nextCueBoundaryMs(cues, 4_050L),
        )
        // At 4300ms next start is 15000ms, but cue 1 ends at 4500ms -> 200ms!
        assertEquals(
            4_500L,
            PlaybackCoordinator.nextCueBoundaryMs(cues, 4_300L),
        )
        // Long silence (9000ms -> next cue 15000ms) caps at 500ms instead of 100ms!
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
        // 2x speed halves real-time wait to next cue boundary (400ms media -> 200ms real).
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
        // Subtitle offset shifts cue boundary lookup accurately.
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
        // No cues: long track caps at 500ms, short track (<=3 min) caps at 250ms.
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
    fun saveProgressAndTrackPositionWritesBothTablesAtomicallyAndPreservesSubtitleOffset() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
            try {
                val dao = db.library()
                dao.putSource(SourceEntity("s1", "Local", "local", "content://root"))
                dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w1",
                            rj = null,
                            title = "Calm Rain",
                            originalTitle = "Calm Rain",
                            artist = "VA",
                            originalArtist = "VA",
                            origin = "local",
                            sourceId = "s1",
                        ),
                    ),
                )
                dao.putTracks(
                    listOf(
                        TrackEntity(
                            id = "t1",
                            workId = "w1",
                            title = "01",
                            fileName = "01.flac",
                            relativePath = "01.flac",
                            uri = "content://t1",
                            order = 1,
                        ),
                    ),
                )
                dao.upsertTrackSubtitleOffset("t1", -250L, 1_000L)

                dao.saveProgressAndTrackPosition("w1", "t1", 42_000L, 2_000L)
                val progress = dao.progress("w1")
                val state = dao.trackState("t1")
                assertEquals(42_000L, progress?.positionMs)
                assertEquals(42_000L, state?.positionMs)
                assertEquals(-250L, state?.subtitleOffsetMs)

                // Position 0 saves progress without clobbering remembered non-zero track position.
                dao.saveProgressAndTrackPosition("w1", "t1", 0L, 3_000L)
                assertEquals(0L, dao.progress("w1")?.positionMs)
                assertEquals(42_000L, dao.trackState("t1")?.positionMs)
            } finally {
                db.close()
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
    fun widgetInfoDisablesPeriodicBackgroundWakeups() {
        val context = RuntimeEnvironment.getApplication()
        val parser = context.resources.getXml(R.xml.whisp_widget_info)
        var updatePeriodMillis: Int? = null
        while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                for (i in 0 until parser.attributeCount) {
                    if (parser.getAttributeName(i) == "updatePeriodMillis") {
                        updatePeriodMillis = parser.getAttributeIntValue(i, -1)
                    }
                }
            }
            parser.next()
        }
        assertEquals(0, updatePeriodMillis)
    }

    @Test
    fun playbackCoordinatorCurrentPositionFallsBackSafelyOffApplicationLooper() =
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

                // Calling from a background IO thread must fall back to StateFlow instead of
                // throwing ExoPlayer's wrong-thread IllegalStateException.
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
}
