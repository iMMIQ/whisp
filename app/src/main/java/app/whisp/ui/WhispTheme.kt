// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Ink = Color(0xFF17101F)
val Surface = Color(0xFF24192D)
val SurfaceLow = Color(0xFF1D1426)
val SurfaceHigh = Color(0xFF2B1F36)
val Raised = Color(0xFF33253E)
val Rose = Color(0xFFEE9EBE)
val RoseContainer = Color(0xFF4A2A40)
val PlumContainer = Color(0xFF3B2744)
val Lavender = Color(0xFFD5B1E6)
val LavenderContainer = Color(0xFF39274A)
val Sage = Color(0xFF8FD3B6)
val SageContainer = Color(0xFF1D3A31)
val AmberWarm = Color(0xFFE7B68A)
val AmberContainer = Color(0xFF3F2B1D)
val Cream = Color(0xFFF9EDF3)
val Muted = Color(0xFFBBA9C5)
val ErrorRose = Color(0xFFF28B95)
val ErrorContainerDark = Color(0xFF4E1E28)
val ScrimDark = Color(0xFF0A060E)

private val AmoledInk = Color(0xFF000000)
private val AmoledSurfaceLow = Color(0xFF0E0A13)
private val AmoledSurface = Color(0xFF140F1B)
private val AmoledSurfaceHigh = Color(0xFF1C1525)
private val AmoledRaised = Color(0xFF261D31)

internal val LocalReducedMotion = staticCompositionLocalOf { false }

internal val LocalAmoledBlack = staticCompositionLocalOf { false }

internal val LocalBottomChromePadding = staticCompositionLocalOf { 0.dp }

internal val TabularNumeralStyle = TextStyle(fontFeatureSettings = "tnum")

internal val TextStyle.tnum: TextStyle
    get() = merge(TabularNumeralStyle)

private fun ts(
    size: Int,
    lineHeight: Int,
    weight: FontWeight = FontWeight.Normal,
    letterSpacing: TextUnit = TextUnit.Unspecified,
) =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = size.sp,
        fontWeight = weight,
        lineHeight = lineHeight.sp,
        letterSpacing = letterSpacing,
    )

private val WhispTypography =
    Typography(
        headlineLarge = ts(28, 36, FontWeight.SemiBold, (-0.4).sp),
        headlineMedium = ts(24, 31, FontWeight.SemiBold, (-0.25).sp),
        headlineSmall = ts(20, 27, FontWeight.SemiBold, (-0.15).sp),
        titleLarge = ts(18, 25, FontWeight.SemiBold),
        titleMedium = ts(16, 22, FontWeight.Medium),
        titleSmall = ts(14, 20, FontWeight.Medium),
        bodyLarge = ts(16, 25),
        bodyMedium = ts(14, 20),
        bodySmall = ts(12, 17),
        labelLarge = ts(14, 20, FontWeight.Medium),
        labelMedium = ts(12, 16, FontWeight.Medium),
        labelSmall = ts(11, 14, FontWeight.Medium),
    )

private val WhispShapes =
    Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(22.dp),
        extraLarge = RoundedCornerShape(28.dp),
    )

// Spatial motion uses critically damped springs for interruptible gesture continuity.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private class WhispMotionScheme(private val reduced: Boolean) : MotionScheme {
    private fun <T> spatial(stiffness: Float): FiniteAnimationSpec<T> =
        if (reduced) snap()
        else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = stiffness)

    override fun <T> defaultSpatialSpec() = spatial<T>(450f)

    override fun <T> fastSpatialSpec() = spatial<T>(700f)

    override fun <T> slowSpatialSpec() = spatial<T>(300f)

    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = tween(if (reduced) 0 else 150)

    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = tween(if (reduced) 0 else 100)

    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = tween(if (reduced) 0 else 220)
}

private fun whispColorScheme(amoledBlack: Boolean): ColorScheme {
    val bg = if (amoledBlack) AmoledInk else Ink
    val low = if (amoledBlack) AmoledSurfaceLow else SurfaceLow
    val mid = if (amoledBlack) AmoledSurface else Surface
    val high = if (amoledBlack) AmoledSurfaceHigh else SurfaceHigh
    val highest = if (amoledBlack) AmoledRaised else Raised
    return darkColorScheme(
        primary = Rose,
        onPrimary = Ink,
        primaryContainer = RoseContainer,
        onPrimaryContainer = Cream,
        secondary = Rose,
        onSecondary = Ink,
        secondaryContainer = PlumContainer,
        onSecondaryContainer = Rose,
        tertiary = Lavender,
        onTertiary = Ink,
        tertiaryContainer = LavenderContainer,
        onTertiaryContainer = Cream,
        background = bg,
        onBackground = Cream,
        surface = mid,
        onSurface = Cream,
        surfaceVariant = highest,
        onSurfaceVariant = Muted,
        surfaceContainerLowest = bg,
        surfaceContainerLow = low,
        surfaceContainer = mid,
        surfaceContainerHigh = high,
        surfaceContainerHighest = highest,
        surfaceTint = Color.Transparent,
        outline = Muted.copy(alpha = .34f),
        outlineVariant = Cream.copy(alpha = .10f),
        error = ErrorRose,
        onError = Ink,
        errorContainer = ErrorContainerDark,
        onErrorContainer = Color(0xFFFFD9DE),
        inverseSurface = Color(0xFF3A2B47),
        inverseOnSurface = Cream,
        inversePrimary = Rose,
        scrim = ScrimDark,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WhispTheme(
    reduceMotion: Boolean = false,
    amoledBlack: Boolean = false,
    content: @Composable () -> Unit,
) {
    val scheme = remember(amoledBlack) { whispColorScheme(amoledBlack) }
    CompositionLocalProvider(
        LocalReducedMotion provides reduceMotion,
        LocalAmoledBlack provides amoledBlack,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = WhispTypography,
            shapes = WhispShapes,
            motionScheme = remember(reduceMotion) { WhispMotionScheme(reduceMotion) },
            content = content,
        )
    }
}
