package ly.anoma.hex.speech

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

    @Test fun cachedPlaintextUsesIdleTtlAndExpiresWhenUnused() {
        val t0 = 10_000L
        val ttl = AndroidApiKeyStore.CACHE_TTL_MS
        AndroidApiKeyStore.cachePlaintext("ciphertext", "secret", nowMs = t0)
        assertEquals("secret", AndroidApiKeyStore.cachedPlaintext("ciphertext", nowMs = t0 + ttl - 1_000L))
        // Accessing refreshed the idle timestamp, so t0 + ttl is still valid.
        assertEquals("secret", AndroidApiKeyStore.cachedPlaintext("ciphertext", nowMs = t0 + ttl + 1_000L))
        // Staying idle for a full TTL from the last read evicts it.
        assertNull(AndroidApiKeyStore.cachedPlaintext("ciphertext", nowMs = t0 + 2 * ttl + 1_000L))
    }
}
