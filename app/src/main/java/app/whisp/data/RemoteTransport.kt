// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.BufferedSink
import okio.buffer
import okio.sink

const val MIB = 1024L * 1024

internal val sharedJson = Json { ignoreUnknownKeys = true }

internal fun <K, V> lruMap(maxEntries: Int): LinkedHashMap<K, V> =
    object : LinkedHashMap<K, V>(maxEntries.coerceAtLeast(4), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
            size > maxEntries
    }

internal fun parseRfc1123Millis(raw: String): Long? = runCatching {
    ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
}
    .getOrNull()

internal inline fun <T, R> chunkedQuery(ids: Collection<T>, block: (List<T>) -> List<R>): List<R> =
    if (ids.isEmpty()) emptyList() else ids.chunked(500).flatMap(block)

/** Per-key coroutine mutex with automatic reference-counted eviction when idle. */
internal class KeyedMutex<K> {
    private class Entry(val mutex: Mutex = Mutex(), var refs: Int = 0)

    private val lock = Any()
    private val entries = mutableMapOf<K, Entry>()

    suspend fun <T> withLock(key: K, block: suspend () -> T): T {
        val entry = synchronized(lock) { entries.getOrPut(key) { Entry() }.also { it.refs++ } }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(lock) {
                entry.refs--
                if (entry.refs == 0) entries.remove(key)
            }
        }
    }

    suspend fun <T> withLocks(
        keys: Collection<K>,
        comparator: Comparator<K>,
        block: suspend () -> T,
    ): T {
        val sorted = keys.distinct().sortedWith(comparator)
        if (sorted.isEmpty()) return block()
        if (sorted.size == 1) return withLock(sorted[0], block)
        val acquired =
            synchronized(lock) {
                sorted.map { key ->
                    key to entries.getOrPut(key) { Entry() }.also { it.refs++ }
                }
            }
        var lockedCount = 0
        return try {
            for ((_, entry) in acquired) {
                entry.mutex.lock()
                lockedCount++
            }
            block()
        } finally {
            for (i in (lockedCount - 1) downTo 0) {
                acquired[i].second.mutex.unlock()
            }
            synchronized(lock) {
                for ((key, entry) in acquired) {
                    entry.refs--
                    if (entry.refs == 0) entries.remove(key)
                }
            }
        }
    }
}

interface RemoteReadHandle : Closeable {
    val length: Long

    fun read(buffer: ByteArray, offset: Long, bufferOffset: Int, count: Int): Int
}

/**
 * 256 KiB DirectByteBuffer sliding window shared by native SMB and NFS sessions so native `pread`
 * writes directly into a JVM-visible buffer without an extra native-to-heap copy.
 */
internal class DirectWindowReader(
    private val sessionLock: Any,
    private val protocolPrefix: String,
    private var file: Long,
    override val length: Long,
    private val currentConnection: () -> Long,
    private val rawConnection: () -> Long,
    private val nativeRead: (Long, Long, Long, ByteArray, Int, Int) -> Int,
    private val nativeReadDirect: (Long, Long, Long, ByteBuffer, Int, Int) -> Int,
    private val nativeCloseFile: (Long, Long) -> Unit,
) : RemoteReadHandle {
    private var window: ByteBuffer? = null
    private var windowStart = -1L
    private var windowAvailable = 0

    override fun read(buffer: ByteArray, offset: Long, bufferOffset: Int, count: Int): Int =
        synchronized(sessionLock) {
            require(
                offset >= 0 &&
                    bufferOffset >= 0 &&
                    count >= 0 &&
                    bufferOffset <= buffer.size - count,
            )
            if (file == 0L) throw IOException("${protocolPrefix}文件已关闭")
            if (count == 0) return@synchronized 0
            if (offset >= length) return@synchronized -1
            val maxReadable = minOf(count.toLong(), length - offset).toInt()
            val cached = window
            if (
                cached != null &&
                    windowAvailable > 0 &&
                    offset >= windowStart &&
                    offset - windowStart < windowAvailable
            ) {
                val cachedOffset = (offset - windowStart).toInt()
                val copied = minOf(maxReadable, windowAvailable - cachedOffset)
                cached.position(cachedOffset)
                cached.get(buffer, bufferOffset, copied)
                return@synchronized copied
            }
            if (maxReadable >= WINDOW_SIZE) {
                val boundedCount = minOf(maxReadable, MAX_NATIVE_READ)
                val n =
                    nativeRead(
                        currentConnection(),
                        file,
                        offset,
                        buffer,
                        bufferOffset,
                        boundedCount,
                    )
                if (n <= 0) throw IOException("${protocolPrefix}文件已改变，请重新扫描")
                return@synchronized n
            }
            val fetchSize = minOf(WINDOW_SIZE.toLong(), length - offset).toInt()
            val targetWindow =
                cached?.takeIf { it.capacity() >= fetchSize }
                    ?: ByteBuffer.allocateDirect(
                            minOf(WINDOW_SIZE.toLong(), length).toInt().coerceAtLeast(fetchSize),
                        )
                        .also { window = it }
            val n = nativeReadDirect(currentConnection(), file, offset, targetWindow, 0, fetchSize)
            if (n <= 0) throw IOException("${protocolPrefix}文件已改变，请重新扫描")
            windowStart = offset
            windowAvailable = n
            val copied = minOf(maxReadable, n)
            targetWindow.position(0)
            targetWindow.get(buffer, bufferOffset, copied)
            copied
        }

    override fun close() =
        synchronized(sessionLock) {
            val handle = file
            file = 0
            val conn = rawConnection()
            try {
                if (handle != 0L && conn != 0L) nativeCloseFile(conn, handle)
            } finally {
                window = null
                windowStart = -1L
                windowAvailable = 0
            }
        }

    companion object {
        private const val WINDOW_SIZE = 256 * 1024
        private const val MAX_NATIVE_READ = 1024 * 1024
    }
}

internal interface PoolKeyWithSource {
    val sourceId: String
}

internal interface PoolableSession : Closeable {
    val isAlive: Boolean
        get() = true
}

internal fun <T> runBlockingIoInterruptible(block: suspend CoroutineScope.() -> T): T =
    try {
        runBlocking(Dispatchers.IO, block)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException("操作已取消").apply { initCause(e) }
    }

private fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {}
}

/**
 * Shared idle-session pool, 4-worker concurrent directory walker, and reconnect-on-reset handle
 * backing both [SmbClient] and [NfsClient].
 */
internal class PooledFsClient<K : PoolKeyWithSource, S : Closeable>(
    private val protocol: String,
    private val threadName: String,
    private val idleTimeoutMs: Long,
    private val maxIdlePerSource: Int,
    private val report: (String) -> Unit,
    private val openFile: (S, String) -> RemoteReadHandle,
) {
    private class IdleSlot<S>(val session: S, var expiryTask: ScheduledFuture<*>? = null)

    private val poolLock = Any()
    private val idlePools = mutableMapOf<K, ArrayDeque<IdleSlot<S>>>()
    private val generations = mutableMapOf<String, Long>()
    private val cleanerLazy = lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, threadName).apply { isDaemon = true }
        }
    }
    private val cleaner by cleanerLazy

    fun shutdown() {
        closeIdle()
        if (cleanerLazy.isInitialized()) cleaner.shutdownNow()
    }

    private fun borrow(key: K, connect: () -> S): Triple<S, Long, Boolean> {
        val generation =
            synchronized(poolLock) {
                val gen = generations[key.sourceId] ?: 0L
                if (idleTimeoutMs > 0L) {
                    val slot = idlePools[key]?.pollLast()
                    if (slot != null) {
                        slot.expiryTask?.cancel(false)
                        slot.expiryTask = null
                        if (idlePools[key]?.isEmpty() == true) idlePools.remove(key)
                        return Triple(slot.session, gen, true)
                    }
                }
                gen
            }
        return Triple(connect(), generation, false)
    }

    private fun release(key: K, session: S, generation: Long, broken: Boolean) {
        val alive = if (session is PoolableSession) session.isAlive else true
        if (idleTimeoutMs <= 0L || broken || !alive) {
            session.closeQuietly()
            return
        }
        var shouldClose = false
        synchronized(poolLock) {
            val currentGen = generations[key.sourceId] ?: 0L
            if (currentGen != generation) {
                shouldClose = true
            } else {
                val deque = idlePools.getOrPut(key) { ArrayDeque() }
                if (deque.size >= maxIdlePerSource) {
                    shouldClose = true
                } else {
                    val slot = IdleSlot(session)
                    slot.expiryTask =
                        cleaner.schedule(
                            { expireSlot(key, slot) },
                            idleTimeoutMs,
                            TimeUnit.MILLISECONDS,
                        )
                    deque.addLast(slot)
                }
            }
        }
        if (shouldClose) session.closeQuietly()
    }

    private fun expireSlot(key: K, slot: IdleSlot<S>) {
        val removed =
            synchronized(poolLock) {
                val deque = idlePools[key]
                val ok = deque?.remove(slot) == true
                if (deque != null && deque.isEmpty()) idlePools.remove(key)
                ok
            }
        if (removed) slot.session.closeQuietly()
    }

    fun evict(sourceId: String) {
        val toClose = mutableListOf<S>()
        synchronized(poolLock) {
            generations[sourceId] = (generations[sourceId] ?: 0L) + 1L
            val iterator = idlePools.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.sourceId == sourceId) {
                    for (slot in entry.value) {
                        slot.expiryTask?.cancel(false)
                        toClose += slot.session
                    }
                    iterator.remove()
                }
            }
        }
        toClose.forEach { it.closeQuietly() }
    }

    fun closeIdle() {
        val toClose = mutableListOf<S>()
        synchronized(poolLock) {
            for (deque in idlePools.values) {
                for (slot in deque) {
                    slot.expiryTask?.cancel(false)
                    toClose += slot.session
                }
            }
            idlePools.clear()
        }
        toClose.forEach { it.closeQuietly() }
    }

    suspend fun <E> walk(
        connect: () -> S,
        list: (S, String) -> List<E>,
        onEntry:
            (
                parent: String,
                entry: E,
                files: MutableList<FileEntry>,
                enqueue: (String) -> Unit,
            ) -> Unit,
    ): List<FileEntry> {
        val workerSessions = ArrayList<S?>(4).apply { repeat(4) { add(null) } }
        val sessionLock = Any()
        var closed = false
        try {
            val files = mutableListOf<FileEntry>()
            walkTreeConcurrent(
                root = "",
                concurrency = 4,
                listOne = { workerIndex, parent ->
                    val existing = synchronized(sessionLock) { workerSessions[workerIndex] }
                    val session =
                        existing
                            ?: connect().also { fresh ->
                                val keep =
                                    synchronized(sessionLock) {
                                        if (closed) false
                                        else {
                                            workerSessions[workerIndex] = fresh
                                            true
                                        }
                                    }
                                if (!keep) {
                                    fresh.closeQuietly()
                                    throw CancellationException("$protocol 扫描已取消")
                                }
                            }
                    list(session, parent)
                },
                onDirectory = { parent, entries, enqueue ->
                    for (entry in entries) onEntry(parent, entry, files, enqueue)
                },
                onProgress = { dirs ->
                    report("$protocol listed $dirs directories; ${files.size} entries")
                },
            )
            return files
        } finally {
            val toClose =
                synchronized(sessionLock) {
                    closed = true
                    workerSessions.filterNotNull()
                }
            toClose.forEach { it.closeQuietly() }
        }
    }

    fun open(key: K, relativePath: String, connect: () -> S): RemoteReadHandle {
        var borrowed = borrow(key, connect)
        val reader =
            try {
                openFile(borrowed.first, relativePath)
            } catch (firstError: Exception) {
                borrowed.first.closeQuietly()
                if (!borrowed.third) throw firstError
                val freshGen = synchronized(poolLock) { generations[key.sourceId] ?: 0L }
                if (freshGen != borrowed.second) throw firstError
                val fresh = connect()
                borrowed = Triple(fresh, freshGen, false)
                try {
                    openFile(fresh, relativePath)
                } catch (retryError: Exception) {
                    fresh.closeQuietly()
                    throw retryError
                }
            }
        val initialSession = borrowed.first
        val initialGeneration = borrowed.second
        val expectedLength = reader.length
        return object : RemoteReadHandle {
            private val handleLock = Any()
            @Volatile private var currentSession = initialSession
            @Volatile private var currentGeneration = initialGeneration
            @Volatile private var currentReader = reader
            @Volatile private var broken = false
            @Volatile private var closed = false

            private var activeReads = 0

            override val length: Long
                get() = expectedLength

            override fun read(buffer: ByteArray, offset: Long, bufferOffset: Int, count: Int): Int {
                val activeReader =
                    synchronized(handleLock) {
                        if (closed || broken) throw IOException("连接已关闭")
                        activeReads++
                        currentReader
                    }
                try {
                    return activeReader.read(buffer, offset, bufferOffset, count)
                } catch (firstError: Exception) {
                    if (
                        firstError !is IOException ||
                            firstError is InterruptedIOException ||
                            closed ||
                            Thread.currentThread().isInterrupted
                    ) {
                        if (firstError is IOException) {
                            synchronized(handleLock) {
                                if (currentReader === activeReader) broken = true
                            }
                        }
                        throw firstError
                    }
                    var existingFreshReader: RemoteReadHandle? = null
                    var staleState: Triple<S, RemoteReadHandle, Long>? = null
                    synchronized(handleLock) {
                        if (closed) throw firstError
                        if (currentReader !== activeReader) {
                            if (broken) throw firstError
                            existingFreshReader = currentReader
                        } else {
                            broken = true
                            staleState = Triple(currentSession, currentReader, currentGeneration)
                        }
                    }
                    existingFreshReader?.let { readerToUse ->
                        return try {
                            readerToUse.read(buffer, offset, bufferOffset, count)
                        } catch (retryError: Exception) {
                            if (retryError is IOException) {
                                synchronized(handleLock) {
                                    if (currentReader === readerToUse) broken = true
                                }
                            }
                            throw retryError
                        }
                    }
                    val (oldSession, oldReader, expectedGen) = staleState ?: throw firstError
                    oldReader.closeQuietly()
                    oldSession.closeQuietly()
                    val freshGen = synchronized(poolLock) { generations[key.sourceId] ?: 0L }
                    if (freshGen != expectedGen) throw firstError
                    val freshSession =
                        try {
                            connect()
                        } catch (_: Exception) {
                            throw firstError
                        }
                    if (closed) {
                        freshSession.closeQuietly()
                        throw firstError
                    }
                    val freshReader =
                        try {
                            openFile(freshSession, relativePath)
                        } catch (openError: Exception) {
                            freshSession.closeQuietly()
                            throw openError
                        }
                    if (freshReader.length != expectedLength) {
                        freshReader.closeQuietly()
                        freshSession.closeQuietly()
                        throw IOException("$protocol：文件已改变，请重新扫描")
                    }
                    val retryReader: RemoteReadHandle? =
                        synchronized(handleLock) {
                            when {
                                closed -> null
                                currentSession === oldSession && currentReader === oldReader -> {
                                    currentSession = freshSession
                                    currentGeneration = freshGen
                                    currentReader = freshReader
                                    broken = false
                                    freshReader
                                }
                                !broken -> currentReader
                                else -> null
                            }
                        }
                    if (retryReader == null) {
                        freshReader.closeQuietly()
                        freshSession.closeQuietly()
                        throw firstError
                    }
                    if (retryReader !== freshReader) {
                        freshReader.closeQuietly()
                        freshSession.closeQuietly()
                    }
                    return try {
                        retryReader.read(buffer, offset, bufferOffset, count)
                    } catch (retryError: Exception) {
                        if (retryError is IOException) {
                            synchronized(handleLock) {
                                if (currentReader === retryReader) broken = true
                            }
                        }
                        throw retryError
                    }
                } finally {
                    synchronized(handleLock) { activeReads-- }
                }
            }

            override fun close() {
                val (sessionToClose, readerToClose, genToRelease, isBroken) =
                    synchronized(handleLock) {
                        if (closed) return
                        closed = true
                        if (activeReads > 0) broken = true
                        Quad(currentSession, currentReader, currentGeneration, broken)
                    }
                var failed = isBroken
                try {
                    readerToClose.close()
                } catch (_: Exception) {
                    failed = true
                } finally {
                    release(key, sessionToClose, genToRelease, failed)
                }
            }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

fun RemoteReadHandle.readFull(limit: Int, errorMessage: String = "文件读取中断"): ByteArray =
    Buffer().also { copyToSink(it, limit, errorMessage) }.readByteArray()

fun RemoteReadHandle.copyToSink(
    sink: BufferedSink,
    limit: Int,
    errorMessage: String = "文件读取中断",
): Long {
    require(limit >= 0 && length in 0..limit.toLong()) { "文件过大" }
    val buffer = ByteArray(64 * 1024)
    var offset = 0L
    val total = length
    while (offset < total) {
        val toRead = minOf(buffer.size.toLong(), total - offset).toInt()
        val n = read(buffer, offset, 0, toRead)
        if (n <= 0) throw IOException(errorMessage)
        sink.write(buffer, 0, n)
        offset += n
    }
    return offset
}

fun RemoteReadHandle.readRange(offset: Long, count: Int): ByteArray {
    val size = minOf(count.toLong(), (length - offset).coerceAtLeast(0)).toInt()
    val bytes = ByteArray(size)
    var used = 0
    while (used < bytes.size) {
        val n = read(bytes, offset + used, used, bytes.size - used)
        if (n <= 0) break
        used += n
    }
    return bytes.copyOf(used)
}

/**
 * Work-stealing concurrent directory walker with fixed [concurrency] worker coroutines. Eliminates
 * level-batch head-of-line blocking where fast directories wait on a single slow directory.
 */
suspend fun <D, E> walkTreeConcurrent(
    root: D,
    concurrency: Int = 4,
    listOne: suspend (workerIndex: Int, dir: D) -> List<E>,
    onDirectory: (parent: D, entries: List<E>, enqueue: (D) -> Unit) -> Unit,
    onProgress: (directories: Int) -> Unit = {},
) = coroutineScope {
    val workers = concurrency.coerceAtLeast(1)
    val queue = Channel<D>(Channel.UNLIMITED)
    val inFlight = AtomicInteger(1)
    val directories = AtomicInteger(0)
    val lock = Any()
    queue.trySend(root)
    try {
        val jobs =
            List(workers) { workerIndex ->
                launch(Dispatchers.IO) {
                    for (dir in queue) {
                        currentCoroutineContext().ensureActive()
                        val entries = listOne(workerIndex, dir)
                        currentCoroutineContext().ensureActive()
                        val count =
                            synchronized(lock) {
                                onDirectory(dir, entries) { child ->
                                    inFlight.incrementAndGet()
                                    queue.trySend(child)
                                }
                                directories.incrementAndGet()
                            }
                        if (count % 16 == 0) onProgress(count)
                        if (inFlight.decrementAndGet() == 0) queue.close()
                    }
                }
            }
        jobs.joinAll()
        onProgress(directories.get())
    } finally {
        queue.close()
    }
}

/** Lazy-delegating Media3 [DataSource] shared by routing factories and signed-URL sources. */
@androidx.annotation.OptIn(UnstableApi::class)
internal abstract class DelegatingDataSource : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    protected var active: DataSource? = null

    protected fun attachActive(source: DataSource): DataSource {
        listeners.forEach(source::addTransferListener)
        active = source
        return source
    }

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        active?.addTransferListener(transferListener)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        active?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            active?.close()
        } finally {
            active = null
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
class RemoteFileDataSource(
    private val protocol: String = "网络",
    private val readerFor: (String) -> RemoteReadHandle,
) : BaseDataSource(true) {
    private var reader: RemoteReadHandle? = null
    private var spec: DataSpec? = null
    private var position = 0L
    private var remaining = 0L
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            reader = readerFor(dataSpec.uri.toString())
            if (dataSpec.position > reader!!.length)
                throw DataSourceException(
                    "播放位置超出文件长度",
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                )
            spec = dataSpec
            position = dataSpec.position
            remaining = reader!!.length - position
            if (dataSpec.length != C.LENGTH_UNSET.toLong())
                remaining = minOf(remaining, dataSpec.length)
            started = true
            transferStarted(dataSpec)
            return remaining
        } catch (e: InterruptedException) {
            close()
            Thread.currentThread().interrupt()
            throw InterruptedIOException("操作已取消").apply { initCause(e) }
        } catch (e: Exception) {
            close()
            throw if (e is IOException) e else IOException(e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count =
            reader!!.read(buffer, position, offset, minOf(length.toLong(), remaining).toInt())
        if (count <= 0) throw IOException("$protocol 文件读取中断")
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        try {
            reader?.close()
        } finally {
            reader = null
            spec = null
            if (started) {
                started = false
                transferEnded()
            }
        }
    }
}

fun boundedRead(stream: InputStream, limit: Int): ByteArray =
    Buffer().also { copyBounded(stream, it, limit) }.readByteArray()

fun copyBounded(stream: InputStream, sink: BufferedSink, limit: Int): Long {
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        val remaining = (limit.toLong() - total + 1L).coerceAtMost(buffer.size.toLong()).toInt()
        val count = stream.read(buffer, 0, remaining)
        if (count < 0) break
        total += count
        require(total <= limit) { "文件过大" }
        sink.write(buffer, 0, count)
    }
    return total
}

internal fun atomicFile(file: File, bytes: ByteArray) {
    val parent = file.absoluteFile.parentFile!!
    Files.createDirectories(parent.toPath())
    val temp = Files.createTempFile(parent.toPath(), file.name + ".", ".tmp")
    try {
        Files.write(temp, bytes)
        Files.move(temp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}

internal suspend fun atomicStream(
    file: File,
    write: suspend (BufferedSink) -> Long,
): Long {
    val parent = file.absoluteFile.parentFile!!
    Files.createDirectories(parent.toPath())
    val temp = Files.createTempFile(parent.toPath(), file.name + ".", ".tmp")
    return try {
        val written = temp.toFile().sink().buffer().use { sink -> write(sink) }
        Files.move(temp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        written
    } finally {
        Files.deleteIfExists(temp)
    }
}
