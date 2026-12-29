// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WhispTextFieldPasswordTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun passwordFieldPropagatesInputAndHonorsExternalReset() {
        var secret by mutableStateOf("")
        composeRule.setContent {
            WhispTheme {
                WhispTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = "密码",
                    password = true,
                    modifier = Modifier.testTag("secret-field"),
                )
            }
        }

        composeRule.onNodeWithTag("secret-field").performTextInput("s3cr3t!")
        composeRule.waitForIdle()
        assertEquals("s3cr3t!", secret)

        // External clear (e.g. post-login reset) must clear OutlinedSecureTextField cleanly.
        composeRule.runOnUiThread { secret = "" }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("secret-field").performTextInput("next")
        composeRule.waitForIdle()
        assertEquals("next", secret)
    }

    @Test
    fun delayedEchoDoesNotOverwriteSubsequentInput() {
        var displayed by mutableStateOf("")
        val emitted = mutableListOf<String>()
        composeRule.setContent {
            WhispTheme {
                WhispTextField(
                    value = displayed,
                    onValueChange = { emitted += it },
                    label = "密码",
                    password = true,
                    modifier = Modifier.testTag("secret-field"),
                )
            }
        }

        val field = composeRule.onNodeWithTag("secret-field")
        field.performTextInput("a")
        composeRule.waitForIdle()
        field.performTextInput("b")
        composeRule.waitForIdle()
        assertEquals(listOf("a", "ab"), emitted)

        // Deliver a stale echo for the earlier keystroke; local state must keep "ab".
        composeRule.runOnUiThread { displayed = "a" }
        composeRule.waitForIdle()

        field.performTextInput("c")
        composeRule.waitForIdle()
        assertEquals("abc", emitted.last())

        // Once caught up, an external reset still clears the field cleanly.
        composeRule.runOnUiThread { displayed = "abc" }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { displayed = "" }
        composeRule.waitForIdle()

        field.performTextInput("z")
        composeRule.waitForIdle()
        assertEquals("z", emitted.last())
    }
}
