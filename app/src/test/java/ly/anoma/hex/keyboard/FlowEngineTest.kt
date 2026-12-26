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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlowEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeTarget(var text: String = "") : KeyboardTextTarget {
        override val connected = true
        override fun before(length: Int) = text.takeLast(length)
        override fun after(length: Int) = ""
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

    private class FakeConfig : TypingConfig {
        override val autoCapitalize = false
        override val autocorrect = true
        override val suggestSwearWords = false
        override val spatial = true
        override val glideTyping = true
        override val learnFromTyping = true
        override fun blocked(language: String, original: String, replacement: String) = false
        override fun undo(language: String, original: String, replacement: String) {}
    }

    private fun model(code: String) = File("src/main/assets/typing/$code.hextm").let {
        TypingModel.file(if (it.exists()) it else File("src/main/assets/typing/en.hextm"), if (it.exists()) code else "en")
    }

    private fun grid(code: String): KeyGrid {
        val rows = KeyboardLetters.rows(code).take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = 100.0
        val pitchY = 150.0
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) put(c, KeyPoint((first + i + 0.5) * pitchX, (r + 0.5) * pitchY))
            }
        }
        return KeyGrid(centres, pitchX, pitchY)
    }

    private fun pathFor(grid: KeyGrid, word: String): List<KeyPoint> =
        word.map { grid.centres.getValue(it) }

    @Test fun flowAutoSpacesBetweenWordsAttachesPunctuationSwitchesAlternativeAndDeletesInOneTap() {
        val target = FakeTarget()
        var shown: List<Suggestion> = emptyList()
        val engine = KeyboardEngine(target, FakeConfig(), { Spoken.English }, { SpatialDecoder(model(it)) },
            clock = { 1000L }, learned = LearnedModel(File(temp.root, "learned.bin")))
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) { shown = slots }
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val g = grid("en")
        // 1. First swiped word: no leading space
        engine.flow(pathFor(g, "hello"), g)
        assertEquals("hello", target.text)
        assertTrue("Strip should offer alternatives", shown.size >= 2)

        // 2. Second swiped word: auto-space inserted before it
        engine.flow(pathFor(g, "world"), g)
        assertEquals("hello world", target.text)

        // 3. Switch to an alternative from strip
        val alt = shown.firstOrNull { it.text != "world" }?.text
        if (alt != null) {
            engine.pickSuggestion(alt)
            assertEquals("hello $alt", target.text)
        }

        // 4. Delete in one tap removes the entire swiped word + its auto-inserted space
        engine.delete()
        assertEquals("hello", target.text)

        // 5. Closing punctuation attaches cleanly with no leftover space
        engine.type(",")
        assertEquals("hello,", target.text)

        // 6. Swiping after comma auto-spaces
        engine.flow(pathFor(g, "world"), g)
        assertEquals("hello, world", target.text)
    }
}
