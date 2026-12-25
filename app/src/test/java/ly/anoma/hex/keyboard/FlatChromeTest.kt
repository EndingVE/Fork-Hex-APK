package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlatChromeTest {
    @Test fun flatThemesNeverShowTextOnEnterKey() {
        assertFalse(FlatChrome.enterShowsText(flat = true))
        assertTrue(FlatChrome.enterShowsText(flat = false))
    }

    @Test fun flatThemesHideIdleHintUnlessMenuIsOpen() {
        assertFalse(FlatChrome.showIdleHint(flat = true, choosing = false))
        assertTrue(FlatChrome.showIdleHint(flat = true, choosing = true))
        assertTrue(FlatChrome.showIdleHint(flat = false, choosing = false))
        assertTrue(FlatChrome.showIdleHint(flat = false, choosing = true))
    }

    @Test fun spaceLabelStaysVisibleForHoldThenFadesToZero() {
        assertEquals(1f, FlatChrome.spaceLabelAlpha(0L), 1e-6f)
        assertEquals(1f, FlatChrome.spaceLabelAlpha(1200L), 1e-6f)
        val mid = FlatChrome.spaceLabelAlpha(1325L)
        assertTrue("expected mid-fade in (0,1), was $mid", mid > 0.1f && mid < 0.9f)
        assertEquals(0f, FlatChrome.spaceLabelAlpha(1450L), 1e-6f)
        assertEquals(0f, FlatChrome.spaceLabelAlpha(5000L), 1e-6f)
    }

    @Test fun shownLetterFollowsShiftInAllThemesIncludingEnye() {
        for (flat in listOf(true, false)) {
            assertEquals("q", FlatChrome.shownLetter('q', symbols = false, shifted = false, locked = false))
            assertEquals("Q", FlatChrome.shownLetter('q', symbols = false, shifted = true, locked = false))
            assertEquals("Q", FlatChrome.shownLetter('q', symbols = false, shifted = true, locked = true))
            assertEquals("Q", FlatChrome.shownLetter('q', symbols = false, shifted = false, locked = true))
            assertEquals("ñ", FlatChrome.shownLetter('ñ', symbols = false, shifted = false, locked = false))
            assertEquals("Ñ", FlatChrome.shownLetter('ñ', symbols = false, shifted = true, locked = false))
            assertEquals("Ñ", FlatChrome.shownLetter('ñ', symbols = false, shifted = true, locked = true))
            assertEquals("g", FlatChrome.shownLetter('g', symbols = false, shifted = false, locked = false))
            // Symbols page never uppercases via shift
            assertEquals("a", FlatChrome.shownLetter('a', symbols = true, shifted = true, locked = true))
        }
    }

    @Test fun shiftVisualStateAndTintDistinctInNormalAndHighContrast() {
        assertEquals(FlatChrome.ShiftVisualState.OFF, FlatChrome.shiftVisualState(shifted = false, locked = false))
        assertEquals(FlatChrome.ShiftVisualState.SHIFTED, FlatChrome.shiftVisualState(shifted = true, locked = false))
        assertEquals(FlatChrome.ShiftVisualState.CAPS_LOCK, FlatChrome.shiftVisualState(shifted = true, locked = true))
        assertEquals(FlatChrome.ShiftVisualState.CAPS_LOCK, FlatChrome.shiftVisualState(shifted = false, locked = true))

        for (theme in listOf(KeyboardTheme.BlackOled, KeyboardTheme.White, KeyboardTheme.Transparent)) {
            for (highContrast in listOf(false, true)) {
                val palette = ThemePalette.of(theme, 50, hasImage = false, imageLuma = 0f, highContrast = highContrast)!!
                val offTint = FlatChrome.shiftTint(flat = true, state = FlatChrome.ShiftVisualState.OFF, letterColor = palette.letter, accentColor = palette.accent)
                val shiftedTint = FlatChrome.shiftTint(flat = true, state = FlatChrome.ShiftVisualState.SHIFTED, letterColor = palette.letter, accentColor = palette.accent)
                val capsTint = FlatChrome.shiftTint(flat = true, state = FlatChrome.ShiftVisualState.CAPS_LOCK, letterColor = palette.letter, accentColor = palette.accent)

                assertEquals(palette.letter, offTint)
                assertEquals(palette.accent, shiftedTint)
                assertEquals(palette.accent, capsTint)
                assertTrue("Shift OFF and SHIFTED must differ in $theme (highContrast=$highContrast)", offTint != shiftedTint)
                assertTrue("Shift OFF and CAPS_LOCK must differ in $theme (highContrast=$highContrast)", offTint != capsTint)

                // Keycap themes (flat = false) also distinguish active shift with accent
                assertEquals(palette.letter, FlatChrome.shiftTint(flat = false, state = FlatChrome.ShiftVisualState.OFF, letterColor = palette.letter, accentColor = palette.accent))
                assertEquals(palette.accent, FlatChrome.shiftTint(flat = false, state = FlatChrome.ShiftVisualState.SHIFTED, letterColor = palette.letter, accentColor = palette.accent))
                assertEquals(palette.accent, FlatChrome.shiftTint(flat = false, state = FlatChrome.ShiftVisualState.CAPS_LOCK, letterColor = palette.letter, accentColor = palette.accent))
            }
        }

        assertFalse(FlatChrome.capsLockBarVisible(FlatChrome.ShiftVisualState.OFF))
        assertFalse(FlatChrome.capsLockBarVisible(FlatChrome.ShiftVisualState.SHIFTED))
        assertTrue(FlatChrome.capsLockBarVisible(FlatChrome.ShiftVisualState.CAPS_LOCK))
    }

    @Test fun letterUnderlineClearsLowercaseDescenders() {
        // At 100% height (glyph = 1f), a flat letter is 26 * 0.775 = 20.15 sp.
        // Descenders (g, j, p, q, y) reach ~0.62 * textSize (~12.5 dp) below centre.
        // With a 2 dp line (1 dp half-thickness), drop must exceed 12.5 + 1.0 + 1.5 = 15.0 dp.
        val textSize = 26f * KeyCap.LETTER_SCALE
        val drop = FlatChrome.letterUnderlineDrop(textSize, glyphScale = 1f)
        assertTrue("Expected drop >= 15.0 dp to clear descenders, was $drop", drop >= 15.0f)
    }
}
