package ly.anoma.hex.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTargetExtractorTest {

    @Test fun selectionTakesPrecedenceOverBeforeCursor() {
        val target = TextTargetExtractor.extract(
            selectedText = "texto seleccionado",
            beforeCursor = "linea previa\notro texto antes del cursor",
        )
        assertNotNull(target)
        target!!
        assertEquals("texto seleccionado", target.text)
        assertTrue(target.isSelection)
        assertEquals(0, target.deleteBeforeCount)
        assertEquals("", target.leadingWhitespace)
        assertEquals("", target.trailingWhitespace)
    }

    @Test fun selectionPreservesOuterWhitespaceWithinMaxChars() {
        val target = TextTargetExtractor.extract(
            selectedText = "  hola mundo  ",
            beforeCursor = "ignorado",
            maxChars = 20,
        )
        assertNotNull(target)
        target!!
        assertFalse(target.tooLong)
        assertTrue(target.isSelection)
        assertEquals(0, target.deleteBeforeCount)
        assertEquals("  ", target.leadingWhitespace)
        assertEquals("hola mundo", target.text)
        assertEquals("  ", target.trailingWhitespace)
    }

    @Test fun oversizedSelectionFailsFastWithTooLongFlag() {
        val target = TextTargetExtractor.extract(
            selectedText = "  hola mundo cruel  ",
            beforeCursor = "ignorado",
            maxChars = 12,
        )
        assertNotNull(target)
        target!!
        assertTrue(target.tooLong)
        assertTrue(target.isSelection)
        assertEquals("", target.text)
        assertEquals(0, target.deleteBeforeCount)
        assertEquals("", target.leadingWhitespace)
        assertEquals("", target.trailingWhitespace)
    }

    @Test fun blankSelectionFallsBackToActiveParagraphBeforeCursor() {
        val target = TextTargetExtractor.extract(
            selectedText = "   \n  ",
            beforeCursor = "Primera línea\nSegunda línea para mejorar",
        )
        assertNotNull(target)
        target!!
        assertFalse(target.isSelection)
        assertEquals("Segunda línea para mejorar", target.text)
        assertEquals("Segunda línea para mejorar".length, target.deleteBeforeCount)
    }

    @Test fun multilineIsolationPreservesPrecedingLinesAndWhitespace() {
        val before = "Primer párrafo.\nSegundo párrafo.\n  hola a todos  "
        val target = TextTargetExtractor.extract(selectedText = null, beforeCursor = before)
        assertNotNull(target)
        target!!
        assertFalse(target.isSelection)
        assertEquals("  ", target.leadingWhitespace)
        assertEquals("hola a todos", target.text)
        assertEquals("  ", target.trailingWhitespace)
        assertEquals("  hola a todos  ".length, target.deleteBeforeCount)

        val simulatedResult = before.dropLast(target.deleteBeforeCount) +
            target.leadingWhitespace + "Hola a todos." + target.trailingWhitespace
        assertEquals("Primer párrafo.\nSegundo párrafo.\n  Hola a todos.  ", simulatedResult)
    }

    @Test fun trailingNewlineOrEmptyActiveLineReturnsNull() {
        assertNull(TextTargetExtractor.extract(null, "Primera línea\n"))
        assertNull(TextTargetExtractor.extract(null, "Primera línea\n   \t "))
        assertNull(TextTargetExtractor.extract(null, ""))
    }

    @Test fun enforcesMinimumWordsOrShortPhraseLengthAndRequiresLetter() {
        assertNull(TextTargetExtractor.extract(null, "123456"))
        assertNull(TextTargetExtractor.extract(null, "12 34 56"))
        assertNull(TextTargetExtractor.extract(null, "😀😀😀😀"))
        assertNull(TextTargetExtractor.extract(null, "a"))
        assertNull(TextTargetExtractor.extract(null, "hi"))
        assertNull(TextTargetExtractor.extract(null, "ok!"))

        val twoShortWords = TextTargetExtractor.extract(null, "a b")
        assertNotNull(twoShortWords)
        assertEquals("a b", twoShortWords!!.text)

        val fourLetterWord = TextTargetExtractor.extract(null, "hola")
        assertNotNull(fourLetterWord)
        assertEquals("hola", fourLetterWord!!.text)
    }

    @Test fun beforeCursorCapsAtMaxCharsAlongWordBoundaryAndKeepsDeleteCountExact() {
        val prefix = "comienzo "
        val tail = "segunda tercera cuarta quinta"
        val before = prefix + tail
        val target = TextTargetExtractor.extract(
            selectedText = null,
            beforeCursor = before,
            maxChars = 24,
        )
        assertNotNull(target)
        target!!
        assertTrue(target.text.length <= 24)
        assertTrue(target.deleteBeforeCount <= 24)
        assertFalse(target.text.startsWith("mienzo"))
        assertTrue(before.endsWith(target.leadingWhitespace + target.text + target.trailingWhitespace))
        assertEquals(
            (target.leadingWhitespace + target.text + target.trailingWhitespace).length,
            target.deleteBeforeCount,
        )
    }

    @Test fun nonPositiveMaxCharsReturnsNull() {
        assertNull(TextTargetExtractor.extract("hola mundo", "", maxChars = 0))
        assertNull(TextTargetExtractor.extract(null, "hola mundo", maxChars = -5))
    }
}
