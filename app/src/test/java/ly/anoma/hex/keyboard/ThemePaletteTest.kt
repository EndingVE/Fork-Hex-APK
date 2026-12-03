package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePaletteTest {
    private fun black() = checkNotNull(ThemePalette.of(KeyboardTheme.BlackOled, 50, hasImage = false, imageLuma = 0f))
    private fun white() = checkNotNull(ThemePalette.of(KeyboardTheme.White, 50, hasImage = false, imageLuma = 0f))
    private fun glass(opacity: Int, luma: Float, image: Boolean = true) =
        checkNotNull(ThemePalette.of(KeyboardTheme.Transparent, opacity, image, luma))

    @Test fun blackOledIsPureBlackWithGreyLettersAndWhiteActive() {
        val p = black()
        assertEquals(0xFF000000.toInt(), p.background)
        assertEquals(0xFF8A8A8A.toInt(), p.letter)
        assertEquals(0xFFFFFFFF.toInt(), p.active)
        assertTrue(p.flat)
        assertTrue(p.lightGlyphs)
    }

    @Test fun whiteHasDarkGreyLettersAndBlackActive() {
        val p = white()
        assertEquals(0xFFFFFFFF.toInt(), p.background)
        assertEquals(0xFF5A5A5A.toInt(), p.letter)
        assertEquals(0xFF000000.toInt(), p.active)
        assertFalse(p.lightGlyphs)
    }

    @Test fun classicHasNoFlatPalette() = assertNull(ThemePalette.of(KeyboardTheme.Classic, 50, false, 0f))

    @Test fun everyThemeKeepsTheAccentRed() {
        val reds = listOf(black(), white(), glass(25, 0.5f)).map { it.accent }
        assertEquals(setOf(ThemePalette.ACCENT), reds.toSet())
    }

    @Test fun restingLettersReadOnTheirBackground() {
        assertTrue(contrast(black().letter, black().background) >= 4.5)
        assertTrue(contrast(white().letter, white().background) >= 4.5)
        assertTrue(contrast(black().quiet, black().background) >= 4.5)
        assertTrue(contrast(white().quiet, white().background) >= 4.5)
    }

    @Test fun activeLetterIsTheHighestContrastOnTheSolidThemes() {
        assertTrue(contrast(black().active, black().background) >= 20.0)
        assertTrue(contrast(white().active, white().background) >= 20.0)
    }

    @Test fun contrastIsTheWcagRatio() {
        assertEquals(21.0, contrast(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.001)
        assertEquals(1.0, contrast(0xFF808080.toInt(), 0xFF808080.toInt()), 0.001)
    }

    @Test fun luminanceOfBlackWhiteAndGrey() {
        assertEquals(0.0, luminance(0xFF000000.toInt()), 1e-9)
        assertEquals(1.0, luminance(0xFFFFFFFF.toInt()), 1e-9)
        assertEquals(0.2159, luminance(0xFF808080.toInt()), 0.002)
    }

    @Test fun transparentWithoutImageIsAFlatDarkNeutral() {
        val p = glass(75, 0.9f, image = false)
        assertEquals(255, p.background ushr 24)
        assertTrue(luminance(p.background) < 0.05)
        assertTrue(p.lightGlyphs)
    }

    @Test fun darkPictureGetsLightGlyphsAndABrightOneAtNoOpacityGetsDarkGlyphs() {
        assertTrue(glass(25, 0.02f).lightGlyphs)
        assertFalse(glass(0, 0.85f).lightGlyphs)
    }

    @Test fun moreOpacityDarkensABrightPictureUntilLightGlyphsWin() {
        assertFalse(glass(0, 0.85f).lightGlyphs)
        assertTrue(glass(90, 0.85f).lightGlyphs)
    }

    @Test fun glyphChoiceFollowsTheBetterContrast() {
        for (luma in listOf(0f, 0.05f, 0.2f, 0.5f, 0.9f, 1f)) for (opacity in ThemeOpacity.LEVELS) {
            val p = glass(opacity, luma)
            val under = effectiveLuminance(luma, opacity)
            val chosen = contrastWithLuminance(luminance(p.letter), under)
            val other = contrastWithLuminance(luminance(if (p.lightGlyphs) ThemePalette.DARK_LETTER else ThemePalette.LIGHT_LETTER), under)
            assertTrue("opacity $opacity luma $luma", chosen >= other)
        }
    }

    @Test fun layerAlphaFollowsTheLevel() {
        assertEquals(0, glass(0, 0.5f).background ushr 24)
        assertEquals(64, glass(25, 0.5f).background ushr 24)
        assertEquals(128, glass(50, 0.5f).background ushr 24)
        assertEquals(191, glass(75, 0.5f).background ushr 24)
        assertEquals(230, glass(90, 0.5f).background ushr 24)
    }

    @Test fun transparentTextCarriesAShadowAndSolidThemesDoNot() {
        assertNotEquals(0, glass(25, 0.5f).shadow)
        assertEquals(0, black().shadow)
        assertEquals(0, white().shadow)
    }

    @Test fun lightPanelsOnDarkAndDarkPanelsOnLight() {
        assertTrue(luminance(black().panel) < 0.1)
        assertTrue(luminance(white().panel) > 0.8)
        assertTrue(contrast(black().panelInk, black().panel) >= 7.0)
        assertTrue(contrast(white().panelInk, white().panel) >= 7.0)
    }

    @Test fun meanLuminanceOfASolidAndAHalfPicture() {
        assertEquals(1.0, meanLuminance(IntArray(16) { 0xFFFFFFFF.toInt() }), 1e-6)
        assertEquals(0.0, meanLuminance(IntArray(16) { 0xFF000000.toInt() }), 1e-6)
        val half = IntArray(10) { if (it < 5) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        assertEquals(0.5, meanLuminance(half), 1e-6)
        assertEquals(0.0, meanLuminance(IntArray(0)), 0.0)
    }

    @Test fun blendMovesEveryChannelFromRestToActive() {
        val grey = 0xFF8A8A8A.toInt(); val white = 0xFFFFFFFF.toInt()
        assertEquals(grey, blend(grey, white, 0f))
        assertEquals(white, blend(grey, white, 1f))
        assertEquals(0xFFC5C5C5.toInt(), blend(grey, white, 0.5f))
        assertEquals(0xFF5A5A5A.toInt(), blend(0xFF5A5A5A.toInt(), 0xFF000000.toInt(), 0f))
    }

    @Test fun highContrastSetsPureWhiteOrPureBlackRestingGlyphs() {
        val oled = checkNotNull(ThemePalette.of(KeyboardTheme.BlackOled, 50, false, 0f, highContrast = true))
        assertEquals(0xFFFFFFFF.toInt(), oled.letter)
        assertEquals(0xFFFFFFFF.toInt(), oled.active)

        val white = checkNotNull(ThemePalette.of(KeyboardTheme.White, 50, false, 0f, highContrast = true))
        assertEquals(0xFF000000.toInt(), white.letter)
        assertEquals(0xFF000000.toInt(), white.active)

        val glassDark = checkNotNull(ThemePalette.of(KeyboardTheme.Transparent, 50, true, 0.1f, highContrast = true))
        assertEquals(0xFFFFFFFF.toInt(), glassDark.letter)

        val glassBright = checkNotNull(ThemePalette.of(KeyboardTheme.Transparent, 0, true, 0.9f, highContrast = true))
        assertEquals(0xFF000000.toInt(), glassBright.letter)
    }

    @Test fun customGlyphAndAccentColorsApplyUnlessHighContrastOverridesGlyph() {
        val cyan = 0xFF38BDF8.toInt()
        val gold = 0xFFFACC15.toInt()
        val p = checkNotNull(ThemePalette.of(KeyboardTheme.BlackOled, 50, false, 0f, glyphColor = cyan, accentColor = gold))
        assertEquals(cyan, p.letter)
        assertEquals(gold, p.accent)

        val hc = checkNotNull(ThemePalette.of(KeyboardTheme.BlackOled, 50, false, 0f, highContrast = true, glyphColor = cyan, accentColor = gold))
        assertEquals(0xFFFFFFFF.toInt(), hc.letter)
        assertEquals(gold, hc.accent)
    }

    @Test fun lowContrastWarningFlagsColorsBelowWcagThreeToOne() {
        assertTrue(ThemePalette.isLowContrast(0xFF222222.toInt(), KeyboardTheme.BlackOled, 50, false, 0f))
        assertFalse(ThemePalette.isLowContrast(0xFF8A8A8A.toInt(), KeyboardTheme.BlackOled, 50, false, 0f))
        assertTrue(ThemePalette.isLowContrast(0xFFDDDDDD.toInt(), KeyboardTheme.White, 50, false, 0f))
        assertFalse(ThemePalette.isLowContrast(0xFFE5322D.toInt(), KeyboardTheme.White, 50, false, 0f))
        assertTrue(ThemePalette.isLowContrast(0xFF2A2A2A.toInt(), KeyboardTheme.Transparent, 50, false, 0f))
    }
}
