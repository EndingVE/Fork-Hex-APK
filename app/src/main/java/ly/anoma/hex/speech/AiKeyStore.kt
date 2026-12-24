package ly.anoma.hex.speech

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.InvalidKeyException
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface ApiKeyStore {
    fun read(): String?
    fun write(key: String?)
    fun hasKey(): Boolean
    fun maskedPreview(): String?
}

internal object ApiKeyMask {
    fun mask(key: String): String {
        val trimmed = key.trim()
        return if (trimmed.length >= 8) "••••" + trimmed.takeLast(4) else "••••"
    }
}

/** Encrypts the OpenCode Go API key via AndroidKeyStore AES-256-GCM; never stores or logs plaintext. */
internal class AndroidApiKeyStore(context: Context) : ApiKeyStore {
    private val prefs = context.applicationContext.getSharedPreferences("speech_secrets", Context.MODE_PRIVATE)

    override fun read(): String? = synchronized(storeLock) {
        val encoded = prefs.getString(PREF_ENC, null) ?: return null
        cachedPlaintext(encoded)?.let { return it }
        return try {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= GCM_IV_LEN) return null
            val key = loadOrCreateKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = payload.copyOfRange(0, GCM_IV_LEN)
            val ciphertext = payload.copyOfRange(GCM_IV_LEN, payload.size)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                ?.also { cachePlaintext(encoded, it) }
        } catch (_: Exception) {
            null
        }
    }

    override fun write(key: String?) = synchronized(storeLock) {
        invalidateCachedPlaintext()
        val trimmed = key?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(PREF_ENC).remove(PREF_MASK).apply()
            return
        }
        val plain = trimmed.toByteArray(Charsets.UTF_8)
        var saved = false
        try {
            encryptAndSave(plain, ApiKeyMask.mask(trimmed), regenerate = false)
            saved = true
        } catch (_: InvalidKeyException) {
            resetAlias()
            saved = runCatching {
                encryptAndSave(plain, ApiKeyMask.mask(trimmed), regenerate = true)
            }.isSuccess
        } catch (_: Exception) {
            // Do not save a masked preview without ciphertext.
        } finally {
            plain.fill(0)
            if (!saved) {
                prefs.edit().remove(PREF_ENC).remove(PREF_MASK).apply()
            }
        }
    }

    override fun hasKey(): Boolean = !prefs.getString(PREF_ENC, null).isNullOrEmpty()

    override fun maskedPreview(): String? =
        if (hasKey()) prefs.getString(PREF_MASK, null)?.takeIf { it.isNotEmpty() } ?: "••••" else null

    private fun encryptAndSave(plain: ByteArray, preview: String, regenerate: Boolean) {
        if (regenerate) resetAlias()
        val secretKey = loadOrCreateKey() ?: error("Keystore unavailable")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv != null && iv.size == GCM_IV_LEN) { "Unexpected GCM IV length" }
        val ciphertext = cipher.doFinal(plain)
        val payload = ByteArray(GCM_IV_LEN + ciphertext.size)
        System.arraycopy(iv, 0, payload, 0, GCM_IV_LEN)
        System.arraycopy(ciphertext, 0, payload, GCM_IV_LEN, ciphertext.size)
        val encoded = Base64.encodeToString(payload, Base64.NO_WRAP)
        prefs.edit()
            .putString(PREF_ENC, encoded)
            .putString(PREF_MASK, preview)
            .apply()
        cachePlaintext(encoded, plain.toString(Charsets.UTF_8))
    }

    private fun loadOrCreateKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun resetAlias() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        }
    }

    companion object {
        internal const val CACHE_TTL_MS = 5 * 60 * 1000L

        private data class CachedKey(val ciphertext: String, val plaintext: String, val cachedAtMs: Long)

        private val storeLock = Any()
        private val cachedKey = AtomicReference<CachedKey?>(null)

        internal fun cachedPlaintext(ciphertext: String, nowMs: Long = System.currentTimeMillis()): String? {
            val entry = cachedKey.get() ?: return null
            if (entry.ciphertext != ciphertext) return null
            if (nowMs < entry.cachedAtMs || nowMs - entry.cachedAtMs >= CACHE_TTL_MS) {
                cachedKey.compareAndSet(entry, null)
                return null
            }
            cachedKey.compareAndSet(entry, entry.copy(cachedAtMs = nowMs))
            return entry.plaintext
        }

        internal fun cachePlaintext(
            ciphertext: String,
            plaintext: String,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            cachedKey.set(CachedKey(ciphertext, plaintext, nowMs))
        }

        internal fun invalidateCachedPlaintext() {
            synchronized(storeLock) {
                cachedKey.set(null)
            }
        }

        const val KEY_ALIAS = "ly.anoma.hex.opencode_go.api_key"
        const val PREF_ENC = "opencode_go_key_enc"
        const val PREF_MASK = "opencode_go_key_mask"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LEN = 12
        const val GCM_TAG_BITS = 128
    }
}
