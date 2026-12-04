package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeSettingsTest {
    private class MapStore(val map: MutableMap<String, String> = HashMap()) : SettingsStore {
        override fun get(key: String) = map[key]
        override fun set(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    }
    private fun settings(store: SettingsStore = MapStore(), present: Set<String> = setOf("/files/theme/bg.jpg")) =
        ThemeSettings(store) { it in present }

    @Test fun defaultsAreBlackOledAtFiftyPercentWithoutPicture() {
        val s = settings()
        assertEquals(KeyboardTheme.BlackOled, s.theme)
        assertEquals(50, s.opacity)
        assertNull(s.image)
    }

    @Test fun eachThemeSurvivesAReload() {
        val store = MapStore()
        for (theme in KeyboardTheme.entries) {
            settings(store).theme = theme
            assertEquals(theme, settings(store).theme)
        }
    }

    @Test fun anUnknownThemeFallsBackToTheDefault() {
        val store = MapStore(hashMapOf("theme" to "neon"))
        assertEquals(KeyboardTheme.BlackOled, settings(store).theme)
    }

    @Test fun idsAreStableBecauseTheyArePersisted() {
        assertEquals(listOf("oled", "transparent", "white", "classic"), KeyboardTheme.entries.take(4).map { it.id })
        assertTrue(KeyboardTheme.entries.map { it.id }.containsAll(listOf(
            "material_you", "frosted_glass", "carbon", "nord", "warm_paper", "forest", "sunset")))
    }

    @Test fun keyStylesAreStoredPerThemeAndSurviveAReload() {
        val store = MapStore()
        val s = settings(store)
        assertNull(s.keyStyle(KeyboardTheme.Carbon))
        s.setKeyStyle(KeyboardTheme.Carbon, KeyStyle.Pill)
        s.setKeyStyle(KeyboardTheme.FrostedGlass, KeyStyle.FlatMinimal)

        val reloaded = settings(store)
        assertEquals(KeyStyle.Pill, reloaded.keyStyle(KeyboardTheme.Carbon))
        assertEquals(KeyStyle.FlatMinimal, reloaded.keyStyle(KeyboardTheme.FrostedGlass))
        assertNull(reloaded.keyStyle(KeyboardTheme.Nord))
        reloaded.theme = KeyboardTheme.Carbon
        assertEquals(KeyStyle.Pill, reloaded.palette()!!.keyStyle)

        reloaded.setKeyStyle(KeyboardTheme.Carbon, null)
        assertNull(reloaded.keyStyle(KeyboardTheme.Carbon))
    }

    @Test fun blurRadiusSnapsToLevelsAndDefaultsOnlyFrostedGlassToGlassBlur() {
        val store = MapStore()
        val s = settings(store)
        s.theme = KeyboardTheme.Carbon
        assertEquals(0, s.blurRadiusDp)
        s.theme = KeyboardTheme.FrostedGlass
        assertEquals(12, s.blurRadiusDp)
        s.blurRadiusDp = 19
        assertEquals(24, settings(store).blurRadiusDp)
        s.blurRadiusDp = 4
        assertEquals(0, settings(store).blurRadiusDp)
    }

    @Test fun opacityOffersFiveLevelsAndSnapsToTheNearest() {
        assertEquals(listOf(0, 25, 50, 75, 90), ThemeOpacity.LEVELS)
        assertEquals(0, ThemeOpacity.nearest(-10))
        assertEquals(25, ThemeOpacity.nearest(30))
        assertEquals(75, ThemeOpacity.nearest(70))
        assertEquals(90, ThemeOpacity.nearest(100))
        assertEquals(90, ThemeOpacity.nearest(85))
    }

    @Test fun opacityIsStoredAsALevel() {
        val store = MapStore()
        val s = settings(store)
        s.opacity = 73
        assertEquals(75, s.opacity)
        assertEquals("75", store.map["themeOpacity"])
        store.map["themeOpacity"] = "banana"
        assertEquals(50, s.opacity)
    }

    @Test fun theChosenPictureIsKeptWithItsLuminance() {
        val store = MapStore()
        val s = settings(store)
        s.setImage("/files/theme/bg.jpg", 0.31f)
        val again = settings(store)
        assertEquals("/files/theme/bg.jpg", again.image)
        assertEquals(0.31f, again.imageLuma, 1e-6f)
    }

    @Test fun aPictureWhoseFileIsGoneIsTreatedAsNoPicture() {
        val store = MapStore()
        settings(store).setImage("/files/theme/old.jpg", 0.5f)
        assertNull(settings(store).image)
        assertTrue(settings(store).palette()!!.background ushr 24 == 255)
    }

    @Test fun removingThePictureForgetsIt() {
        val store = MapStore()
        val s = settings(store)
        s.setImage("/files/theme/bg.jpg", 0.4f)
        s.clearImage()
        assertNull(s.image)
        assertNull(store.map["themeImage"])
    }

    @Test fun paletteUsesThePictureOnlyOnTheTransparentTheme() {
        val s = settings()
        s.setImage("/files/theme/bg.jpg", 0.9f)
        s.theme = KeyboardTheme.BlackOled
        assertEquals(0xFF000000.toInt(), s.palette()!!.background)
        s.theme = KeyboardTheme.Transparent
        s.opacity = 25
        assertEquals(64, s.palette()!!.background ushr 24)
        s.theme = KeyboardTheme.Classic
        assertNull(s.palette())
    }

    @Test fun theSignatureChangesWithAnythingThatChangesTheLook() {
        val store = MapStore()
        val s = settings(store)
        val seen = mutableSetOf(s.signature)
        s.theme = KeyboardTheme.Transparent; seen += s.signature
        s.opacity = 90; seen += s.signature
        s.setImage("/files/theme/bg.jpg", 0.2f); seen += s.signature
        s.setImage("/files/theme/bg.jpg", 0.7f); seen += s.signature
        s.theme = KeyboardTheme.White; seen += s.signature
        s.highContrast = true; seen += s.signature
        s.setGlyphColor(KeyboardTheme.White, 0xFF112233.toInt()); seen += s.signature
        s.setAccentColor(KeyboardTheme.White, 0xFF38BDF8.toInt()); seen += s.signature
        s.setKeyStyle(KeyboardTheme.White, KeyStyle.Pill); seen += s.signature
        s.blurRadiusDp = 24; seen += s.signature
        assertEquals(11, seen.size)
        assertEquals(s.signature, settings(store).signature)
        assertNotEquals("", s.signature)
    }

    @Test fun customColorsAreStoredPerThemeAndCanBeReset() {
        val store = MapStore()
        val s = settings(store)
        s.setGlyphColor(KeyboardTheme.BlackOled, 0xFF38BDF8.toInt())
        s.setAccentColor(KeyboardTheme.BlackOled, 0xFFFACC15.toInt())
        s.setAccentColor(KeyboardTheme.White, 0xFF34C759.toInt())

        val reloaded = settings(store)
        assertEquals(0xFF38BDF8.toInt(), reloaded.glyphColor(KeyboardTheme.BlackOled))
        assertEquals(0xFFFACC15.toInt(), reloaded.accentColor(KeyboardTheme.BlackOled))
        assertNull(reloaded.glyphColor(KeyboardTheme.White))
        assertEquals(0xFF34C759.toInt(), reloaded.accentColor(KeyboardTheme.White))
        assertNull(reloaded.accentColor(KeyboardTheme.Transparent))

        reloaded.resetColors(KeyboardTheme.BlackOled)
        assertNull(reloaded.glyphColor(KeyboardTheme.BlackOled))
        assertNull(reloaded.accentColor(KeyboardTheme.BlackOled))
        assertEquals(0xFF34C759.toInt(), reloaded.accentColor(KeyboardTheme.White))
    }
}
