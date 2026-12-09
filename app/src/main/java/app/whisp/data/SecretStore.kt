// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretStoreException(message: String, cause: Throwable? = null) : IOException(message, cause)

open class SecretStore {
    private val alias = "whisp-source-credentials"
    private var cachedKey: SecretKey? = null
    private val cache = lruMap<String, String>(32)

    @Synchronized
    private fun key(forceReload: Boolean = false, recreate: Boolean = false): SecretKey {
        if (!forceReload && !recreate)
            cachedKey?.let {
                return it
            }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (recreate) {
            cachedKey = null
            synchronized(cache) { cache.clear() }
            runCatching { store.deleteEntry(alias) }
        } else {
            (store.getKey(alias, null) as? SecretKey)?.let {
                cachedKey = it
                return it
            }
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
            }
            .generateKey()
            .also { cachedKey = it }
    }

    private fun isKeystoreFailure(e: Throwable): Boolean =
        e is GeneralSecurityException || e is ProviderException

    private fun withKeyRetry(
        allowRecreate: Boolean,
        failMessage: String,
        block: (SecretKey) -> String,
    ): String {
        val attempts =
            if (allowRecreate) listOf(false to false, true to false, false to true)
            else listOf(false to false, true to false)
        var lastError: Exception? = null
        for ((reload, recreate) in attempts) {
            try {
                return block(key(forceReload = reload, recreate = recreate))
            } catch (e: Exception) {
                if (!isKeystoreFailure(e)) throw e
                lastError = e
            }
        }
        throw SecretStoreException(failMessage, lastError)
    }

    open fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        return withKeyRetry(allowRecreate = true, failMessage = "无法加密保存来源凭据") { secretKey ->
            val cipher =
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.ENCRYPT_MODE, secretKey)
                }
            val bytes = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
    }

    open fun decrypt(value: String): String {
        if (value.isEmpty()) return ""
        val bytes =
            try {
                Base64.decode(value, Base64.NO_WRAP)
            } catch (e: IllegalArgumentException) {
                throw SecretStoreException("来源凭据已损坏，请重新配置或登录", e)
            }
        if (bytes.size < 28) throw SecretStoreException("来源凭据已损坏，请重新配置或登录")
        return withKeyRetry(allowRecreate = false, failMessage = "来源凭据已失效，请重新配置或登录") { secretKey ->
            Cipher.getInstance("AES/GCM/NoPadding")
                .apply {
                    init(
                        Cipher.DECRYPT_MODE,
                        secretKey,
                        GCMParameterSpec(128, bytes.copyOfRange(0, 12)),
                    )
                }
                .doFinal(bytes.copyOfRange(12, bytes.size))
                .toString(Charsets.UTF_8)
        }
    }

    /** Key carries the ciphertext so password rotations never return stale entries. */
    fun decryptCached(source: SourceEntity): String =
        synchronized(cache) {
            cache.getOrPut("${source.id}|${source.secret}") { decrypt(source.secret) }
        }

    fun evict(sourceId: String) {
        val prefix = "$sourceId|"
        synchronized(cache) { cache.keys.removeAll { it.startsWith(prefix) } }
    }
}
