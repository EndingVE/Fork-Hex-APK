package ly.anoma.hex.keyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.File
import ly.anoma.hex.R
import ly.anoma.hex.ai.TextRewriteController
import ly.anoma.hex.productivity.SnippetStore
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.Suggestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlagshipIntegrationTest {
    @get:Rule val temp = TemporaryFolder()

    private class EditorFakeTarget(
        initialText: String = "",
        initialSelection: String = "",
    ) : KeyboardTextTarget {
        val buffer = StringBuilder(initialText)
        var selectedText: String = initialSelection
        var batchDepth = 0
        var maxBatchDepth = 0

        override val connected = true
        override fun before(length: Int): String = buffer.toString().takeLast(length)
        override fun after(length: Int): String = ""
        override fun selected(): String = selectedText
        override fun capsMode(mask: Int): Int = 0

        override fun commit(text: String): Boolean {
            if (selectedText.isNotEmpty()) {
                selectedText = ""
            }
            buffer.append(text)
            return true
        }

        override fun deleteBefore(length: Int): Boolean {
            if (length <= 0) return true
            val drop = minOf(length, buffer.length)
            buffer.delete(buffer.length - drop, buffer.length)
            return true
        }

        override fun deleteCodePointsBefore(count: Int): Boolean = deleteBefore(count)

        override fun beginBatch() {
            batchDepth++
            if (batchDepth > maxBatchDepth) maxBatchDepth = batchDepth
        }

        override fun endBatch() {
            if (batchDepth > 0) batchDepth--
        }

        override fun setSelection(start: Int, end: Int): Boolean = true
        override fun performEditorAction(id: Int): Boolean = true
        override fun defaultEditorAction(): Boolean = true
        override fun sendKey(code: Int) {}
    }

    private fun buildEngine(
        target: KeyboardTextTarget,
        learned: LearnedModel,
        snippetStore: SnippetStore,
        onTextActivity: (() -> Unit)? = null,
        onSuggestions: (List<Suggestion>) -> Unit,
    ): KeyboardEngine {
        val engine = KeyboardEngine(
            target = target,
            feedback = EmailSuggestionsTest.FakeConfig(learnFromTyping = false),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1000L },
            learned = learned,
            snippetStore = snippetStore,
            onTextActivity = onTextActivity,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {
                onSuggestions(slots)
            }
        }
        return engine
    }

    @Test fun snippetExpansionReplacesExactTriggerAtomicallyAndRespectsSecureFields() {
        val learned = LearnedModel(File(temp.root, "learned.bin"))
        learned.putQuickData("Correo", "stefano@anoma.ly")
        val snippets = SnippetStore(File(temp.root, "snippets.tsv"))
        snippets.put("dir", "Av. Principal 123", "Dirección")

        val target = EditorFakeTarget("hola ")
        var shown = emptyList<Suggestion>()
        val engine = buildEngine(target, learned, snippets) { shown = it }

        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        for (ch in ";dir") engine.type(ch.toString())
        assertEquals(listOf("Av. Principal 123"), shown.map { it.text })
        engine.pickSuggestion("Av. Principal 123")
        assertEquals("hola Av. Principal 123", target.buffer.toString())
        assertTrue(target.maxBatchDepth >= 1)
        assertEquals(0, target.batchDepth)

        target.buffer.append(" mi ")
        for (ch in ";correo") engine.type(ch.toString())
        assertEquals(listOf("stefano@anoma.ly"), shown.map { it.text })
        engine.pickSuggestion("stefano@anoma.ly")
        assertEquals("hola Av. Principal 123 mi stefano@anoma.ly", target.buffer.toString())

        // Secure password field: never matches or expands snippets.
        val secureTarget = EditorFakeTarget("secret ")
        var secureShown = emptyList<Suggestion>()
        val secureEngine = buildEngine(secureTarget, learned, snippets) { secureShown = it }
        secureEngine.startInput(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            },
        )
        secureEngine.configureTyping()
        for (ch in ";dir") secureEngine.type(ch.toString())
        assertTrue(secureShown.isEmpty())
        secureEngine.pickSuggestion("Av. Principal 123")
        assertEquals("secret ;dir", secureTarget.buffer.toString())
    }

    @Test fun aiReplacementAndOneTapUndoRestoreSelectionAndParagraph() {
        val learned = LearnedModel(File(temp.root, "learned2.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets2.tsv"))

        // 1) Selection replacement + undo
        val selTarget = EditorFakeTarget(initialText = "Hola ", initialSelection = "mundo cruel")
        val selEngine = buildEngine(selTarget, learned, snippets) {}
        selEngine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        selEngine.configureTyping()

        val extractedSel = selEngine.extractAiTarget()
        assertNotNull(extractedSel)
        assertTrue(extractedSel!!.isSelection)
        assertEquals("mundo cruel", extractedSel.text)

        assertTrue(selEngine.applyAiTextReplacement(extractedSel, "mundo amable"))
        assertEquals("Hola mundo amable", selTarget.buffer.toString())
        assertEquals("", selTarget.selectedText)

        assertTrue(
            selEngine.undoAiTextReplacement(
                TextRewriteController.UndoSnapshot(
                    originalText = "mundo cruel",
                    replacedText = "mundo amable",
                    isSelection = true,
                ),
            ),
        )
        assertEquals("Hola mundo cruel", selTarget.buffer.toString())

        // 2) Paragraph before cursor (with trailing space) + undo
        val paraTarget = EditorFakeTarget(initialText = "linea uno\nesto es una prueba ")
        val paraEngine = buildEngine(paraTarget, learned, snippets) {}
        paraEngine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        paraEngine.configureTyping()

        val extractedPara = paraEngine.extractAiTarget()
        assertNotNull(extractedPara)
        assertFalse(extractedPara!!.isSelection)
        assertEquals("esto es una prueba", extractedPara.text)
        assertEquals(" ", extractedPara.trailingWhitespace)

        assertTrue(paraEngine.applyAiTextReplacement(extractedPara, "Esto es una prueba."))
        assertEquals("linea uno\nEsto es una prueba. ", paraTarget.buffer.toString())

        assertTrue(
            paraEngine.undoAiTextReplacement(
                TextRewriteController.UndoSnapshot(
                    originalText = "esto es una prueba",
                    replacedText = "Esto es una prueba.",
                    isSelection = false,
                ),
            ),
        )
        assertEquals("linea uno\nesto es una prueba ", paraTarget.buffer.toString())

        // 3) Secure field blocks extraction and replacement
        val secureTarget = EditorFakeTarget(initialText = "texto secreto aqui")
        val secureEngine = buildEngine(secureTarget, learned, snippets) {}
        secureEngine.startInput(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            },
        )
        secureEngine.configureTyping()
        assertNull(secureEngine.extractAiTarget())
        assertFalse(secureEngine.applyAiTextReplacement(extractedPara, "Bloqueado"))
        assertEquals("texto secreto aqui", secureTarget.buffer.toString())
    }

    @Test fun emojiMetricsAndCatalogReflectUpgradedErgonomics() {
        assertEquals(46f, KeyboardMetrics.MEDIA_EMOJI_CELL, 0f)
        assertEquals(31f, KeyboardMetrics.MEDIA_EMOJI_TEXT, 0f)
        assertEquals(3f, KeyboardMetrics.MEDIA_EMOJI_PAD, 0f)

        assertEquals(R.string.emoji_category_recent, EmojiCatalog.categories[0].titleRes)
        assertEquals(R.string.emoji_category_favorites, EmojiCatalog.categories[1].titleRes)
        assertEquals("⭐", EmojiCatalog.categories[1].icon)

        assertEquals("👍", EmojiCatalog.baseEmoji("👍🏽"))
        assertTrue(EmojiCatalog.skinToneVariants("👍").orEmpty().contains("👍🏽"))
    }

    @Test fun staleAiRewriteIsRejectedAndTextActivityFiresOnlyOnUserMutations() {
        val learned = LearnedModel(File(temp.root, "learned_stale.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets_stale.tsv"))

        var activityCount = 0
        val paraTarget = EditorFakeTarget(initialText = "hola mundo cruel")
        val paraEngine = buildEngine(
            paraTarget,
            learned,
            snippets,
            onTextActivity = { activityCount++ },
        ) {}
        paraEngine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        paraEngine.configureTyping()

        val extractedPara = paraEngine.extractAiTarget()!!
        // User types while request is in flight: fires activity and changes live buffer.
        paraEngine.type("!")
        assertTrue(activityCount >= 1)
        assertFalse(paraEngine.applyAiTextReplacement(extractedPara, "Hola, mundo amable."))
        assertEquals("hola mundo cruel!", paraTarget.buffer.toString())

        // Selection mismatch also rejects replacement without touching buffer.
        val selTarget = EditorFakeTarget(initialText = "Hola ", initialSelection = "mundo")
        val selEngine = buildEngine(selTarget, learned, snippets) {}
        selEngine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        selEngine.configureTyping()
        val extractedSel = selEngine.extractAiTarget()!!
        selTarget.selectedText = "otro"
        assertFalse(selEngine.applyAiTextReplacement(extractedSel, "reemplazo"))
        assertEquals("Hola ", selTarget.buffer.toString())
        assertEquals("otro", selTarget.selectedText)

        // Applying valid AI replacement itself must NOT fire onTextActivity.
        val cleanTarget = EditorFakeTarget(initialText = "texto original valido")
        var cleanActivity = 0
        val cleanEngine = buildEngine(
            cleanTarget,
            learned,
            snippets,
            onTextActivity = { cleanActivity++ },
        ) {}
        cleanEngine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        cleanEngine.configureTyping()
        val validExtracted = cleanEngine.extractAiTarget()!!
        assertTrue(cleanEngine.applyAiTextReplacement(validExtracted, "Texto corregido"))
        assertEquals(0, cleanActivity)

        // External selection change notifies onTextActivity.
        cleanEngine.updateSelection(0, 0, 5, 5)
        assertEquals(1, cleanActivity)

        // Incognito (NO_PERSONALIZED_LEARNING) blocks AI extraction and replacement.
        val incogTarget = EditorFakeTarget(initialText = "busqueda privada")
        val incogEngine = buildEngine(incogTarget, learned, snippets) {}
        incogEngine.startInput(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            },
        )
        incogEngine.configureTyping()
        assertNull(incogEngine.extractAiTarget())
        assertFalse(incogEngine.applyAiTextReplacement(validExtracted, "Bloqueado"))
    }
}
