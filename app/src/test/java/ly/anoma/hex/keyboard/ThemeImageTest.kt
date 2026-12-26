package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeImageTest {
    @Test fun returnsNullWhenAlreadyWithinLimitOrInvalid() {
        assertNull(ThemeImage.computeTargetSize(800, 600, 1600))
        assertNull(ThemeImage.computeTargetSize(1600, 1200, 1600))
        assertNull(ThemeImage.computeTargetSize(0, 1000, 1600))
        assertNull(ThemeImage.computeTargetSize(1000, -5, 1600))
        assertNull(ThemeImage.computeTargetSize(2000, 2000, 0))
    }

    @Test fun scalesLandscapeAndPortraitKeepingAspectRatio() {
        assertEquals(1600 to 800, ThemeImage.computeTargetSize(3200, 1600, 1600))
        assertEquals(800 to 1600, ThemeImage.computeTargetSize(1600, 3200, 1600))
    }

    @Test fun clampsUltraThinDimensionsToAtLeastOnePixel() {
        val scaled = ThemeImage.computeTargetSize(20_000, 1, 1600)
        assertEquals(1600 to 1, scaled)
        val scaledTall = ThemeImage.computeTargetSize(1, 20_000, 1600)
        assertEquals(1 to 1600, scaledTall)
    }

    @Test fun avoidsIntOverflowOnVeryLargeDimensions() {
        val scaled = ThemeImage.computeTargetSize(2_000_000, 1_000_000, 1600)
        assertEquals(1600 to 800, scaled)
        assertTrue(scaled!!.first >= 1 && scaled.second >= 1)
    }
}
