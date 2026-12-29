// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

/**
 * Pure, single-source-of-truth arbitration for Activity privacy/PiP/AppLock and Player
 * brightness/keepScreenOn combinations so competing UI effects never clobber each other.
 */
object WindowExperiencePolicy {
    const val BEDSIDE_DIM_BRIGHTNESS = 0.01f
    const val RELOCK_BACKGROUND_TIMEOUT_MS = 30_000L

    data class ActivityInput(
        val sdkInt: Int,
        val activityResumed: Boolean,
        val appLockEnabled: Boolean,
        val appLocked: Boolean,
        val hideRecents: Boolean,
        val hideArtwork: Boolean,
        val hasVideo: Boolean,
        val videoPlaying: Boolean,
        val audioOnly: Boolean,
        val videoOutputActive: Boolean,
    )

    data class ActivityDecision(
        val flagSecure: Boolean,
        val recentsScreenshotEnabled: Boolean,
        val autoPipEligible: Boolean,
        val pipTitle: String,
    )

    data class PlayerWindowInput(
        val appLocked: Boolean = false,
        val bedsideDimMode: Boolean = false,
        val bedsideSleepStopped: Boolean = false,
        val fullscreen: Boolean = false,
        val videoActive: Boolean = false,
        val videoPlaying: Boolean = false,
        val fullscreenBrightnessOverride: Float? = null,
    )

    data class PlayerWindowDecision(
        val bedsideDimOverlayVisible: Boolean,
        val screenBrightness: Float?,
        val keepScreenOn: Boolean,
    )

    fun resolveActivity(input: ActivityInput): ActivityDecision {
        val flagSecure =
            input.appLocked ||
                (input.sdkInt >= 33 && input.hideRecents && !input.activityResumed) ||
                (input.sdkInt < 33 && (input.hideRecents || input.appLockEnabled))
        val recentsScreenshotEnabled = !input.hideRecents && !input.appLockEnabled
        val autoPipEligible =
            !input.appLocked &&
                input.hasVideo &&
                input.videoPlaying &&
                !input.audioOnly &&
                input.videoOutputActive
        val pipTitle = if (input.hideArtwork) "正在收听" else "Whisp"
        return ActivityDecision(
            flagSecure = flagSecure,
            recentsScreenshotEnabled = recentsScreenshotEnabled,
            autoPipEligible = autoPipEligible,
            pipTitle = pipTitle,
        )
    }

    fun shouldRelockOnResume(
        appLockEnabled: Boolean,
        appLocked: Boolean,
        backgroundedAtElapsedMs: Long,
        nowElapsedMs: Long,
        deviceSecure: Boolean,
        timeoutMs: Long = RELOCK_BACKGROUND_TIMEOUT_MS,
    ): Boolean =
        appLockEnabled &&
            !appLocked &&
            deviceSecure &&
            backgroundedAtElapsedMs > 0L &&
            nowElapsedMs - backgroundedAtElapsedMs >= timeoutMs

    fun resolvePlayerWindow(input: PlayerWindowInput): PlayerWindowDecision {
        if (input.appLocked) {
            return PlayerWindowDecision(
                bedsideDimOverlayVisible = false,
                screenBrightness = null,
                keepScreenOn = false,
            )
        }
        val bedsideActive = input.bedsideDimMode && !input.fullscreen
        val screenBrightness =
            when {
                input.fullscreen -> input.fullscreenBrightnessOverride?.coerceIn(0.01f, 1f)
                bedsideActive -> BEDSIDE_DIM_BRIGHTNESS
                else -> null
            }
        val keepScreenOn =
            (bedsideActive && !input.bedsideSleepStopped) ||
                (input.videoActive && input.videoPlaying)
        return PlayerWindowDecision(
            bedsideDimOverlayVisible = bedsideActive,
            screenBrightness = screenBrightness,
            keepScreenOn = keepScreenOn,
        )
    }
}
