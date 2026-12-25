package ly.anoma.hex.emoji

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiPreferencesTest {

    private class FakeSharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()
        var skinTonesReads = 0

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String, defValue: String?): String? {
            if (key == EmojiPreferences.KEY_SKIN_TONES) skinTonesReads++
            return (data[key] as? String) ?: defValue
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }

        fun notifyChange(key: String?) {
            for (listener in listeners.toList()) {
                listener.onSharedPreferenceChanged(this, key)
            }
        }

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { pending[key] = values?.toSet() }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                    notifyChange(k)
                }
            }
        }
    }

    @Test fun defaultsAreCorrect() {
        val prefs = EmojiPreferences(FakeSharedPreferences())
        assertEquals(EmojiPack.System, prefs.selectedPack)
        assertEquals(7, prefs.gridColumns)
        assertEquals(31f, prefs.emojiSizeSp, 0.001f)
        assertTrue(prefs.kitchenEnabled)
        assertTrue(prefs.favorites.isEmpty())
        assertNull(prefs.preferredSkinTone("👍"))
    }

    @Test fun selectedPackPersistsAndUnknownFallsBackToSystem() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)
        for (pack in EmojiPack.entries) {
            prefs.selectedPack = pack
            assertEquals(pack, EmojiPreferences(store).selectedPack)
        }
        store.edit().putString(EmojiPreferences.KEY_SELECTED_PACK, "non_existent").apply()
        assertEquals(EmojiPack.System, EmojiPreferences(store).selectedPack)
    }

    @Test fun gridColumnsSnapToSixSevenOrEight() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)

        prefs.gridColumns = 2
        assertEquals(6, prefs.gridColumns)
        prefs.gridColumns = 6
        assertEquals(6, prefs.gridColumns)
        prefs.gridColumns = 7
        assertEquals(7, prefs.gridColumns)
        prefs.gridColumns = 8
        assertEquals(8, prefs.gridColumns)
        prefs.gridColumns = 15
        assertEquals(8, prefs.gridColumns)
        assertEquals(8, EmojiPreferences(store).gridColumns)
    }

    @Test fun emojiSizeClampsBetween26And34() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)

        prefs.emojiSizeSp = 12f
        assertEquals(26f, prefs.emojiSizeSp, 0.001f)
        prefs.emojiSizeSp = 48f
        assertEquals(34f, prefs.emojiSizeSp, 0.001f)
        prefs.emojiSizeSp = 29.5f
        assertEquals(29.5f, EmojiPreferences(store).emojiSizeSp, 0.001f)
        prefs.emojiSizeSp = Float.NaN
        assertEquals(31f, prefs.emojiSizeSp, 0.001f)
    }

    @Test fun kitchenEnabledPersists() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)
        prefs.kitchenEnabled = false
        assertFalse(EmojiPreferences(store).kitchenEnabled)
        prefs.kitchenEnabled = true
        assertTrue(EmojiPreferences(store).kitchenEnabled)
    }

    @Test fun skinToneMemoryPersistsMultipleBaseEmojisAndZwjSequences() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)
        prefs.setPreferredSkinTone("👍", "👍🏽")
        prefs.setPreferredSkinTone("👋", "👋🏿")
        prefs.setPreferredSkinTone("🧑‍💻", "🧑🏽‍💻")

        val reloaded = EmojiPreferences(store)
        assertEquals("👍🏽", reloaded.preferredSkinTone("👍"))
        assertEquals("👋🏿", reloaded.preferredSkinTone("👋"))
        assertEquals("🧑🏽‍💻", reloaded.preferredSkinTone("🧑‍💻"))
        assertNull(reloaded.preferredSkinTone("🙏"))

        // Overwrite existing preference
        reloaded.setPreferredSkinTone("👍", "👍🏻")
        assertEquals("👍🏻", EmojiPreferences(store).preferredSkinTone("👍"))
    }

    @Test fun skinToneMapIsCachedAndInvalidatedOnWriteOrExternalChange() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)
        prefs.setPreferredSkinTone("👍", "👍🏽")
        store.skinTonesReads = 0

        assertEquals("👍🏽", prefs.preferredSkinTone("👍"))
        assertEquals("👍🏽", prefs.preferredSkinTone("👍"))
        assertNull(prefs.preferredSkinTone("🙏"))
        assertEquals("Expected single SharedPreferences read for cached skin_tones", 1, store.skinTonesReads)

        // Write invalidates cache
        prefs.setPreferredSkinTone("👍", "👍🏿")
        assertEquals("👍🏿", prefs.preferredSkinTone("👍"))
        assertEquals(2, store.skinTonesReads)

        // External update invalidates cache via listener
        store.edit().putString(EmojiPreferences.KEY_SKIN_TONES, "").apply()
        assertNull(prefs.preferredSkinTone("👍"))
        assertEquals(3, store.skinTonesReads)
    }

    @Test fun favoritesToggleAndEnforceCapOf32() {
        val store = FakeSharedPreferences()
        val prefs = EmojiPreferences(store)

        assertTrue(prefs.toggleFavorite("😀"))
        assertTrue(prefs.isFavorite("😀"))
        assertFalse(prefs.toggleFavorite("😀"))
        assertFalse(prefs.isFavorite("😀"))
        assertTrue(prefs.favorites.isEmpty())

        // Add 40 distinct emojis -> capped at 32, newest preserved
        val emojis = (0 until 40).map { idx -> String(Character.toChars(0x1F600 + idx)) }
        for (e in emojis) {
            assertTrue(prefs.toggleFavorite(e))
        }

        val reloaded = EmojiPreferences(store)
        assertEquals(32, reloaded.favorites.size)
        assertTrue(reloaded.isFavorite(emojis.last()))
        assertFalse(reloaded.isFavorite(emojis.first()))
    }

    @Test fun keysSetContainsAllPersistedKeys() {
        assertEquals(
            setOf(
                EmojiPreferences.KEY_SELECTED_PACK,
                EmojiPreferences.KEY_GRID_COLUMNS,
                EmojiPreferences.KEY_EMOJI_SIZE_SP,
                EmojiPreferences.KEY_KITCHEN_ENABLED,
                EmojiPreferences.KEY_SKIN_TONES,
                EmojiPreferences.KEY_FAVORITES,
            ),
            EmojiPreferences.KEYS,
        )
    }
}
