// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ProgressWriterTest {
    @Test
    fun burstsKeepTheLatestPositionForEveryWork() = runIsolatedTest { scope ->
        val saved = mutableListOf<ProgressEntity>()
        val writer = ProgressWriter(scope, { saved += it })
        writer.save(ProgressEntity("a", "a1", 100, 1))
        writer.save(ProgressEntity("b", "b1", 200, 2))
        writer.save(ProgressEntity("a", "a2", 300, 3))
        writer.flush()
        assertEquals(listOf("b", "a"), saved.map { it.workId })
        assertEquals(listOf(200L, 300L), saved.map { it.positionMs })
        assertEquals("a2", saved.last().trackId)
    }

    @Test
    fun updatesDuringAnInFlightWriteAreNotLostOrReordered() = runIsolatedTest { scope ->
        val gate = Gate()
        val saved = mutableListOf<ProgressEntity>()
        val writer =
            ProgressWriter(
                scope,
                {
                    if (saved.isEmpty()) gate.arrive()
                    saved += it
                },
            )
        writer.save(ProgressEntity("a", "a1", 100, 1))
        val flush = scope.async { writer.flush() }
        gate.awaitArrival()
        writer.save(ProgressEntity("a", "a2", 900, 2))
        writer.save(ProgressEntity("b", "b1", 200, 3))
        gate.open()
        flush.await()
        assertEquals(listOf(100L, 900L, 200L), saved.map { it.positionMs })
    }

    @Test
    fun aFailedWriteNeverOverwritesANewerPendingPosition() = runIsolatedTest { scope ->
        var failWrites = true
        val saved = mutableListOf<ProgressEntity>()
        val writer =
            ProgressWriter(
                scope,
                {
                    if (failWrites) throw IOException("disk")
                    saved += it
                },
            )
        writer.save(ProgressEntity("a", "a1", 100))
        try {
            writer.flush()
            fail("Expected write failure")
        } catch (_: IOException) {}
        writer.save(ProgressEntity("a", "a2", 900))
        writer.save(ProgressEntity("b", "b1", 200))
        failWrites = false
        writer.flush()
        assertEquals(listOf(900L, 200L), saved.map { it.positionMs })
    }

    @Test
    fun duplicateCallbacksAreIgnoredButReturningToAnotherWorkIsSaved() = runIsolatedTest { scope ->
        val saved = mutableListOf<ProgressEntity>()
        val writer = ProgressWriter(scope, { saved += it })
        writer.save(ProgressEntity("a", "a1", 100, 1))
        writer.flush()
        writer.save(ProgressEntity("a", "a1", 100, 2))
        writer.flush()
        assertEquals(1, saved.size)
        writer.save(ProgressEntity("b", "b1", 100, 3))
        writer.flush()
        writer.save(ProgressEntity("a", "a1", 100, 4))
        writer.flush()
        assertEquals(listOf("a", "b", "a"), saved.map { it.workId })
    }

    @Test
    fun immediateSavePersistsWithoutDebounceDelay() = runIsolatedTest { scope ->
        val written = CompletableDeferred<ProgressEntity>()
        val writer = ProgressWriter(scope, { written.complete(it) })
        writer.saveImmediate(ProgressEntity("a", "a1", 777, 1))
        val entity = withTimeout(1000) { written.await() }
        assertEquals(777L, entity.positionMs)
    }

    @Test
    fun allowsSamePositionRetryAfterMaxConsecutiveFailures() =
        runTest(StandardTestDispatcher()) {
            var remainingFailures = 5
            var written: ProgressEntity? = null
            val writer =
                ProgressWriter(
                    scope = backgroundScope,
                    write = { entity ->
                        if (remainingFailures > 0) {
                            remainingFailures--
                            throw IOException("transient db lock")
                        }
                        written = entity
                    },
                )
            val progress = ProgressEntity("w1", "t1", 42_000L, 100L)
            writer.save(progress)
            repeat(5) { assertTrue(runCatching { writer.flush() }.isFailure) }
            assertNull(written)
            writer.saveImmediate(progress)
            writer.flush()
            assertEquals(progress, written)
        }

    @Test
    fun saveImmediateInterruptsPendingDebounce() = runBlocking {
        val written = CompletableDeferred<ProgressEntity>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val writer = ProgressWriter(scope = scope, write = { written.complete(it) })
            val start = System.nanoTime()
            writer.save(ProgressEntity("w1", "t1", 1000L, 1L))
            delay(10)
            writer.saveImmediate(ProgressEntity("w1", "t1", 2000L, 2L))
            val result = withTimeout(100) { written.await() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            assertEquals(2000L, result.positionMs)
            assertTrue("Expected immediate flush (<120ms), took ${elapsedMs}ms", elapsedMs < 120)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun saveImmediateBypassesFiveSecondErrorBackoff() = runBlocking {
        val firstFailureEntered = CompletableDeferred<Unit>()
        val allowFailureReturn = CompletableDeferred<Unit>()
        val persisted = CompletableDeferred<ProgressEntity>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var failOnce = true
        try {
            val writer =
                ProgressWriter(
                    scope = scope,
                    write = { entity ->
                        if (failOnce) {
                            failOnce = false
                            firstFailureEntered.complete(Unit)
                            allowFailureReturn.await()
                            throw IOException("transient failure")
                        }
                        persisted.complete(entity)
                    },
                )
            writer.saveImmediate(ProgressEntity("w1", "t1", 1000L, 1L))
            withTimeout(1_000) { firstFailureEntered.await() }
            // Enqueue an immediate save while the first write is failing so immediateRequested is
            // already true when the catch block enters backoff logic.
            val start = System.nanoTime()
            writer.saveImmediate(ProgressEntity("w1", "t1", 2500L, 2L))
            allowFailureReturn.complete(Unit)
            val result = withTimeout(1_000) { persisted.await() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            assertEquals(2500L, result.positionMs)
            assertTrue("Expected immediate retry (<500ms), took ${elapsedMs}ms", elapsedMs < 500)
        } finally {
            scope.cancel()
        }
    }
}
