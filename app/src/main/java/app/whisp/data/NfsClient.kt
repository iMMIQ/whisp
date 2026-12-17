// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.Closeable

data class NfsEntry(val name: String, val type: Int, val size: Long, val modifiedMs: Long)

interface NfsSession : Closeable {
    fun list(path: String): List<NfsEntry>

    fun open(path: String): RemoteReadHandle
}

/**
 * NFS client with optional per-source idle session pooling so consecutive file/fragment reads reuse
 * mounted RPC contexts while keeping connections isolated across sources and reclaiming idle
 * mounts.
 */
class NfsClient(
    private val connect: (NfsAddress) -> NfsSession = { NativeNfsSession(it) },
    poolIdleTimeoutMs: Long = 0L,
    maxIdlePerSource: Int = 4,
    report: (String) -> Unit = {},
) {
    private data class PoolKey(override val sourceId: String, val root: String) : PoolKeyWithSource

    private val pool =
        PooledFsClient<PoolKey, NfsSession>(
            protocol = "NFS",
            threadName = "whisp-nfs-pool-idle",
            idleTimeoutMs = poolIdleTimeoutMs,
            maxIdlePerSource = maxIdlePerSource,
            report = report,
            openFile = NfsSession::open,
        )

    fun evict(sourceId: String) = pool.evict(sourceId)

    fun closeIdle() = pool.closeIdle()

    fun check(source: SourceEntity) =
        connect(NfsAddress.parse(source.root)).use {
            it.list("")
            Unit
        }

    suspend fun walk(source: SourceEntity): List<FileEntry> {
        val address = NfsAddress.parse(source.root)
        return pool.walk(connect = { connect(address) }, list = NfsSession::list) {
            parent,
            entry,
            files,
            enqueue ->
            if (entry.name == "." || entry.name == ".." || (entry.type != 1 && entry.type != 2)) {
                return@walk
            }
            val validName = runCatching {
                NfsAddress.safeSegments(entry.name).size == 1
            }
                .getOrDefault(false)
            if (!validName) return@walk
            val path = if (parent.isEmpty()) entry.name else "$parent/${entry.name}"
            val directory = entry.type == 2
            files +=
                FileEntry(
                    path,
                    NfsAddress.assetUri(source.id, path),
                    directory,
                    entry.size,
                    entry.modifiedMs,
                )
            require(files.size <= 100_000) { "目录文件过多，请选择 ASMR 子目录" }
            if (directory && path.count { it == '/' } + 1 <= 32) enqueue(path)
        }
    }

    fun open(source: SourceEntity, uri: String): RemoteReadHandle {
        val path = NfsAddress.assetPath(uri, source.id)
        val address = NfsAddress.parse(source.root)
        return pool.open(PoolKey(source.id, source.root), path) { connect(address) }
    }

    fun bytes(source: SourceEntity, uri: String, limit: Int): ByteArray =
        open(source, uri).use { it.readFull(limit, "NFS 文件读取中断") }
}
