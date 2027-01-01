// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.whisp.data.LibraryLayout
import app.whisp.data.LibrarySort
import app.whisp.data.ProgressEntity
import app.whisp.data.Settings
import app.whisp.data.ThemeMode
import app.whisp.data.TrackSummary
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VisualHelpersTest {
    @Test
    fun ambientSamplingClampsBrightCoversToNocturnalRange() {
        val bright =
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                eraseColor(AndroidColor.rgb(255, 240, 120))
            }
        try {
            val sampled = sampleAmbientPalette("test-bright-cover", bright).primary
            val hsv = FloatArray(3)
            AndroidColor.colorToHSV(sampled.toArgb(), hsv)
            assertTrue("Ambient saturation must stay muted (${hsv[1]})", hsv[1] in 0.17f..0.53f)
            assertTrue("Ambient brightness must stay muted (${hsv[2]})", hsv[2] in 0.17f..0.35f)
            assertEquals(sampled, cachedAmbientPalette("test-bright-cover")?.primary)
        } finally {
            bright.recycle()
        }
    }

    @Test
    fun amoledSettingDefaultsOffAndPreservesNormalization() {
        val defaults = Settings()
        assertFalse(defaults.amoledBlack)
        assertTrue(defaults.copy(amoledBlack = true).normalized().amoledBlack)
        assertEquals(10, defaults.skipSeconds)
        assertEquals(15, defaults.copy(skipSeconds = 15).normalized().skipSeconds)
        assertEquals(10, defaults.copy(skipSeconds = 99).normalized().skipSeconds)
        assertEquals(
            LibrarySort.RECENT,
            defaults.copy(librarySort = LibrarySort.RECENT).normalized().librarySort,
        )
        assertEquals(
            LibrarySort.ADDED_DESC,
            defaults.copy(librarySort = "invalid").normalized().librarySort,
        )
        assertEquals(LibraryLayout.GRID, defaults.libraryLayout)
        assertEquals(
            LibraryLayout.COMPACT_GRID,
            defaults.copy(libraryLayout = LibraryLayout.COMPACT_GRID).normalized().libraryLayout,
        )
        assertEquals(
            LibraryLayout.LIST,
            defaults.copy(libraryLayout = LibraryLayout.LIST).normalized().libraryLayout,
        )
        assertEquals(
            LibraryLayout.GRID,
            defaults.copy(libraryLayout = "invalid").normalized().libraryLayout,
        )
    }

    @Test
    fun adaptiveWorkGridAvoidsSingleColumnCollapseOn360dpPhones() {
        // 360dp phone with 16dp horizontal padding on each side -> 328dp available width.
        val density = Density(density = 3f)
        val standardCells = WhispAdaptiveGridCells(minSize = 148.dp, minColumns = 2)
        val compactCells = WhispAdaptiveGridCells(minSize = 104.dp, minColumns = 3)
        with(density) {
            val spacing12 = 12.dp.roundToPx()
            val spacing8 = 8.dp.roundToPx()

            val cols360Standard =
                with(standardCells) { calculateCrossAxisCellSizes(328.dp.roundToPx(), spacing12) }
            assertEquals("360dp phone must render 2 standard columns", 2, cols360Standard.size)
            assertEquals(328.dp.roundToPx() - spacing12, cols360Standard.sum())

            val cols320Standard =
                with(standardCells) { calculateCrossAxisCellSizes(288.dp.roundToPx(), spacing12) }
            assertEquals("320dp phone must still render 2 columns", 2, cols320Standard.size)

            val cols600Standard =
                with(standardCells) { calculateCrossAxisCellSizes(568.dp.roundToPx(), spacing12) }
            assertEquals(3, cols600Standard.size)

            val cols360Compact =
                with(compactCells) { calculateCrossAxisCellSizes(336.dp.roundToPx(), spacing8) }
            assertEquals("360dp phone must render 3 compact columns", 3, cols360Compact.size)
            assertEquals(336.dp.roundToPx() - spacing8 * 2, cols360Compact.sum())

            val cols600Compact =
                with(compactCells) { calculateCrossAxisCellSizes(576.dp.roundToPx(), spacing8) }
            assertEquals(5, cols600Compact.size)
        }
        assertEquals(
            WhispAdaptiveGridCells(148.dp, 2),
            WhispAdaptiveGridCells(148.dp, 2),
        )
        assertNotEquals(standardCells, compactCells)
        assertEquals(WhispIcons.Outlined.GridView, libraryLayoutIcon(LibraryLayout.GRID))
        assertEquals(WhispIcons.Outlined.Apps, libraryLayoutIcon(LibraryLayout.COMPACT_GRID))
        assertEquals(
            WhispIcons.AutoMirrored.Outlined.ViewList,
            libraryLayoutIcon(LibraryLayout.LIST),
        )
    }

    @Test
    fun workProgressFractionComputesRealRatioInsteadOfFullBar() {
        val tracks =
            listOf(
                TrackSummary("t1", "w1", 1, 60_000),
                TrackSummary("t2", "w1", 2, 60_000),
            )
        assertNull(workProgressFraction(tracks, null))
        assertNull(workProgressFraction(tracks, ProgressEntity("w1", "t1", 0)))
        assertEquals(
            0.25f,
            workProgressFraction(tracks, ProgressEntity("w1", "t1", 30_000))!!,
            0.001f,
        )
        assertEquals(
            0.75f,
            workProgressFraction(tracks, ProgressEntity("w1", "t2", 30_000))!!,
            0.001f,
        )
        val unknownDur = listOf(TrackSummary("t1", "w1", 1, 0))
        val frac = workProgressFraction(unknownDur, ProgressEntity("w1", "t1", 5_000))!!
        assertTrue("Unknown duration must not display as 100% completed ($frac)", frac < 0.5f)
    }

    @Test
    fun ambientPaletteSamplesDistinctNocturnalDualColors() {
        val split =
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                for (y in 0 until 16) {
                    val color =
                        if (y < 8) AndroidColor.rgb(240, 80, 120)
                        else AndroidColor.rgb(60, 120, 240)
                    for (x in 0 until 16) setPixel(x, y, color)
                }
            }
        try {
            val palette = sampleAmbientPalette("test-split-cover", split)
            assertEquals(palette, cachedAmbientPalette("test-split-cover"))
            assertNotEquals(palette.primary, palette.secondary)
            val hsv = FloatArray(3)
            for (c in listOf(palette.primary, palette.secondary)) {
                AndroidColor.colorToHSV(c.toArgb(), hsv)
                assertTrue(
                    "Palette saturation must stay nocturnal (${hsv[1]})",
                    hsv[1] in 0.17f..0.53f,
                )
                assertTrue(
                    "Palette brightness must stay nocturnal (${hsv[2]})",
                    hsv[2] in 0.17f..0.35f,
                )
            }
        } finally {
            split.recycle()
        }
    }

    @Test
    fun audioComfortPresetsApplyAndMatchRoundTrip() {
        val base = Settings()
        assertTrue(AudioComfortPreset.NATURAL.matches(base))
        for (preset in AudioComfortPreset.entries) {
            val applied = preset.apply(base).normalized()
            assertTrue("Preset ${preset.name} must match after apply", preset.matches(applied))
        }
        val night = AudioComfortPreset.NIGHT_SLEEP.apply(base)
        assertTrue(night.nightDynamics)
        assertTrue(night.highPassFilter)
        assertFalse(night.monoAudio)
        assertTrue(night.volumeGain <= 0.85f)

        val side = AudioComfortPreset.SIDE_SLEEP.apply(base)
        assertTrue(side.monoAudio)
        assertTrue(side.nightDynamics)
    }

    @Test
    fun themeAndAppearanceSettingsNormalizeSafely() {
        val defaults = Settings()
        assertEquals(ThemeMode.DARK, defaults.themeMode)
        assertFalse(defaults.dynamicColor)
        assertTrue(defaults.artworkDynamicAccent)
        assertTrue(defaults.subtitleAlignLeft)

        assertEquals(
            ThemeMode.LIGHT,
            defaults.copy(themeMode = ThemeMode.LIGHT).normalized().themeMode,
        )
        assertEquals(
            ThemeMode.SYSTEM,
            defaults.copy(themeMode = ThemeMode.SYSTEM).normalized().themeMode,
        )
        assertEquals(
            ThemeMode.DARK,
            defaults.copy(themeMode = "unknown-mode").normalized().themeMode,
        )
    }

    @Test
    fun deriveArtworkAccentMaintainsContrastAndGrayscaleFallback() {
        // Near-grayscale ambient falls back to brand rose in dark mode
        val grayAccentDark = deriveArtworkAccent(Color(0xFF282828), isDark = true)
        assertEquals(Rose, grayAccentDark)

        // Saturated cyan-blue cover produces luminous pastel accent in dark mode and deep readable
        // accent in light mode
        val blueSeed = Color(0xFF223D54)
        val darkAccent = deriveArtworkAccent(blueSeed, isDark = true)
        val lightAccent = deriveArtworkAccent(blueSeed, isDark = false)
        val darkHsv = FloatArray(3)
        val lightHsv = FloatArray(3)
        AndroidColor.colorToHSV(darkAccent.toArgb(), darkHsv)
        AndroidColor.colorToHSV(lightAccent.toArgb(), lightHsv)
        assertTrue("Dark accent must stay luminous (${darkHsv[2]})", darkHsv[2] >= 0.83f)
        assertTrue("Light accent must stay deep enough (${lightHsv[2]})", lightHsv[2] <= 0.67f)

        val darkContainer = deriveArtworkContainer(darkAccent, isDark = true)
        val lightContainer = deriveArtworkContainer(lightAccent, isDark = false)
        val dcHsv = FloatArray(3)
        val lcHsv = FloatArray(3)
        AndroidColor.colorToHSV(darkContainer.toArgb(), dcHsv)
        AndroidColor.colorToHSV(lightContainer.toArgb(), lcHsv)
        assertTrue("Dark container must stay dark (${dcHsv[2]})", dcHsv[2] <= 0.32f)
        assertTrue("Light container must stay soft (${lcHsv[2]})", lcHsv[2] >= 0.92f)
    }

    @Test
    fun chunkLongTextHandlesEmptyShortParagraphsAndLongSingleLines() {
        assertEquals(emptyList<String>(), chunkLongText(""))
        assertEquals(listOf("short text"), chunkLongText("short text", maxChunkChars = 100))

        val paragraphs = (1..20).joinToString("\n") { idx -> "Paragraph $idx: " + "a".repeat(30) }
        val chunks = chunkLongText(paragraphs, maxChunkChars = 120)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 120 })
        assertEquals(paragraphs, chunks.joinToString("\n"))

        val giantLine = "x".repeat(500)
        val splitGiant = chunkLongText(giantLine, maxChunkChars = 120)
        assertEquals(5, splitGiant.size)
        assertTrue(splitGiant.all { it.length <= 120 })
        assertEquals(giantLine, splitGiant.joinToString(""))

        val blankBoundary = "abc\n\ndef"
        assertEquals(
            blankBoundary,
            chunkLongText(blankBoundary, maxChunkChars = 3).joinToString("\n"),
        )
        val leadingBlanks = "\n\nabc"
        assertEquals(
            leadingBlanks,
            chunkLongText(leadingBlanks, maxChunkChars = 3).joinToString("\n"),
        )

        val withEmoji = "a".repeat(119) + "\uD83D\uDE00" + "b"
        val emojiChunks = chunkLongText(withEmoji, maxChunkChars = 120)
        assertEquals(2, emojiChunks.size)
        assertFalse(Character.isHighSurrogate(emojiChunks[0].last()))
        assertFalse(Character.isLowSurrogate(emojiChunks[1].first()))
        assertEquals(withEmoji, emojiChunks.joinToString(""))
    }

    @Test
    fun externalIntentParserRejectsZeroRjScansMultipleUrlsAndAvoidsMismatchedCode() {
        val zeroAction = app.whisp.system.ExternalIntentParser.parseTextPayload("RJ000000")
        assertEquals(
            app.whisp.system.ExternalLaunchAction.SearchQuery("RJ000000"),
            zeroAction,
        )

        val multiUrl =
            app.whisp.system.ExternalIntentParser.parseTextPayload(
                "https://x.com/user/status/1 https://asmr.one/work/123456",
            )
        assertEquals(
            app.whisp.system.ExternalLaunchAction.OpenWorkCode("RJ123456", 123456L),
            multiUrl,
        )

        val mixed =
            app.whisp.system.ExternalIntentParser.parseTextPayload(
                "VJ123456 https://asmr.one/work/999999",
            )
        assertEquals(
            app.whisp.system.ExternalLaunchAction.OpenWorkCode("RJ999999", 999999L),
            mixed,
        )
    }

    @Test
    fun ambientPaletteCacheEvictsWhenImageCacheEpochAdvances() {
        val bmp =
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                eraseColor(AndroidColor.rgb(220, 60, 80))
            }
        try {
            val epochBefore = 100
            syncAmbientPaletteEpoch(epochBefore)
            val sampled = sampleAmbientPalette("img:cover-epoch-test", bmp, epochBefore)
            assertEquals(sampled, cachedAmbientPalette("img:cover-epoch-test", epochBefore))

            syncAmbientPaletteEpoch(epochBefore + 1)
            assertNull(cachedAmbientPalette("img:cover-epoch-test", epochBefore + 1))
        } finally {
            bmp.recycle()
        }
    }
}
