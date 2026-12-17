// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.benchmark

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Macrobenchmark Baseline Profile generator covering cold startup, library scrolling, and tab
 * navigation. Run on a rooted/userdebug or profileable API 28+ device/emulator with: `./gradlew
 * :benchmark:connectedBenchmarkAndroidTest
 * -Pandroid.testInstrumentationRunnerArguments.class=app.whisp.benchmark.BaselineProfileGenerator`
 */
@RequiresApi(Build.VERSION_CODES.P)
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Test
    fun generateBaselineProfile() {
        rule.collect(packageName = "app.whisp", includeInStartupProfile = true) {
            pressHome()
            startActivityAndWait()
            device.wait(Until.hasObject(By.pkg("app.whisp")), 5_000L)
            device.waitForIdle()
            val sourcesTab = device.wait(Until.findObject(By.desc("来源")), 3_000L)
            assertNotNull("Sources tab should be reachable", sourcesTab)
            sourcesTab.click()
            device.waitForIdle()
            val settingsTab = device.wait(Until.findObject(By.desc("设置")), 3_000L)
            assertNotNull("Settings tab should be reachable", settingsTab)
            settingsTab.click()
            device.waitForIdle()
            device.findObject(By.scrollable(true))?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                device.waitForIdle()
                fling(Direction.UP)
                device.waitForIdle()
            }
            val libraryTab = device.wait(Until.findObject(By.desc("作品")), 3_000L)
            assertNotNull("Library tab should be reachable", libraryTab)
            libraryTab.click()
            device.waitForIdle()
            device.findObject(By.text("收藏"))?.click()
            device.waitForIdle()
            device.findObject(By.text("全部"))?.click()
            device.waitForIdle()
            device.findObject(By.scrollable(true))?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                device.waitForIdle()
                fling(Direction.UP)
                device.waitForIdle()
            }
        }
    }
}
