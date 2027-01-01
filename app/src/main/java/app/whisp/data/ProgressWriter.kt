// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Retain the latest pending position per work, including when several works change. */
internal class ProgressWriter(
    scope: CoroutineScope,
    private val write: suspend (ProgressEntity) -> Unit,
    private val failed: (Exception) -> Unit = {},
) {
    private val pending = LinkedHashMap<String, ProgressEntity>()
    private val failures = HashMap<String, Int>()
    private val signal = Channel<Boolean>(Channel.CONFLATED)
    private val writes = Mutex()
    private var latest: ProgressEntity? = null
    private var immediateRequested = false
    private var wakeNow = CompletableDeferred<Unit>()

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 5
    }

    init {
        scope.launch {
            for (immediate in signal) {
                val (skipDelay, wake) =
                    synchronized(pending) {
                        val value = immediate || immediateRequested
                        immediateRequested = false
                        val nextWake = CompletableDeferred<Unit>()
                        wakeNow = nextWake
                        value to nextWake
                    }
                // Merge the callbacks produced by a single pause/seek/transition unless shutting
                // down; saveImmediate() completes [wake] to bypass waiting immediately.
                if (!skipDelay) withTimeoutOrNull(150) { wake.await() }
                try {
                    flush()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed(e)
                    val retryWake =
                        synchronized(pending) {
                            if (pending.isEmpty()) null
                            else if (immediateRequested) CompletableDeferred(Unit)
                            else CompletableDeferred<Unit>().also { wakeNow = it }
                        }
                    if (retryWake != null) {
                        if (!retryWake.isCompleted) withTimeoutOrNull(5000) { retryWake.await() }
                        signal.trySend(false)
                    }
                }
            }
        }
    }

    fun save(progress: ProgressEntity) = enqueue(progress, immediate = false)

    fun saveImmediate(progress: ProgressEntity) = enqueue(progress, immediate = true)

    private fun enqueue(progress: ProgressEntity, immediate: Boolean) =
        synchronized(pending) {
            if (
                latest?.let {
                    it.workId == progress.workId &&
                        it.trackId == progress.trackId &&
                        it.positionMs == progress.positionMs
                } == true
            ) {
                if (immediate && pending.isNotEmpty()) {
                    immediateRequested = true
                    wakeNow.complete(Unit)
                    signal.trySend(true)
                }
                return@synchronized
            }
            latest = progress
            failures.remove(progress.workId)
            pending.remove(progress.workId)
            pending[progress.workId] = progress
            if (immediate) {
                immediateRequested = true
                wakeNow.complete(Unit)
            }
            signal.trySend(immediate)
            Unit
        }

    suspend fun flush() = writes.withLock {
        val failedThisPass = HashSet<String>()
        var lastError: Exception? = null
        while (true) {
            val progress =
                synchronized(pending) {
                    val next =
                        pending.entries.firstOrNull { it.key !in failedThisPass }?.value
                            ?: return@synchronized null
                    pending.remove(next.workId)
                    next
                } ?: break
            try {
                write(progress)
                synchronized(pending) { failures.remove(progress.workId) }
            } catch (e: CancellationException) {
                synchronized(pending) { pending.putIfAbsent(progress.workId, progress) }
                throw e
            } catch (e: Exception) {
                failedThisPass.add(progress.workId)
                lastError = e
                synchronized(pending) {
                    val count = (failures[progress.workId] ?: 0) + 1
                    if (count < MAX_CONSECUTIVE_FAILURES) {
                        failures[progress.workId] = count
                        pending.putIfAbsent(progress.workId, progress)
                    } else {
                        failures.remove(progress.workId)
                        if (latest?.workId == progress.workId) latest = null
                    }
                }
            }
        }
        lastError?.let { throw it }
    }
}
