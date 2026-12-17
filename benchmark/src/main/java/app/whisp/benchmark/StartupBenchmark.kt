// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold startup & scroll frame-timing Macrobenchmark measuring Baseline Profile AOT impact against
 * None compilation.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test fun startupColdPartialBaselineProfile() = startup(CompilationMode.Partial())

    @Test fun startupColdNoCompilation() = startup(CompilationMode.None())

    @Test
    fun scrollTabsAndListsFrameTiming() =
        benchmarkRule.measureRepeated(
            packageName = "app.whisp",
            metrics = listOf(FrameTimingMetric()),
            iterations = 5,
            startupMode = StartupMode.WARM,
            compilationMode = CompilationMode.Partial(),
            setupBlock = {
                pressHome()
                startActivityAndWait()
                device.wait(Until.hasObject(By.pkg("app.whisp")), 5_000L)
            },
        ) {
            device.findObject(By.desc("设置"))?.click()
            device.waitForIdle()
            device.findObject(By.scrollable(true))?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                device.waitForIdle()
                fling(Direction.UP)
                device.waitForIdle()
            }
            device.findObject(By.desc("作品"))?.click()
            device.waitForIdle()
        }

    private fun startup(compilationMode: CompilationMode) =
        benchmarkRule.measureRepeated(
            packageName = "app.whisp",
            metrics = listOf(StartupTimingMetric()),
            iterations = 5,
            startupMode = StartupMode.COLD,
            compilationMode = compilationMode,
        ) {
            pressHome()
            startActivityAndWait()
        }
}
