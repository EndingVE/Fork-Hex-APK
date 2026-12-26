package ly.anoma.hex.media

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import ly.anoma.hex.BuildConfig

internal data class GifVariant(
    val url: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
)

internal data class GifItem(
    val id: String,
    val title: String,
    val previewWebp: GifVariant?,
    val previewGif: GifVariant?,
    val shareWebp: GifVariant?,
    val shareGif: GifVariant?,
    val shareUrl: String,
)

internal data class GifSearchResult(
    val items: List<GifItem>,
    val providerName: String,
    val attributionText: String,
    val nextPage: String?,
)

internal interface GifProvider {
    val name: String
    val attributionText: String

    fun trending(page: String? = null, limit: Int = 24, locale: String = "es"): GifSearchResult?

    fun search(query: String, page: String? = null, limit: Int = 24, locale: String = "es"): GifSearchResult?
}

internal object GifUrlValidator {
    private val STRICT_ASCII_HOST_REGEX =
        Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$")

    internal fun containsAsciiControl(value: String): Boolean =
        value.any { it.code <= 0x1F || it.code == 0x7F }

    private fun hasBackslashInAuthority(raw: String): Boolean {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) return false
        val authorityStart = schemeEnd + 3
        val authorityEnd = raw.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
            .let { if (it == -1) raw.length else it }
        return '\\' in raw.substring(authorityStart, authorityEnd)
    }

    internal fun hasStrictAuthority(rawUrl: String?, parsed: URL, host: String): Boolean {
        val external = parsed.toExternalForm()
        if (containsAsciiControl(external) || hasBackslashInAuthority(external)) return false
        if (rawUrl != null) {
            if (rawUrl != rawUrl.trim() || containsAsciiControl(rawUrl) || hasBackslashInAuthority(rawUrl)) return false
        }
        if (host.isEmpty() || host.length > 253 || !STRICT_ASCII_HOST_REGEX.matches(host)) return false
        val expectedAuthority = if (parsed.port == -1) host else "$host:${parsed.port}"
        return parsed.authority != null && parsed.authority.lowercase(Locale.ROOT) == expectedAuthority
    }

    fun isTrustedShareUrl(url: String, allowedHosts: Set<String>): Boolean {
        if (url.isBlank() || allowedHosts.isEmpty()) return false
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        if (parsed.protocol != "https" || parsed.userInfo != null || parsed.port !in listOf(-1, 443)) {
            return false
        }
        val host = parsed.host.lowercase(Locale.ROOT)
        if (!hasStrictAuthority(url, parsed, host)) return false
        return allowedHosts.any { allowed ->
            val domain = allowed.lowercase(Locale.ROOT)
            host == domain || host.endsWith(".$domain")
        }
    }

    fun validatedShareUrl(candidate: String?, mediaUrl: String, allowedHosts: Set<String>): String =
        candidate?.takeIf { isTrustedShareUrl(it, allowedHosts) }
            ?: mediaUrl.takeIf { isTrustedShareUrl(it, allowedHosts) }
            ?: ""
}

internal object GifHttp {
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 5_000

    data class Response(val status: Int, val body: String)

    fun query(params: List<Pair<String, String>>): String = params.joinToString("&") { (key, value) ->
        encode(key) + "=" + encode(value)
    }

    fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    fun getJson(url: URL, requiredHttpsHost: String, allowLoopbackHttp: Boolean): Response? {
        if (!allowedEndpoint(url, requiredHttpsHost, allowLoopbackHttp)) return null
        val conn = runCatching { url.openConnection() as? HttpURLConnection }.getOrNull() ?: return null
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "HexAndroid/1")
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            Response(status, stream?.use { readBounded(it, MAX_RESPONSE_BYTES) } ?: "")
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun allowedEndpoint(url: URL, requiredHttpsHost: String, allowLoopbackHttp: Boolean): Boolean {
        if (url.userInfo != null) return false
        val host = url.host.lowercase(Locale.ROOT)
        val loopback = allowLoopbackHttp && url.protocol == "http" && (host == "127.0.0.1" || host == "localhost")
        val production = url.protocol == "https" && host == requiredHttpsHost && url.port in listOf(-1, 443)
        return production || loopback
    }

    fun readBounded(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (read == -1) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }
}

internal interface GifSecretStore {
    fun read(key: String): String?
    fun write(key: String, value: String?)
    fun writeChecked(key: String, value: String?): Boolean {
        write(key, value)
        return true
    }
    fun hasKey(key: String): Boolean = !read(key).isNullOrBlank()
    fun rawToken(key: String): String? = read(key)
}

/** Encrypts custom GIF provider API keys via AndroidKeyStore AES-256-GCM and migrates legacy plaintext entries once. */
internal class AndroidGifSecretStore internal constructor(
    private val prefs: SharedPreferences,
    private val encryptCiphertext: ((plain: ByteArray, regenerate: Boolean) -> String)? = null,
    private val decryptCiphertext: ((encoded: String) -> ByteArray?)? = null,
    private val isKeyInvalidated: (Throwable) -> Boolean = { it is KeyPermanentlyInvalidatedException },
) : GifSecretStore {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("gif_prefs", Context.MODE_PRIVATE),
    )

    override fun read(key: String): String? = synchronized(storeLock) {
        val legacy = prefs.getString(key, null)
        if (legacy != null) {
            val clean = legacy.trim().takeIf { it.isNotEmpty() }
            if (clean == null) {
                prefs.edit { remove(key) }
            } else {
                return if (writeChecked(key, clean)) clean else null
            }
        }
        val encoded = prefs.getString(encKey(key), null) ?: return null
        cachedPlaintext(key, encoded)?.let { return it }
        return try {
            val decrypted = if (decryptCiphertext != null) {
                decryptCiphertext.invoke(encoded)
            } else {
                decryptWithKeystore(encoded)
            } ?: return null
            try {
                decrypted.toString(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                    ?.also { cachePlaintext(key, encoded, it) }
            } finally {
                decrypted.fill(0)
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun write(key: String, value: String?) {
        writeChecked(key, value)
    }

    @SuppressLint("ApplySharedPref", "UseKtx")
    override fun writeChecked(key: String, value: String?): Boolean = synchronized(storeLock) {
        cachedByKey.remove(key)
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) {
            return@synchronized prefs.edit().remove(key).remove(encKey(key)).commit()
        }
        val plain = clean.toByteArray(Charsets.UTF_8)
        try {
            encryptAndSave(key, plain, regenerate = false)
        } catch (e: Exception) {
            if (isKeyInvalidated(e)) {
                // Only regenerate the alias on permanent invalidation; keep the existing ciphertext
                // intact on transient keystore failures.
                runCatching {
                    encryptAndSave(key, plain, regenerate = true)
                }.getOrDefault(false)
            } else {
                // Preserve the previously saved encrypted secret on transient keystore errors.
                // Never fall back to plaintext storage.
                false
            }
        } finally {
            plain.fill(0)
        }
    }

    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun encryptAndSave(key: String, plain: ByteArray, regenerate: Boolean): Boolean {
        val encoded = if (encryptCiphertext != null) {
            encryptCiphertext.invoke(plain, regenerate)
        } else {
            encryptWithKeystore(plain, regenerate)
        }
        val committed = prefs.edit()
            .remove(key)
            .putString(encKey(key), encoded)
            .commit()
        if (committed) {
            cachePlaintext(key, encoded, plain.toString(Charsets.UTF_8))
        }
        return committed
    }

    private fun decryptWithKeystore(encoded: String): ByteArray? {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        if (payload.size <= GCM_IV_LEN) return null
        val secretKey = loadOrCreateKey() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val iv = payload.copyOfRange(0, GCM_IV_LEN)
        val ciphertext = payload.copyOfRange(GCM_IV_LEN, payload.size)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun encryptWithKeystore(plain: ByteArray, regenerate: Boolean): String {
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
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun loadOrCreateKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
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

    override fun hasKey(key: String): Boolean =
        !prefs.getString(encKey(key), null).isNullOrEmpty() ||
            !prefs.getString(key, null).isNullOrBlank()

    override fun rawToken(key: String): String? =
        prefs.getString(encKey(key), null)?.takeIf { it.isNotEmpty() }
            ?: prefs.getString(key, null)?.trim()?.takeIf { it.isNotEmpty() }

    private fun encKey(key: String): String = "${key}_enc"

    internal companion object {
        internal const val CACHE_TTL_MS = 5 * 60 * 1000L

        private data class CachedSecret(val ciphertext: String, val plaintext: String, val cachedAtMs: Long)

        private val storeLock = Any()
        private val cachedByKey = ConcurrentHashMap<String, CachedSecret>()

        internal fun cachedPlaintext(
            key: String,
            ciphertext: String,
            nowMs: Long = System.currentTimeMillis(),
        ): String? {
            val entry = cachedByKey[key] ?: return null
            if (entry.ciphertext != ciphertext) return null
            if (nowMs < entry.cachedAtMs || nowMs - entry.cachedAtMs >= CACHE_TTL_MS) {
                cachedByKey.remove(key, entry)
                return null
            }
            return entry.plaintext
        }

        internal fun cachePlaintext(
            key: String,
            ciphertext: String,
            plaintext: String,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            cachedByKey[key] = CachedSecret(ciphertext, plaintext, nowMs)
        }

        internal fun invalidateCachedPlaintext() {
            synchronized(storeLock) {
                cachedByKey.clear()
            }
        }

        const val KEY_ALIAS = "ly.anoma.hex.gif.api_keys"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LEN = 12
        const val GCM_TAG_BITS = 128
    }
}

internal class GifPreferences internal constructor(
    private val secretStore: GifSecretStore,
) {
    constructor(context: Context) : this(AndroidGifSecretStore(context.applicationContext))

    var customKlipyKey: String?
        get() = secretStore.read(KEY_KLIPY)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = secretStore.write(KEY_KLIPY, value?.trim()?.takeIf { it.isNotEmpty() })

    var customGiphyKey: String?
        get() = secretStore.read(KEY_GIPHY)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = secretStore.write(KEY_GIPHY, value?.trim()?.takeIf { it.isNotEmpty() })

    fun saveCustomKlipyKey(value: String?): Boolean =
        secretStore.writeChecked(KEY_KLIPY, value?.trim()?.takeIf { it.isNotEmpty() })

    fun saveCustomGiphyKey(value: String?): Boolean =
        secretStore.writeChecked(KEY_GIPHY, value?.trim()?.takeIf { it.isNotEmpty() })

    val effectiveKlipyKey: String?
        get() = customKlipyKey ?: BuildConfig.KLIPY_API_KEY.trim().takeIf { it.isNotEmpty() }

    val effectiveGiphyKey: String?
        get() = customGiphyKey ?: BuildConfig.GIPHY_API_KEY.trim().takeIf { it.isNotEmpty() }

    /** Presence check backed only by raw SharedPreferences state (no TEE/Keystore decryption). */
    fun hasCustomKlipyKey(): Boolean = secretStore.hasKey(KEY_KLIPY)

    /** Presence check backed only by raw SharedPreferences state (no TEE/Keystore decryption). */
    fun hasCustomGiphyKey(): Boolean = secretStore.hasKey(KEY_GIPHY)

    /** Cache fingerprint computed from raw encrypted tokens and BuildConfig flags (no decryption). */
    fun customKeyFingerprint(): String {
        val raw = buildString {
            append(secretStore.rawToken(KEY_KLIPY).orEmpty())
            append('\n')
            append(secretStore.rawToken(KEY_GIPHY).orEmpty())
            append('\n')
            append(BuildConfig.KLIPY_API_KEY.isNotBlank())
            append('\n')
            append(BuildConfig.GIPHY_API_KEY.isNotBlank())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    internal companion object {
        const val KEY_KLIPY = "custom_klipy_key"
        const val KEY_GIPHY = "custom_giphy_key"
    }
}

internal class GifProviderRouter(
    private val primary: GifProvider?,
    private val fallback: GifProvider?,
) : GifProvider {
    override val name = "router"
    override val attributionText = primary?.attributionText ?: fallback?.attributionText ?: ""

    override fun trending(page: String?, limit: Int, locale: String): GifSearchResult? =
        withFallback { it.trending(page, limit, locale) }

    override fun search(query: String, page: String?, limit: Int, locale: String): GifSearchResult? =
        withFallback { it.search(query, page, limit, locale) }

    private inline fun withFallback(call: (GifProvider) -> GifSearchResult?): GifSearchResult? {
        primary?.let { provider ->
            val result = runCatching { call(provider) }.getOrNull()
            if (result != null) return result
        }
        fallback?.let { provider ->
            return runCatching { call(provider) }.getOrNull()
        }
        return null
    }

    companion object {
        fun fromPreferences(preferences: GifPreferences): GifProviderRouter = GifProviderRouter(
            primary = KlipyGifProvider(apiKeyProvider = { preferences.effectiveKlipyKey }),
            fallback = GiphyGifProvider(apiKeyProvider = { preferences.effectiveGiphyKey }),
        )
    }
}
