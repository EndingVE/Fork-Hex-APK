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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EditObserverEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private class RecordingConfig(override var autocorrect: Boolean = true) : TypingConfig {
        override val autoCapitalize = false
        override val suggestSwearWords = false
        override val spatial = true
        override val glideTyping = true
        override val learnFromTyping = true
        val undone = ArrayList<Triple<String, String, String>>()
        override fun blocked(language: String, original: String, replacement: String) =
            undone.count { it.first == language && it.second.equals(original, true) && it.third.equals(replacement, true) } >= 2
        override fun undo(language: String, original: String, replacement: String) {
            undone.add(Triple(language, original, replacement))
        }
    }

    private fun newEngine(
        target: EmailSuggestionsTest.FakeTarget,
        learned: LearnedModel,
        config: TypingConfig = RecordingConfig(),
        language: Spoken = Spoken.English,
        clock: () -> Long = { 1_000L },
    ): Pair<KeyboardEngine, MutableList<Suggestion>> {
        val shown = ArrayList<Suggestion>()
        val engine = KeyboardEngine(
            target = target,
            feedback = config,
            layoutLanguage = { language },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = clock,
            learned = learned,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {
                shown.clear()
                shown.addAll(slots)
            }
        }
        return engine to shown
    }

    private fun typeWord(engine: KeyboardEngine, grid: KeyGrid, word: String) {
        for (c in word) {
            val pt = grid.centres.getValue(c.lowercaseChar())
            engine.letter(c.toString(), pt.x, pt.y, grid)
        }
    }

    @Test fun typingEditPromotesAcrossTwoSessionsAndLearnedReplacementSupportsUndo() {
        val lm = LearnedModel(File(temp.root, "edit.dat"))
        val target = EmailSuggestionsTest.FakeTarget()
        val config = RecordingConfig(autocorrect = true)
        val (engine, _) = newEngine(target, lm, config)
        val grid = EmailSuggestionsTest.grid("en")

        // Session 1: type "zorbexx", backspace once, type "q" -> "zorbexq" -> commit with space?
        // Actually edit "zorbexq" -> "zorbex" by backspacing 'q' and committing with space.
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        typeWord(engine, grid, "zorbeq")
        engine.delete() // "zorbe"
        typeWord(engine, grid, "x") // "zorbex"
        engine.space()
        assertEquals("zorbex", lm.correctionSuggestion("en", "zorbeq"))
        assertNull(lm.correctionTarget("en", "zorbeq"))

        // Session 2: repeat edit -> promotes to correctionTarget
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        typeWord(engine, grid, "zorbeq")
        engine.delete()
        typeWord(engine, grid, "x")
        engine.space()
        assertEquals("zorbex", lm.correctionTarget("en", "zorbeq"))

        // Session 3: typing "zorbeq" + space auto-replaces to "zorbex " and sets Undo!
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        target.text = ""
        typeWord(engine, grid, "zorbeq")
        engine.space()
        assertEquals("zorbex ", target.text)

        // Backspace reverts "zorbex " -> "zorbeq", invokes feedback.undo, and records undo correction
        engine.delete()
        assertEquals("zorbeq", target.text)
        assertEquals(1, config.undone.size)
        assertEquals(Triple("en", "zorbeq", "zorbex"), config.undone[0])
        assertTrue(lm.isDemoted("en", "zorbex"))
    }

    @Test fun flowPickRecordsExplicitCorrection() {
        val lm = LearnedModel(File(temp.root, "flow_pick.dat"))
        val target = EmailSuggestionsTest.FakeTarget()
        val (engine, shown) = newEngine(target, lm)
        val grid = EmailSuggestionsTest.grid("en")
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        engine.flow("world".map { grid.centres.getValue(it) }, grid)
        val first = target.text
        val alt = shown.firstOrNull { !it.text.equals(first, ignoreCase = true) }?.text
        if (alt != null) {
            engine.pickSuggestion(alt)
            assertEquals(alt, lm.correctionSuggestion("en", first))
            assertEquals("flow_pick", lm.recentCorrections(1).first().source)
        }
    }

    @Test fun postDictationLcsDiffExtracts1to1And2to1And1to2AndAbortsExcessiveEdits() {
        var now = 1_000L
        val lm = LearnedModel(File(temp.root, "dict.dat"), clock = { now })
        val common = setOf("la", "con", "y", "suena", "hoy", "es", "genial")
        val observer = EditObserver(lm, clock = { now }) { _, w -> w in common }

        observer.onDictationInserted(
            anchorBefore = "Hola. ",
            hexOutput = "la bocalia con open code y opencore suena hoy",
            rawAsr = "la bocalia con open code y opencore suena hoy",
            asrModelId = "whisper-tiny",
            language = "es",
            sessionId = "s1",
        )
        observer.resolveDictation("Hola. la Vocalia con OpenCode y Open Core suena hoy") { it in common }

        assertEquals("Vocalia", lm.asrAliasMap()["bocalia"])
        assertEquals("OpenCode", lm.asrAliasMap()["open code"])
        assertEquals("Open Core", lm.asrAliasMap()["opencore"])
        val ev = lm.recentCorrections(1).first()
        assertEquals("dictation", ev.source)
        assertEquals("whisper-tiny", ev.asrModel)

        // > 60% changed aborts cleanly
        observer.onDictationInserted("Start ", "uno dos tres cuatro cinco", "uno dos tres cuatro cinco", "m", "es", "s2")
        observer.resolveDictation("Start seis siete ocho nueve diez") { false }
        assertNull(lm.asrAliasMap()["uno"])
    }

    @Test fun whatsappSendExternalClearResolvesWithoutExtraIpcAndStartInputReadsNothingFromNewField() {
        val lm = LearnedModel(File(temp.root, "send.dat"))
        val target = EmailSuggestionsTest.FakeTarget()
        val (engine, _) = newEngine(target, lm)
        val grid = EmailSuggestionsTest.grid("en")

        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        typeWord(engine, grid, "zorbeq")
        engine.delete()
        typeWord(engine, grid, "x")
        // User hits WhatsApp Send without pressing space: box clears to empty and updateSelection(7, 7, 0, 0) fires
        target.text = ""
        engine.updateSelection(7, 7, 0, 0)
        assertEquals("zorbex", lm.correctionSuggestion("en", "zorbeq"))

        // Focus-switch security regression: switching to a password field that already has text must make 0 before() reads
        val passwordTarget = EmailSuggestionsTest.FakeTarget("secret123@example.com")
        val (secEngine, _) = newEngine(passwordTarget, lm)
        passwordTarget.beforeCalls = 0
        secEngine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        })
        assertEquals(0, passwordTarget.beforeCalls)
        assertTrue(lm.emailSuggestions("secret").isEmpty())
    }

    @Test fun deleteSlideBulkDeleteInvalidatesPendingEdit() {
        val lm = LearnedModel(File(temp.root, "bulk.dat"))
        val observer = EditObserver(lm)
        observer.onDeleteStarted("hello zorbeq", "", "en", "s1")
        observer.onBulkDelete()
        observer.onWordCommitted("hello zorbex", "en", "s1")
        assertNull(lm.correctionSuggestion("en", "zorbeq"))
    }

    @Test fun sensitiveEditorBlocksTypingAndCorrectionLearning() {
        val lm = LearnedModel(File(temp.root, "sensitive_engine.dat"))
        val target = EmailSuggestionsTest.FakeTarget()
        val (engine, _) = newEngine(target, lm)
        val grid = EmailSuggestionsTest.grid("en")

        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "Contraseña"
        })
        engine.configureTyping()
        assertFalse(engine.canLearnPersonal)
        typeWord(engine, grid, "zorbeq")
        engine.delete()
        typeWord(engine, grid, "x")
        engine.space()
        assertFalse(lm.isLearned("en", "zorbex"))
        assertNull(lm.correctionSuggestion("en", "zorbeq"))
        assertNull(engine.dictationContext().localBeforeCursor)
    }
}
