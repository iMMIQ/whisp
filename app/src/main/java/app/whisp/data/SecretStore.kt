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
import okio.ByteString.Companion.encodeUtf8

class SecretStoreException(message: String, cause: Throwable? = null) : IOException(message, cause)

open class SecretStore {
    private data class CachedSecret(val ciphertextHash: String, val plaintext: String)

    private val alias = "whisp-source-credentials"
    @Volatile private var cachedKey: SecretKey? = null
    private val cache = lruMap<String, CachedSecret>(32)
    private var cacheGeneration = 0L

    @Synchronized
    private fun key(forceReload: Boolean = false): SecretKey {
        if (!forceReload)
            cachedKey?.let {
                return it
            }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias(alias)) {
            val existing =
                store.getKey(alias, null) as? SecretKey
                    ?: throw GeneralSecurityException("Keystore key temporarily unavailable")
            cachedKey = existing
            return existing
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setKeySize(256)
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
        failMessage: String,
        block: (SecretKey) -> String,
    ): String {
        val attempts = listOf(false, true)
        var lastError: Exception? = null
        for (reload in attempts) {
            try {
                return block(key(forceReload = reload))
            } catch (e: Exception) {
                if (!isKeystoreFailure(e)) throw e
                cachedKey = null
                lastError = e
            }
        }
        throw SecretStoreException(failMessage, lastError)
    }

    open fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        return withKeyRetry(failMessage = "无法加密保存来源凭据") { secretKey ->
            val cipher =
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.ENCRYPT_MODE, secretKey)
                }
            val iv = cipher.iv
            require(iv.size == 12) { "Unexpected GCM IV length: ${iv.size}" }
            val bytes = iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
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
        return withKeyRetry(failMessage = "来源凭据已失效，请重新配置或登录") { secretKey ->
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

    /**
     * Caches decrypted secrets per source ID keyed by ciphertext SHA-256 so rotations overwrite in
     * place without holding the cache monitor across slow Keystore IPC.
     */
    fun decryptCached(source: SourceEntity): String {
        if (source.secret.isEmpty()) return ""
        val hash = source.secret.encodeUtf8().sha256().hex()
        val gen =
            synchronized(cache) {
                cache[source.id]
                    ?.takeIf { it.ciphertextHash == hash }
                    ?.let {
                        return it.plaintext
                    }
                cacheGeneration
            }
        val plaintext = decrypt(source.secret)
        synchronized(cache) {
            if (cacheGeneration == gen) {
                cache[source.id] = CachedSecret(hash, plaintext)
            }
        }
        return plaintext
    }

    fun evict(sourceId: String) {
        synchronized(cache) {
            cacheGeneration++
            cache.remove(sourceId)
        }
    }

    /** Clears all decrypted credentials from heap (e.g. when App Lock engages). */
    fun clearCache() {
        synchronized(cache) {
            cacheGeneration++
            cache.clear()
        }
    }
}
