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
}
