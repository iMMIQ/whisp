// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncedSliderTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun draggingPastDebounceAndReleasingDoesNotRevertToInitialValue() {
        var committed by mutableFloatStateOf(0f)
        val commits = mutableListOf<Float>()
        val previews = mutableListOf<Float>()
        composeRule.setContent {
            WhispTheme {
                Box(Modifier.width(300.dp)) {
                    SyncedSlider(
                        value = committed,
                        range = 0f..100f,
                        debounceCommitMs = 180L,
                        onPreview = { previews += it },
                        onValueChange = { next ->
                            commits += next
                            committed = next
                        },
                    )
                }
            }
        }

        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.performTouchInput {
            down(Offset(width * 0.1f, centerY))
            moveTo(Offset(width * 0.8f, centerY), delayMillis = 50L)
            advanceEventTime(250L)
        }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        assertTrue("Expected debounce commit near 80, got $commits", commits.any { it > 60f })

        slider.performTouchInput { up() }
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.waitForIdle()
        assertTrue(
            "Releasing after debounce commit must keep value > 60f (not revert to 0f), commits=$commits committed=$committed",
            committed > 60f && commits.last() > 60f,
        )
    }

    @Test
    fun continuingDragAfterDebounceEchoDoesNotSnapBackOnRelease() {
        var committed by mutableFloatStateOf(10f)
        val commits = mutableListOf<Float>()
        val previews = mutableListOf<Float>()
        composeRule.setContent {
            WhispTheme {
                Box(Modifier.width(300.dp)) {
                    SyncedSlider(
                        value = committed,
                        range = 0f..100f,
                        debounceCommitMs = 180L,
                        onPreview = { previews += it },
                        onValueChange = { next ->
                            commits += next
                            // Simulate synchronous echo only for the mid-drag debounce commit,
                            // while final commit is asynchronous (does not update committed yet).
                            if (commits.size == 1) committed = next
                        },
                    )
                }
            }
        }

        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.performTouchInput {
            down(Offset(width * 0.1f, centerY))
            moveTo(Offset(width * 0.5f, centerY), delayMillis = 50L)
            advanceEventTime(250L)
        }
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        assertTrue("Mid-drag debounce should echo around 50, got $committed", committed in 35f..65f)

        slider.performTouchInput {
            moveTo(Offset(width * 0.9f, centerY), delayMillis = 50L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(50L)
        composeRule.waitForIdle()
        assertTrue(
            "Release must commit near 90 without snapping back to mid-drag value $committed, previews=${previews.takeLast(3)} commits=$commits",
            commits.last() > 75f && previews.last() > 75f,
        )
    }
}
