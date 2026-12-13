// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.media3.common.util.UnstableApi
import app.whisp.data.*
import app.whisp.playback.*
import app.whisp.testing.*
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Stateful model-based random-walk test driving real
 * [PlaybackCoordinator] + [PlaybackRuntime] + [SleepTimerController] + [AbLoopController] + [WhispAudioProcessor] + [SettingsStore]
 * through randomized interleaved action sequences and asserting cross-feature invariants after
 * every step.
 *
 * Increase coverage in nightly runs via `-Dwhisp.stressSeeds=500`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackStatefulModelTest {
    private val seedCount: Int
        get() = System.getProperty("whisp.stressSeeds")?.toIntOrNull()?.coerceIn(1, 2000) ?: 30

    private val stepsPerSeed = 28

    @Test
    fun randomInterleavedPlaybackActionsPreserveAllCrossFeatureInvariants() {
        for (seed in 1..seedCount) {
            runSeed(seed.toLong())
        }
    }

    private fun runSeed(seed: Long) =
        runTest(StandardTestDispatcher()) {
            val rng = Random(seed)
            val output = FakeAudioOutputPort().apply { setWired("InitWired") }
            val env =
                TestWhispEnv.create(
                    scope = backgroundScope,
                    sdkInt = if (seed % 5L == 0L) 28 else 35,
                    allowAlarm = seed % 2L == 0L,
                    initialOutput = output,
                )
            val trace = mutableListOf<String>()
            try {
                env.library.dao.putSource(SourceEntity("s1", "NAS", "local", "content://root"))
                val work =
                    WorkEntity(
                        id = "w1",
                        rj = "RJ000777",
                        title = "Stateful Work",
                        originalTitle = "Stateful Work",
                        artist = "VA",
                        sourceId = "s1",
                    )
                val tracks =
                    (1..3).map { idx ->
                        TrackEntity(
                            id = "t$idx",
                            workId = work.id,
                            title = "Track $idx",
                            fileName = "0$idx.mp3",
                            relativePath = "0$idx.mp3",
                            order = idx,
                            durationMs = 60_000L,
                            uri = "file:///tmp/t$idx.mp3",
                        )
                    }
                env.library.dao.putWorks(listOf(work))
                env.library.dao.putTracks(tracks)
                tracks.forEach { env.fakePlayer.setTrackDuration(it.id, it.durationMs) }
                val detail = WorkDetails(work, tracks, emptyList())
                val bookmark =
                    BookmarkEntity(
                        id = "bm-loop",
                        workId = work.id,
                        trackId = tracks[0].id,
                        positionMs = 10_000L,
                        title = "Loop Clip",
                        endMs = 20_000L,
                    )

                // Seed initial play so queue exists for most operations.
                env.playback.playWork(detail)
                advanceTimeBy(300L)
                runCurrent()

                for (step in 1..stepsPerSeed) {
                    val action = rng.nextInt(18)
                    val label =
                        when (action) {
                            0 -> {
                                val track = tracks[rng.nextInt(tracks.size)]
                                val shuffle = rng.nextBoolean()
                                env.playback.playWork(detail, track.id, shuffle = shuffle)
                                "PlayWork(${track.id}, shuffle=$shuffle)"
                            }
                            1 -> {
                                val repeat = rng.nextBoolean()
                                env.playback.playBookmark(detail, bookmark, repeat = repeat)
                                "PlayBookmark(repeat=$repeat)"
                            }
                            2 -> {
                                env.playback.togglePlay()
                                "TogglePlay"
                            }
                            3 -> {
                                val pos = rng.nextLong(0L, 58_000L)
                                env.playback.seek(pos)
                                "Seek($pos)"
                            }
                            4 -> {
                                val a = rng.nextLong(1_000L, 40_000L)
                                val b = a + rng.nextLong(1_000L, 15_000L)
                                env.playback.setLoop(a, b)
                                "SetLoop($a..$b)"
                            }
                            5 -> {
                                env.playback.clearLoop()
                                "ClearLoop"
                            }
                            6 -> {
                                val mins = listOf(0, 1, 15, 30)[rng.nextInt(4)]
                                env.playback.setTimer(mins)
                                "SetTimer($mins)"
                            }
                            7 -> {
                                val stop = rng.nextBoolean()
                                env.playback.setStopAfterTrack(stop)
                                "SetStopAfterTrack($stop)"
                            }
                            8 -> {
                                val deadline = env.runtime.timer.deadlineMs
                                if (
                                    deadline > 0L && env.alarmScheduler.scheduledTriggerMs != null
                                ) {
                                    val delta = listOf(100L, 6_000L)[rng.nextInt(2)]
                                    env.clock.setElapsed(
                                        (deadline - delta).coerceAtLeast(
                                            env.clock.elapsedRealtimeMs(),
                                        ),
                                    )
                                    env.alarmScheduler.fireWake()
                                    "FireAlarmWake(left=$delta)"
                                } else {
                                    "FireAlarmWake(noop)"
                                }
                            }
                            9 -> {
                                val nextPos =
                                    (env.fakePlayer.currentPosition + rng.nextLong(2_000L, 25_000L))
                                        .coerceAtMost(60_000L)
                                env.fakePlayer.simulateAdvanceTo(nextPos)
                                "AdvancePlayback($nextPos)"
                            }
                            10 -> {
                                val gain = listOf(0.25f, 0.5f, 0.8f, 1.0f)[rng.nextInt(4)]
                                env.settings.update { it.copy(volumeGain = gain) }
                                "SetVolumeGain($gain)"
                            }
                            11 -> {
                                val swap = rng.nextBoolean()
                                val mono = rng.nextBoolean()
                                val night = rng.nextBoolean()
                                val hp = rng.nextBoolean()
                                val bal = listOf(-0.5f, 0f, 0.5f)[rng.nextInt(3)]
                                env.settings.update {
                                    it.copy(
                                        swapChannels = swap,
                                        monoAudio = mono,
                                        nightDynamics = night,
                                        highPassFilter = hp,
                                        stereoBalance = bal,
                                    )
                                }
                                "SetDsp(swap=$swap,mono=$mono,night=$night,hp=$hp,bal=$bal)"
                            }
                            12 -> {
                                val db = listOf(-6f, 0f, 6f)[rng.nextInt(3)]
                                env.library.updateWorkVolumeOffset(work.id, db)
                                "SetWorkGainDb($db)"
                            }
                            13 -> {
                                val spd = listOf(0.75f, 1.0f, 1.5f, 2.0f)[rng.nextInt(4)]
                                env.playback.setPlaybackSpeed(spd)
                                "SetSpeed($spd)"
                            }
                            14 -> {
                                val guard = rng.nextBoolean()
                                val shake = rng.nextBoolean()
                                val gapless = rng.nextBoolean()
                                val autoProf = rng.nextBoolean()
                                env.settings.update {
                                    it.copy(
                                        speakerGuard = guard,
                                        shakeExtendTimer = shake,
                                        gaplessPriority = gapless,
                                        autoDeviceAudioProfile = autoProf,
                                    )
                                }
                                "ToggleFlags(guard=$guard,shake=$shake,gapless=$gapless,autoProf=$autoProf)"
                            }
                            15 -> {
                                when (rng.nextInt(4)) {
                                    0 -> output.setSpeaker()
                                    1 -> output.setBluetooth("Buds-A")
                                    2 -> output.setBluetooth("Buds-B")
                                    else -> output.setWired("Wired-1")
                                }
                                "SwitchOutput(${output.output.value.deviceKey})"
                            }
                            16 -> {
                                if (env.playback.speakerGuardPrompt.value != null) {
                                    if (rng.nextBoolean()) {
                                        env.playback.confirmSpeakerPlayback()
                                        "ConfirmSpeakerGuard"
                                    } else {
                                        env.playback.dismissSpeakerGuard()
                                        "DismissSpeakerGuard"
                                    }
                                } else {
                                    val advanceMs = listOf(1_000L, 360_000L)[rng.nextInt(2)]
                                    env.clock.advanceBy(advanceMs)
                                    "AdvanceClock($advanceMs)"
                                }
                            }
                            else -> {
                                env.fakePlayer.simulateAudioFocusLoss()
                                "AudioFocusLoss"
                            }
                        }
                    trace += "step $step: $label"

                    // Let coroutines & short soft-fades settle (300ms covers the 8*24ms soft resume
                    // fade).
                    advanceTimeBy(300L)
                    runCurrent()

                    assertInvariants(env, seed, step, trace)
                }
            } finally {
                env.close()
            }
        }

    private fun assertInvariants(
        env: TestWhispEnv,
        seed: Long,
        step: Int,
        trace: List<String>,
    ) {
        val ctx = "seed=$seed step=$step\nTrace:\n${trace.joinToString("\n")}"
        val s = env.settings.settings.value
        val loop = env.runtime.loop
        val timer = env.runtime.timer
        val player = env.fakePlayer
        val uiState = env.playback.state.value

        // Invariant 1: pauseAtEndOfMediaItems matches (loop.active || timer.stopAfterTrack).
        assertEquals(
            "pauseAtEndOfMediaItems invariant violated at $ctx",
            loop.active || timer.stopAfterTrack,
            player.pauseAtEndOfMediaItems,
        )

        // Invariant 2: Shake detector active iff shakeExtendTimer && timerDeadline > 0.
        assertEquals(
            "shakeDetector invariant violated at $ctx",
            s.shakeExtendTimer && timer.deadlineMs > 0L,
            env.shakeDetectorActive,
        )

        // Invariant 3: AudioOffload TrackSelectionParameters matches PlaybackAudioPolicy.
        val lastDecision = env.runtime.lastSessionDecision
        assertNotNull("Session decision must be initialized at $ctx", lastDecision)
        if (AudioOffload.supported(if (seed % 5L == 0L) 28 else 35)) {
            assertEquals(
                "AudioOffload preference invariant violated at $ctx",
                lastDecision!!.offloadPreferences,
                player.trackSelectionParameters.audioOffloadPreferences,
            )
        }

        // Invariant 4: Active A-B loop is always structurally valid and bounded.
        if (loop.active) {
            assertTrue("Loop start < 0 at $ctx", loop.startMs >= 0L)
            assertTrue("Loop span < 500ms at $ctx", loop.endMs - loop.startMs >= 500L)
            if (player.duration > 0L) {
                assertTrue("Loop end > duration at $ctx", loop.endMs <= player.duration)
            }
        }

        // Invariant 5: Coordinator UI state mirrors loop & timer controllers accurately.
        assertEquals("UI loopStart desync at $ctx", loop.startMs, uiState.loopStart)
        assertEquals("UI loopEnd desync at $ctx", loop.endMs, uiState.loopEnd)
        assertEquals(
            "UI stopAfterTrack desync at $ctx",
            timer.stopAfterTrack,
            uiState.timerStopAfterTrack,
        )
        assertEquals("UI timerEnd desync at $ctx", timer.deadlineMs, uiState.timerEnd)

        // Invariant 6: Steady-state volume when playing & not fading matches configured settings
        // gain.
        if (player.isPlaying && !timer.fading) {
            assertEquals(
                "Steady playing volume drifted from settings.volumeGain at $ctx",
                s.volumeGain,
                player.volume,
                0.02f,
            )
        }

        // Invariant 7: Volume is always bounded within [0, 1].
        assertTrue("Volume out of range (${player.volume}) at $ctx", player.volume in 0f..1f)

        // Invariant 8: Speaker guard prompt is automatically dismissed when external output
        // connects.
        if (env.audioDevices.output.value.hasExternalOutput) {
            assertNull(
                "Speaker guard prompt lingered with external audio output at $ctx",
                env.playback.speakerGuardPrompt.value,
            )
        }
    }
}
