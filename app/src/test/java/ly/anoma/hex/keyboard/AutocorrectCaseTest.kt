package ly.anoma.hex.keyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.File
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.FlowDecoder
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.KeyPoint
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.Suggestion
import ly.anoma.hex.typing.TypingConfig
import ly.anoma.hex.typing.TypingModel
import ly.anoma.hex.typing.TypingWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutocorrectCaseTest {
    @get:Rule val temp = TemporaryFolder()

    private class CapTarget(var text: String = "") : KeyboardTextTarget {
        override val connected = true
        override fun before(length: Int) = text.takeLast(length)
        override fun after(length: Int) = ""
        override fun selected() = ""
        override fun capsMode(mask: Int): Int {
            if ((mask and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) == 0) return 0
            return if (TypingWord.startsSentence(text)) InputType.TYPE_TEXT_FLAG_CAP_SENTENCES else 0
        }
        override fun commit(text: String): Boolean {
            this.text += text
            return true
        }
        override fun deleteBefore(length: Int): Boolean {
            text = text.dropLast(length)
            return true
        }
        override fun deleteCodePointsBefore(count: Int): Boolean {
            text = text.dropLast(count)
            return true
        }
        override fun beginBatch() {}
        override fun endBatch() {}
        override fun setSelection(start: Int, end: Int) = true
        override fun performEditorAction(id: Int) = true
        override fun defaultEditorAction() = true
        override fun sendKey(code: Int) {}
    }

    private class CapConfig(
        override val autoCapitalize: Boolean = true,
        override val autocorrect: Boolean = true,
    ) : TypingConfig {
        override val suggestSwearWords = false
        override val spatial = true
        override val glideTyping = true
        override val learnFromTyping = true
        override fun blocked(language: String, original: String, replacement: String) = false
        override fun undo(language: String, original: String, replacement: String) {}
    }

    private fun esModel(): TypingModel =
        TypingModel.file(File("src/main/assets/typing/es.hextm"), "es")

    private fun newEngine(
        target: CapTarget,
        learned: LearnedModel,
        onShown: (List<Suggestion>) -> Unit = {},
    ): KeyboardEngine {
        val engine = KeyboardEngine(
            target = target,
            feedback = CapConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(esModel()) },
            clock = { 1000L },
            learned = learned,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) { onShown(slots) }
        }
        return engine
    }

    private fun tapWord(engine: KeyboardEngine, grid: KeyGrid, word: String) {
        for (c in word) {
            val shown = if (engine.uppercase) c.uppercase() else c.lowercase()
            val pt = grid.centres.getValue(c.lowercaseChar())
            engine.letter(shown, pt.x, pt.y, grid)
        }
    }

    @Test fun midSentenceAutocorrectStaysLowercaseEvenWithPoisonedLearnedModel() {
        val file = File(temp.root, "learned.bin")
        file.writeText(
            "HXLM\t1\nU\tes\tcuando\tCuando\t5\t1\nU\tes\tporque\tPorque\t5\t1\nB\tes\tquiero\tporque\t5\t1\n",
            Charsets.UTF_8,
        )
        val learned = LearnedModel(file).apply { loadSync() }
        val target = CapTarget("Hola quiero ")
        val engine = newEngine(target, learned)
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        })
        engine.configureTyping()

        assertFalse(engine.uppercase)
        val grid = EmailSuggestionsTest.grid("es")
        tapWord(engine, grid, "porqur")
        engine.space()
        assertEquals("Hola quiero porque ", target.text)
    }

    @Test fun sentenceStartsCapitalizeAndContinuationAutocorrectsLowercase() {
        val learned = LearnedModel(File(temp.root, "learned.bin"))
        val target = CapTarget("")
        val engine = newEngine(target, learned)
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("es")
        assertTrue(engine.uppercase)
        tapWord(engine, grid, "cuanfo")
        engine.space()
        assertEquals("Cuando ", target.text)
        assertFalse(engine.uppercase)

        // Next word is a continuation: must autocorrect in lowercase, not inherit "Cuando".
        tapWord(engine, grid, "cuanfo")
        engine.space()
        assertEquals("Cuando cuando ", target.text)

        // Continuation with period + space re-arms sentence-start capitalization immediately.
        tapWord(engine, grid, "cuanfo")
        engine.type(".")
        engine.space()
        assertEquals("Cuando cuando cuando. ", target.text)
        assertTrue(engine.uppercase)
        tapWord(engine, grid, "porqur")
        engine.space()
        assertEquals("Cuando cuando cuando. Porque ", target.text)
        assertFalse(engine.uppercase)

        // Continuation after period-space sentence autocorrects in lowercase.
        tapWord(engine, grid, "porqur")
        engine.space()
        assertEquals("Cuando cuando cuando. Porque porque ", target.text)

        // Newline re-arms sentence-start capitalization immediately.
        engine.type("\n")
        assertTrue(engine.uppercase)
        tapWord(engine, grid, "porqur")
        engine.space()
        assertEquals("Cuando cuando cuando. Porque porque \nPorque ", target.text)
    }

    @Test fun midSentenceStripPredictionsAndFlowIgnoreStrayTitleCaseButKeepCustomNames() {
        val file = File(temp.root, "learned.bin")
        file.writeText(
            "HXLM\t1\nU\tes\tcuando\tCuando\t6\t1\nU\tes\tporque\tPorque\t6\t1\n" +
                "U\tes\tganaderiapp\tGanaderiAPP\t5\t1\nU\tes\tzorbex\tZorbex\t5\t1\n" +
                "B\tes\thola\tporque\t6\t1\nB\tes\thola\tganaderiapp\t4\t1\n",
            Charsets.UTF_8,
        )
        val learned = LearnedModel(file).apply { loadSync() }
        var lastSlots: List<Suggestion> = emptyList()
        val target = CapTarget("hola ")
        val engine = newEngine(target, learned) { lastSlots = it }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        })
        engine.configureTyping()

        // Next-word predictions mid-sentence must strip stray "Porque" -> "porque", keep "GanaderiAPP".
        assertTrue(lastSlots.any { it.text == "porque" })
        assertFalse(lastSlots.any { it.text == "Porque" })
        assertTrue(lastSlots.any { it.text == "GanaderiAPP" })

        // Strip completions mid-sentence must strip stray "Cuando" -> "cuando".
        val model = esModel()
        val w = TypingWord(SpatialDecoder(model), spatial = true, learned = learned)
        w.reset("hola ")
        for (c in "cua") w.explicit(c.toString())
        val slots = w.strip(autocorrect = true).map { it.text }
        assertTrue("Expected lowercase cuando in $slots", "cuando" in slots)
        assertFalse("Did not expect stray Cuando in $slots", "Cuando" in slots)

        // Internal-caps and custom out-of-vocabulary names keep their casing.
        w.reset("hola ")
        for (c in "gan") w.explicit(c.toString())
        assertTrue(w.strip(autocorrect = true).any { it.text == "GanaderiAPP" })

        w.reset("hola ")
        for (c in "zor") w.explicit(c.toString())
        assertTrue(w.strip(autocorrect = true).any { it.text == "Zorbex" })

        // FlowDecoder mid-sentence strips stray "Porque" -> "porque" and keeps "GanaderiAPP".
        val grid = EmailSuggestionsTest.grid("es")
        val fd = FlowDecoder(model, learned = learned)
        val porquePath = "porque".map { grid.centres.getValue(it) }
        val porqueCands = fd.decode(grid, porquePath, capitalize = false, allCaps = false)
        assertTrue("Expected lowercase porque in ${porqueCands.map { it.text }}",
            porqueCands.any { it.text == "porque" })
        assertFalse("Did not expect stray Porque in ${porqueCands.map { it.text }}",
            porqueCands.any { it.text == "Porque" })

        val gappPath = "ganaderiapp".map { grid.centres.getValue(it) }
        val gappCands = fd.decode(grid, gappPath, capitalize = false, allCaps = false)
        assertTrue("Expected GanaderiAPP in ${gappCands.map { it.text }}",
            gappCands.any { it.text == "GanaderiAPP" })
    }
}
