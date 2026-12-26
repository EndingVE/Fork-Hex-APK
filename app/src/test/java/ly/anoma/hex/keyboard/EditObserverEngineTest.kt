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

    @Test fun undoCommonAutocorrectNeverCreatesInvertedRuleOrDemotesCommonWord() {
        val lm = LearnedModel(File(temp.root, "undo_common.dat"))
        val target = EmailSuggestionsTest.FakeTarget()
        val config = RecordingConfig(autocorrect = true)
        val (engine, _) = newEngine(target, lm, config)
        val grid = EmailSuggestionsTest.grid("en")

        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        target.text = ""
        typeWord(engine, grid, "hellp")
        engine.space()
        assertEquals("help ", target.text)
        engine.delete()
        assertEquals("hellp", target.text)

        // Even if multiple undo events fire against common word "help", never invert or demote it.
        val directObserver = EditObserver(lm) { _, w -> w == "help" }
        repeat(2) { directObserver.onUndoRecorded("en", "help", "hellp") }

        assertNull(lm.correctionTarget("en", "help"))
        assertNull(lm.correctionSuggestion("en", "help"))
        assertFalse(lm.isDemoted("en", "help"))

        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        target.text = ""
        typeWord(engine, grid, "help")
        engine.space()
        assertEquals("help ", target.text)
    }

    @Test fun postCommitCursorBackEditRecordsCorrectionOnSpace() {
        val lm = LearnedModel(File(temp.root, "cursor_back.dat"))
        val target = EmailSuggestionsTest.FakeTarget()
        val (engine, _) = newEngine(target, lm)
        val grid = EmailSuggestionsTest.grid("en")

        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        typeWord(engine, grid, "hello")
        engine.space()
        typeWord(engine, grid, "zorbeq")
        engine.space()
        assertEquals("hello zorbeq ", target.text)

        // User taps back inside "zorbeq" (before trailing space), resets word token via updateSelection
        target.text = "hello zorbeq"
        engine.updateSelection(13, 13, 12, 12)
        engine.delete() // "hello zorbe"
        typeWord(engine, grid, "x") // "hello zorbex"
        engine.space()
        assertEquals("zorbex", lm.correctionSuggestion("en", "zorbeq"))
    }

    @Test fun leavePreservesMidTextAfterAndExternalEmptyClear() {
        val lm = LearnedModel(File(temp.root, "leave_mid.dat"))
        var beforeText = ""
        var afterText = ""
        val splitTarget = object : KeyboardTextTarget {
            override val connected = true
            override fun before(length: Int) = beforeText.takeLast(length)
            override fun after(length: Int) = afterText.take(length)
            override fun selected() = ""
            override fun capsMode(mask: Int) = 0
            override fun commit(text: String): Boolean { beforeText += text; return true }
            override fun deleteBefore(length: Int): Boolean { beforeText = beforeText.dropLast(length); return true }
            override fun deleteCodePointsBefore(count: Int): Boolean { beforeText = beforeText.dropLast(count); return true }
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int) = true
            override fun performEditorAction(id: Int) = true
            override fun defaultEditorAction() = true
            override fun sendKey(code: Int) {}
        }
        val engine = KeyboardEngine(
            target = splitTarget,
            feedback = RecordingConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1_000L },
            learned = lm,
        )

        // Case 1: cursor sits mid-dictation when leave() runs -> fullBefore + fullAfter resolves cleanly
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        engine.insertDictation("la bocalia suena hoy", "es", aiUsedContext = true, rawAsr = "la bocalia suena hoy")
        beforeText = "la Vocalia"
        afterText = " suena hoy"
        engine.leave()
        assertEquals("Vocalia", lm.asrAliasMap()["bocalia"])

        // Case 2: field already cleared externally before leave() -> resolves against lastStableBefore
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        beforeText = ""
        afterText = ""
        engine.insertDictation("con open code hoy", "es", aiUsedContext = true, rawAsr = "con open code hoy")
        beforeText = "con OpenCode hoy"
        engine.type(".") // refreshes passive snapshot to "con OpenCode hoy."
        beforeText = "" // external clear before leave()
        engine.leave()
        assertEquals("OpenCode", lm.asrAliasMap()["open code"])
    }

    @Test fun editDistanceRejectsHighDistanceDespiteCommonPrefixOrSuffix() {
        val lm = LearnedModel(File(temp.root, "dl_guard.dat"))
        val observer = EditObserver(lm)

        // testing -> terrible: common prefix "te" (>=2), but DL = 5 > maxDist(3) -> rejected
        observer.onDeleteStarted("testing", "", "en", "s1")
        observer.onWordCommitted("terrible", "en", "s1")
        assertNull(lm.correctionSuggestion("en", "testing"))

        // walking -> talkingpoint: common suffix/prefix, DL = 6 > maxDist(3) -> rejected
        observer.onDeleteStarted("walking", "", "en", "s2")
        observer.onWordCommitted("talkingpoint", "en", "s2")
        assertNull(lm.correctionSuggestion("en", "walking"))

        // walking -> barking: DL = 2 <= maxDist(3) -> accepted
        observer.onDeleteStarted("walking", "", "en", "s3")
        observer.onWordCommitted("barking", "en", "s3")
        assertEquals("barking", lm.correctionSuggestion("en", "walking"))
    }

    @Test fun lcsAnchorsAreCaseInsensitiveAndPunctTrimIncludesTypographicChars() {
        val lm = LearnedModel(File(temp.root, "case_punct.dat"))
        val observer = EditObserver(lm)

        // Capitalizing "hola" should not break anchor alignment; typographic punctuation trims cleanly.
        observer.onDictationInserted(
            anchorBefore = "",
            hexOutput = "hola mundo bocalia… hoy",
            rawAsr = "hola mundo bocalia hoy",
            asrModelId = "m",
            language = "es",
            sessionId = "s1",
        )
        observer.resolveDictation("Hola mundo {Vocalia}- hoy’") { it in setOf("hola", "mundo", "hoy") }
        assertEquals("Vocalia", lm.asrAliasMap()["bocalia"])
        assertNull(lm.asrAliasMap()["hola"])
    }

    @Test fun resolveDictationUsesAnchorAfterTiebreakerWhenAnchorBeforeRepeats() {
        val lm = LearnedModel(File(temp.root, "tiebreak.dat"))
        val observer = EditObserver(lm)

        observer.onDictationInserted(
            anchorBefore = "ok ",
            hexOutput = "la bocalia hoy",
            rawAsr = "la bocalia hoy",
            asrModelId = "m",
            language = "es",
            sessionId = "s1",
            anchorAfter = " fin.",
        )
        // "ok " repeats later with no " fin." after it; anchorAfter selects the first occurrence.
        observer.resolveDictation("ok la Vocalia hoy fin. ok otro texto") { it in setOf("la", "hoy") }
        assertEquals("Vocalia", lm.asrAliasMap()["bocalia"])
    }
}
