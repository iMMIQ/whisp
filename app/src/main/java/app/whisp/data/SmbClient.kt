// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.Closeable
import java.io.IOException
import okio.ByteString.Companion.encodeUtf8

data class SmbEntry(val name: String, val directory: Boolean, val size: Long, val modifiedMs: Long)

interface SmbSession : Closeable {
    fun list(path: String): List<SmbEntry>

    fun open(path: String): RemoteReadHandle
}

internal class NativeSmbSession(
    private val address: SmbAddress,
    account: SmbAccount,
    password: String,
) : SmbSession, PoolableSession {
    override val isAlive: Boolean
        @Synchronized get() = connection != 0L

    private var connection: Long = run {
        require(account.user.isNotEmpty() || password.isEmpty()) { "请填写账号" }
        val host = address.host
        val hostPort =
            if (address.port == 445) host
            else if (':' in host && !host.startsWith('[')) "[$host]:${address.port}"
            else "$host:${address.port}"
        val passBytes = password.toByteArray(Charsets.UTF_8)
        try {
            SmbNative.connect(
                hostPort.toByteArray(Charsets.UTF_8),
                address.share.toByteArray(Charsets.UTF_8),
                account.user.toByteArray(Charsets.UTF_8),
                account.domain.toByteArray(Charsets.UTF_8),
                passBytes,
                address.encrypt,
            )
        } finally {
            passBytes.fill(0)
        }
    }

    private fun current(): Long = connection.takeIf { it != 0L } ?: throw IOException("SMB：连接已关闭")

    private fun encodedPath(relative: String): ByteArray =
        address.filePath(relative).toByteArray(Charsets.UTF_8)

    @Synchronized
    override fun list(path: String): List<SmbEntry> =
        SmbNative.entries(current(), encodedPath(path)).map {
            SmbEntry(it.name.toString(Charsets.UTF_8), it.directory, it.size, it.modified * 1000L)
        }

    @Synchronized
    override fun open(path: String): RemoteReadHandle {
        val opened = SmbNative.open(current(), encodedPath(path))
        return DirectWindowReader(
            sessionLock = this,
            protocolPrefix = "SMB：",
            file = opened[0],
            length = opened[1],
            currentConnection = ::current,
            rawConnection = { connection },
            nativeRead = SmbNative::read,
            nativeReadDirect = SmbNative::readDirect,
            nativeCloseFile = SmbNative::closeFile,
        )
    }

    @Synchronized
    override fun close() {
        val handle = connection
        connection = 0
        if (handle != 0L) SmbNative.close(handle)
    }
}

/**
 * Pool-backed native libsmb2 7.0.0 client: reuses authenticated SMB 2/3 sessions across concurrent
 * reads and cache fragments with automatic idle eviction and transparent reconnect-on-reset.
 */
class SmbClient(
    private val connect: (SmbAddress, SmbAccount, String) -> SmbSession = { addr, account, pass ->
        NativeSmbSession(addr, account, pass)
    },
    idleTimeoutMs: Long = 210_000L,
    maxIdlePerSource: Int = 4,
    report: (String) -> Unit = {},
) {
    constructor(report: (String) -> Unit) : this(idleTimeoutMs = 210_000L, report = report)

    private data class PoolKey(
        override val sourceId: String,
        val root: String,
        val username: String,
        val secretDigest: String,
    ) : PoolKeyWithSource

    private val pool =
        PooledFsClient<PoolKey, SmbSession>(
            protocol = "SMB",
            threadName = "whisp-smb-pool-idle",
            idleTimeoutMs = idleTimeoutMs,
            maxIdlePerSource = maxIdlePerSource,
            report = report,
            openFile = SmbSession::open,
        )

    fun evict(sourceId: String) = pool.evict(sourceId)

    fun closeIdle() = pool.closeIdle()

    fun check(source: SourceEntity, password: String) {
        val address = SmbAddress.parse(source.root)
        val account = SmbAccount.parse(source.username)
        connect(address, account, password).use {
            it.list("")
            Unit
        }
    }

    suspend fun walk(source: SourceEntity, password: String): List<FileEntry> {
        val address = SmbAddress.parse(source.root)
        val account = SmbAccount.parse(source.username)
        return pool.walk(
            connect = { connect(address, account, password) },
            list = SmbSession::list,
        ) { parent, entry, files, enqueue ->
            if (entry.name == "." || entry.name == "..") return@walk
            val validName = runCatching {
                SmbAddress.safeSegments(entry.name).size == 1
            }
                .getOrDefault(false)
            if (!validName) return@walk
            val path = if (parent.isEmpty()) entry.name else "$parent/${entry.name}"
            files +=
                FileEntry(
                    path,
                    SmbAddress.assetUri(source.id, path),
                    entry.directory,
                    entry.size,
                    entry.modifiedMs,
                )
            require(files.size <= 100_000) { "目录文件过多，请选择 ASMR 子目录" }
            if (entry.directory && path.count { it == '/' } + 1 <= 32) enqueue(path)
        }
    }

    fun open(source: SourceEntity, password: String, uri: String): RemoteReadHandle {
        val relative = SmbAddress.assetPath(uri, source.id)
        val address = SmbAddress.parse(source.root)
        val account = SmbAccount.parse(source.username)
        // Prefer the encrypted ciphertext (unique random IV per rotation) to avoid
        // hashing/retaining
        // plaintext password digests in the idle pool key.
        val credentialTag =
            source.secret.ifEmpty {
                if (password.isEmpty()) "" else password.encodeUtf8().sha256().hex()
            }
        val key = PoolKey(source.id, source.root, source.username, credentialTag)
        return pool.open(key, relative) { connect(address, account, password) }
    }

    fun range(
        uri: String,
        source: SourceEntity,
        password: String,
        offset: Long,
        count: Int,
    ): ByteArray = open(source, password, uri).use { it.readRange(offset, count) }

    fun bytes(uri: String, source: SourceEntity, password: String, limit: Int): ByteArray =
        open(source, password, uri).use { it.readFull(limit) }
}
