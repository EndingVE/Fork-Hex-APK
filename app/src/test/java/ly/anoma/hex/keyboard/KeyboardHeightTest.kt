package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardHeightTest {
    private class MapStore(val map: MutableMap<String, String> = HashMap()) : SettingsStore {
        override fun get(key: String) = map[key]
        override fun set(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    }
    private fun settings(store: MapStore = MapStore()) = ThemeSettings(store) { true }

    @Test fun levelsRunFrom80To130InStepsOfFive() {
        assertEquals(listOf(80, 85, 90, 95, 100, 105, 110, 115, 120, 125, 130), KeyboardHeight.LEVELS)
        assertEquals(100, KeyboardHeight.DEFAULT)
    }

    @Test fun nearestSnapsAndClamps() {
        assertEquals(100, KeyboardHeight.nearest(100))
        assertEquals(105, KeyboardHeight.nearest(103))
        assertEquals(100, KeyboardHeight.nearest(102))
        assertEquals(80, KeyboardHeight.nearest(10))
        assertEquals(130, KeyboardHeight.nearest(500))
        assertEquals(80, KeyboardHeight.nearest(-5))
    }

    @Test fun keysAreTheSizeOfTheirPercentWhereTheTouchTargetIsBigEnough() {
        // Portrait: a row is 58.9 dp, so even 80 % (47.1 dp) is above the 40 dp touch minimum.
        for (percent in KeyboardHeight.LEVELS) {
            val fit = HeightFit(percent, landscape = false)
            assertEquals(percent / 100f, fit.key, 1e-6f)
            assertTrue(KeyboardMetrics.ROW * fit.key >= KeyboardHeight.MIN_TOUCH_DP)
        }
    }

    @Test fun glyphFollowsTheSquareRootOfTheHeight() {
        assertEquals(1f, HeightFit(100, false).glyph, 1e-6f)
        assertEquals(Math.sqrt(0.8).toFloat(), HeightFit(80, false).glyph, 1e-5f)
        assertEquals(Math.sqrt(1.3).toFloat(), HeightFit(130, false).glyph, 1e-5f)
        // Moderate: a 30 % taller key gets a glyph about 14 % bigger, a 20 % shorter one about 11 % smaller.
        assertTrue(HeightFit(130, false).glyph in 1.13f..1.15f)
        assertTrue(HeightFit(80, false).glyph in 0.89f..0.90f)
    }

    @Test fun glyphChangesLessThanTheKey() {
        for (percent in KeyboardHeight.LEVELS.filter { it != 100 }) {
            val fit = HeightFit(percent, false)
            assertTrue(Math.abs(fit.glyph - 1f) < Math.abs(fit.key - 1f))
            assertEquals(fit.key > 1f, fit.glyph > 1f)
        }
    }

    @Test fun landscapeRowsNeverDropBelowFortyDp() {
        // Landscape rows are 43 dp: 80 % would be 34.4 dp, so the row stays at 40 dp.
        for (percent in KeyboardHeight.LEVELS) {
            val fit = HeightFit(percent, landscape = true)
            assertTrue("$percent %", KeyboardMetrics.ROW_LANDSCAPE * fit.key >= KeyboardHeight.MIN_TOUCH_DP - 1e-3f)
        }
        assertEquals(KeyboardHeight.MIN_TOUCH_DP / KeyboardMetrics.ROW_LANDSCAPE, HeightFit(80, true).key, 1e-6f)
        assertEquals(1f, HeightFit(100, true).key, 1e-6f)
        assertEquals(1.3f, HeightFit(130, true).key, 1e-6f)
    }

    @Test fun theSuggestionStripKeepsFortyDpToo() {
        // 44.25 dp at 100 %, so 80 % (35.4 dp) is lifted to 40 dp.
        val fit = HeightFit(80, landscape = false)
        assertEquals(KeyboardHeight.MIN_TOUCH_DP / KeyboardMetrics.STRIP, fit.strip, 1e-6f)
        assertTrue(KeyboardMetrics.STRIP * fit.strip >= KeyboardHeight.MIN_TOUCH_DP - 1e-3f)
        assertEquals(1.3f, HeightFit(130, false).strip, 1e-6f)
    }

    @Test fun landscapeStripKeepsAtLeastFortyDp() {
        assertTrue(KeyboardMetrics.STRIP_LANDSCAPE >= KeyboardHeight.MIN_TOUCH_DP)
        assertEquals(20f, KeyboardMetrics.STRIP_CENTER_LANDSCAPE, 1e-6f)
        for (percent in KeyboardHeight.LEVELS) {
            val fit = HeightFit(percent, landscape = true)
            assertTrue("$percent %", KeyboardMetrics.STRIP_LANDSCAPE * fit.strip >= KeyboardHeight.MIN_TOUCH_DP - 1e-3f)
        }
    }

    @Test fun glyphUsesTheRealFactorNotThePercentWhenTheFloorApplies() {
        val fit = HeightFit(80, landscape = true)
        assertEquals(Math.sqrt(fit.key.toDouble()).toFloat(), fit.glyph, 1e-6f)
        assertTrue(fit.glyph > HeightFit(80, false).glyph)
    }

    @Test fun reachMeasuresTheVerticalDistanceInTheHundredPercentGeometry() {
        // 4 dp above a 80 % row is the same relative miss as 5 dp above a 100 % row.
        val density = 2.0
        val reference = KeyboardHeight.reachDp(0.0, 10.0, density, 1.0)
        val shorter = KeyboardHeight.reachDp(0.0, 8.0, density, 0.8)
        val taller = KeyboardHeight.reachDp(0.0, 13.0, density, 1.3)
        assertEquals(reference, shorter, 1e-9)
        assertEquals(reference, taller, 1e-9)
        // Sideways distance is not scaled.
        assertEquals(3.0, KeyboardHeight.reachDp(6.0, 0.0, density, 0.8), 1e-9)
    }

    @Test fun heightIsSavedAndSnapped() {
        val store = MapStore()
        val s = settings(store)
        assertEquals(100, s.height)
        s.height = 85
        assertEquals(85, settings(store).height)
        s.height = 133
        assertEquals(130, settings(store).height)
        s.height = 3
        assertEquals(80, settings(store).height)
    }

    @Test fun anUnreadableStoredHeightIsOneHundred() {
        val store = MapStore(hashMapOf("keyboardHeight" to "tall"))
        assertEquals(100, settings(store).height)
    }

    @Test fun resetGoesBackToOneHundred() {
        val s = settings()
        s.height = 120
        s.height = KeyboardHeight.DEFAULT
        assertEquals(100, s.height)
    }

    @Test fun theHeightChangesTheSignatureSoTheOpenKeyboardRebuilds() {
        val s = settings()
        val before = s.signature
        s.height = 90
        assertFalse(before == s.signature)
        s.height = 100
        assertEquals(before, s.signature)
        assertTrue("keyboardHeight" in ThemeSettings.KEYS)
    }

    @Test fun theHeightDoesNotTouchTheThemeChoices() {
        val s = settings()
        s.theme = KeyboardTheme.BlackOled
        s.opacity = 50
        s.height = 120
        assertEquals(KeyboardTheme.BlackOled, s.theme)
        assertEquals(50, s.opacity)
    }
}
