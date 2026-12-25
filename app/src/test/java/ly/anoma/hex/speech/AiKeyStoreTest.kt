package ly.anoma.hex.speech

import android.content.SharedPreferences
import ly.anoma.hex.media.AndroidGifSecretStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun saveApiKeyPropagatesPersistenceFailureWithoutDisablingExistingSetting() {
        val prefs = InMemorySharedPreferences()
        val typing = InMemorySharedPreferences()
        prefs.edit().putBoolean("aiRewrite", true).putLong("aiKeyRevision", 3L).apply()

        var persistSuccess = false
        var stored: String? = "sk-existing"
        val keyStore = object : ApiKeyStore {
            override fun read(): String? = stored
            override fun write(key: String?) {
                if (persistSuccess) stored = key
            }
            override fun writeChecked(key: String?): Boolean {
                if (!persistSuccess) return false
                stored = key
                return true
            }
            override fun hasKey(): Boolean = !stored.isNullOrEmpty()
            override fun maskedPreview(): String? = stored?.let { ApiKeyMask.mask(it) }
        }
        val speechPrefs = SpeechPreferences(prefs, typing, keyStore)

        assertFalse(speechPrefs.saveApiKey("sk-new"))
        assertTrue(speechPrefs.aiRewrite)
        assertEquals(3L, speechPrefs.aiKeyRevision)
        assertEquals("sk-existing", stored)

        persistSuccess = true
        assertTrue(speechPrefs.saveApiKey("sk-new"))
        assertTrue(speechPrefs.aiRewrite)
        assertEquals(4L, speechPrefs.aiKeyRevision)
        assertEquals("sk-new", stored)

        assertTrue(speechPrefs.saveApiKey("   "))
        assertFalse(speechPrefs.aiRewrite)
        assertEquals(5L, speechPrefs.aiKeyRevision)
        assertNull(stored)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) if (v == null) data.remove(k) else data[k] = v
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
