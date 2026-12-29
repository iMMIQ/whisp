// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.combinatorial

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import app.whisp.AppLockScreen
import app.whisp.testing.PairwiseGenerator
import app.whisp.ui.WhispTheme
import app.whisp.ui.WindowExperiencePolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pairwise combinatorial matrix tests for [WindowExperiencePolicy] (AppLock × hideRecents ×
 * hideArtwork × PiP × bedsideDimMode × fullscreen × video playback) plus Robolectric Compose UI
 * verification that AppLock overlay preserves inner navigation/counter state and never replays
 * consumed external launch actions.
 */
@RunWith(RobolectricTestRunner::class)
class WindowExperiencePolicyMatrixTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun pairwiseActivityWindowPolicyEnforcesPrivacyPipAndLockInvariants() {
        val domains: List<List<Any?>> =
            listOf(
                listOf(28, 31, 33, 35), // sdkInt
                listOf(false, true), // activityResumed
                listOf(false, true), // appLockEnabled
                listOf(false, true), // appLocked
                listOf(false, true), // hideRecents
                listOf(false, true), // hideArtwork
                listOf(false, true), // hasVideo
                listOf(false, true), // videoPlaying
                listOf(false, true), // audioOnly
                listOf(false, true), // videoOutputActive
            )
        val matrix = PairwiseGenerator.generate(domains)
        PairwiseGenerator.assertFullPairwiseCoverage(domains, matrix)

        for ((idx, row) in matrix.withIndex()) {
            val input =
                WindowExperiencePolicy.ActivityInput(
                    sdkInt = row[0] as Int,
                    activityResumed = row[1] as Boolean,
                    appLockEnabled = row[2] as Boolean,
                    appLocked = row[3] as Boolean,
                    hideRecents = row[4] as Boolean,
                    hideArtwork = row[5] as Boolean,
                    hasVideo = row[6] as Boolean,
                    videoPlaying = row[7] as Boolean,
                    audioOnly = row[8] as Boolean,
                    videoOutputActive = row[9] as Boolean,
                )
            val d = WindowExperiencePolicy.resolveActivity(input)
            val ctx = "row #$idx ($input)"

            // Invariant 1: Locked app ALWAYS has FLAG_SECURE and NEVER auto-enters PiP.
            if (input.appLocked) {
                assertTrue("Locked app must enforce FLAG_SECURE at $ctx", d.flagSecure)
                assertFalse("Locked app must never enter auto-PiP at $ctx", d.autoPipEligible)
            }
            // Invariant 2: Recents screenshots disabled whenever hideRecents OR appLockEnabled.
            assertEquals(
                "recentsScreenshotEnabled mismatch at $ctx",
                !input.hideRecents && !input.appLockEnabled,
                d.recentsScreenshotEnabled,
            )
            // Invariant 3: Backgrounded on API 33+ with hideRecents enforces FLAG_SECURE.
            if (input.sdkInt >= 33 && input.hideRecents && !input.activityResumed) {
                assertTrue(
                    "Backgrounded hideRecents on API33+ must set FLAG_SECURE at $ctx",
                    d.flagSecure,
                )
            }
            // Invariant 4: PiP title respects hideArtwork privacy mask.
            assertEquals(if (input.hideArtwork) "正在收听" else "Whisp", d.pipTitle)
            // Invariant 5: Audio-only mode always suppresses PiP.
            if (input.audioOnly) assertFalse("audioOnly must block PiP at $ctx", d.autoPipEligible)
        }
    }

    @Test
    fun pairwisePlayerWindowPolicyPreventsBedsideDimAndFullscreenConflicts() {
        val domains: List<List<Any?>> =
            listOf(
                listOf(false, true), // appLocked
                listOf(false, true), // bedsideDimMode
                listOf(false, true), // fullscreen
                listOf(false, true), // videoActive
                listOf(false, true), // videoPlaying
                listOf(null, 0.2f, 0.85f), // fullscreenBrightnessOverride
            )
        val matrix = PairwiseGenerator.generate(domains)
        PairwiseGenerator.assertFullPairwiseCoverage(domains, matrix)

        for ((idx, row) in matrix.withIndex()) {
            val input =
                WindowExperiencePolicy.PlayerWindowInput(
                    appLocked = row[0] as Boolean,
                    bedsideDimMode = row[1] as Boolean,
                    fullscreen = row[2] as Boolean,
                    videoActive = row[3] as Boolean,
                    videoPlaying = row[4] as Boolean,
                    fullscreenBrightnessOverride = row[5] as Float?,
                )
            val d = WindowExperiencePolicy.resolvePlayerWindow(input)
            val ctx = "row #$idx ($input)"

            if (input.appLocked) {
                assertFalse(d.bedsideDimOverlayVisible)
                assertNull(d.screenBrightness)
                assertFalse(d.keepScreenOn)
                continue
            }
            // Fullscreen video never applies bedside 0.01f dim lock or dark scrim.
            if (input.fullscreen) {
                assertFalse(
                    "Fullscreen must hide bedside scrim at $ctx",
                    d.bedsideDimOverlayVisible,
                )
                assertEquals(input.fullscreenBrightnessOverride, d.screenBrightness)
                assertEquals(input.videoActive && input.videoPlaying, d.keepScreenOn)
            } else if (input.bedsideDimMode) {
                assertTrue(
                    "Bedside mode outside fullscreen must dim at $ctx",
                    d.bedsideDimOverlayVisible,
                )
                assertEquals(
                    WindowExperiencePolicy.BEDSIDE_DIM_BRIGHTNESS,
                    d.screenBrightness!!,
                    0.001f,
                )
                assertTrue(
                    "Bedside mode must keep screen on even when video paused at $ctx",
                    d.keepScreenOn,
                )
            } else {
                assertFalse(d.bedsideDimOverlayVisible)
                assertNull(d.screenBrightness)
                assertEquals(input.videoActive && input.videoPlaying, d.keepScreenOn)
            }
        }
    }

    @Test
    fun appLockRelockThresholdChecksTimeoutAndDeviceSecurity() {
        val t = WindowExperiencePolicy.RELOCK_BACKGROUND_TIMEOUT_MS
        assertTrue(
            WindowExperiencePolicy.shouldRelockOnResume(true, false, 10_000L, 10_000L + t, true),
        )
        assertFalse(
            WindowExperiencePolicy.shouldRelockOnResume(
                true,
                false,
                10_000L,
                10_000L + t - 1L,
                true,
            ),
        )
        assertFalse(
            WindowExperiencePolicy.shouldRelockOnResume(
                false,
                false,
                10_000L,
                10_000L + t + 10_000L,
                true,
            ),
        )
        assertFalse(
            WindowExperiencePolicy.shouldRelockOnResume(
                true,
                false,
                10_000L,
                10_000L + t + 10_000L,
                false,
            ),
        )
        assertFalse(
            WindowExperiencePolicy.shouldRelockOnResume(
                true,
                true,
                10_000L,
                10_000L + t + 10_000L,
                true,
            ),
        )
    }

    @Test
    fun appLockOverlayPreservesInnerStateAndNeverReplaysConsumedLaunchAction() {
        var lockedState by mutableStateOf(false)
        var launchCounter by mutableIntStateOf(1)
        var pendingAction by mutableStateOf<String?>("sleep-30")
        var executedActions = 0

        composeRule.setContent {
            var hasUnlockedOnce by rememberSaveable { mutableStateOf(!lockedState) }
            if (!lockedState) hasUnlockedOnce = true
            WhispTheme {
                Box(Modifier.fillMaxSize()) {
                    if (hasUnlockedOnce) {
                        var innerPage by rememberSaveable { mutableStateOf("Detail-RJ01") }
                        var handledCounter by rememberSaveable { mutableIntStateOf(0) }
                        val effectiveCounter = if (lockedState) 0 else launchCounter
                        val effectiveAction = if (lockedState) null else pendingAction
                        LaunchedEffect(effectiveCounter, effectiveAction) {
                            if (effectiveAction != null && effectiveCounter > handledCounter) {
                                handledCounter = effectiveCounter
                                executedActions++
                                if (launchCounter == effectiveCounter) pendingAction = null
                            }
                        }
                        Column {
                            Text("Route:$innerPage")
                            Button(onClick = { innerPage = "Player" }) { Text("GoPlayer") }
                        }
                    }
                    if (lockedState) {
                        AppLockScreen(error = null, onUnlock = { lockedState = false })
                    }
                }
            }
        }

        // Initial launch action runs once.
        composeRule.waitForIdle()
        assertEquals(1, executedActions)
        composeRule.onNodeWithText("GoPlayer").performClick()
        composeRule.onNodeWithText("Route:Player").assertExists()

        // Background relock shows AppLockScreen overlay.
        composeRule.runOnUiThread { lockedState = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Whisp 已锁定").assertIsDisplayed()

        // Unlocking preserves inner route ("Player") and MUST NOT replay the consumed launch
        // action!
        composeRule.onNodeWithText("验证解锁").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Whisp 已锁定").assertDoesNotExist()
        composeRule.onNodeWithText("Route:Player").assertExists()
        assertEquals("Consumed launch action must not replay after unlock", 1, executedActions)

        // A genuinely new external action after unlock executes once.
        composeRule.runOnUiThread {
            pendingAction = "open-storage"
            launchCounter++
        }
        composeRule.waitForIdle()
        assertEquals(2, executedActions)
    }
}
