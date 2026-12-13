// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import app.whisp.playback.PlaybackAudioPolicy
import app.whisp.testing.PairwiseGenerator
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/**
 * Pure-JVM Pairwise t=2 combinatorial matrix test verifying every cross-feature interaction inside
 * [PlaybackAudioPolicy]: audio offload, A-B loop, sleep timer (alarm vs coroutine vs fading),
 * stopAfterTrack, DSP/workGain, speed, gapless, wake mode, shake detector, volume arbitration, and
 * smart resume rewind.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackPolicyMatrixTest {
    @Test
    fun pairwiseSessionPolicyInvariantsHoldAcrossAllParameterPairs() {
        val domains: List<List<Any?>> =
            listOf(
                listOf(28, 29, 35), // sdkInt
                listOf(false, true), // loopActive
                listOf(false, true), // stopAfterTrack
                listOf(0L, 600_000L), // timerDeadlineMs
                listOf(false, true), // timerHandledByAlarm
                listOf(false, true), // timerFading
                listOf(false, true), // dspEffectsActive
                listOf(0.75f, 1.0f, 1.5f, 2.0f), // speed
                listOf(false, true), // gaplessPriority
                listOf(false, true), // shakeExtendTimer
                listOf(false, true), // isLocalOrDownloaded
                listOf(false, true), // isLoading
                listOf(
                    Player.STATE_IDLE,
                    Player.STATE_BUFFERING,
                    Player.STATE_READY,
                    Player.STATE_ENDED,
                ),
                listOf(false, true), // playWhenReady
                listOf(false, true), // sleepingForOffload
            )
        val matrix = PairwiseGenerator.generate(domains)
        PairwiseGenerator.assertFullPairwiseCoverage(domains, matrix)

        for ((idx, row) in matrix.withIndex()) {
            val sdkInt = row[0] as Int
            val loopActive = row[1] as Boolean
            val stopAfterTrack = row[2] as Boolean
            val timerDeadline = row[3] as Long
            val handledByAlarm = row[4] as Boolean
            val timerFading = row[5] as Boolean
            val dspActive = row[6] as Boolean
            val speed = row[7] as Float
            val gapless = row[8] as Boolean
            val shakeExtend = row[9] as Boolean
            val isLocal = row[10] as Boolean
            val isLoading = row[11] as Boolean
            val playbackState = row[12] as Int
            val playWhenReady = row[13] as Boolean
            val sleeping = row[14] as Boolean

            val input =
                PlaybackAudioPolicy.SessionInput(
                    sdkInt = sdkInt,
                    loopStartMs = if (loopActive) 5_000L else -1L,
                    loopEndMs = if (loopActive) 15_000L else -1L,
                    stopAfterTrack = stopAfterTrack,
                    timerDeadlineMs = timerDeadline,
                    timerHandledByAlarm = handledByAlarm,
                    timerFading = timerFading,
                    dspEffectsActive = dspActive,
                    speed = speed,
                    gaplessPriority = gapless,
                    shakeExtendTimer = shakeExtend,
                    isLocalOrDownloaded = isLocal,
                    isLoading = isLoading,
                    playbackState = playbackState,
                    playWhenReady = playWhenReady,
                    sleepingForOffload = sleeping,
                )
            val d = PlaybackAudioPolicy.resolveSession(input)
            val ctx = "row #$idx ($input)"

            // Invariant 1: Audio offload is enabled iff API>=29 and no AP-precision deadline/DSP.
            val needsApTimer = timerDeadline > 0L && (!handledByAlarm || timerFading)
            val expectedOffload = sdkInt >= 29 && !loopActive && !needsApTimer && !dspActive
            assertEquals("offloadEnabled mismatch at $ctx", expectedOffload, d.offloadEnabled)
            if (expectedOffload) {
                assertEquals(
                    AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED,
                    d.offloadPreferences.audioOffloadMode,
                )
                assertEquals(
                    abs(speed - 1f) > 0.01f,
                    d.offloadPreferences.isSpeedChangeSupportRequired,
                )
                assertEquals(gapless, d.offloadPreferences.isGaplessSupportRequired)
            } else {
                assertEquals(AudioOffloadPreferences.DEFAULT, d.offloadPreferences)
            }

            // Invariant 2: Pause at end of media item iff A-B loop OR stopAfterTrack is active.
            assertEquals(
                "pauseAtEndOfMediaItems mismatch at $ctx",
                loopActive || stopAfterTrack,
                d.pauseAtEndOfMediaItems,
            )

            // Invariant 3: Network wake lock only while actively streaming remote media.
            val expectedWake =
                if (isLocal || sleeping || (!isLoading && playbackState == Player.STATE_READY)) {
                    C.WAKE_MODE_LOCAL
                } else {
                    C.WAKE_MODE_NETWORK
                }
            assertEquals("wakeMode mismatch at $ctx", expectedWake, d.wakeMode)

            // Invariant 4: Accelerometer active ONLY when shake-to-extend enabled AND timer armed.
            assertEquals(
                "shakeDetectorActive mismatch at $ctx",
                shakeExtend && timerDeadline > 0L,
                d.shakeDetectorActive,
            )

            // Invariant 5: Periodic checkpoint suspended during offload sleep or pause/idle/ended.
            val expectedCheckpoint =
                !sleeping &&
                    playWhenReady &&
                    (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)
            assertEquals(
                "checkpointActive mismatch at $ctx",
                expectedCheckpoint,
                d.checkpointActive,
            )
        }
    }

    @Test
    fun volumeArbitrationExhaustivePrecedenceInvariantsHold() {
        val gains = listOf(0f, 0.15f, 0.5f, 0.8f, 1.0f)
        val bools = listOf(false, true)
        val fractions = listOf(0f, 0.5f, 1f)

        for (gain in gains) {
            for (extMuted in bools) {
                for (expiredMuted in bools) {
                    for (sleepFade in bools) {
                        for (softResume in bools) {
                            for (frac in fractions) {
                                val vol =
                                    PlaybackAudioPolicy.resolveVolume(
                                        PlaybackAudioPolicy.VolumeInput(
                                            configuredGain = gain,
                                            externallyMuted = extMuted,
                                            sleepTimerExpiredMuted = expiredMuted,
                                            sleepFadeActive = sleepFade,
                                            sleepFadeLinearFraction = frac,
                                            softResumeActive = softResume,
                                            softResumeLinearFraction = frac,
                                        ),
                                    )
                                assertTrue("Volume must stay in [0,1], got $vol", vol in 0f..1f)
                                assertTrue(
                                    "Volume must never exceed base gain",
                                    vol <= gain + 0.001f,
                                )
                                if (extMuted || expiredMuted || gain <= 0.01f) {
                                    assertEquals(0f, vol, 0.0001f)
                                } else if (sleepFade) {
                                    // Sleep fade always overrides soft resume fade with quadratic
                                    // curve.
                                    assertEquals(gain * frac * frac, vol, 0.0005f)
                                } else if (softResume) {
                                    assertTrue(vol >= minOf(gain, 0.02f) - 0.0005f)
                                    if (frac == 1f) assertEquals(gain, vol, 0.0005f)
                                } else {
                                    assertEquals(gain, vol, 0.0005f)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun smartResumeRewindRespectsLoopThresholdPositionAndStateBoundaries() {
        val threshold = PlaybackAudioPolicy.LONG_PAUSE_REWIND_THRESHOLD_MS
        // Enabled, paused >= 5m, no loop, READY, pos > 5s -> rewinds 3s.
        assertEquals(
            17_000L,
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = true,
                pausedAtElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + threshold,
                loopActive = false,
                currentPositionMs = 20_000L,
                playbackState = Player.STATE_READY,
            ),
        )
        // Suppressed when A-B loop is active (prevents jumping before A and clearing the loop!).
        assertNull(
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = true,
                pausedAtElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + threshold + 60_000L,
                loopActive = true,
                currentPositionMs = 20_000L,
                playbackState = Player.STATE_READY,
            ),
        )
        // Suppressed when pause duration < 5m, setting disabled, pos <= 5s, or not READY.
        assertNull(
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = true,
                pausedAtElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + threshold - 1L,
                loopActive = false,
                currentPositionMs = 20_000L,
                playbackState = Player.STATE_READY,
            ),
        )
        assertNull(
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = false,
                pausedAtElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + threshold + 10_000L,
                loopActive = false,
                currentPositionMs = 20_000L,
                playbackState = Player.STATE_READY,
            ),
        )
        assertNull(
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = true,
                pausedAtElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + threshold + 10_000L,
                loopActive = false,
                currentPositionMs = 5_000L,
                playbackState = Player.STATE_READY,
            ),
        )
        assertNull(
            PlaybackAudioPolicy.smartResumeRewindTargetMs(
                smartResumeRewind = true,
                pausedAtElapsedMs = 1_000L,
                nowElapsedMs = 1_000L + threshold + 10_000L,
                loopActive = false,
                currentPositionMs = 20_000L,
                playbackState = Player.STATE_BUFFERING,
            ),
        )
    }
}
