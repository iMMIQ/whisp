// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.MediaRouter2
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView

internal val LocalTouchFeedback = staticCompositionLocalOf { true }

internal val LocalVideoBoundsReporter = staticCompositionLocalOf<(Rect?) -> Unit> { {} }

internal val LocalPipMode = staticCompositionLocalOf { false }

internal val LocalAppLocked = staticCompositionLocalOf { false }

internal fun systemPrefersReducedMotion(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) == 0f
}
    .getOrDefault(false)

internal fun copyTextWithPrivacy(
    context: Context,
    label: String,
    text: String,
    sensitive: Boolean,
) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    if (sensitive && Build.VERSION.SDK_INT >= 33) {
        clip.description.extras =
            PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    cm.setPrimaryClip(clip)
}

internal enum class HapticKind {
    None,
    Tick,
    Confirm,
}

/** Feedback only accompanies explicit actions, never playback or subtitle following. */
internal class WhispHaptics(private val view: View, private val enabled: Boolean) {
    fun confirm() {
        if (enabled)
            view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                else HapticFeedbackConstants.CONTEXT_CLICK,
            )
    }

    fun tick() {
        if (enabled)
            view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
                else HapticFeedbackConstants.CLOCK_TICK,
            )
    }
}

@Composable
internal fun rememberWhispHaptics(): WhispHaptics {
    val view = LocalView.current
    val enabled = LocalTouchFeedback.current
    return remember(view, enabled) { WhispHaptics(view, enabled) }
}

internal fun openAudioOutput(context: Context) {
    try {
        if (
            Build.VERSION.SDK_INT >= 34 &&
                MediaRouter2.getInstance(context).showSystemOutputSwitcher()
        )
            return
        context.startActivity(
            Intent(
                if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_VOLUME
                else Settings.ACTION_SOUND_SETTINGS,
            ),
        )
    } catch (e: Exception) {
        if (e is android.content.ActivityNotFoundException || e is SecurityException) {
            Toast.makeText(context, "无法打开系统音频面板", Toast.LENGTH_SHORT).show()
        } else throw e
    }
}
