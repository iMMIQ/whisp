// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

data class DlsiteMediaResource(
    val client: DlsiteAccountClient,
    val workno: String,
    val path: String,
)

@androidx.annotation.OptIn(UnstableApi::class)
internal class DlsiteDataSource(
    private val resolve: suspend (String, String) -> DlsiteMediaResource,
    private val loginRequired: (String, DlsiteAccountClient?) -> Unit = { _, _ -> },
) : DelegatingDataSource() {
    private var account: DlsiteAccountClient? = null

    override fun open(spec: DataSpec): Long {
        account = null
        return try {
            openAuthorized(spec)
        } catch (e: DlsiteLoginRequired) {
            spec.uri.authority?.let { loginRequired(it, account) }
            throw e
        }
    }

    private fun openAuthorized(spec: DataSpec): Long {
        val source = spec.uri.authority ?: throw IOException("来源未关联")
        val asset = spec.uri.lastPathSegment ?: throw IOException("文件标识无效")
        val resource =
            try {
                runBlocking(Dispatchers.IO) { resolve(source, asset) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("DLsite 音频连接已中断").apply { initCause(e) }
            } catch (e: CancellationException) {
                throw InterruptedIOException("DLsite 音频连接已取消").apply { initCause(e) }
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("DLsite 音频资源解析失败", e)
            }
        account = resource.client
        for (attempt in 0..1) {
            val url =
                try {
                    runBlocking(Dispatchers.IO) {
                        resource.client.signedUrl(
                            resource.workno,
                            resource.path,
                            force = attempt > 0,
                        )
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("DLsite 音频连接已中断").apply { initCause(e) }
                } catch (e: CancellationException) {
                    throw InterruptedIOException("DLsite 音频连接已取消").apply { initCause(e) }
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException("DLsite 签名地址获取失败", e)
                }
            val upstream =
                attachActive(
                    OkHttpDataSource.Factory(resource.client.http)
                        .setDefaultRequestProperties(mapOf("Referer" to "https://play.dlsite.com/"))
                        .createDataSource(),
                )
            try {
                return upstream.open(spec.withUri(url.toString().toUri()))
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                super.close()
                if (e.responseCode !in setOf(401, 403)) throw e
                if (attempt == 1) throw DlsiteLoginRequired()
            } catch (e: CancellationException) {
                super.close()
                throw e
            } catch (e: InterruptedException) {
                super.close()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("DLsite 音频连接已中断").apply { initCause(e) }
            } catch (e: InterruptedIOException) {
                super.close()
                throw e
            } catch (e: Exception) {
                super.close()
                throw IOException("DLsite 音频连接失败", e)
            }
        }
        throw DlsiteLoginRequired()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        active?.read(buffer, offset, length) ?: throw IOException("音频尚未打开")

    override fun close() {
        account = null
        super.close()
    }
}
