// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.sqrt

/**
 * Pure threshold & debounce state machine for gentle bedside shake detection. Requires two peaks
 * above [GRAVITY_THRESHOLD] within [DOUBLE_SHAKE_WINDOW_MS] and enforces a [COOLDOWN_MS] lockout so
 * accidental pillow adjustments never spam sleep timer extensions.
 */
class ShakeStateMachine(
    private val gravityThreshold: Float = GRAVITY_THRESHOLD,
    private val doubleShakeWindowMs: Long = DOUBLE_SHAKE_WINDOW_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
) {
    companion object {
        const val GRAVITY_THRESHOLD = 2.35f
        const val DOUBLE_SHAKE_WINDOW_MS = 650L
        const val COOLDOWN_MS = 5_000L
        private const val MIN_PEAK_GAP_MS = 120L
    }

    private var lastPeakMs = 0L
    private var lastTriggerMs = 0L
    private var peakCount = 0

    fun onAcceleration(ax: Float, ay: Float, az: Float, nowMs: Long): Boolean {
        val gForce = sqrt(ax * ax + ay * ay + az * az) / SensorManager.GRAVITY_EARTH
        if (!gForce.isFinite() || gForce < gravityThreshold) return false
        if (lastTriggerMs > 0L && nowMs - lastTriggerMs < cooldownMs) return false
        if (lastPeakMs > 0L && nowMs - lastPeakMs < MIN_PEAK_GAP_MS) return false
        if (lastPeakMs > 0L && nowMs - lastPeakMs <= doubleShakeWindowMs) {
            peakCount++
        } else {
            peakCount = 1
        }
        lastPeakMs = nowMs
        if (peakCount >= 2) {
            peakCount = 0
            lastPeakMs = 0L
            lastTriggerMs = nowMs
            return true
        }
        return false
    }

    fun reset() {
        lastPeakMs = 0L
        lastTriggerMs = 0L
        peakCount = 0
    }
}

/**
 * Registers the accelerometer ONLY while a sleep timer is actively running and the user enabled
 * shake-to-extend, ensuring zero sensor wakeups during normal playback or standby.
 */
class SleepShakeDetector(
    context: Context,
    private val onShake: () -> Unit,
) {
    companion object {
        internal const val ACTIVE_BATCH_LATENCY_US = 200_000
        internal const val SCREEN_OFF_BATCH_LATENCY_US = 2_000_000
        // Conservative per-event budget (~20 Hz) with 75% FIFO headroom so the Sensor Hub FIFO
        // never overflows before waking the AP when batching at SENSOR_DELAY_UI (~15 Hz).
        private const val CONSERVATIVE_EVENT_INTERVAL_US = 50_000L

        internal fun resolveBatchLatencyUs(
            interactive: Boolean,
            urgent: Boolean,
            wakeUpSensor: Boolean,
            fifoMaxEventCount: Int,
        ): Int {
            if (interactive || urgent || !wakeUpSensor || fifoMaxEventCount <= 0) {
                return ACTIVE_BATCH_LATENCY_US
            }
            val safeFifoUs =
                ((fifoMaxEventCount.toLong() * CONSERVATIVE_EVENT_INTERVAL_US * 3L) / 4L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            return SCREEN_OFF_BATCH_LATENCY_US.coerceAtMost(safeFifoUs)
                .coerceAtLeast(ACTIVE_BATCH_LATENCY_US)
        }
    }

    private val appContext = context.applicationContext ?: context
    private val sensorManager = appContext.getSystemService(SensorManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    // Prefer a wake-up accelerometer so shake-to-extend still fires while the AP sleeps during
    // hardware audio offload; fall back to the default non-wakeup sensor if unavailable.
    private val accelerometer =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val stateMachine = ShakeStateMachine()
    private var active = false
    private var urgent = false
    private var registered = false
    private var registeredLatencyUs = -1
    private var screenReceiverRegistered = false

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!active) return
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> reconfigureBatchLatency(interactive = true)
                    Intent.ACTION_SCREEN_OFF -> reconfigureBatchLatency(interactive = false)
                }
            }
        }

    private val listener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                val eventMs =
                    if (event.timestamp > 0L) event.timestamp / 1_000_000L
                    else SystemClock.elapsedRealtime()
                val triggered =
                    stateMachine.onAcceleration(
                        event.values[0],
                        event.values[1],
                        event.values[2],
                        eventMs,
                    )
                if (triggered) onShake()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

    fun setActive(active: Boolean) = setActive(active, urgent)

    fun setUrgent(urgent: Boolean) {
        if (this.urgent == urgent) return
        this.urgent = urgent
        if (active) reconfigureBatchLatency(interactive = isInteractive())
    }

    fun setActive(active: Boolean, urgent: Boolean) {
        val urgentChanged = this.urgent != urgent
        this.urgent = urgent
        if (active == this.active) {
            if (active && urgentChanged) reconfigureBatchLatency(interactive = isInteractive())
            return
        }
        this.active = active
        if (active) {
            stateMachine.reset()
            registerScreenReceiver()
            reconfigureBatchLatency(interactive = isInteractive())
        } else {
            unregisterScreenReceiver()
            unregisterSensor()
            stateMachine.reset()
        }
    }

    private fun isInteractive(): Boolean = runCatching {
        powerManager?.isInteractive != false
    }
        .getOrDefault(true)

    private fun reconfigureBatchLatency(interactive: Boolean) {
        val manager = sensorManager ?: return
        val sensor = accelerometer ?: return
        val targetLatencyUs =
            resolveBatchLatencyUs(
                interactive = interactive,
                urgent = urgent,
                wakeUpSensor = sensor.isWakeUpSensor,
                fifoMaxEventCount = sensor.fifoMaxEventCount,
            )
        if (registered && registeredLatencyUs == targetLatencyUs) return
        if (registered) {
            try {
                manager.unregisterListener(listener)
            } catch (_: Exception) {}
            registered = false
            registeredLatencyUs = -1
        }
        val ok = runCatching {
            manager.registerListener(
                listener,
                sensor,
                SensorManager.SENSOR_DELAY_UI,
                targetLatencyUs,
            )
        }
            .getOrDefault(false)
        registered = ok
        registeredLatencyUs = if (ok) targetLatencyUs else -1
    }

    private fun unregisterSensor() {
        if (!registered) return
        sensorManager?.let { manager ->
            try {
                manager.unregisterListener(listener)
            } catch (_: Exception) {}
        }
        registered = false
        registeredLatencyUs = -1
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(
                    screenReceiver,
                    filter,
                    Context.RECEIVER_NOT_EXPORTED,
                )
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(screenReceiver, filter)
            }
            true
        }
            .getOrDefault(false)
        screenReceiverRegistered = ok
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            appContext.unregisterReceiver(screenReceiver)
        } catch (_: Exception) {}
        screenReceiverRegistered = false
    }

    fun release() = setActive(false, false)
}
