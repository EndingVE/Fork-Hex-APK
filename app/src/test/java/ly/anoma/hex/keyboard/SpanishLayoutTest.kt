package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Spanish keyboard keeps its own ñ key, and every other layout still offers ñ when n is held. */
class SpanishLayoutTest {
    @Test fun spanishRowTwoEndsInN_withTilde() {
        val row = KeyboardLetters.rows("es")[1]
        assertEquals("asdfghjklñ", row)
        assertEquals('ñ', row.last())
    }

    @Test fun spanishRowTwoHasTenKeys_andRowOneToo() {
        val rows = KeyboardLetters.rows("es")
        assertEquals(10, rows[1].length)
        assertEquals(10, rows[0].length)
        assertEquals("the ñ key does not take the place of another letter", 26 + 1, rows.sumOf { it.length })
    }

    @Test fun spanishKeepsEveryLetterOfTheAlphabetPlusN() {
        val letters = KeyboardLetters.rows("es").joinToString("")
        for (c in 'a'..'z') assertTrue("missing $c", c in letters)
        assertTrue('ñ' in letters)
    }

    @Test fun otherLayoutsHaveNoDedicatedKey_butHoldingNOffersIt() {
        for (code in listOf("en", "de", "nb", "it", "fr")) {
            assertFalse("$code has no ñ key", 'ñ' in KeyboardLetters.rows(code).joinToString(""))
            assertTrue("$code: holding n offers ñ", "ñ" in LetterFeedback.options('n', code))
        }
    }

    @Test fun holdingNOnSpanishOffersN_andTheTildeVersionLast() {
        val options = LetterFeedback.options('n', "es")
        assertEquals("n", options.first())
        assertEquals("ñ", options.last())
        assertTrue("ń" in options)
    }

    @Test fun spanishPeriodHoldsExposeInvertedMarksFromMainPlane() {
        val esHolds = LetterFeedback.periodHoldsFor("es")
        assertEquals(",", esHolds[0][LetterFeedback.PERIOD_DEFAULT])
        assertTrue("¿" in esHolds[0])
        assertTrue("¡" in esHolds[0])

        val urlHolds = LetterFeedback.periodHoldsFor("es", FieldKind.Url)
        val emailHolds = LetterFeedback.periodHoldsFor("en", FieldKind.Email)
        assertTrue(".com" in urlHolds[0])
        assertTrue(".es" in urlHolds[0])
        assertEquals(urlHolds, emailHolds)
    }

    @Test fun holdingTheTildeKeyOffersItsOwnLetterAndN() {
        assertEquals(listOf("ñ", "n"), LetterFeedback.options('ñ', "es"))
        assertEquals(listOf("Ñ", "N"), LetterFeedback.options('Ñ', "es"))
    }

    @Test fun capitalNWithTildeKeepsItsCase() {
        assertTrue("Ñ" in LetterFeedback.options('N', "en"))
    }
}
