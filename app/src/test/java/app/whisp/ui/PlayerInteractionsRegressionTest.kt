// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import app.whisp.data.TrackEntity
import app.whisp.data.WorkDetails
import app.whisp.data.WorkEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlayerInteractionsRegressionTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun coverFocusPaneVerticalDragReachesDismissModifierWhenContentFits() {
        var totalDragY = 0f
        val work =
            WorkEntity(
                id = "w-cover",
                rj = "RJ000001",
                title = "Rainy Night",
                originalTitle = "Rainy Night",
                artist = "Voice Actor",
                originalArtist = "Voice Actor",
                sourceId = "s1",
            )
        val track =
            TrackEntity(
                id = "t-cover",
                workId = "w-cover",
                title = "Whisper Intro",
                fileName = "01.mp3",
                relativePath = "01.mp3",
                order = 1,
                durationMs = 60_000L,
            )
        val dismissModifier =
            Modifier.pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount -> totalDragY += dragAmount }
            }
        composeRule.setContent {
            WhispTheme {
                Box(Modifier.size(width = 400.dp, height = 720.dp)) {
                    CoverFocusPane(
                        detail = WorkDetails(work, listOf(track), emptyList()),
                        track = track,
                        coverImage = null,
                        video = false,
                        playing = false,
                        hasNext = false,
                        hasPrevious = false,
                        onSkipNext = {},
                        onSkipPrevious = {},
                        onToggleFavorite = null,
                        onOpenWorkDetail = null,
                        onAmbientPalette = {},
                        modifier = Modifier.fillMaxSize(),
                        dismissDragModifier = dismissModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("subtitle-pane").performTouchInput {
            down(Offset(centerX, centerY))
            moveTo(Offset(centerX, centerY + 180f), delayMillis = 80L)
            up()
        }
        composeRule.waitForIdle()

        assertTrue(
            "Downward drag over CoverFocusPane must reach parent dismissDragModifier, got $totalDragY",
            totalDragY > 100f,
        )
    }

    @Test
    fun subtitleOffsetStepperResyncsCleanlyAcrossTrackSwitchAndTimeout() {
        var activeTrackId by mutableStateOf("t1")
        var storedOffsetMs by mutableLongStateOf(0L)
        val writes = mutableListOf<Pair<String, Long>>()

        composeRule.setContent {
            WhispTheme {
                SubtitleOffsetStepper(
                    offsetMs = storedOffsetMs,
                    trackKey = activeTrackId,
                    onChange = { next -> writes += activeTrackId to next },
                )
            }
        }

        // User taps +1s on track 1 (pendingTargetMs = 1000L), then before DB echoes / 1.5s timeout
        // track automatically switches to track 2 (stored offset = 2000ms).
        composeRule.onNodeWithText("+1s").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("t1" to 1_000L), writes)
        composeRule.onNodeWithText("+1000 ms").assertIsDisplayed()

        activeTrackId = "t2"
        storedOffsetMs = 2_000L
        composeRule.waitForIdle()
        composeRule.onNodeWithText("+2000 ms").assertIsDisplayed()

        // Even after the old 1.5s timeout window passes, track 2 must stay at +2000 ms (never
        // revert to track 1's stale 0 ms).
        composeRule.mainClock.advanceTimeBy(2_000L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("+2000 ms").assertIsDisplayed()

        // Tapping +250 on track 2 writes 2250 ms for track 2 (not 250 ms!).
        composeRule.onNodeWithText("+250").performClick()
        composeRule.waitForIdle()
        assertEquals("t2" to 2_250L, writes.last())

        // Same-track external update during pending window: timeout must settle to latest
        // storedOffsetMs (500 ms), NOT the stale pre-click value (2000 ms).
        storedOffsetMs = 500L
        composeRule.mainClock.advanceTimeBy(2_000L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("+500 ms").assertIsDisplayed()
    }
}
