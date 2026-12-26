package ly.anoma.hex.keyboard

import ly.anoma.hex.productivity.EditPadView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceRulesAndGesturesTest {
    @Test fun spaceRulesSkipsUrlsEmailsPathsAndInternalPeriods() {
        assertFalse(SpaceRules.periodFits("https://example.com "))
        assertFalse(SpaceRules.periodFits("http://localhost:8080 "))
        assertFalse(SpaceRules.periodFits("user@mail.com "))
        assertFalse(SpaceRules.periodFits("/usr/local/bin "))
        assertFalse(SpaceRules.periodFits("report.pdf "))
        assertFalse(SpaceRules.periodFits("v1.2.3 "))
        assertFalse(SpaceRules.periodFits("www.example.com "))
        assertFalse(SpaceRules.periodFits("(foo.bar) "))
    }

    @Test fun spaceRulesAllowsDoubleSpaceAfterClosingMarksAndWords() {
        assertTrue(SpaceRules.periodFits("Hi "))
        assertTrue(SpaceRules.periodFits("at 5 "))
        assertTrue(SpaceRules.periodFits("done) "))
        assertTrue(SpaceRules.periodFits("item] "))
        assertTrue(SpaceRules.periodFits("\"hello\" "))
        assertTrue(SpaceRules.periodFits("«hola» "))
        assertTrue(SpaceRules.periodFits("bien” "))
        assertTrue(SpaceRules.periodFits("ok’ "))
    }

    @Test fun spaceRulesClauseMarksIncludeClosingQuotesAndEllipsis() {
        for (mark in listOf(',', '.', '!', '?', ';', ':', ')', ']', '}', '»', '”', '’', '…')) {
            assertTrue("Missing clause mark $mark", mark in SpaceRules.CLAUSE_MARKS)
        }
    }

    @Test fun insertionHandlesSpanishOpeningClosingAndDashes() {
        assertEquals("hola", insertion("hola", '¿', '?'))
        assertEquals("sí", insertion("sí", '¡', '!'))
        assertEquals("cita", insertion("cita", '«', '»'))
        assertEquals("nota", insertion("nota", '—', null))
        assertEquals("nota ", insertion("nota", '—', '—'))
        assertEquals("rango", insertion("rango", '–', ' '))
        assertEquals("…", insertion("…", 'a', null))
        assertEquals("word", insertion("word", '"', null))
        assertEquals("¿cómo", insertion("¿cómo", ' ', ' '))
    }

    @Test fun deleteSlideClampsSelectionStartAndHandlesClusters() {
        val selections = ArrayList<Pair<Int, Int>>()
        val target = object : KeyboardTextTarget {
            override val connected = true
            override fun before(length: Int) = ""
            override fun after(length: Int) = ""
            override fun selected() = ""
            override fun capsMode(mask: Int) = 0
            override fun commit(text: String) = true
            override fun deleteBefore(length: Int) = true
            override fun deleteCodePointsBefore(count: Int) = true
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int): Boolean {
                selections += start to end
                return true
            }
            override fun performEditorAction(id: Int) = true
            override fun defaultEditorAction() = true
            override fun sendKey(code: Int) {}
        }

        // Cursor smaller than word length must clamp cleanly to 0, never negative.
        val slide = DeleteSlide(target, cursor = 2, before = "longerword")
        slide.select(1)
        assertEquals(listOf(0 to 2), selections)
        slide.select(0)
        assertEquals(listOf(0 to 2, 2 to 2), selections)

        // Surrogate pairs, flags, ZWJ sequences, and subdivision flag tags stay whole.
        assertEquals(2, DeleteSlide.lastCharacter("a\uD83D\uDC4D")) // 👍
        assertEquals(4, DeleteSlide.lastCharacter("\uD83C\uDDEA\uD83C\uDDF8")) // 🇪🇸
        assertEquals(8, DeleteSlide.lastCharacter("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67")) // 👨‍👩‍👧
        val englandFlag = "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F"
        assertEquals(englandFlag.length, DeleteSlide.lastCharacter("x$englandFlag"))
        // Trailing lone high surrogate never crashes or returns negative.
        assertEquals(1, DeleteSlide.lastCharacter("a\uD83D"))
    }

    @Test fun cursorSlideRestoresSelectionOnReturnToZero() {
        val selections = ArrayList<Pair<Int, Int>>()
        val target = object : KeyboardTextTarget {
            override val connected = true
            override fun before(length: Int) = "ab"
            override fun after(length: Int) = "yz"
            override fun selected() = "cd"
            override fun capsMode(mask: Int) = 0
            override fun commit(text: String) = true
            override fun deleteBefore(length: Int) = true
            override fun deleteCodePointsBefore(count: Int) = true
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int): Boolean {
                selections += start to end
                return true
            }
            override fun performEditorAction(id: Int) = true
            override fun defaultEditorAction() = true
            override fun sendKey(code: Int) {}
        }

        val slide = CursorSlide(target, start = 2, end = 4, readable = true)
        slide.moveTo(-1)
        slide.moveTo(0)
        slide.moveTo(1)
        assertEquals(listOf(1 to 1, 2 to 4, 5 to 5), selections)
    }

    @Test fun editPadTrackpadMultiplierScalesWithVelocity() {
        assertEquals(1, EditPadView.trackpadMultiplier(0f))
        assertEquals(1, EditPadView.trackpadMultiplier(0.2f))
        assertEquals(1, EditPadView.trackpadMultiplier(-1f))
        assertEquals(1, EditPadView.trackpadMultiplier(Float.NaN))
        assertEquals(2, EditPadView.trackpadMultiplier(0.45f))
        assertEquals(2, EditPadView.trackpadMultiplier(1.0f))
        assertEquals(3, EditPadView.trackpadMultiplier(1.2f))
        assertEquals(3, EditPadView.trackpadMultiplier(5.0f))
    }

    @Test fun letterFeedbackOffersSpanishInvertedMarksAndUrlEmailDomains() {
        val es = LetterFeedback.periodHoldsFor("es")
        assertTrue("¿" in es.flatten())
        assertTrue("¡" in es.flatten())
        assertEquals(",", es[0][LetterFeedback.PERIOD_DEFAULT])

        val en = LetterFeedback.periodHoldsFor("en")
        assertEquals(LetterFeedback.periodHolds, en)

        val url = LetterFeedback.periodHoldsFor("en", FieldKind.Url)
        val email = LetterFeedback.periodHoldsFor("es", FieldKind.Email)
        assertEquals(listOf(listOf(".com", ".es", ".org", ".net", ".io")), url)
        assertEquals(url, email)

        val nEs = LetterFeedback.options('n', "es")
        assertEquals("n", nEs.first())
        assertEquals("ñ", nEs.last())
    }
}
