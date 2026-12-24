package ly.anoma.hex.sensory

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensoryPreferencesTest {
    private class FakeSharedPreferences : SharedPreferences {
        val values = LinkedHashMap<String, Any?>()
        private val listeners = ArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? =
            (values[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (values[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (values[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (values[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (values[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null && listener !in listeners) listeners += listener
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true; pending.clear() }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) values.clear()
                for ((k, v) in pending) {
                    if (v == null) values.remove(k) else values[k] = v
                }
                val changedKeys = if (clearAll) listOf<String?>(null) else pending.keys.toList()
                for (listener in listeners.toList()) {
                    for (k in changedKeys) listener.onSharedPreferenceChanged(this@FakeSharedPreferences, k)
                }
            }
        }
    }

    @Test
    fun defaultsMatchSpec() {
        val prefs = SensoryPreferences(FakeSharedPreferences())
        assertEquals(HapticIntensity.Medium, prefs.hapticIntensity)
        assertEquals(SoundProfile.Off, prefs.soundProfile)
        assertEquals(0.55f, prefs.soundVolume, 1e-6f)
        assertTrue(prefs.liquidGlassEnabled)
        assertTrue(prefs.keySpringEnabled)
        assertEquals(KeyFont.Inter, prefs.keyFont)
        assertFalse(prefs.numberRowEnabled)
        assertEquals(OneHandedMode.Off, prefs.oneHandedMode)
    }

    @Test
    fun persistedIdsAreStableAndUnknownIdsFallBackToDefaults() {
        assertEquals(listOf("off", "system", "light", "medium", "strong"), HapticIntensity.entries.map { it.id })
        assertEquals(listOf("off", "system", "thock", "soft_click", "typewriter"), SoundProfile.entries.map { it.id })
        assertEquals(listOf("inter", "rounded", "mono", "system"), KeyFont.entries.map { it.id })
        assertEquals(listOf("off", "left", "right"), OneHandedMode.entries.map { it.id })

        val backing = FakeSharedPreferences().apply {
            values[SensoryPreferences.KEY_HAPTIC_INTENSITY] = "ultra"
            values[SensoryPreferences.KEY_SOUND_PROFILE] = "banana"
            values[SensoryPreferences.KEY_KEY_FONT] = "comic"
            values[SensoryPreferences.KEY_ONE_HANDED_MODE] = "center"
        }
        val prefs = SensoryPreferences(backing)
        assertEquals(HapticIntensity.Medium, prefs.hapticIntensity)
        assertEquals(SoundProfile.Off, prefs.soundProfile)
        assertEquals(KeyFont.Inter, prefs.keyFont)
        assertEquals(OneHandedMode.Off, prefs.oneHandedMode)
    }

    @Test
    fun allValuesPersistAcrossReloads() {
        val backing = FakeSharedPreferences()
        for (h in HapticIntensity.entries) {
            SensoryPreferences(backing).hapticIntensity = h
            assertEquals(h, SensoryPreferences(backing).hapticIntensity)
        }
        for (s in SoundProfile.entries) {
            SensoryPreferences(backing).soundProfile = s
            assertEquals(s, SensoryPreferences(backing).soundProfile)
        }
        for (f in KeyFont.entries) {
            SensoryPreferences(backing).keyFont = f
            assertEquals(f, SensoryPreferences(backing).keyFont)
        }
        for (m in OneHandedMode.entries) {
            SensoryPreferences(backing).oneHandedMode = m
            assertEquals(m, SensoryPreferences(backing).oneHandedMode)
        }

        val writer = SensoryPreferences(backing)
        writer.liquidGlassEnabled = false
        writer.keySpringEnabled = false
        writer.numberRowEnabled = true
        writer.soundVolume = 0.82f

        val reader = SensoryPreferences(backing)
        assertFalse(reader.liquidGlassEnabled)
        assertFalse(reader.keySpringEnabled)
        assertTrue(reader.numberRowEnabled)
        assertEquals(0.82f, reader.soundVolume, 1e-6f)
    }

    @Test
    fun soundVolumeIsClampedAndSanitizedOnReadAndWrite() {
        val backing = FakeSharedPreferences()
        val prefs = SensoryPreferences(backing)

        prefs.soundVolume = -1.5f
        assertEquals(0.1f, prefs.soundVolume, 1e-6f)
        prefs.soundVolume = 0.05f
        assertEquals(0.1f, prefs.soundVolume, 1e-6f)
        prefs.soundVolume = 2.4f
        assertEquals(1.0f, prefs.soundVolume, 1e-6f)
        prefs.soundVolume = Float.NaN
        assertEquals(0.55f, prefs.soundVolume, 1e-6f)

        backing.values[SensoryPreferences.KEY_SOUND_VOLUME] = 99f
        prefs.refresh()
        assertEquals(1.0f, prefs.soundVolume, 1e-6f)
        backing.values[SensoryPreferences.KEY_SOUND_VOLUME] = 0f
        prefs.refresh()
        assertEquals(0.1f, prefs.soundVolume, 1e-6f)
    }

    @Test
    fun cachedPreferencesSyncAcrossInstancesViaListener() {
        val backing = FakeSharedPreferences()
        val reader = SensoryPreferences(backing)
        val writer = SensoryPreferences(backing)

        writer.soundProfile = SoundProfile.System
        writer.hapticIntensity = HapticIntensity.Strong
        writer.liquidGlassEnabled = false
        assertEquals(SoundProfile.System, reader.soundProfile)
        assertEquals(HapticIntensity.Strong, reader.hapticIntensity)
        assertFalse(reader.liquidGlassEnabled)
    }

    @Test
    fun signatureTracksOnlyVisualAndLayoutPreferences() {
        val backing = FakeSharedPreferences()
        val prefs = SensoryPreferences(backing)
        val initial = prefs.signature
        assertNotEquals("", initial)

        // Audio and haptic preferences do not invalidate layout/visual signature.
        prefs.hapticIntensity = HapticIntensity.Strong
        prefs.soundProfile = SoundProfile.Thock
        prefs.soundVolume = 0.9f
        assertEquals(initial, prefs.signature)

        val signatures = linkedSetOf(initial)
        prefs.keyFont = KeyFont.Mono
        signatures += prefs.signature
        prefs.liquidGlassEnabled = false
        signatures += prefs.signature
        prefs.keySpringEnabled = false
        signatures += prefs.signature
        prefs.numberRowEnabled = true
        signatures += prefs.signature
        prefs.oneHandedMode = OneHandedMode.Right
        signatures += prefs.signature

        assertEquals(6, signatures.size)
        assertEquals(prefs.signature, SensoryPreferences(backing).signature)
    }

    @Test
    fun keysSetCoversEveryPreferenceKey() {
        assertEquals(8, SensoryPreferences.KEYS.size)
        assertTrue(SensoryPreferences.KEYS.containsAll(
            listOf(
                SensoryPreferences.KEY_HAPTIC_INTENSITY,
                SensoryPreferences.KEY_SOUND_PROFILE,
                SensoryPreferences.KEY_SOUND_VOLUME,
                SensoryPreferences.KEY_LIQUID_GLASS,
                SensoryPreferences.KEY_KEY_SPRING,
                SensoryPreferences.KEY_KEY_FONT,
                SensoryPreferences.KEY_NUMBER_ROW,
                SensoryPreferences.KEY_ONE_HANDED_MODE,
            ),
        ))
    }
}
