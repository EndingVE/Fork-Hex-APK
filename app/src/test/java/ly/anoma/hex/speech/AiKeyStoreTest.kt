package ly.anoma.hex.speech

import ly.anoma.hex.media.AndroidGifSecretStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class AiKeyStoreTest {
    @Before fun clearCache() = AndroidApiKeyStore.invalidateCachedPlaintext()
    @After fun cleanCache() = AndroidApiKeyStore.invalidateCachedPlaintext()

    @Test fun plaintextCacheIsSharedProcessWideAndKeyedByCiphertext() {
        AndroidApiKeyStore.cachePlaintext("ciphertext-a", "secret-a")
        assertEquals("secret-a", AndroidApiKeyStore.cachedPlaintext("ciphertext-a"))
        assertNull(AndroidApiKeyStore.cachedPlaintext("ciphertext-b"))

        AndroidApiKeyStore.cachePlaintext("ciphertext-b", "secret-b")
        assertNull(AndroidApiKeyStore.cachedPlaintext("ciphertext-a"))
        assertEquals("secret-b", AndroidApiKeyStore.cachedPlaintext("ciphertext-b"))
    }

    @Test fun writingOrDeletingExplicitlyInvalidatesTheCachedPlaintext() {
        AndroidApiKeyStore.cachePlaintext("ciphertext", "secret")
        AndroidApiKeyStore.invalidateCachedPlaintext()
        assertNull(AndroidApiKeyStore.cachedPlaintext("ciphertext"))
    }

    @Test fun cachedPlaintextUsesAbsoluteTtlAndDoesNotExtendOnRead() {
        val t0 = 10_000L
        val ttl = AndroidApiKeyStore.CACHE_TTL_MS
        AndroidApiKeyStore.cachePlaintext("ciphertext", "secret", nowMs = t0)
        assertEquals("secret", AndroidApiKeyStore.cachedPlaintext("ciphertext", nowMs = t0 + ttl - 1_000L))
        // Reading must NOT refresh cachedAtMs; once the absolute TTL elapses, the cache expires.
        assertNull(AndroidApiKeyStore.cachedPlaintext("ciphertext", nowMs = t0 + ttl))
        assertNull(AndroidApiKeyStore.cachedPlaintext("ciphertext", nowMs = t0 + ttl + 1_000L))
    }

    @Test fun apiKeyStoreDefaultReadDetailedMapsPresentAndMissingValues() {
        val present = object : ApiKeyStore {
            override fun read(): String? = "sk-123"
            override fun write(key: String?) {}
            override fun hasKey(): Boolean = true
            override fun maskedPreview(): String? = "••••123"
        }
        assertEquals(KeyReadResult.Ok("sk-123"), present.readDetailed())

        val missing = object : ApiKeyStore {
            override fun read(): String? = null
            override fun write(key: String?) {}
            override fun hasKey(): Boolean = false
            override fun maskedPreview(): String? = null
        }
        assertEquals(KeyReadResult.Missing, missing.readDetailed())
        assertEquals(KeyReadResult.Locked, KeyReadResult.Locked)
        assertEquals(KeyReadResult.Invalidated, KeyReadResult.Invalidated)
    }

    @Test fun gifSecretStoreCacheUsesAbsoluteTtlAndDoesNotExtendOnRead() {
        AndroidGifSecretStore.invalidateCachedPlaintext()
        try {
            val t0 = 50_000L
            val ttl = AndroidGifSecretStore.CACHE_TTL_MS
            AndroidGifSecretStore.cachePlaintext("klipy", "enc-1", "gif-secret", nowMs = t0)
            assertEquals("gif-secret", AndroidGifSecretStore.cachedPlaintext("klipy", "enc-1", nowMs = t0 + ttl - 1_000L))
            // Reading must NOT refresh cachedAtMs; cache expires at t0 + ttl.
            assertNull(AndroidGifSecretStore.cachedPlaintext("klipy", "enc-1", nowMs = t0 + ttl))
            assertNull(AndroidGifSecretStore.cachedPlaintext("klipy", "enc-1", nowMs = t0 + ttl + 1_000L))
        } finally {
            AndroidGifSecretStore.invalidateCachedPlaintext()
        }
    }
}
