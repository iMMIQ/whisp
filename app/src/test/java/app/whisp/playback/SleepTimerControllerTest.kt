// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.whisp.testing.FakeClock
import app.whisp.testing.FakeSleepAlarmScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class SleepTimerControllerTest {
    @Test
    fun perceptualFadeFollowsQuadraticCurve() {
        assertEquals(0f, SleepTimerController.perceptualFadeFactor(0f), 0.0001f)
        assertEquals(0.25f, SleepTimerController.perceptualFadeFactor(0.5f), 0.0001f)
        assertEquals(1f, SleepTimerController.perceptualFadeFactor(1f), 0.0001f)
    }

    @Test
    fun ignoresPrematureWakeAndReschedulesAlarm() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 10_000L)
            val alarm = FakeSleepAlarmScheduler(allowAlarm = true)
            var expired = false
            val controller =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = { expired = true },
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = alarm,
                )
            controller.register()
            controller.setMinutes(30)
            alarm.fireWake()
            runCurrent()
            assertFalse("Premature wake must not enter fading", controller.fading)
            assertFalse("Premature wake must not expire timer", expired)
            assertNotNull("Alarm must be rescheduled for real deadline", alarm.scheduledTriggerMs)
            controller.release()
        }

    @Test
    fun reconcilesOnResumeAfterDozeOnCoroutineFallback() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 1_000L)
            var expired = false
            val timer =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = { expired = true },
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = null,
                )
            timer.setMinutes(1)
            assertFalse(expired)
            clock.advanceBy(65_000L)
            timer.reconcileOnResume()
            assertTrue(expired)
        }

    @Test
    fun hybridTimerUsesInexactCruiseThenHandsOffToPrecisionLandingWithoutExactPermission() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 1_000_000L)
            val alarm = FakeSleepAlarmScheduler(allowAlarm = false, allowInexactAlarm = true)
            var expired = false
            val controller =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = { expired = true },
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = alarm,
                )
            controller.register()
            controller.setMinutes(60)
            assertTrue(controller.handledByAlarm)
            assertTrue(controller.inexactCruiseActive)
            assertNotNull(alarm.scheduledInexactTriggerMs)
            assertNull(alarm.scheduledTriggerMs)
            val cruiseDecision =
                PlaybackAudioPolicy.resolveSession(
                    PlaybackAudioPolicy.SessionInput(
                        sdkInt = 35,
                        timerDeadlineMs = controller.deadlineMs,
                        timerHandledByAlarm = controller.handledByAlarm,
                        timerFading = controller.fading,
                        playWhenReady = true,
                        playbackState = Player.STATE_READY,
                    ),
                )
            assertTrue(cruiseDecision.offloadEnabled)

            val wakeAt = alarm.scheduledInexactTriggerMs!! + 5 * 60_000L
            clock.advanceBy(wakeAt - clock.elapsedRealtimeMs())
            alarm.fireWake()
            runCurrent()

            assertFalse(controller.handledByAlarm)
            assertFalse(controller.inexactCruiseActive)
            assertNull(alarm.scheduledInexactTriggerMs)
            assertFalse(expired)

            val remainingMs = controller.deadlineMs - clock.elapsedRealtimeMs()
            val stepMs = 1_000L
            var elapsed = 0L
            while (elapsed < remainingMs + 5_000L) {
                clock.advanceBy(stepMs)
                advanceTimeBy(stepMs)
                runCurrent()
                elapsed += stepMs
            }
            assertTrue(expired)
            controller.release()
        }

    @Test
    fun shortTimerWithoutExactPermissionEntersPrecisionDirectly() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 10_000L)
            val alarm = FakeSleepAlarmScheduler(allowAlarm = false, allowInexactAlarm = true)
            val controller =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = {},
                    onChanged = {},
                    clock = clock,
                    alarmScheduler = alarm,
                )
            controller.register()
            controller.setMinutes(10)
            assertFalse(controller.handledByAlarm)
            assertFalse(controller.inexactCruiseActive)
            assertNull(alarm.scheduledInexactTriggerMs)
            controller.release()
        }

    @Test
    fun androidSleepAlarmSchedulerRejectsStaleTokensAfterCancel() {
        val ctx =
            androidx.test.core.app.ApplicationProvider.getApplicationContext<
                android.content.Context,
            >()
        val scheduler = AndroidSleepAlarmScheduler(ctx)
        var wakes = 0
        scheduler.register { wakes++ }
        try {
            scheduler.scheduleInexactWake(triggerAtElapsedMs = 50_000L, deadlineMs = 99_000L)
            scheduler.cancel()
            val action = "${ctx.packageName}.ACTION_SLEEP_TIMER"
            ctx.sendBroadcast(
                android.content
                    .Intent(action)
                    .setPackage(ctx.packageName)
                    .putExtra("deadline_ms", 99_000L),
            )
            ctx.sendBroadcast(
                android.content
                    .Intent(action)
                    .setPackage(ctx.packageName)
                    .putExtra("deadline_ms", 0L),
            )
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("Stale/zero alarm broadcasts after cancel must be ignored", 0, wakes)
        } finally {
            scheduler.unregister()
        }
    }

    @Test
    fun redundantWakeDuringFadeDoesNotCorruptVolumeRestore() =
        runTest(StandardTestDispatcher()) {
            val clock = FakeClock(elapsedMs = 10_000L)
            var currentVolume = 0.0f
            var expired = false
            val controller =
                SleepTimerController(
                    context = null,
                    scope = backgroundScope,
                    onExpired = { expired = true },
                    onChanged = {},
                    getVolume = { currentVolume },
                    getBaseVolume = { 1.0f },
                    setVolume = { currentVolume = it },
                    clock = clock,
                    alarmScheduler = null,
                )
            controller.setMinutes(1)
            currentVolume = 1.0f
            clock.advanceBy(50_000L)
            controller.onWakeForDeadline()
            assertTrue(controller.fading)
            currentVolume = 0.001f
            clock.advanceBy(9_900L)
            // Stray wake near end of active fade must be ignored while fading is already active.
            controller.onWakeForDeadline()
            assertFalse("Stray wake during active fade must not immediately expire", expired)
            controller.release()
        }
}
