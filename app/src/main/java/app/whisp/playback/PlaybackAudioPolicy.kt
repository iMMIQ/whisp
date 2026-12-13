// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import kotlin.math.abs

/**
 * Pure, deterministic arbitration layer for all interacting playback policies (audio offload, sleep
 * timer, A-B loop, DSP, volume fades, wake locks, checkpointing, smart resume rewind).
 */
@androidx.annotation.OptIn(UnstableApi::class)
object PlaybackAudioPolicy {
    const val LONG_PAUSE_REWIND_THRESHOLD_MS = 5 * 60_000L
    const val SMART_RESUME_REWIND_MS = 3_000L
    const val MIN_SMART_REWIND_POSITION_MS = 5_000L

    data class SessionInput(
        val sdkInt: Int,
        val loopStartMs: Long = -1L,
        val loopEndMs: Long = -1L,
        val stopAfterTrack: Boolean = false,
        val timerDeadlineMs: Long = 0L,
        val timerHandledByAlarm: Boolean = false,
        val timerFading: Boolean = false,
        val dspEffectsActive: Boolean = false,
        val speed: Float = 1f,
        val gaplessPriority: Boolean = false,
        val shakeExtendTimer: Boolean = false,
        val isLocalOrDownloaded: Boolean = true,
        val isLoading: Boolean = false,
        val playbackState: Int = Player.STATE_IDLE,
        val playWhenReady: Boolean = false,
        val sleepingForOffload: Boolean = false,
    )

    data class SessionDecision(
        val offloadEnabled: Boolean,
        val offloadPreferences: AudioOffloadPreferences,
        val pauseAtEndOfMediaItems: Boolean,
        val wakeMode: Int,
        val shakeDetectorActive: Boolean,
        val checkpointActive: Boolean,
    )

    data class VolumeInput(
        val configuredGain: Float,
        val externallyMuted: Boolean = false,
        val sleepTimerExpiredMuted: Boolean = false,
        val sleepFadeActive: Boolean = false,
        val sleepFadeLinearFraction: Float = 1f,
        val softResumeActive: Boolean = false,
        val softResumeLinearFraction: Float = 1f,
    )

    fun resolveSession(input: SessionInput): SessionDecision {
        val loopActive = input.loopStartMs >= 0L && input.loopEndMs > input.loopStartMs
        val handlerDeadlineMs =
            if (input.timerHandledByAlarm && !input.timerFading) 0L else input.timerDeadlineMs
        val offloadEnabled =
            AudioOffload.supported(input.sdkInt) &&
                !AudioOffload.needsPreciseDeadline(
                    loopStart = input.loopStartMs,
                    loopEnd = input.loopEndMs,
                    timerEnd = handlerDeadlineMs,
                    dspEffectsActive = input.dspEffectsActive,
                )
        val speedChanged = abs(input.speed - 1f) > 0.01f
        val offloadPrefs =
            AudioOffload.preferences(
                enabled = offloadEnabled,
                speedChangeRequired = speedChanged,
                gaplessRequired = input.gaplessPriority,
            )
        val idleBetweenBursts = !input.isLoading && input.playbackState == Player.STATE_READY
        val wakeMode =
            if (input.isLocalOrDownloaded || input.sleepingForOffload || idleBetweenBursts) {
                C.WAKE_MODE_LOCAL
            } else {
                C.WAKE_MODE_NETWORK
            }
        val checkpointActive =
            !input.sleepingForOffload &&
                input.playWhenReady &&
                (input.playbackState == Player.STATE_READY ||
                    input.playbackState == Player.STATE_BUFFERING)
        return SessionDecision(
            offloadEnabled = offloadEnabled,
            offloadPreferences = offloadPrefs,
            pauseAtEndOfMediaItems = loopActive || input.stopAfterTrack,
            wakeMode = wakeMode,
            shakeDetectorActive = input.shakeExtendTimer && input.timerDeadlineMs > 0L,
            checkpointActive = checkpointActive,
        )
    }

    fun resolveVolume(input: VolumeInput): Float {
        val base = input.configuredGain.coerceIn(0f, 1f)
        if (input.externallyMuted || input.sleepTimerExpiredMuted || base <= 0.01f) return 0f
        if (input.sleepFadeActive) {
            return base * SleepTimerController.perceptualFadeFactor(input.sleepFadeLinearFraction)
        }
        if (input.softResumeActive) {
            val f = input.softResumeLinearFraction.coerceIn(0f, 1f)
            return (base * (0.15f + 0.85f * f * f)).coerceAtLeast(minOf(base, 0.02f))
        }
        return base
    }

    fun smartResumeRewindTargetMs(
        smartResumeRewind: Boolean,
        pausedAtElapsedMs: Long,
        nowElapsedMs: Long,
        loopActive: Boolean,
        currentPositionMs: Long,
        playbackState: Int,
        thresholdMs: Long = LONG_PAUSE_REWIND_THRESHOLD_MS,
        rewindMs: Long = SMART_RESUME_REWIND_MS,
    ): Long? {
        if (!smartResumeRewind || pausedAtElapsedMs <= 0L || loopActive) return null
        if (nowElapsedMs - pausedAtElapsedMs < thresholdMs) return null
        if (
            currentPositionMs <= MIN_SMART_REWIND_POSITION_MS || playbackState != Player.STATE_READY
        )
            return null
        return (currentPositionMs - rewindMs).coerceAtLeast(0L)
    }
}
