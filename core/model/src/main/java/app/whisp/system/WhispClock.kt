// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.os.SystemClock

/** Injectable monotonic and wall-clock abstraction for deterministic time-dependent tests. */
interface WhispClock {
    fun elapsedRealtimeMs(): Long

    fun currentTimeMillis(): Long
}

object SystemWhispClock : WhispClock {
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

    override fun currentTimeMillis(): Long = System.currentTimeMillis()
}
