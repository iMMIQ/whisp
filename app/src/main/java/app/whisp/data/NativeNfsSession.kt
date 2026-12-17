// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException

internal class NativeNfsSession(address: NfsAddress) : NfsSession, PoolableSession {
    override val isAlive: Boolean
        @Synchronized get() = connection != 0L

    private var connection =
        NfsNative.connect(
            address.host.removeSurrounding("[", "]").toByteArray(Charsets.UTF_8),
            address.exportPath.toByteArray(Charsets.UTF_8),
            address.version,
            address.uid,
            address.gid,
            address.port,
            address.mountPort,
        )

    private fun current(): Long = connection.takeIf { it != 0L } ?: throw IOException("NFS 连接已关闭")

    private fun encodedPath(relative: String) =
        ("/" + NfsAddress.safeSegments(relative).joinToString("/")).toByteArray(Charsets.UTF_8)

    @Synchronized
    override fun list(path: String) =
        NfsNative.entries(current(), encodedPath(path)).map {
            NfsEntry(it.name.toString(Charsets.UTF_8), it.type, it.size, it.modified * 1000)
        }

    @Synchronized
    override fun open(path: String): RemoteReadHandle {
        val opened = NfsNative.open(current(), encodedPath(path))
        return DirectWindowReader(
            sessionLock = this,
            protocolPrefix = "NFS ",
            file = opened[0],
            length = opened[1],
            currentConnection = ::current,
            rawConnection = { connection },
            nativeRead = NfsNative::read,
            nativeReadDirect = NfsNative::readDirect,
            nativeCloseFile = NfsNative::closeFile,
        )
    }

    @Synchronized
    override fun close() {
        val handle = connection
        connection = 0
        if (handle != 0L) NfsNative.close(handle)
    }
}
