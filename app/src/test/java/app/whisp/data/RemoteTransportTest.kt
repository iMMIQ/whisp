// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class RemoteTransportTest {
    @Test
    fun pooledFsClientNeverRepoolsClosedOrBrokenSession() {
        var nextId = 0
        val created = mutableListOf<Int>()
        val closed = mutableSetOf<Int>()
        data class FakeKey(override val sourceId: String) : PoolKeyWithSource
        class FakeSession(val id: Int) : PoolableSession {
            override val isAlive: Boolean
                get() = id !in closed

            override fun close() {
                closed += id
            }
        }
        val pool =
            PooledFsClient<FakeKey, FakeSession>(
                protocol = "SMB",
                threadName = "test-pool",
                idleTimeoutMs = 60_000L,
                maxIdlePerSource = 2,
                report = {},
                openFile = { session, _ ->
                    object : RemoteReadHandle {
                        override val length: Long = 16L

                        override fun read(
                            buffer: ByteArray,
                            offset: Long,
                            bufferOffset: Int,
                            count: Int,
                        ): Int {
                            if (session.id == 1) throw IOException("reset")
                            return 4
                        }

                        override fun close() = Unit
                    }
                },
            )
        val key = FakeKey("s1")
        var connectCalls = 0
        val handle =
            pool.open(key, "a.mp3") {
                connectCalls++
                if (connectCalls == 1) {
                    val id = ++nextId
                    created += id
                    FakeSession(id)
                } else {
                    throw IOException("offline")
                }
            }
        try {
            handle.read(ByteArray(4), 0L, 0, 4)
            fail("Expected read failure")
        } catch (_: IOException) {}
        handle.close()
        assertTrue("Broken session #1 must be closed", 1 in closed)

        val handle2 =
            pool.open(key, "a.mp3") {
                val id = ++nextId
                created += id
                FakeSession(id)
            }
        assertEquals(4, handle2.read(ByteArray(4), 0L, 0, 4))
        handle2.close()
        assertEquals(listOf(1, 2), created)
        pool.closeIdle()
    }

    @Test
    fun pooledFsClientDoesNotResurrectEvictedSourceOnReconnect() {
        val closedSessions = AtomicInteger(0)
        val connects = AtomicInteger(0)
        data class TestPoolKey(override val sourceId: String, val root: String) : PoolKeyWithSource
        class FakeSession : Closeable {
            private val closed = AtomicBoolean(false)

            override fun close() {
                if (closed.compareAndSet(false, true)) closedSessions.incrementAndGet()
            }
        }
        val pool =
            PooledFsClient<TestPoolKey, FakeSession>(
                protocol = "TEST",
                threadName = "test-pool",
                idleTimeoutMs = 60_000L,
                maxIdlePerSource = 4,
                report = {},
                openFile = { _, _ ->
                    object : RemoteReadHandle {
                        override val length: Long = 16L

                        override fun read(
                            buffer: ByteArray,
                            offset: Long,
                            bufferOffset: Int,
                            count: Int,
                        ): Int = throw IOException("connection reset")

                        override fun close() = Unit
                    }
                },
            )
        try {
            val handle =
                pool.open(TestPoolKey("s1", "root"), "file.mp3") {
                    connects.incrementAndGet()
                    FakeSession()
                }
            pool.evict("s1")
            try {
                handle.read(ByteArray(8), 0L, 0, 8)
                fail("Expected IOException")
            } catch (_: IOException) {} finally {
                handle.close()
            }
            assertEquals("Evicted handle must not reconnect with stale closure", 1, connects.get())
            assertEquals(1, closedSessions.get())
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun walkTreeConcurrentVisitsAllBranchesAndCancelsOnError() = runBlocking {
        val tree =
            mapOf(
                "root" to listOf("a", "b", "c"),
                "a" to listOf("a1", "a2"),
                "b" to listOf("b1"),
                "c" to emptyList(),
                "a1" to listOf("a1x"),
            )
        val visited = mutableSetOf<String>()
        walkTreeConcurrent(
            root = "root",
            concurrency = 3,
            listOne = { _, node -> tree[node].orEmpty() },
            onDirectory = { dir, children, enqueue ->
                visited += dir
                children.forEach(enqueue)
            },
        )
        assertEquals(setOf("root", "a", "b", "c", "a1", "a2", "b1", "a1x"), visited)

        val startedSiblings = AtomicInteger(0)
        val bothRunning = CompletableDeferred<Unit>()
        val cancelledSiblings = AtomicInteger(0)
        try {
            walkTreeConcurrent(
                root = "root",
                concurrency = 3,
                listOne = { _, node ->
                    when (node) {
                        "root" -> listOf("slow1", "slow2", "fail")
                        "fail" -> {
                            bothRunning.await()
                            throw IOException("boom")
                        }
                        else -> {
                            if (startedSiblings.incrementAndGet() == 2) bothRunning.complete(Unit)
                            try {
                                delay(5_000L)
                            } finally {
                                cancelledSiblings.incrementAndGet()
                            }
                            emptyList()
                        }
                    }
                },
                onDirectory = { _, children, enqueue -> children.forEach(enqueue) },
            )
            fail("Expected IOException")
        } catch (_: IOException) {}
        assertEquals(2, cancelledSiblings.get())
    }

    @Test
    fun smbWalkSkipsControlCharFilenamesLikeMacOsIcon() = runBlocking {
        val smbSource = SourceEntity("s1", "SMB", "smb", "smb://nas.example/share/")
        val smb =
            SmbClient(
                connect = { _, _, _ ->
                    object : SmbSession {
                        override fun list(path: String): List<SmbEntry> =
                            listOf(
                                SmbEntry("Icon\r", false, 0L, 0L),
                                SmbEntry("01_track.mp3", false, 1024L, 100L),
                            )

                        override fun open(path: String): RemoteReadHandle =
                            throw UnsupportedOperationException()

                        override fun close() = Unit
                    }
                },
            )
        val smbEntries = smb.walk(smbSource, "")
        assertEquals(listOf("01_track.mp3"), smbEntries.map { it.path })
    }

    @Test
    fun smbClientRetriesReadOnBrokenConnectionAndDetectsFileLengthChange() {
        val source = SourceEntity("smb-retry", "NAS", "smb", "smb://nas.example/media/", "user")
        val uri = SmbAddress.assetUri(source.id, "01.wav")
        var sessionCount = 0
        var failFirstRead = true
        var secondLength = 4L
        val client =
            SmbClient(
                connect = { _, _, _ ->
                    val id = ++sessionCount
                    object : SmbSession {
                        override fun list(path: String) = emptyList<SmbEntry>()

                        override fun open(path: String) =
                            object : RemoteReadHandle {
                                override val length: Long = if (id == 1) 4L else secondLength

                                override fun read(
                                    buffer: ByteArray,
                                    offset: Long,
                                    bufferOffset: Int,
                                    count: Int,
                                ): Int {
                                    if (id == 1 && failFirstRead) {
                                        failFirstRead = false
                                        throw IOException("SMB reset")
                                    }
                                    val data = byteArrayOf(11, 12, 13, 14)
                                    val n = minOf(count, (4L - offset).toInt())
                                    System.arraycopy(data, offset.toInt(), buffer, bufferOffset, n)
                                    return n
                                }

                                override fun close() {}
                            }

                        override fun close() {}
                    }
                },
                idleTimeoutMs = 30_000L,
            )

        assertArrayEquals(byteArrayOf(11, 12, 13, 14), client.bytes(uri, source, "pass", 1024))
        assertEquals(2, sessionCount)
        client.closeIdle()

        sessionCount = 0
        failFirstRead = true
        secondLength = 8L
        val handle = client.open(source, "pass", uri)
        try {
            handle.read(ByteArray(4), 0L, 0, 4)
            fail("Expected length mismatch IOException")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("文件已改变") == true)
        } finally {
            handle.close()
        }
    }

    @Test
    fun onlineCopyToSinkStopsWritingBeforeCancellationReturns() = runBlocking {
        withMockServer { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse.Builder()
                            .body("a".repeat(256 * 1024))
                            .throttleBody(4096, 20, TimeUnit.MILLISECONDS)
                            .build()
                }
            val closed = AtomicBoolean(false)
            val wroteAfterClose = AtomicBoolean(false)
            val firstChunkWritten = CompletableDeferred<Unit>()
            val guardedSink =
                object : Sink {
                    override fun write(source: Buffer, byteCount: Long) {
                        if (closed.get()) wroteAfterClose.set(true)
                        source.skip(byteCount)
                        firstChunkWritten.complete(Unit)
                    }

                    override fun flush() {
                        if (closed.get()) wroteAfterClose.set(true)
                    }

                    override fun timeout(): Timeout = Timeout.NONE

                    override fun close() {
                        closed.set(true)
                    }
                }
            val client = OkHttpClient()
            val job =
                launch(Dispatchers.IO) {
                    guardedSink.buffer().use { buffered ->
                        client.onlineCopyToSink(
                            Request.Builder().url(server.url("/stream")).build(),
                            buffered,
                            1024 * 1024,
                        )
                    }
                }
            withTimeout(5_000) { firstChunkWritten.await() }
            job.cancelAndJoin()
            delay(100)
            assertTrue(closed.get())
            assertFalse("Sink was written after close/cancellation", wroteAfterClose.get())
        }
    }

    @Test
    fun unpooledClientWithZeroIdleTimeoutReconnectsAfterEvict() {
        val source = SourceEntity("smb-unpooled", "NAS", "smb", "smb://nas.example/share/", "user")
        val uri = SmbAddress.assetUri(source.id, "01.wav")
        var connects = 0
        var failOnce = true
        val client =
            SmbClient(
                idleTimeoutMs = 0L,
                connect = { _, _, _ ->
                    val id = ++connects
                    object : SmbSession {
                        override fun list(path: String) = emptyList<SmbEntry>()

                        override fun open(path: String) =
                            object : RemoteReadHandle {
                                override val length: Long = 4L

                                override fun read(
                                    buffer: ByteArray,
                                    offset: Long,
                                    bufferOffset: Int,
                                    count: Int,
                                ): Int {
                                    if (id == 1 && failOnce) {
                                        failOnce = false
                                        throw IOException("transient reset")
                                    }
                                    val data = byteArrayOf(7, 8, 9, 10)
                                    val n = minOf(count, data.size - offset.toInt())
                                    System.arraycopy(data, offset.toInt(), buffer, bufferOffset, n)
                                    return n
                                }

                                override fun close() = Unit
                            }

                        override fun close() = Unit
                    }
                },
            )
        // Evict increments generations[source.id] from 0 to 1 before borrowing.
        client.evict(source.id)
        client.open(source, "", uri).use { handle ->
            val out = ByteArray(4)
            assertEquals(4, handle.read(out, 0L, 0, 4))
            assertArrayEquals(byteArrayOf(7, 8, 9, 10), out)
        }
        assertEquals(2, connects)
    }

    @Test
    fun concurrentReadRecoveryDoesNotCloseFreshlyInstalledReader() {
        val readerCloses = AtomicInteger()
        val r0Entered = java.util.concurrent.CountDownLatch(2)
        val releaseThreadB = java.util.concurrent.CountDownLatch(1)
        val threadARecovered = java.util.concurrent.CountDownLatch(1)
        val openCount = AtomicInteger()
        data class TestPoolKey(override val sourceId: String, val root: String) : PoolKeyWithSource
        class FakeSession : Closeable {
            override fun close() = Unit
        }
        val pool =
            PooledFsClient<TestPoolKey, FakeSession>(
                protocol = "TEST",
                threadName = "test-concurrent-pool",
                idleTimeoutMs = 60_000L,
                maxIdlePerSource = 4,
                report = {},
                openFile = { _, _ ->
                    val readerId = openCount.incrementAndGet()
                    object : RemoteReadHandle {
                        override val length: Long = 16L

                        override fun read(
                            buffer: ByteArray,
                            offset: Long,
                            bufferOffset: Int,
                            count: Int,
                        ): Int {
                            if (readerId == 1) {
                                r0Entered.countDown()
                                assertTrue(
                                    r0Entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
                                )
                                if (offset == 4L) {
                                    assertTrue(
                                        releaseThreadB.await(
                                            5,
                                            java.util.concurrent.TimeUnit.SECONDS,
                                        ),
                                    )
                                }
                                throw IOException("stale reset")
                            }
                            buffer[bufferOffset] = 42
                            if (offset == 0L) threadARecovered.countDown()
                            return 1
                        }

                        override fun close() {
                            if (readerId > 1) readerCloses.incrementAndGet()
                        }
                    }
                },
            )
        try {
            val handle = pool.open(TestPoolKey("s1", "root"), "file.mp3") { FakeSession() }
            val resultA = java.util.concurrent.atomic.AtomicInteger()
            val resultB = java.util.concurrent.atomic.AtomicInteger()
            val tA = Thread {
                val buf = ByteArray(1)
                handle.read(buf, 0L, 0, 1)
                resultA.set(buf[0].toInt())
            }
            val tB = Thread {
                val buf = ByteArray(1)
                handle.read(buf, 4L, 0, 1)
                resultB.set(buf[0].toInt())
            }
            tA.start()
            tB.start()
            assertTrue(threadARecovered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            releaseThreadB.countDown()
            tA.join(5_000)
            tB.join(5_000)
            assertEquals(42, resultA.get())
            assertEquals(42, resultB.get())
            assertEquals(
                "Lagging thread must reuse Thread A's fresh reader without closing it",
                0,
                readerCloses.get(),
            )
            handle.close()
        } finally {
            pool.shutdown()
        }
    }
}
