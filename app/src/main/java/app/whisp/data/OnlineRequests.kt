// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink

internal class OnlineHttpException(val code: Int) : IOException("请求失败（$code）")

internal fun JsonObject.str(key: String): String =
    (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun isDlsiteHost(host: String): Boolean =
    host == "dlsite.com" ||
        host == "dlsite.jp" ||
        host.endsWith(".dlsite.com") ||
        host.endsWith(".dlsite.jp")

internal fun isLoopbackHost(host: String): Boolean =
    host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"

internal fun isCleartextLoopbackAllowed(host: String): Boolean =
    isLoopbackHost(host) &&
        runCatching {
                android.security.NetworkSecurityPolicy.getInstance()
                    .isCleartextTrafficPermitted(host)
            }
            .getOrDefault(false)

internal fun HttpUrl.hasNoUserInfo(): Boolean = username.isEmpty() && password.isEmpty()

/**
 * Executes [request] synchronously on [Dispatchers.IO] with coroutine cancellation wired directly
 * to [okhttp3.Call.cancel], guaranteeing the call stops reading/writing before cancellation returns
 * to the caller.
 */
internal suspend fun <T> OkHttpClient.executeCancellable(
    request: Request,
    handle: (Response) -> T,
): T =
    withContext(Dispatchers.IO) {
        coroutineScope {
            coroutineContext.ensureActive()
            val call = newCall(request)
            val done = AtomicBoolean(false)
            val cancelWatcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!done.get()) call.cancel()
                    }
                }
            try {
                call.execute().use(handle)
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                throw e
            } finally {
                done.set(true)
                cancelWatcher.cancel()
            }
        }
    }

internal suspend fun OkHttpClient.onlineCopyToSink(
    request: Request,
    sink: BufferedSink,
    limit: Int,
): Long =
    executeCancellable(request) { response ->
        if (!response.isSuccessful) throw OnlineHttpException(response.code)
        copyBounded(response.body.byteStream(), sink, limit)
    }

internal suspend fun OkHttpClient.onlineBytes(request: Request, limit: Int): ByteArray =
    Buffer().also { onlineCopyToSink(request, it, limit) }.readByteArray()
