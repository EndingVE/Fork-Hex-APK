package ly.anoma.hex.typing

import java.io.File
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The keyboard's height changes the real geometry the spatial autocorrect measures: row pitch and key
 * centres move vertically, the widths do not. A tap at the centre of a key, or at the same place
 * relative to the key's height, must decode exactly as it does at 100 %.
 */
class SpatialHeightTest {
    // A Pixel-8-like phone: 1080 px wide at 2.625 px per dp, the keyboard's own row pitch (58.9 dp).
    private val density = 2.625
    private val width = 1080.0
    private val side = 1.9 * density
    private val rowPitch = 58.9 * density
    private val keyHeight = 47.0 * density

    private fun model(code: String) = File("src/main/assets/typing/$code.hextm").let {
        TypingModel.file(if (it.exists()) it else File("src/main/assets/typing/en.hextm"), if (it.exists()) code else "en")
    }

    private class Plane(val grid: KeyGrid, val factor: Double)

    /** The measured geometry at a height: widths fixed, every vertical distance scaled by [factor]. */
    private fun plane(code: String, factor: Double): Plane {
        val rows = KeyboardLetters.rows(code).take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = (width - 2 * side) / columns
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) put(c, KeyPoint(side + (first + i + .5) * pitchX, rowPitch * factor * (r + .5)))
            }
        }
        val spaceCentre = rowPitch * factor * 3.5
        val space = KeyRect(side + 2.5 * pitchX, spaceCentre - keyHeight * factor / 2, width - side - 2.5 * pitchX, spaceCentre + keyHeight * factor / 2)
        return Plane(gridFor(centres, pitchX, rowPitch * factor, space, factor), factor)
    }

    private fun gridFor(centres: Map<Char, KeyPoint>, pitchX: Double, pitchY: Double, space: KeyRect, factor: Double): KeyGrid =
        KeyGrid(centres, pitchX, pitchY, space, factor)

    private fun assertSameTap(label: String, a: SpatialDecoder.Tap, b: SpatialDecoder.Tap) {
        assertArrayEquals("$label: costs", a.cost, b.cost, 1e-9)
        // Letters that cost the same may swap places by a rounding error: same set, same costs in the same order.
        assertEquals("$label: choices", a.choices.toSet(), b.choices.toSet())
        assertArrayEquals("$label: costs in order", a.choices.map { a.cost[it] }.toDoubleArray(), b.choices.map { b.cost[it] }.toDoubleArray(), 1e-9)
        assertEquals("$label: below the letters", a.belowLetters, b.belowLetters)
        assertEquals("$label: missed space cost", a.missedSpaceCost, b.missedSpaceCost, 1e-9)
        assertEquals("$label: space cost", a.spaceCost, b.spaceCost, 1e-9)
    }

    private val layouts = listOf("en", "es", "de", "nb", "fr", "it")
    private val factors = listOf(0.80, 0.90, 1.30)

    @Test fun centreOfEveryKeyDecodesTheSameAtEveryHeight() {
        for (code in layouts) {
            val decoder = SpatialDecoder(model(code))
            val reference = plane(code, 1.0)
            for (factor in factors) {
                val scaled = plane(code, factor)
                for ((c, p) in reference.grid.centres) {
                    val q = scaled.grid.centres.getValue(c)
                    val label = "$code '$c' at ${(factor * 100).toInt()} %"
                    val want = decoder.score(reference.grid, p.x, p.y)
                    val got = decoder.score(scaled.grid, q.x, q.y)
                    assertSameTap(label, want, got)
                    if (decoder.model.code(c) != 0) assertEquals("$label: the key's own letter wins", c, decoder.model.character(got.choices.first()))
                }
            }
        }
    }

    @Test fun spanishNKeyStillDecodesAsItsOwnLetterAt80And130() {
        val decoder = SpatialDecoder(model("es"))
        for (factor in listOf(0.80, 1.30)) {
            val p = plane("es", factor).grid.centres.getValue('ñ')
            val tap = decoder.score(plane("es", factor).grid, p.x, p.y)
            assertEquals('ñ', decoder.model.character(tap.choices.first()))
        }
    }

    @Test fun offCentreTapsAtTheSameRelativeOffsetDecodeTheSame() {
        // Offsets are a fraction of the key's pitch: sideways of its width, up or down of its height.
        val offsets = listOf(0.30 to 0.35, -0.40 to 0.20, 0.45 to -0.45, 0.0 to 0.49, -0.25 to -0.30, 0.5 to 0.0)
        for (code in layouts) {
            val decoder = SpatialDecoder(model(code))
            val reference = plane(code, 1.0)
            val pitchX = reference.grid.pitchX
            for (factor in factors) {
                val scaled = plane(code, factor)
                for ((c, p) in reference.grid.centres) for ((fx, fy) in offsets) {
                    val q = scaled.grid.centres.getValue(c)
                    val want = decoder.score(reference.grid, p.x + fx * pitchX, p.y + fy * rowPitch)
                    val got = decoder.score(scaled.grid, q.x + fx * pitchX, q.y + fy * rowPitch * factor)
                    assertSameTap("$code '$c' offset ($fx, $fy) at ${(factor * 100).toInt()} %", want, got)
                }
            }
        }
    }

    @Test fun aTapBetweenTheBottomRowAndSpaceIsReadTheSameAtEveryHeight() {
        val decoder = SpatialDecoder(model("en"))
        val reference = plane("en", 1.0)
        val bar = reference.grid.space!!
        for (factor in factors) {
            val scaled = plane("en", factor)
            val x = scaled.grid.space!!.let { (it.left + it.right) / 2 }
            for (t in listOf(0.2, 0.5, 0.8)) {
                val yRef = reference.grid.bottomY + t * (bar.centreY - reference.grid.bottomY)
                val yNew = scaled.grid.bottomY + t * (scaled.grid.space!!.centreY - scaled.grid.bottomY)
                assertSameTap("space gap $t at ${(factor * 100).toInt()} %", decoder.score(reference.grid, x, yRef), decoder.score(scaled.grid, x, yNew))
            }
        }
    }

    @Test fun nothingMovedSidewaysSoTheKeysKeepTheirColumns() {
        for (code in layouts) {
            val reference = plane(code, 1.0).grid
            val shorter = plane(code, 0.8).grid
            val taller = plane(code, 1.3).grid
            for ((c, p) in reference.centres) {
                assertEquals(p.x, shorter.centres.getValue(c).x, 1e-9)
                assertEquals(p.x, taller.centres.getValue(c).x, 1e-9)
            }
            assertEquals(reference.pitchX, shorter.pitchX, 1e-9)
            assertTrue(shorter.pitchY < reference.pitchY && reference.pitchY < taller.pitchY)
        }
    }

    @Test fun spanishBottomRowMissedSpaceIsActiveWithCalibratedCost() {
        val decoder = SpatialDecoder(model("es"))
        val reference = plane("es", 1.0).grid
        val b = reference.centres.getValue('b')
        val tap = decoder.score(reference, b.x, b.y)
        assertTrue("Spanish spaceTapCost should be finite on bottom row above space bar", tap.spaceCost.isFinite())
        assertTrue("Spanish spaceTapCost should be >= 7.5, was ${tap.spaceCost}", tap.spaceCost >= 7.5)
    }
}
