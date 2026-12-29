// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.app.Activity
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import app.whisp.data.ThemeMode

// Core brand palette (dark nocturnal defaults kept public for compatibility)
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

// Refined daylight porcelain / rose-plum palette
private val LightBg = Color(0xFFFAF6F9)
private val LightSurfaceLow = Color(0xFFF3ECF2)
private val LightSurface = Color(0xFFFFFFFF)
private val LightSurfaceHigh = Color(0xFFEDE3EC)
private val LightRaised = Color(0xFFE4D8E3)
private val LightRose = Color(0xFFB43D6E)
private val LightRoseContainer = Color(0xFFFFD8E6)
private val LightLavender = Color(0xFF7B4DA3)
private val LightLavenderContainer = Color(0xFFEFDDFB)
private val LightSage = Color(0xFF237A57)
private val LightSageContainer = Color(0xFFD4F3E5)
private val LightAmber = Color(0xFFB56625)
private val LightAmberContainer = Color(0xFFFFE5CE)
private val LightTextPrimary = Color(0xFF21162B)
private val LightTextMuted = Color(0xFF6B5B78)
private val LightError = Color(0xFFC4344B)
private val LightErrorContainer = Color(0xFFFFDADF)
private val LightInverseSurface = Color(0xFF2F233A)

@Immutable
data class WhispExtendedColors(
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val onAccent: Color,
    val accentContainer: Color,
    val secondaryAccent: Color,
    val positive: Color,
    val positiveContainer: Color,
    val warm: Color,
    val warmContainer: Color,
    val scrim: Color,
    val glassFill: Color,
    val glassBorder: Color,
    val glassHighlight: Color,
    val isDark: Boolean,
)

private fun darkExtendedColors(
    primary: Color,
    onPrimary: Color,
    primaryContainer: Color,
    secondary: Color,
    amoled: Boolean,
) =
    WhispExtendedColors(
        textPrimary = Cream,
        textSecondary = Muted,
        accent = primary,
        onAccent = onPrimary,
        accentContainer = primaryContainer,
        secondaryAccent = secondary,
        positive = Sage,
        positiveContainer = SageContainer,
        warm = AmberWarm,
        warmContainer = AmberContainer,
        scrim = ScrimDark,
        glassFill = (if (amoled) AmoledSurfaceHigh else SurfaceHigh).copy(alpha = 0.78f),
        glassBorder = Cream.copy(alpha = 0.13f),
        glassHighlight = Cream.copy(alpha = 0.08f),
        isDark = true,
    )

private fun lightExtendedColors(
    primary: Color,
    onPrimary: Color,
    primaryContainer: Color,
    secondary: Color,
) =
    WhispExtendedColors(
        textPrimary = LightTextPrimary,
        textSecondary = LightTextMuted,
        accent = primary,
        onAccent = onPrimary,
        accentContainer = primaryContainer,
        secondaryAccent = secondary,
        positive = LightSage,
        positiveContainer = LightSageContainer,
        warm = LightAmber,
        warmContainer = LightAmberContainer,
        scrim = Color(0xFF191020),
        glassFill = LightSurface.copy(alpha = 0.84f),
        glassBorder = LightTextPrimary.copy(alpha = 0.10f),
        glassHighlight = Color.White.copy(alpha = 0.65f),
        isDark = false,
    )

internal val LocalWhispColors = staticCompositionLocalOf {
    darkExtendedColors(Rose, Ink, RoseContainer, Lavender, amoled = false)
}

internal val LocalReducedMotion = staticCompositionLocalOf { false }

internal val LocalAmoledBlack = staticCompositionLocalOf { false }

internal val LocalBottomChromePadding = staticCompositionLocalOf { 0.dp }

internal val TabularNumeralStyle = TextStyle(fontFeatureSettings = "tnum")

internal val TextStyle.tnum: TextStyle
    get() = merge(TabularNumeralStyle)

internal val whispColors: WhispExtendedColors
    @Composable @ReadOnlyComposable get() = LocalWhispColors.current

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
        displaySmall = ts(34, 42, FontWeight.Bold, (-0.5).sp),
        headlineLarge = ts(28, 36, FontWeight.Bold, (-0.45).sp),
        headlineMedium = ts(24, 31, FontWeight.SemiBold, (-0.3).sp),
        headlineSmall = ts(20, 27, FontWeight.SemiBold, (-0.2).sp),
        titleLarge = ts(18, 25, FontWeight.SemiBold, (-0.1).sp),
        titleMedium = ts(16, 22, FontWeight.Medium),
        titleSmall = ts(14, 20, FontWeight.Medium),
        bodyLarge = ts(16, 25),
        bodyMedium = ts(14, 21),
        bodySmall = ts(12, 17),
        labelLarge = ts(14, 20, FontWeight.Medium),
        labelMedium = ts(12, 16, FontWeight.Medium),
        labelSmall = ts(11, 14, FontWeight.Medium, 0.15.sp),
    )

private val WhispShapes =
    Shapes(
        extraSmall = RoundedCornerShape(10.dp),
        small = RoundedCornerShape(14.dp),
        medium = RoundedCornerShape(18.dp),
        large = RoundedCornerShape(24.dp),
        extraLarge = RoundedCornerShape(30.dp),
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

private fun whispDarkColorScheme(amoledBlack: Boolean): ColorScheme {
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
        secondary = Lavender,
        onSecondary = Ink,
        secondaryContainer = PlumContainer,
        onSecondaryContainer = Cream,
        tertiary = Sage,
        onTertiary = Ink,
        tertiaryContainer = SageContainer,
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

private fun whispLightColorScheme(): ColorScheme =
    lightColorScheme(
        primary = LightRose,
        onPrimary = Color.White,
        primaryContainer = LightRoseContainer,
        onPrimaryContainer = Color(0xFF420D23),
        secondary = LightLavender,
        onSecondary = Color.White,
        secondaryContainer = LightLavenderContainer,
        onSecondaryContainer = Color(0xFF2D1148),
        tertiary = LightSage,
        onTertiary = Color.White,
        tertiaryContainer = LightSageContainer,
        onTertiaryContainer = Color(0xFF0A3322),
        background = LightBg,
        onBackground = LightTextPrimary,
        surface = LightSurface,
        onSurface = LightTextPrimary,
        surfaceVariant = LightRaised,
        onSurfaceVariant = LightTextMuted,
        surfaceContainerLowest = LightSurface,
        surfaceContainerLow = LightSurfaceLow,
        surfaceContainer = LightSurface,
        surfaceContainerHigh = LightSurfaceHigh,
        surfaceContainerHighest = LightRaised,
        surfaceTint = Color.Transparent,
        outline = LightTextMuted.copy(alpha = .36f),
        outlineVariant = LightTextPrimary.copy(alpha = .10f),
        error = LightError,
        onError = Color.White,
        errorContainer = LightErrorContainer,
        onErrorContainer = Color(0xFF470815),
        inverseSurface = LightInverseSurface,
        inverseOnSurface = Cream,
        inversePrimary = Rose,
        scrim = Color(0xFF191020),
    )

/**
 * Derives a vibrant, high-contrast accent color from an ambient cover sample so player controls
 * harmonize with the current artwork while maintaining WCAG readability in dark or light mode.
 */
internal fun deriveArtworkAccent(ambientPrimary: Color, isDark: Boolean): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(ambientPrimary.toArgb(), hsv)
    // Fall back gently toward brand rose when the cover is nearly grayscale.
    if (hsv[1] < 0.08f) return if (isDark) Rose else LightRose
    return if (isDark) {
        hsv[1] = hsv[1].coerceIn(0.32f, 0.62f)
        hsv[2] = hsv[2].coerceIn(0.84f, 0.96f)
        Color(android.graphics.Color.HSVToColor(hsv))
    } else {
        hsv[1] = hsv[1].coerceIn(0.52f, 0.78f)
        hsv[2] = hsv[2].coerceIn(0.48f, 0.66f)
        Color(android.graphics.Color.HSVToColor(hsv))
    }
}

internal fun deriveArtworkContainer(accent: Color, isDark: Boolean): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(accent.toArgb(), hsv)
    return if (isDark) {
        hsv[1] = (hsv[1] * 0.78f).coerceIn(0.24f, 0.56f)
        hsv[2] = 0.28f
        Color(android.graphics.Color.HSVToColor(hsv))
    } else {
        hsv[1] = (hsv[1] * 0.30f).coerceIn(0.10f, 0.24f)
        hsv[2] = 0.96f
        Color(android.graphics.Color.HSVToColor(hsv))
    }
}

@Composable
internal fun WhispArtworkAccentOverride(
    ambientPrimary: Color?,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    val baseScheme = MaterialTheme.colorScheme
    val baseExt = whispColors
    val reduced = LocalReducedMotion.current
    val targetPrimary =
        remember(ambientPrimary, enabled, baseExt.isDark, baseScheme.primary) {
            if (enabled && ambientPrimary != null) {
                deriveArtworkAccent(ambientPrimary, baseExt.isDark)
            } else {
                baseScheme.primary
            }
        }
    val targetContainer =
        remember(targetPrimary, enabled, baseExt.isDark, baseScheme.primaryContainer) {
            if (enabled && ambientPrimary != null) {
                deriveArtworkContainer(targetPrimary, baseExt.isDark)
            } else {
                baseScheme.primaryContainer
            }
        }
    val animPrimary by
        animateColorAsState(
            targetPrimary,
            tween(if (reduced) 0 else 420, easing = FastOutSlowInEasing),
            label = "artwork-accent-primary",
        )
    val animContainer by
        animateColorAsState(
            targetContainer,
            tween(if (reduced) 0 else 420, easing = FastOutSlowInEasing),
            label = "artwork-accent-container",
        )
    val onAccent = if (animPrimary.luminance() > 0.45f) Ink else Color.White
    val overriddenScheme =
        baseScheme.copy(
            primary = animPrimary,
            onPrimary = onAccent,
            primaryContainer = animContainer,
            inversePrimary = animPrimary,
        )
    val overriddenExt =
        baseExt.copy(
            accent = animPrimary,
            onAccent = onAccent,
            accentContainer = animContainer,
        )
    CompositionLocalProvider(LocalWhispColors provides overriddenExt) {
        MaterialTheme(
            colorScheme = overriddenScheme,
            typography = MaterialTheme.typography,
            shapes = MaterialTheme.shapes,
            content = content,
        )
    }
}

/** Layered translucent specular glass container for floating bars, HUDs, and overlays. */
@Composable
internal fun Modifier.whispGlassSurface(
    shape: Shape,
    tint: Color? = null,
    borderColor: Color? = null,
    borderWidth: Dp = 0.75.dp,
): Modifier {
    val ext = whispColors
    val fillBase = tint ?: ext.glassFill
    val topGlow = ext.glassHighlight
    val rimColor = borderColor ?: ext.glassBorder
    val brush =
        remember(fillBase, topGlow) {
            Brush.verticalGradient(
                0f to lerp(fillBase, topGlow, 0.24f),
                0.35f to fillBase,
                1f to fillBase.copy(alpha = (fillBase.alpha + 0.08f).coerceAtMost(0.96f)),
            )
        }
    return this.clip(shape).background(brush).border(borderWidth, rimColor, shape)
}

private fun android.content.Context.findActivity(): Activity? {
    var cur = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur
        cur = cur.baseContext
    }
    return null
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WhispTheme(
    reduceMotion: Boolean = false,
    amoledBlack: Boolean = false,
    themeMode: String = ThemeMode.DARK,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val isDark =
        when (themeMode) {
            ThemeMode.LIGHT -> false
            ThemeMode.SYSTEM -> systemDark
            else -> true
        }
    val effectiveAmoled = isDark && amoledBlack
    val context = LocalContext.current
    val view = LocalView.current
    val scheme =
        remember(isDark, effectiveAmoled, dynamicColor, context) {
            if (dynamicColor && Build.VERSION.SDK_INT >= 31) {
                val dyn =
                    if (isDark) dynamicDarkColorScheme(context)
                    else dynamicLightColorScheme(context)
                if (effectiveAmoled) {
                    dyn.copy(
                        background = AmoledInk,
                        surface = AmoledSurface,
                        surfaceContainerLowest = AmoledInk,
                        surfaceContainerLow = AmoledSurfaceLow,
                        surfaceContainer = AmoledSurface,
                        surfaceContainerHigh = AmoledSurfaceHigh,
                        surfaceContainerHighest = AmoledRaised,
                        surfaceTint = Color.Transparent,
                    )
                } else {
                    dyn.copy(surfaceTint = Color.Transparent)
                }
            } else {
                if (isDark) whispDarkColorScheme(effectiveAmoled) else whispLightColorScheme()
            }
        }
    val extended =
        remember(scheme, isDark, effectiveAmoled) {
            if (isDark) {
                darkExtendedColors(
                    primary = scheme.primary,
                    onPrimary = scheme.onPrimary,
                    primaryContainer = scheme.primaryContainer,
                    secondary = scheme.secondary,
                    amoled = effectiveAmoled,
                )
            } else {
                lightExtendedColors(
                    primary = scheme.primary,
                    onPrimary = scheme.onPrimary,
                    primaryContainer = scheme.primaryContainer,
                    secondary = scheme.secondary,
                )
            }
        }
    if (!view.isInEditMode) {
        SideEffect {
            val window = context.findActivity()?.window ?: return@SideEffect
            val insets = WindowCompat.getInsetsController(window, view)
            insets.isAppearanceLightStatusBars = !isDark
            insets.isAppearanceLightNavigationBars = !isDark
        }
    }
    CompositionLocalProvider(
        LocalReducedMotion provides reduceMotion,
        LocalAmoledBlack provides effectiveAmoled,
        LocalWhispColors provides extended,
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
