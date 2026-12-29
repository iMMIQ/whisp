// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import org.junit.Assert.assertEquals
import org.junit.Test

class ShakeDetectorBatchingTest {
    @Test
    fun resolveBatchLatencyUsesLowLatencyWhenInteractiveOrUrgentOrNonWakeup() {
        assertEquals(
            SleepShakeDetector.ACTIVE_BATCH_LATENCY_US,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = true,
                urgent = false,
                wakeUpSensor = true,
                fifoMaxEventCount = 500,
            ),
        )
        assertEquals(
            SleepShakeDetector.ACTIVE_BATCH_LATENCY_US,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = false,
                urgent = true,
                wakeUpSensor = true,
                fifoMaxEventCount = 500,
            ),
        )
        assertEquals(
            SleepShakeDetector.ACTIVE_BATCH_LATENCY_US,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = false,
                urgent = false,
                wakeUpSensor = false,
                fifoMaxEventCount = 500,
            ),
        )
        assertEquals(
            SleepShakeDetector.ACTIVE_BATCH_LATENCY_US,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = false,
                urgent = false,
                wakeUpSensor = true,
                fifoMaxEventCount = 0,
            ),
        )
    }

    @Test
    fun resolveBatchLatencyExpandsDuringScreenOffWithinHardwareFifoHeadroom() {
        // Large Sensor Hub FIFO -> full 2s batching (10x fewer AP wakeups than 200ms).
        assertEquals(
            SleepShakeDetector.SCREEN_OFF_BATCH_LATENCY_US,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = false,
                urgent = false,
                wakeUpSensor = true,
                fifoMaxEventCount = 300,
            ),
        )
        // Small hardware FIFO (e.g. 20 events -> 20 * 50ms * 0.75 = 750ms) clamps safely.
        assertEquals(
            750_000,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = false,
                urgent = false,
                wakeUpSensor = true,
                fifoMaxEventCount = 20,
            ),
        )
        // Tiny FIFO (2 events -> 75ms < 200ms) never drops below ACTIVE_BATCH_LATENCY_US.
        assertEquals(
            SleepShakeDetector.ACTIVE_BATCH_LATENCY_US,
            SleepShakeDetector.resolveBatchLatencyUs(
                interactive = false,
                urgent = false,
                wakeUpSensor = true,
                fifoMaxEventCount = 2,
            ),
        )
    }
}
