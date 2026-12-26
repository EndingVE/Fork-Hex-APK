package ly.anoma.hex.keyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.File
import java.util.concurrent.Executors
import ly.anoma.hex.ai.TargetAnchor
import ly.anoma.hex.ai.TextAiAction
import ly.anoma.hex.ai.TextAiOutputCleaner
import ly.anoma.hex.ai.TextRewriteController
import ly.anoma.hex.productivity.SnippetStore
import ly.anoma.hex.speech.CompletionOutcome
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.Suggestion
import ly.anoma.hex.typing.TypingConfig
import ly.anoma.hex.typing.TypingModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WritingErgonomicsTest {
    @get:Rule val temp = TemporaryFolder()

    private class BufferTarget(
        initialText: String = "",
        initialSelStart: Int = initialText.length,
        initialSelEnd: Int = initialText.length,
    ) : KeyboardTextTarget {
        val buf = StringBuilder(initialText)
        var selStart: Int = initialSelStart
        var selEnd: Int = initialSelEnd
        var failCommit = false
        var failCommitAfterDelete = false
        var deletedBeforeWithCodePoints = false
        var deletedAfterCount = 0
        private var deleteCount = 0

        override val connected = true

        override fun before(length: Int): String {
            if (length <= 0) return ""
            val lo = minOf(selStart, selEnd).coerceIn(0, buf.length)
            return buf.substring((lo - length).coerceAtLeast(0), lo)
        }

        override fun after(length: Int): String {
            if (length <= 0) return ""
            val hi = maxOf(selStart, selEnd).coerceIn(0, buf.length)
            return buf.substring(hi, (hi + length).coerceAtMost(buf.length))
        }

        override fun selected(): String {
            if (selStart == selEnd) return ""
            val lo = minOf(selStart, selEnd).coerceIn(0, buf.length)
            val hi = maxOf(selStart, selEnd).coerceIn(0, buf.length)
            return buf.substring(lo, hi)
        }

        override fun capsMode(mask: Int) = 0

        override fun commit(text: String): Boolean {
            if (failCommit || (failCommitAfterDelete && deleteCount > 0)) {
                failCommitAfterDelete = false
                return false
            }
            val lo = minOf(selStart, selEnd).coerceIn(0, buf.length)
            val hi = maxOf(selStart, selEnd).coerceIn(0, buf.length)
            buf.replace(lo, hi, text)
            val caret = lo + text.length
            selStart = caret
            selEnd = caret
            return true
        }

        override fun deleteBefore(length: Int): Boolean {
            if (length <= 0) return true
            deleteCount++
            val lo = minOf(selStart, selEnd).coerceIn(0, buf.length)
            val from = (lo - length).coerceAtLeast(0)
            buf.delete(from, lo)
            selStart = from
            selEnd = from
            return true
        }

        override fun deleteAfter(length: Int): Boolean {
            if (length <= 0) return true
            deletedAfterCount += length
            val hi = maxOf(selStart, selEnd).coerceIn(0, buf.length)
            val to = (hi + length).coerceAtMost(buf.length)
            buf.delete(hi, to)
            return true
        }

        override fun deleteCodePointsBefore(count: Int): Boolean {
            if (count <= 0) return true
            deletedBeforeWithCodePoints = true
            deleteCount++
            val lo = minOf(selStart, selEnd).coerceIn(0, buf.length)
            var pos = lo
            var rem = count
            while (rem > 0 && pos > 0) {
                val cp = Character.codePointBefore(buf, pos)
                pos -= Character.charCount(cp)
                rem--
            }
            buf.delete(pos, lo)
            selStart = pos
            selEnd = pos
            return true
        }

        override fun deleteCodePointsAfter(count: Int): Boolean {
            if (count <= 0) return true
            val hi = maxOf(selStart, selEnd).coerceIn(0, buf.length)
            var pos = hi
            var rem = count
            while (rem > 0 && pos < buf.length) {
                val cp = Character.codePointAt(buf, pos)
                pos += Character.charCount(cp)
                rem--
            }
            deletedAfterCount += pos - hi
            buf.delete(hi, pos)
            return true
        }

        override fun beginBatch() {}
        override fun endBatch() {}

        override fun setSelection(start: Int, end: Int): Boolean {
            selStart = start.coerceIn(0, buf.length)
            selEnd = end.coerceIn(0, buf.length)
            return true
        }

        override fun performEditorAction(id: Int) = true
        override fun defaultEditorAction() = true
        override fun sendKey(code: Int) {}
    }

    private class TrackConfig : TypingConfig {
        override val autoCapitalize = false
        override val autocorrect = true
        override val suggestSwearWords = false
        override val spatial = true
        override val glideTyping = true
        override val learnFromTyping = false
        val undonePairs = ArrayList<Triple<String, String, String>>()
        override fun blocked(language: String, original: String, replacement: String) = false
        override fun undo(language: String, original: String, replacement: String) {
            undonePairs.add(Triple(language, original, replacement))
        }
    }

    private fun model(code: String): TypingModel {
        val f = File("src/main/assets/typing/$code.hextm")
        return TypingModel.file(if (f.exists()) f else File("src/main/assets/typing/en.hextm"), if (f.exists()) code else "en")
    }

    private fun tapWord(engine: KeyboardEngine, grid: KeyGrid, word: String) {
        for (c in word) {
            val pt = grid.centres.getValue(c.lowercaseChar())
            engine.letter(c.toString(), pt.x, pt.y, grid)
        }
    }

    @Test fun punctuationAutocorrectPreservesUndoAndRestoresOriginalOnDelete() {
        val target = BufferTarget()
        val config = TrackConfig()
        val engine = KeyboardEngine(
            target = target,
            feedback = config,
            layoutLanguage = { Spoken.English },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("en")
        tapWord(engine, grid, "teh")
        engine.type(",")
        assertEquals("the,", target.buf.toString())

        engine.delete()
        assertEquals("teh", target.buf.toString())
        assertTrue(config.undonePairs.any { it.second == "teh" && it.third == "the" })
    }

    @Test fun textUndoStackHandlesDeleteSlideSnippetDictationAndRedo() {
        val snippets = SnippetStore(File(temp.root, "snippets.tsv"))
        snippets.put("sig", "Best regards", "Sig")
        val target = BufferTarget("uno dos tres")
        var lastChip: UndoChip? = null
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            snippetStore = snippets,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
            override fun undoChip(chip: UndoChip?) { lastChip = chip }
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        // DeleteSlide -> chip -> undo -> redo
        val slide = engine.deleteSlide()!!
        slide.select(2)
        target.selStart = target.buf.length - "dos tres".length
        target.selEnd = target.buf.length
        engine.deleteSelection()
        assertEquals("uno ", target.buf.toString())
        assertEquals(2, lastChip?.wordCount)
        assertTrue(engine.undoLast())
        assertEquals("uno dos tres", target.buf.toString())
        assertNull(lastChip)
        engine.editRedo()
        assertEquals("uno ", target.buf.toString())

        // Dictation -> editUndo -> editRedo
        engine.insertDictation("Hola mundo", "es", aiUsedBeforeCursor = true)
        assertEquals("uno Hola mundo", target.buf.toString())
        engine.editUndo()
        assertEquals("uno ", target.buf.toString())
        engine.editRedo()
        assertEquals("uno Hola mundo", target.buf.toString())

        // Snippet -> editUndo -> editRedo
        for (c in " ;sig") engine.type(c.toString())
        engine.space()
        assertEquals("uno Hola mundo Best regards ", target.buf.toString())
        engine.editUndo()
        assertEquals("uno Hola mundo ;sig", target.buf.toString())
        engine.editRedo()
        assertEquals("uno Hola mundo Best regards ", target.buf.toString())
    }

    @Test fun transactionalAiReplacementHandlesAnchorRollbackSurrogatesAndWhitespace() {
        val target = BufferTarget("  hola 😀 mundo  ")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            packageName = "com.example.app"
            fieldId = 42
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        val extracted = engine.extractAiTarget()!!
        assertEquals("  ", extracted.leadingWhitespace)
        assertEquals("  ", extracted.trailingWhitespace)
        assertEquals("hola 😀 mundo", extracted.text)

        // Anchor mismatch aborts without mutating buffer
        val wrongAnchor = extracted.copy(anchor = TargetAnchor(sessionId = 999L, packageName = "com.other", fieldId = 1))
        assertFalse(engine.applyAiTextReplacement(wrongAnchor, "Hola 😀 planeta"))
        assertEquals("  hola 😀 mundo  ", target.buf.toString())

        // deleteBefore succeeds, commit fails -> immediate rollback restores originalSpan
        target.failCommitAfterDelete = true
        assertFalse(engine.applyAiTextReplacement(extracted, "Hola 😀 planeta"))
        assertEquals("  hola 😀 mundo  ", target.buf.toString())
        assertTrue(target.deletedBeforeWithCodePoints)

        // Valid transactional replacement preserves leading/trailing whitespace
        assertTrue(engine.applyAiTextReplacement(extracted, "Hola 😀 planeta"))
        assertEquals("  Hola 😀 planeta  ", target.buf.toString())

        // Cursor in middle handles afterCursor cleanly
        target.setSelection(4, 4)
        engine.updateSelection(target.buf.length, target.buf.length, 4, 4)
        val mid = engine.extractAiTarget()!!
        assertTrue(mid.hasAfterCursor)
        assertTrue(mid.deleteAfterCount > 0)
        assertTrue(engine.applyAiTextReplacement(mid, "Buenos 😀 dias"))
        assertEquals("  Buenos 😀 dias  ", target.buf.toString())
        assertTrue(target.deletedAfterCount > 0)
    }

    @Test fun failedUndoAiTextReplacementPreservesControllerUndoSnapshot() {
        val controller = TextRewriteController(
            completeFn = { _, _, _, _, _ -> CompletionOutcome.Ok("Texto pulido") },
            executor = Executors.newSingleThreadExecutor(),
            mainPost = Runnable::run,
        )
        val target = BufferTarget("texto original")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        val extracted = engine.extractAiTarget()!!
        controller.rewrite(
            target = extracted,
            action = ly.anoma.hex.ai.TextAiAction.Polish,
            allowCloud = true,
            secure = false,
            previewMode = ly.anoma.hex.ai.AiPreviewMode.Direct,
            onApply = { replacement, t -> engine.applyAiTextReplacement(t, replacement) },
        )
        Thread.sleep(200)
        val snap = controller.peekUndo()
        assertNotNull(snap)
        // Simulate buffer edited externally so undoAiTextReplacement returns false
        target.buf.append(" extra")
        target.setSelection(target.buf.length, target.buf.length)
        assertFalse(engine.undoAiTextReplacement(snap!!))
        // Snapshot stays on stack because commitUndoPop was NOT called!
        assertNotNull(controller.peekUndo())
    }

    @Test fun shiftCaseCyclingOnSelectionCyclesLowerTitleUpperLower() {
        val target = BufferTarget("hola mundo", initialSelStart = 0, initialSelEnd = 10)
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = 0
            initialSelEnd = 10
        })
        engine.configureTyping()

        engine.shiftDown()
        engine.shiftUp()
        assertEquals("Hola Mundo", target.buf.toString())
        assertEquals("Hola Mundo", target.selected())

        engine.shiftDown()
        engine.shiftUp()
        assertEquals("HOLA MUNDO", target.buf.toString())
        assertEquals("HOLA MUNDO", target.selected())

        engine.shiftDown()
        engine.shiftUp()
        assertEquals("hola mundo", target.buf.toString())
        assertEquals("hola mundo", target.selected())
    }

    @Test fun composingReattachOnTapOffersCorrectionsForCommittedWord() {
        val target = BufferTarget("hola teh")
        var lastSlots: List<Suggestion> = emptyList()
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.English },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) { lastSlots = slots }
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = 0
            initialSelEnd = 0
        })
        engine.configureTyping()

        target.setSelection(8, 8)
        engine.updateSelection(0, 0, 8, 8)
        assertTrue("Expected suggestions for reattached word 'teh', got $lastSlots", lastSlots.isNotEmpty())
    }

    @Test fun snippetAutoExpansionResolvesPlaceholdersAndOneBackspaceRestoresTrigger() {
        val snippets = SnippetStore(File(temp.root, "snippets_auto.tsv"))
        snippets.put("mt", "Date {date} | {cursor}end", "Meeting")
        val fixedNow = 1704110400000L // 2024-01-01T12:00:00Z
        val expectedDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(fixedNow))
        val target = BufferTarget("hello ")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.English },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            snippetStore = snippets,
            autoExpandSnippets = { true },
            wallClock = { fixedNow },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        for (c in ";mt") {
            engine.type(c.toString())
            target.selStart = target.buf.length
            target.selEnd = target.buf.length
        }
        engine.space()
        val expanded = target.buf.toString()
        assertTrue("Expected resolved date '$expectedDate' in '$expanded'", expanded.contains(expectedDate))
        assertFalse(expanded.contains("{cursor}"))
        assertTrue(expanded.endsWith("end"))
        // Cursor positioned right before "end"
        assertEquals("end", target.after(3))

        // 1 Backspace restores original ";mt"
        engine.delete()
        assertEquals("hello ;mt", target.buf.toString())
    }

    @Test fun autoSpaceAnchorConsumesPhantomSpaceBeforeClauseMark() {
        val target = BufferTarget()
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.English },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("en")
        tapWord(engine, grid, "teh")
        engine.space()
        assertEquals("the ", target.buf.toString())

        engine.type(",")
        assertEquals("the,", target.buf.toString())
    }

    @Test fun allowCloudRewriteExcludesUriEmailNumberPhoneAndSensitiveAutofillHints() {
        val target = BufferTarget()
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )

        val blockedTypes = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
        )
        for (inputType in blockedTypes) {
            engine.startInput(EditorInfo().apply { this.inputType = inputType })
            assertFalse("Expected allowCloudRewrite=false for inputType=$inputType", engine.allowCloudRewrite)
        }

        engine.startInput(
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT },
            autofillHints = arrayOf("creditCardNumber"),
        )
        assertFalse("Expected allowCloudRewrite=false for sensitive autofillHints", engine.allowCloudRewrite)

        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
        })
        assertTrue(engine.allowCloudRewrite)
    }

    @Test fun asyncUpdateSelectionMatchingExpectedCaretDoesNotFireTextActivity() {
        var activityCount = 0
        val target = BufferTarget("Hola")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            onTextActivity = { activityCount++ },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        // insertDictation returns exact inserted string with leading space and continuing case.
        val inserted = engine.insertDictation("Mundo", "es", aiUsedBeforeCursor = true)
        assertEquals(" Mundo", inserted)
        assertEquals("Hola Mundo", target.buf.toString())
        assertEquals(0, activityCount)

        // Matching async selection IPC must NOT fire onTextActivity.
        engine.updateSelection(4, 4, target.buf.length, target.buf.length)
        assertEquals(0, activityCount)

        // Non-matching selection IPC MUST fire onTextActivity.
        engine.updateSelection(target.buf.length, target.buf.length, 2, 2)
        assertEquals(1, activityCount)

        // Restore cursor and test applyAiTextReplacement + undoAiTextReplacement.
        target.setSelection(target.buf.length, target.buf.length)
        engine.updateSelection(2, 2, target.buf.length, target.buf.length)
        activityCount = 0

        val extracted = engine.extractAiTarget()!!
        val oldLen = target.buf.length
        assertTrue(engine.applyAiTextReplacement(extracted, "Hola universo"))
        val newLen = target.buf.length
        engine.updateSelection(oldLen, oldLen, newLen, newLen)
        assertEquals("Matching selection after applyAiTextReplacement must not fire activity", 0, activityCount)

        assertTrue(
            engine.undoAiTextReplacement(
                TextRewriteController.UndoSnapshot(
                    originalText = extracted.text,
                    replacedText = "Hola universo",
                    leadingWhitespace = extracted.leadingWhitespace,
                    trailingWhitespace = extracted.trailingWhitespace,
                    isSelection = false,
                ),
            ),
        )
        engine.updateSelection(newLen, newLen, target.buf.length, target.buf.length)
        assertEquals("Matching selection after undoAiTextReplacement must not fire activity", 0, activityCount)

        // Failed commit returns empty string.
        target.failCommit = true
        assertEquals("", engine.insertDictation("nope", "es", aiUsedBeforeCursor = true))
    }

    @Test fun nestedWithOwnMutationPreventsActivityDuringSnippetCursorMove() {
        var activityCount = 0
        val snippets = SnippetStore(File(temp.root, "snippets_nested.tsv"))
        snippets.put("tag", "<a>{cursor}</a>", "Tag")
        lateinit var engine: KeyboardEngine
        val target = object : KeyboardTextTarget {
            val buf = StringBuilder("hi ")
            var selStart = buf.length
            var selEnd = buf.length
            override val connected = true
            override fun before(length: Int) = buf.substring((selStart - length).coerceAtLeast(0), selStart)
            override fun after(length: Int) = buf.substring(selEnd, (selEnd + length).coerceAtMost(buf.length))
            override fun selected() = if (selStart == selEnd) "" else buf.substring(selStart, selEnd)
            override fun capsMode(mask: Int) = 0
            override fun commit(text: String): Boolean {
                buf.replace(selStart, selEnd, text)
                val c = selStart + text.length
                selStart = c
                selEnd = c
                return true
            }
            override fun deleteBefore(length: Int): Boolean {
                val from = (selStart - length).coerceAtLeast(0)
                buf.delete(from, selStart)
                selStart = from
                selEnd = from
                return true
            }
            override fun deleteCodePointsBefore(count: Int) = deleteBefore(count)
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int): Boolean {
                val oldS = selStart
                val oldE = selEnd
                selStart = start.coerceIn(0, buf.length)
                selEnd = end.coerceIn(0, buf.length)
                // Simulate synchronous selection callback inside expandSnippet's outer withOwnMutation.
                engine.updateSelection(oldS, oldE, selStart, selEnd)
                return true
            }
            override fun performEditorAction(id: Int) = true
            override fun defaultEditorAction() = true
            override fun sendKey(code: Int) {}
        }
        engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.English },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            snippetStore = snippets,
            autoExpandSnippets = { true },
            onTextActivity = { activityCount++ },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        for (c in ";tag") engine.type(c.toString())
        assertEquals("hi <a></a>", run {
            activityCount = 0
            engine.space()
            target.buf.toString()
        })
        assertEquals("</a>", target.after(4))
        // Exactly 1 notification from space()'s outer commit, NOT 2 from setSelection inside nested withOwnMutation.
        assertEquals(1, activityCount)
    }

    @Test fun insertDictationReturnsExactCommittedStringWithContinuingAndSpaces() {
        val target = BufferTarget("Yo digo")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        // Mid-sentence after word without trailing space -> leading space + continuing lowercasing if known.
        val exact = engine.insertDictation("Que bueno", "es", aiUsedBeforeCursor = false)
        assertTrue("Expected leading space in '$exact'", exact.startsWith(" "))
        assertTrue("Buffer must end with exact returned string '$exact'", target.buf.toString().endsWith(exact))
        assertEquals("Yo digo$exact", target.buf.toString())

        // Insert between adjacent letters -> both leading and trailing spaces preserved in returned exact string.
        val midTarget = BufferTarget("holamundo", initialSelStart = 4, initialSelEnd = 4)
        val midEngine = KeyboardEngine(
            target = midTarget,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        midEngine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        midEngine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = 4
            initialSelEnd = 4
        })
        midEngine.configureTyping()

        val midExact = midEngine.insertDictation("buen", "es", aiUsedBeforeCursor = true)
        assertEquals(" buen ", midExact)
        assertEquals("hola buen mundo", midTarget.buf.toString())
    }

    @Test fun replaceAndUndoLastDictationSyncExpectedCaretAndUndoStack() {
        var activityCount = 0
        val target = BufferTarget("Hola")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            onTextActivity = { activityCount++ },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        val exact = engine.insertDictation("Mundo", "es", aiUsedBeforeCursor = true)
        assertEquals(" Mundo", exact)
        assertEquals(1, engine.undoStack.size)

        assertTrue(engine.replaceLastDictation(exact, " planeta"))
        assertEquals("Hola planeta", target.buf.toString())
        engine.updateSelection(10, 10, target.buf.length, target.buf.length)
        assertEquals(0, activityCount)

        assertTrue(engine.undoLastDictation(" planeta"))
        assertEquals("Hola", target.buf.toString())
        assertEquals("Matching UndoKind.Dictation entry must be popped", 0, engine.undoStack.size)
        engine.updateSelection(12, 12, target.buf.length, target.buf.length)
        assertEquals(0, activityCount)
    }

    private fun intField(instance: Any, name: String): Int {
        val f = instance.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.getInt(instance)
    }

    private fun wordLangPrior(engine: KeyboardEngine): Double {
        val wordField = engine.javaClass.getDeclaredField("word")
        wordField.isAccessible = true
        val word = checkNotNull(wordField.get(engine)) { "Engine word must be initialized" }
        val priorField = word.javaClass.getDeclaredField("langPrior")
        priorField.isAccessible = true
        return priorField.getDouble(word)
    }

    @Test fun flowConfirmsLanguageOnceAndDoesNotMutateLangPriorOnFailedCommit() {
        val target = BufferTarget()
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            secondaryLanguage = { "en" },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = 0
            initialSelEnd = 0
        })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("es")
        val points = "hola".map { grid.centres.getValue(it) }

        // Failed commit must NOT mutate w.langPrior.
        target.failCommit = true
        engine.flow(points, grid)
        assertEquals("", target.buf.toString())
        assertEquals(0.0, wordLangPrior(engine), 1e-6)

        // Successful commit updates w.langPrior by exactly +-0.5 (single confirmLanguage call inside decode).
        target.failCommit = false
        engine.flow(points, grid)
        assertTrue("Expected non-empty flow commit", target.buf.isNotEmpty())
        assertEquals(
            "Expected single confirmLanguage delta of 0.5, not double 1.0",
            0.5,
            kotlin.math.abs(wordLangPrior(engine)),
            1e-6,
        )
    }

    @Test fun dictationInsertAndUndoHandleSyncUpdateSelectionWithoutDoubleCountingCaret() {
        lateinit var engine: KeyboardEngine
        val target = object : KeyboardTextTarget {
            val buf = StringBuilder("Hola")
            var selStart = buf.length
            var selEnd = buf.length
            override val connected = true
            override fun before(length: Int) = buf.substring((selStart - length).coerceAtLeast(0), selStart)
            override fun after(length: Int) = buf.substring(selEnd, (selEnd + length).coerceAtMost(buf.length))
            override fun selected() = if (selStart == selEnd) "" else buf.substring(selStart, selEnd)
            override fun capsMode(mask: Int) = 0
            override fun commit(text: String): Boolean {
                val oldS = selStart
                val oldE = selEnd
                buf.replace(minOf(selStart, selEnd), maxOf(selStart, selEnd), text)
                val caret = minOf(oldS, oldE) + text.length
                selStart = caret
                selEnd = caret
                engine.updateSelection(oldS, oldE, selStart, selEnd)
                return true
            }
            override fun deleteBefore(length: Int): Boolean {
                val oldS = selStart
                val oldE = selEnd
                val from = (minOf(selStart, selEnd) - length).coerceAtLeast(0)
                buf.delete(from, minOf(oldS, oldE))
                selStart = from
                selEnd = from
                engine.updateSelection(oldS, oldE, selStart, selEnd)
                return true
            }
            override fun deleteCodePointsBefore(count: Int) = deleteBefore(count)
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int): Boolean {
                val oldS = selStart
                val oldE = selEnd
                selStart = start.coerceIn(0, buf.length)
                selEnd = end.coerceIn(0, buf.length)
                engine.updateSelection(oldS, oldE, selStart, selEnd)
                return true
            }
            override fun performEditorAction(id: Int) = true
            override fun defaultEditorAction() = true
            override fun sendKey(code: Int) {}
        }
        engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        val inserted = engine.insertDictation("Mundo", "es", aiUsedBeforeCursor = true)
        assertEquals(" Mundo", inserted)
        assertEquals("Hola Mundo", target.buf.toString())
        assertEquals(target.buf.length, intField(engine, "selStart"))
        assertEquals(target.buf.length, intField(engine, "selEnd"))

        engine.editUndo()
        assertEquals("Hola", target.buf.toString())
        assertEquals(target.buf.length, intField(engine, "selStart"))
        assertEquals(target.buf.length, intField(engine, "selEnd"))
    }

    @Test fun expectedCaretIsConsumedOnMatchingUpdateSelection() {
        var activityCount = 0
        val target = BufferTarget("Hola")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            onTextActivity = { activityCount++ },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        engine.insertDictation("Mundo", "es", aiUsedBeforeCursor = true)
        assertEquals(10, intField(engine, "expectedCaret"))

        // First matching IPC consumes expectedCaret and suppresses onTextActivity.
        engine.updateSelection(4, 4, 10, 10)
        assertEquals(0, activityCount)
        assertEquals(-1, intField(engine, "expectedCaret"))

        // Moving away and back to offset 10 must now fire onTextActivity each time.
        engine.updateSelection(10, 10, 2, 2)
        assertEquals(1, activityCount)
        engine.updateSelection(2, 2, 10, 10)
        assertEquals(2, activityCount)
    }

    @Test fun bilingualPairControlsAiLanguageAndPreservesEnglishOnce() {
        val surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }

        val bilingual = KeyboardEngine(
            target = BufferTarget(),
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            secondaryLanguage = { "en" },
        ).apply {
            this.surface = surface
            startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
            configureTyping()
        }
        assertNotNull(bilingual.activeBilingualPair)
        assertEquals("es" to "en", bilingual.activeBilingualPair)

        val monolingual = KeyboardEngine(
            target = BufferTarget(),
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
            secondaryLanguage = { null },
        ).apply {
            this.surface = surface
            startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
            configureTyping()
        }
        assertNull(monolingual.activeBilingualPair)

        val original = "Call me once you finish."
        val rewritten = "Please call me when you finish."
        val bilingualLang = if (bilingual.activeBilingualPair != null) null else "es"
        val monolingualLang = if (monolingual.activeBilingualPair != null) null else "es"
        assertEquals(
            rewritten,
            TextAiOutputCleaner.clean(rewritten, original, TextAiAction.Polish, language = bilingualLang),
        )
        assertNull(
            TextAiOutputCleaner.clean(rewritten, original, TextAiAction.Polish, language = monolingualLang),
        )
    }

    @Test fun flowSkipsLeadingSpaceAfterSpanishOpenersAndRespectsManualShift() {
        val target = BufferTarget("¿")
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        engine.shiftDown()
        engine.shiftUp()
        val grid = EmailSuggestionsTest.grid("es")
        val points = "hola".map { grid.centres.getValue(it) }
        engine.flow(points, grid)
        val out = target.buf.toString()
        assertFalse("Did not expect leading space after '¿' in '$out'", out.startsWith("¿ "))
        assertTrue("Expected manual Shift to capitalize flow output in '$out'", out.length > 1 && out[1].isUpperCase())
        assertEquals(out.length, intField(engine, "selStart"))
        assertEquals(out.length, intField(engine, "selEnd"))
        assertEquals(out.length, intField(engine, "expectedCaret"))
    }

    @Test fun undoChipClearsOnTypingAndDeleteSlideValidatesAnchorBeforeRestore() {
        val target = BufferTarget("uno dos tres")
        var lastChip: UndoChip? = null
        val engine = KeyboardEngine(
            target = target,
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
            override fun undoChip(chip: UndoChip?) { lastChip = chip }
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        engine.deleteSlide()!!.select(2)
        target.selStart = target.buf.length - "dos tres".length
        target.selEnd = target.buf.length
        engine.deleteSelection()
        assertEquals("uno ", target.buf.toString())
        assertNotNull(lastChip)

        // Typing any character clears the stale undo chip.
        engine.type("x")
        assertNull(lastChip)

        // Anchor mismatch prevents DeleteSlide undo from pasting deleted text in the wrong place.
        assertFalse(engine.undoLast())
        assertEquals("uno x", target.buf.toString())
    }

    @Test fun doubleSpaceAndAutoCapsRulesHandleOpenersAndAbbreviations() {
        var now = 1000L
        var capsModeReturn = 0
        val target = object : KeyboardTextTarget {
            val buf = StringBuilder("hola")
            var selStart = buf.length
            var selEnd = buf.length
            override val connected = true
            override fun before(length: Int) = buf.substring((selStart - length).coerceAtLeast(0), selStart)
            override fun after(length: Int) = buf.substring(selEnd, (selEnd + length).coerceAtMost(buf.length))
            override fun selected() = ""
            override fun capsMode(mask: Int) = capsModeReturn
            override fun commit(text: String): Boolean {
                buf.replace(selStart, selEnd, text)
                val c = selStart + text.length
                selStart = c
                selEnd = c
                return true
            }
            override fun deleteBefore(length: Int): Boolean {
                val from = (selStart - length).coerceAtLeast(0)
                buf.delete(from, selStart)
                selStart = from
                selEnd = from
                return true
            }
            override fun deleteCodePointsBefore(count: Int) = deleteBefore(count)
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int): Boolean {
                selStart = start.coerceIn(0, buf.length)
                selEnd = end.coerceIn(0, buf.length)
                return true
            }
            override fun performEditorAction(id: Int) = true
            override fun defaultEditorAction() = true
            override fun sendKey(code: Int) {}
        }
        val config = object : TypingConfig {
            override val autoCapitalize = true
            override val autocorrect = false
            override val suggestSwearWords = false
            override val spatial = true
            override val glideTyping = true
            override val learnFromTyping = false
            override fun blocked(language: String, original: String, replacement: String) = false
            override fun undo(language: String, original: String, replacement: String) {}
        }
        val engine = KeyboardEngine(
            target = target,
            feedback = config,
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { now },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            initialSelStart = target.buf.length
            initialSelEnd = target.buf.length
        })
        engine.configureTyping()

        // DoubleSpace -> 1 Backspace restores single space.
        engine.space()
        now += 150L
        engine.space()
        assertEquals("hola. ", target.buf.toString())
        engine.delete()
        assertEquals("hola ", target.buf.toString())

        // Opener after sentence end keeps auto-caps active even if editor capsMode returns 0.
        target.buf.setLength(0)
        target.buf.append("Hola. ")
        target.selStart = target.buf.length
        target.selEnd = target.buf.length
        capsModeReturn = 0
        engine.type("¿")
        assertTrue("Expected auto-caps after sentence-ending '. ¿'", engine.uppercase)

        // Known abbreviation suppresses auto-caps even when editor capsMode returns non-zero.
        target.buf.setLength(0)
        target.buf.append("Hable con el Dr.")
        target.selStart = target.buf.length
        target.selEnd = target.buf.length
        capsModeReturn = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        engine.space()
        assertFalse("Expected auto-caps suppressed after 'Dr. '", engine.uppercase)
    }

    @Test fun isCommonWordFallsBackToSpokenTextWhenModelNotLoaded() {
        val engine = KeyboardEngine(
            target = BufferTarget(),
            feedback = TrackConfig(),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
        )
        assertTrue(engine.isCommonWord("en", "The"))
        assertFalse(engine.isCommonWord("en", "Xyzzyqwert"))
    }

    @Test fun undoAutocorrectDoesNotReCorrectOnFirstSpaceAndOpenerAfterNewlineCapitalizes() {
        val target = BufferTarget()
        val config = TrackConfig()
        val engine = KeyboardEngine(
            target = target,
            feedback = config,
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("es")
        tapWord(engine, grid, "tambien")
        engine.space()
        assertEquals("también ", target.buf.toString())

        engine.delete()
        assertEquals("tambien", target.buf.toString())

        engine.space()
        assertEquals("tambien ", target.buf.toString())

        val capTarget = BufferTarget("Hola\n")
        val capConfig = object : TypingConfig {
            override val autoCapitalize = true
            override val autocorrect = false
            override val suggestSwearWords = false
            override val spatial = true
            override val glideTyping = true
            override val learnFromTyping = false
            override fun blocked(language: String, original: String, replacement: String) = false
            override fun undo(language: String, original: String, replacement: String) {}
        }
        val capEngine = KeyboardEngine(
            target = capTarget,
            feedback = capConfig,
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        capEngine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        capEngine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            initialSelStart = capTarget.buf.length
            initialSelEnd = capTarget.buf.length
        })
        capEngine.configureTyping()
        capEngine.type("¿")
        assertTrue("Expected auto-caps after newline + '¿'", capEngine.uppercase)
    }

    @Test fun undoAutocorrectPreservesExpectedCaretAcrossAsyncSelectionCallbacks() {
        val target = BufferTarget()
        val config = TrackConfig()
        val engine = KeyboardEngine(
            target = target,
            feedback = config,
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(model(it)) },
            clock = { 1000L },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = 0
            initialSelEnd = 0
        })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("es")
        tapWord(engine, grid, "tambien")
        engine.space()
        assertEquals("también ", target.buf.toString())

        engine.updateSelection(7, 7, 8, 8)

        engine.delete()
        assertEquals("tambien", target.buf.toString())

        engine.updateSelection(8, 8, 7, 7)

        engine.space()
        assertEquals("tambien ", target.buf.toString())
    }
}
