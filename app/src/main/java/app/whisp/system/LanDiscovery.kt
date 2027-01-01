// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import app.whisp.data.SourceKind
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

data class DiscoveredNasService(
    val name: String,
    val host: String,
    val port: Int,
    val kind: SourceKind,
) {
    fun suggestedUrl(): String {
        val safeHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
        return when (kind) {
            SourceKind.SMB ->
                if (port > 0 && port != 445) "smb://$safeHost:$port/" else "smb://$safeHost/"
            SourceKind.NFS ->
                if (port > 0 && port != 2049) "nfs://$safeHost:$port/" else "nfs://$safeHost/"
            SourceKind.WEBDAV ->
                if (port > 0 && port != 443) "https://$safeHost:$port/" else "https://$safeHost/"
            else -> safeHost
        }
    }
}

/**
 * Discovers LAN SMB, NFS, and HTTPS WebDAV services via Android's built-in [NsdManager] (mDNS /
 * DNS-SD) without requiring location or extra network scan permissions.
 */
object LanDiscovery {
    internal fun serviceTypeFor(kind: SourceKind): String? =
        when (kind) {
            SourceKind.SMB -> "_smb._tcp."
            SourceKind.NFS -> "_nfs._tcp."
            SourceKind.WEBDAV -> "_webdavs._tcp."
            else -> null
        }

    internal fun pickBestAddress(addresses: List<InetAddress>): String? {
        val usable = addresses.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        val chosen = usable.firstOrNull { it is Inet4Address } ?: usable.firstOrNull()
        return chosen?.hostAddress?.substringBefore('%')
    }

    fun discover(context: Context, kind: SourceKind): Flow<List<DiscoveredNasService>> =
        callbackFlow {
            val serviceType = serviceTypeFor(kind)
            val nsd = context.getSystemService(NsdManager::class.java)
            if (serviceType == null || nsd == null) {
                trySend(emptyList())
                close()
                return@callbackFlow
            }
            val found = ConcurrentHashMap<String, DiscoveredNasService>()
            // Use a non-shutdown single-lane dispatcher so callbacks execute in FIFO order while
            // late unregister callbacks after awaitClose never throw RejectedExecutionException.
            val executor: Executor? =
                if (Build.VERSION.SDK_INT >= 34) {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    Dispatchers.IO.limitedParallelism(1).asExecutor()
                } else null
            val infoCallbacks = ConcurrentHashMap<String, Any>()
            val activeLegacyServices = HashMap<String, Long>()
            val legacyGeneration = java.util.concurrent.atomic.AtomicLong(0L)
            val closed = AtomicBoolean(false)
            val callbackLock = Any()

            fun emitSnapshot() {
                if (!closed.get()) trySend(found.values.sortedBy { it.name.lowercase() })
            }

            fun removeByName(rawName: String?) {
                val key = rawName?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return
                if (found.remove(key) != null) {
                    emitSnapshot()
                }
            }

            fun record(info: NsdServiceInfo, host: String?) {
                val cleanHost = host?.trim()?.takeIf(String::isNotEmpty) ?: return
                val cleanName = info.serviceName?.trim()?.ifEmpty { cleanHost } ?: cleanHost
                val key = cleanName.lowercase()
                found[key] = DiscoveredNasService(cleanName, cleanHost, info.port, kind)
                emitSnapshot()
            }

            val legacyQueue =
                if (Build.VERSION.SDK_INT < 34)
                    Channel<Triple<NsdServiceInfo, String, Long>>(Channel.UNLIMITED)
                else null
            val legacyWorker = legacyQueue?.let { queue ->
                launch {
                    for ((serviceInfo, key, token) in queue) {
                        val stillActive =
                            synchronized(callbackLock) {
                                !closed.get() && activeLegacyServices[key] == token
                            }
                        if (!stillActive) continue
                        resolveLegacySingle(nsd, serviceInfo) { resolvedInfo, host ->
                            synchronized(callbackLock) {
                                if (!closed.get() && activeLegacyServices[key] == token) {
                                    record(resolvedInfo, host)
                                }
                            }
                        }
                    }
                }
            }

            val discoveryListener =
                object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                        if (closed.compareAndSet(false, true)) {
                            trySend(emptyList())
                        }
                        close()
                    }

                    override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

                    override fun onDiscoveryStarted(serviceType: String?) {
                        emitSnapshot()
                    }

                    override fun onDiscoveryStopped(serviceType: String?) = Unit

                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        if (closed.get()) return
                        val rawName = serviceInfo.serviceName ?: return
                        val normalizedKey =
                            rawName.trim().lowercase().ifEmpty {
                                return
                            }
                        if (Build.VERSION.SDK_INT >= 34 && executor != null) {
                            resolveApi34(
                                nsd,
                                serviceInfo,
                                executor,
                                infoCallbacks,
                                callbackLock,
                                closed,
                                normalizedKey,
                                ::record,
                                onLost = { removeByName(rawName) },
                            )
                        } else {
                            val token =
                                synchronized(callbackLock) {
                                    if (closed.get()) return
                                    val next = legacyGeneration.incrementAndGet()
                                    activeLegacyServices[normalizedKey] = next
                                    next
                                }
                            legacyQueue?.trySend(Triple(serviceInfo, normalizedKey, token))
                        }
                    }

                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                        val rawName = serviceInfo.serviceName
                        val normalizedKey = rawName?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
                        synchronized(callbackLock) {
                            if (Build.VERSION.SDK_INT >= 34 && normalizedKey != null) {
                                unregisterApi34Callback(nsd, infoCallbacks, normalizedKey)
                            } else if (normalizedKey != null) {
                                activeLegacyServices.remove(normalizedKey)
                            }
                            removeByName(rawName)
                        }
                    }
                }

            val started = runCatching {
                nsd.discoverServices(
                    serviceType,
                    NsdManager.PROTOCOL_DNS_SD,
                    discoveryListener,
                )
            }
                .isSuccess
            if (!started) {
                closed.set(true)
                legacyQueue?.close()
                legacyWorker?.cancel()
                trySend(emptyList())
                close()
                return@callbackFlow
            }

            awaitClose {
                closed.set(true)
                legacyQueue?.close()
                legacyWorker?.cancel()
                synchronized(callbackLock) {
                    if (Build.VERSION.SDK_INT >= 34) {
                        unregisterApi34Callbacks(nsd, infoCallbacks)
                    }
                    infoCallbacks.clear()
                    activeLegacyServices.clear()
                }
                try {
                    nsd.stopServiceDiscovery(discoveryListener)
                } catch (_: Exception) {}
            }
        }

    @RequiresApi(34)
    private fun resolveApi34(
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo,
        executor: java.util.concurrent.Executor,
        callbacks: ConcurrentHashMap<String, Any>,
        callbackLock: Any,
        closed: AtomicBoolean,
        key: String,
        onResolved: (NsdServiceInfo, String?) -> Unit,
        onLost: () -> Unit,
    ) {
        synchronized(callbackLock) {
            if (closed.get() || callbacks.containsKey(key)) return
            val cb =
                object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        synchronized(callbackLock) { callbacks.remove(key, this) }
                    }

                    override fun onServiceUpdated(info: NsdServiceInfo) {
                        synchronized(callbackLock) {
                            if (closed.get() || callbacks[key] !== this) return
                            val host = pickBestAddress(info.hostAddresses)
                            onResolved(info, host)
                        }
                    }

                    override fun onServiceLost() {
                        synchronized(callbackLock) {
                            val owned = callbacks.remove(key, this)
                            try {
                                nsd.unregisterServiceInfoCallback(this)
                            } catch (_: Exception) {}
                            if (owned) onLost()
                        }
                    }

                    override fun onServiceInfoCallbackUnregistered() {
                        synchronized(callbackLock) { callbacks.remove(key, this) }
                    }
                }
            callbacks[key] = cb
            runCatching { nsd.registerServiceInfoCallback(serviceInfo, executor, cb) }
                .onFailure { callbacks.remove(key, cb) }
        }
    }

    @RequiresApi(34)
    private fun unregisterApi34Callback(
        nsd: NsdManager,
        callbacks: ConcurrentHashMap<String, Any>,
        key: String,
    ) {
        val cb = callbacks.remove(key) as? NsdManager.ServiceInfoCallback ?: return
        try {
            nsd.unregisterServiceInfoCallback(cb)
        } catch (_: Exception) {}
    }

    @RequiresApi(34)
    private fun unregisterApi34Callbacks(
        nsd: NsdManager,
        callbacks: ConcurrentHashMap<String, Any>,
    ) {
        callbacks.values.forEach { cb ->
            if (cb is NsdManager.ServiceInfoCallback) {
                try {
                    nsd.unregisterServiceInfoCallback(cb)
                } catch (_: Exception) {}
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveLegacySingle(
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo,
        onResolved: (NsdServiceInfo, String?) -> Unit,
    ) {
        withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                val result = runCatching {
                    nsd.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                                if (cont.isActive) cont.resume(Unit)
                            }

                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val host = pickBestAddress(listOfNotNull(info.host))
                                onResolved(info, host)
                                if (cont.isActive) cont.resume(Unit)
                            }
                        },
                    )
                }
                if (result.isFailure && cont.isActive) cont.resume(Unit)
            }
        }
    }
}
