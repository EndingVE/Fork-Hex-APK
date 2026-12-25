package ly.anoma.hex.keyboard

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import java.io.File
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.SpatialDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchBufferTargetTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun bufferCommitsDeletesHandlesSurrogatePairsAndNotifiesChanges() {
        val changes = ArrayList<String>()
        var submitted: String? = null
        val buf = SearchBufferTarget(
            onQueryChanged = { changes += it },
            onSubmit = { submitted = it },
        )

        assertTrue(buf.connected)
        assertEquals("", buf.before(10))
        assertEquals("", buf.after(10))
        assertEquals("", buf.selected())

        assertTrue(buf.commit("cafe"))
        assertEquals("cafe", buf.query)
        assertEquals("cafe", buf.before(10))
        assertEquals("fe", buf.before(2))

        assertTrue(buf.deleteBefore(1))
        assertEquals("caf", buf.query)

        assertTrue(buf.commit("☕🔥"))
        assertEquals("caf☕🔥", buf.query)
        assertTrue(buf.deleteCodePointsBefore(1))
        assertEquals("caf☕", buf.query)

        buf.sendKey(KeyEvent.KEYCODE_DEL)
        assertEquals("caf", buf.query)

        buf.sendKey(KeyEvent.KEYCODE_ENTER)
        assertEquals("caf", submitted)

        buf.setSelection(1, 2)
        assertEquals("a", buf.selected())
        assertEquals("c", buf.before(5))
        assertEquals("f", buf.after(5))
        assertTrue(buf.commit("o"))
        assertEquals("cof", buf.query)

        assertEquals(listOf("cafe", "caf", "caf☕🔥", "caf☕", "caf", "cof"), changes)
    }

    @Test fun batchEditsCoalesceToOneQueryNotification() {
        val changes = ArrayList<String>()
        val buf = SearchBufferTarget(onQueryChanged = { changes += it })
        buf.commit("hello")
        changes.clear()

        buf.beginBatch()
        buf.deleteBefore(2)
        buf.commit("p!")
        assertTrue(changes.isEmpty())
        buf.endBatch()

        assertEquals(listOf("help!"), changes)
    }

    @Test fun navigationKeysMoveCaretAcrossCodePointsAndBounds() {
        val buf = SearchBufferTarget(onQueryChanged = {})
        buf.commit("a🔥b")
        // Caret at end (4 UTF-16 units)
        buf.sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("b", buf.after(5))
        buf.sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("a", buf.before(5))
        assertEquals("🔥b", buf.after(5))

        buf.sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("a🔥", buf.before(5))
        assertEquals("b", buf.after(5))

        buf.sendKey(KeyEvent.KEYCODE_MOVE_HOME)
        assertEquals("", buf.before(5))
        assertEquals("a🔥b", buf.after(5))

        buf.sendKey(KeyEvent.KEYCODE_MOVE_END)
        assertEquals("a🔥b", buf.before(5))
        assertEquals("", buf.after(5))

        // Collapsing a selection with DPAD_LEFT/RIGHT
        buf.setSelection(1, 3) // selects 🔥
        buf.sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("", buf.selected())
        assertEquals("a", buf.before(5))

        buf.setSelection(1, 3)
        buf.sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("", buf.selected())
        assertEquals("b", buf.after(5))
    }

    @Test fun engineRoutesTypingToSearchBufferWithoutLearningOrTouchingExternalEditor() {
        val external = EmailSuggestionsTest.FakeTarget(text = "hola ")
        val learned = LearnedModel(File(temp.root, "learned.bin"))
        val engine = KeyboardEngine(
            target = external,
            feedback = EmailSuggestionsTest.FakeConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1000L },
            learned = learned,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<ly.anoma.hex.typing.Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        var submittedQuery: String? = null
        val queries = ArrayList<String>()
        val search = SearchBufferTarget(
            onQueryChanged = { queries += it },
            onSubmit = { submittedQuery = it },
        )
        engine.setSearchTarget(search)
        val grid = EmailSuggestionsTest.grid("es")

        for (c in "gato") {
            val pt = grid.centres.getValue(c)
            engine.letter(c.toString(), pt.x, pt.y, grid)
        }
        engine.space()
        engine.type("?")
        engine.delete()
        engine.enter()

        assertEquals("hola ", external.text)
        assertEquals("gato ", search.query)
        assertEquals("gato ", submittedQuery)
        assertFalse(learned.personalTokenSuggestions("ga", null).contains("gato"))

        engine.clearSearchTarget()
        engine.type("!")
        assertEquals("hola !", external.text)
        assertEquals("gato ", search.query)
    }
}
