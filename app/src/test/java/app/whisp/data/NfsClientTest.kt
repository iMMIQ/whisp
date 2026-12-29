// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NfsClientTest {
    private val source = SourceEntity("nfs-test", "示例来源", "nfs", "nfs://nas.example/media")

    private class Session(val tree: Map<String, List<NfsEntry>>, val broken: String? = null) :
        NfsSession {
        var closed = false
        val listed = CopyOnWriteArrayList<String>()

        override fun list(path: String): List<NfsEntry> {
            listed += path
            if (path == broken) throw IOException("synthetic failure")
            return tree[path].orEmpty()
        }

        override fun open(path: String): RemoteReadHandle = error("unexpected read")

        override fun close() {
            closed = true
        }
    }

    @Test
    fun traversalUsesDirectoryAttributesAndClosesEveryConnection() = runBlocking {
        val tree =
            mapOf(
                "" to (1..5).map { NfsEntry("目录$it", 2, 0, 0) } + NfsEntry("循环链接", 5, 0, 0),
                *(1..5)
                    .map { "目录$it" to listOf(NfsEntry("01. 示例😀.wav", 1, 123, 456)) }
                    .toTypedArray(),
            )
        val sessions = CopyOnWriteArrayList<Session>()
        val client = NfsClient(connect = { Session(tree).also(sessions::add) })
        val files = client.walk(source)
        assertEquals(10, files.size)
        assertEquals(5, files.count { !it.directory })
        assertTrue(files.none { it.path.contains("循环链接") })
        assertEquals(6, sessions.sumOf { it.listed.size })
        assertTrue(sessions.size in 1..4 && sessions.all { it.closed })
        assertEquals(123L, files.first { !it.directory }.size)
        assertTrue(files.all { NfsAddress.assetPath(it.uri, source.id) == it.path })
    }

    @Test
    fun failedDirectoryScanReleasesEveryConnection() = runBlocking {
        val sessions = CopyOnWriteArrayList<Session>()
        val client =
            NfsClient(
                connect = {
                    Session(mapOf("" to listOf(NfsEntry("child", 2, 0, 0))), "child")
                        .also(sessions::add)
                },
            )
        try {
            client.walk(source)
            fail("Expected scan failure")
        } catch (_: IOException) {}
        assertTrue(sessions.all { it.closed })
    }

    @Test
    fun wrongSourceDoesNotConnect() {
        val client = NfsClient(connect = { error("must not connect") })
        assertThrows(IllegalArgumentException::class.java) {
            client.open(source, NfsAddress.assetUri("other", "01.wav"))
        }
    }

    @Test
    fun oversizedAttachmentIsRejectedBeforeReadingAndConnectionIsClosed() {
        var read = false
        var closed = false
        var fileClosed = false
        val client =
            NfsClient(
                connect = {
                    object : NfsSession {
                        override fun list(path: String) = emptyList<NfsEntry>()

                        override fun open(path: String) =
                            object : RemoteReadHandle {
                                override val length = 100L

                                override fun read(
                                    buffer: ByteArray,
                                    offset: Long,
                                    bufferOffset: Int,
                                    count: Int,
                                ): Int {
                                    read = true
                                    return 0
                                }

                                override fun close() {
                                    fileClosed = true
                                }
                            }

                        override fun close() {
                            closed = true
                        }
                    }
                },
            )
        assertThrows(IllegalArgumentException::class.java) {
            client.bytes(source, NfsAddress.assetUri(source.id, "cover.png"), 10)
        }
        assertFalse(read)
        assertTrue(closed && fileClosed)
    }

    @Test
    fun pooledSessionIsReusedAcrossReadsAndClosedOnEvict() {
        val sessions = CopyOnWriteArrayList<NfsSession>()
        val closedFlags = CopyOnWriteArrayList<Boolean>()
        val client =
            NfsClient(
                connect = {
                    val idx = closedFlags.size
                    closedFlags += false
                    object : NfsSession {
                            override fun list(path: String) = emptyList<NfsEntry>()

                            override fun open(path: String) =
                                object : RemoteReadHandle {
                                    override val length = 4L

                                    override fun read(
                                        buffer: ByteArray,
                                        offset: Long,
                                        bufferOffset: Int,
                                        count: Int,
                                    ): Int {
                                        if (offset >= 4L) return -1
                                        val data = byteArrayOf(1, 2, 3, 4)
                                        val n = minOf(count, (4L - offset).toInt())
                                        System.arraycopy(
                                            data,
                                            offset.toInt(),
                                            buffer,
                                            bufferOffset,
                                            n,
                                        )
                                        return n
                                    }

                                    override fun close() {}
                                }

                            override fun close() {
                                closedFlags[idx] = true
                            }
                        }
                        .also(sessions::add)
                },
                poolIdleTimeoutMs = 30_000L,
            )
        val uri = NfsAddress.assetUri(source.id, "01.wav")
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), client.bytes(source, uri, 1024))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), client.bytes(source, uri, 1024))
        assertEquals(1, sessions.size)
        assertFalse(closedFlags[0])
        client.evict(source.id)
        assertTrue(closedFlags[0])
    }

    @Test
    fun pooledSessionDiscardsBrokenConnectionAndRetriesOnce() {
        var created = 0
        var firstClosed = false
        val client =
            NfsClient(
                connect = {
                    val id = ++created
                    var opens = 0
                    object : NfsSession {
                        override fun list(path: String) = emptyList<NfsEntry>()

                        override fun open(path: String): RemoteReadHandle {
                            opens++
                            if (id == 1 && opens == 2) throw IOException("stale pooled mount")
                            return object : RemoteReadHandle {
                                override val length = 2L

                                override fun read(
                                    buffer: ByteArray,
                                    offset: Long,
                                    bufferOffset: Int,
                                    count: Int,
                                ): Int {
                                    if (offset >= 2L) return -1
                                    val data = byteArrayOf(9, 8)
                                    val n = minOf(count, (2L - offset).toInt())
                                    System.arraycopy(data, offset.toInt(), buffer, bufferOffset, n)
                                    return n
                                }

                                override fun close() {}
                            }
                        }

                        override fun close() {
                            if (id == 1) firstClosed = true
                        }
                    }
                },
                poolIdleTimeoutMs = 30_000L,
            )
        val uri = NfsAddress.assetUri(source.id, "02.wav")
        assertArrayEquals(byteArrayOf(9, 8), client.bytes(source, uri, 1024))
        assertArrayEquals(byteArrayOf(9, 8), client.bytes(source, uri, 1024))
        assertEquals(2, created)
        assertTrue(firstClosed)
        client.evict(source.id)
    }

    @Test
    fun retriesReadOnBrokenConnectionAndDetectsFileLengthChange() {
        val retrySource = SourceEntity("nfs-retry", "NAS", "nfs", "nfs://nas.example/media")
        val uri = NfsAddress.assetUri(retrySource.id, "01.wav")
        var sessionCount = 0
        var failFirstRead = true
        var secondLength = 4L
        val client =
            NfsClient(
                connect = {
                    val id = ++sessionCount
                    object : NfsSession {
                        override fun list(path: String) = emptyList<NfsEntry>()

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
                                        throw IOException("transient reset")
                                    }
                                    val data = byteArrayOf(7, 8, 9, 10)
                                    val n = minOf(count, (4L - offset).toInt())
                                    System.arraycopy(data, offset.toInt(), buffer, bufferOffset, n)
                                    return n
                                }

                                override fun close() {}
                            }

                        override fun close() {}
                    }
                },
                poolIdleTimeoutMs = 30_000L,
            )

        assertArrayEquals(byteArrayOf(7, 8, 9, 10), client.bytes(retrySource, uri, 1024))
        assertEquals(2, sessionCount)
        client.closeIdle()

        sessionCount = 0
        failFirstRead = true
        secondLength = 8L
        val handle = client.open(retrySource, uri)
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
    fun walkSkipsControlCharFilenamesLikeMacOsIcon() = runBlocking {
        val nfsSource = SourceEntity("s2", "NFS", "nfs", "nfs://nas.example/export")
        val nfs =
            NfsClient(
                connect = {
                    object : NfsSession {
                        override fun list(path: String): List<NfsEntry> =
                            listOf(
                                NfsEntry("Icon\r", 1, 0L, 0L),
                                NfsEntry("02_track.flac", 1, 2048L, 200L),
                            )

                        override fun open(path: String): RemoteReadHandle =
                            throw UnsupportedOperationException()

                        override fun close() = Unit
                    }
                },
            )
        val entries = nfs.walk(nfsSource)
        assertEquals(listOf("02_track.flac"), entries.map { it.path })
    }
}
