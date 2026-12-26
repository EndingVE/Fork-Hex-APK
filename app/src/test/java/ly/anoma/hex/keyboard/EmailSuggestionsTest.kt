package ly.anoma.hex.keyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.File
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.KeyPoint
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.Suggestion
import ly.anoma.hex.typing.TypingConfig
import ly.anoma.hex.typing.TypingModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EmailSuggestionsTest {
    @get:Rule val temp = TemporaryFolder()

    internal class FakeTarget(var text: String = "") : KeyboardTextTarget {
        var beforeCalls = 0
        var afterCalls = 0
        override val connected = true
        override fun before(length: Int): String { beforeCalls++; return text.takeLast(length) }
        override fun after(length: Int): String { afterCalls++; return "" }
        override fun selected() = ""
        override fun capsMode(mask: Int) = 0
        override fun commit(text: String): Boolean { this.text += text; return true }
        override fun deleteBefore(length: Int): Boolean { text = text.dropLast(length); return true }
        override fun deleteCodePointsBefore(count: Int): Boolean { text = text.dropLast(count); return true }
        override fun beginBatch() {}
        override fun endBatch() {}
        override fun setSelection(start: Int, end: Int) = true
        override fun performEditorAction(id: Int) = true
        override fun defaultEditorAction() = true
        override fun sendKey(code: Int) {}
    }

    internal class FakeConfig(
        override var glideTyping: Boolean = true,
        override var learnFromTyping: Boolean = true,
    ) : TypingConfig {
        override val autoCapitalize = false
        override val autocorrect = true
        override val suggestSwearWords = false
        override val spatial = true
        override fun blocked(language: String, original: String, replacement: String) = false
        override fun undo(language: String, original: String, replacement: String) {}
    }

    internal class Harness(inputType: Int, val learned: LearnedModel, imeOptions: Int = 0) {
        val target = FakeTarget()
        var shown: List<Suggestion> = emptyList()
        val engine = KeyboardEngine(target, FakeConfig(), { Spoken.English }, { SpatialDecoder(model(it)) }, clock = { 1000L }, learned = learned)
        val keys = grid("en")
        init {
            engine.surface = object : KeyboardSurface {
                override fun showPage(page: KeyboardPage) {}
                override fun suggestions(slots: List<Suggestion>) { shown = slots }
            }
            engine.startInput(EditorInfo().apply { this.inputType = inputType; this.imeOptions = imeOptions })
            engine.configureTyping()
        }
        fun typeLetters(text: String) {
            for (c in text) {
                val p = keys.centres[c.lowercaseChar()]
                if (p != null && c.isLetter()) engine.letter(c.toString(), p.x, p.y, keys) else engine.type(c.toString())
            }
        }
    }

    companion object {
        internal fun model(code: String) = File("src/main/assets/typing/$code.hextm").let {
            TypingModel.file(if (it.exists()) it else File("src/main/assets/typing/en.hextm"), if (it.exists()) code else "en")
        }
        internal fun grid(code: String): KeyGrid {
            val rows = KeyboardLetters.rows(code).take(3)
            val columns = maxOf(rows[0].length, rows[1].length)
            val pitchX = 100.0; val pitchY = 150.0
            val centres = buildMap {
                for ((r, letters) in rows.withIndex()) {
                    val first = (columns - letters.length) / 2.0
                    for ((i, c) in letters.withIndex()) put(c, KeyPoint((first + i + 0.5) * pitchX, (r + 0.5) * pitchY))
                }
            }
            return KeyGrid(centres, pitchX, pitchY)
        }
    }

    @Test fun emailFieldSuggestsLearnedEmailsAndDomainsWithoutAutocorrect() {
        val learned = LearnedModel(File(temp.root, "learned.bin"))
        learned.recordEmail("stefano@anoma.ly")
        learned.recordEmail("ventas@ganaderiapp.com")
        val h = Harness(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, learned)
        assertFalse("Flow must be disabled in email field", h.engine.flowAllowed)
        assertTrue("Empty email field should suggest learned emails", h.shown.any { it.text == "stefano@anoma.ly" })

        h.typeLetters("ste")
        assertTrue(h.shown.any { it.text == "stefano@anoma.ly" })
        h.engine.pickSuggestion("stefano@anoma.ly")
        assertEquals("stefano@anoma.ly", h.target.text)

        h.target.commit("\n")
        h.typeLetters("nuevo")
        h.engine.type("@")
        assertTrue("Expected gmail.com in ${h.shown.map { it.text }}", h.shown.any { it.text == "gmail.com" })
        assertTrue("Expected anoma.ly in ${h.shown.map { it.text }}", h.shown.any { it.text == "anoma.ly" })
        h.engine.pickSuggestion("gmail.com")
        assertEquals("stefano@anoma.ly\nnuevo@gmail.com", h.target.text)
    }

    @Test fun ordinaryFieldRealLetterFlowSuggestsEmailWithoutAutoReplacingOnSpace() {
        val learned = LearnedModel(File(temp.root, "learned.bin"))
        learned.recordEmail("stefano@anoma.ly")
        val h = Harness(InputType.TYPE_CLASS_TEXT, learned)

        h.typeLetters("stef")
        assertTrue("Expected learned email suggestion in ordinary field: ${h.shown.map { it.text }}",
            h.shown.any { it.text == "stefano@anoma.ly" })
        h.engine.space()
        assertEquals("stef ", h.target.text)

        h.typeLetters("hola")
        h.engine.type("@")
        assertTrue("Expected gmail.com after @ in ordinary field: ${h.shown.map { it.text }}",
            h.shown.any { it.text == "gmail.com" })
        h.engine.pickSuggestion("gmail.com")
        assertEquals("stef hola@gmail.com", h.target.text)
    }

    @Test fun noPersonalizedLearningReadsButNeverRecordsAndSecureDoesNeither() {
        val file = File(temp.root, "learned.bin")
        val learned = LearnedModel(file)
        learned.putQuickData("Correo", "pinned@example.com")
        var h = Harness(InputType.TYPE_CLASS_TEXT, learned, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        h.typeLetters("pin")
        assertTrue("Pinned data stays readable with NO_PERSONALIZED_LEARNING", h.shown.any { it.text == "pinned@example.com" })
        h.typeLetters("private")
        h.engine.type("@")
        h.typeLetters("mail")
        h.engine.type(".")
        h.typeLetters("com")
        h.engine.leave()
        assertFalse(learned.emailSuggestions("private").any { it == "private@mail.com" })

        h = Harness(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, learned)
        h.typeLetters("secret")
        h.engine.type("@")
        h.typeLetters("mail")
        h.engine.type(".")
        h.typeLetters("com")
        h.engine.leave()
        assertFalse(learned.emailSuggestions("secret").any { it == "secret@mail.com" })
    }
}
