package ly.anoma.hex.keyboard

import android.net.Uri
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
        var commitResult = true
        var commitContentCalls = 0
        var commitContentResult = true

        override val connected = true
        override fun before(length: Int): String = buffer.toString().takeLast(length)
        override fun after(length: Int): String = ""
        override fun selected(): String = selectedText
        override fun capsMode(mask: Int): Int = 0

        override fun commit(text: String): Boolean {
            if (!commitResult) return false
            if (selectedText.isNotEmpty()) {
                selectedText = ""
            }
            buffer.append(text)
            return true
        }

        override fun commitContent(uri: Uri, mimeType: String, description: String, linkUri: Uri?): Boolean {
            commitContentCalls++
            return commitContentResult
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

    private fun testUri(): Uri {
        val srcDir = temp.newFolder("uri_src_${System.nanoTime()}")
        val pkgDir = File(srcDir, "android/net").apply { mkdirs() }
        val srcFile = File(pkgDir, "TestFakeUri.java")
        srcFile.writeText(
            """
            package android.net;
            import android.os.Parcel;
            import java.util.Collections;
            import java.util.List;
            public final class TestFakeUri extends Uri {
                @Override public Uri.Builder buildUpon() { return null; }
                @Override public int describeContents() { return 0; }
                @Override public String getAuthority() { return null; }
                @Override public String getEncodedAuthority() { return null; }
                @Override public String getEncodedFragment() { return null; }
                @Override public String getEncodedPath() { return null; }
                @Override public String getEncodedQuery() { return null; }
                @Override public String getEncodedSchemeSpecificPart() { return null; }
                @Override public String getEncodedUserInfo() { return null; }
                @Override public String getFragment() { return null; }
                @Override public String getHost() { return null; }
                @Override public String getLastPathSegment() { return null; }
                @Override public String getPath() { return null; }
                @Override public List<String> getPathSegments() { return Collections.emptyList(); }
                @Override public int getPort() { return -1; }
                @Override public String getQuery() { return null; }
                @Override public String getScheme() { return "content"; }
                @Override public String getSchemeSpecificPart() { return null; }
                @Override public String getUserInfo() { return null; }
                @Override public boolean isHierarchical() { return true; }
                @Override public boolean isRelative() { return false; }
                @Override public String toString() { return "content://hex/test.gif"; }
                @Override public void writeToParcel(Parcel dest, int flags) {}
            }
            """.trimIndent(),
        )
        val provider = Class.forName("javax.tools.ToolProvider")
        val compiler = provider.getMethod("getSystemJavaCompiler").invoke(null)
        check(compiler != null) { "JDK compiler unavailable for test Uri stub" }
        val outDir = temp.newFolder("uri_out_${System.nanoTime()}")
        val toolClass = Class.forName("javax.tools.Tool")
        val runMethod = toolClass.getMethod(
            "run",
            java.io.InputStream::class.java,
            java.io.OutputStream::class.java,
            java.io.OutputStream::class.java,
            Array<String>::class.java,
        )
        val args = arrayOf(
            "-cp",
            System.getProperty("java.class.path"),
            "-d",
            outDir.absolutePath,
            srcFile.absolutePath,
        )
        val rc = runMethod.invoke(compiler, null, null, null, args) as Int
        check(rc == 0) { "Failed to compile TestFakeUri (exit $rc)" }
        val classBytes = File(outDir, "android/net/TestFakeUri.class").readBytes()
        val mhClass = Class.forName("java.lang.invoke.MethodHandles")
        val lookupClass = Class.forName("java.lang.invoke.MethodHandles\$Lookup")
        val baseLookup = mhClass.getMethod("lookup").invoke(null)
        val uriLookup = mhClass.getMethod("privateLookupIn", Class::class.java, lookupClass)
            .invoke(null, Uri::class.java, baseLookup)
        val defined = lookupClass.getMethod("defineClass", ByteArray::class.java)
            .invoke(uriLookup, classBytes) as Class<*>
        return defined.getDeclaredConstructor().newInstance() as Uri
    }

    @Test fun incognitoAndSensitiveEditorsBlockCloudMediaAndCommitGif() {
        val learned = LearnedModel(File(temp.root, "learned_incog.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets_incog.tsv"))
        val target = EditorFakeTarget("hola ")
        val engine = buildEngine(target, learned, snippets) {}
        val dummyUri = testUri()

        // Normal field permits cloud rewrite, network media, and commitGif.
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        assertTrue(engine.allowCloudRewrite)
        assertTrue(engine.allowNetworkMedia)
        assertTrue(engine.commitGif(dummyUri, "image/gif", "cat", null))
        assertEquals(1, target.commitContentCalls)

        // IME_FLAG_NO_PERSONALIZED_LEARNING blocks all three.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        })
        engine.configureTyping()
        assertFalse(engine.allowCloudRewrite)
        assertFalse(engine.allowNetworkMedia)
        assertFalse(engine.commitGif(dummyUri, "image/gif", "cat", null))
        assertEquals(1, target.commitContentCalls)

        // Sensitive editor (OTP/PIN hint) blocks all three.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "Código OTP"
        })
        engine.configureTyping()
        assertFalse(engine.allowCloudRewrite)
        assertFalse(engine.allowNetworkMedia)
        assertFalse(engine.commitGif(dummyUri, "image/gif", "cat", null))
        assertEquals(1, target.commitContentCalls)
    }

    @Test fun pickSuggestionDoesNotHijackNormalWordOverlappingPersonalHits() {
        val learned = LearnedModel(File(temp.root, "learned_overlap.bin"))
        learned.putQuickData("Casa", "casa")
        assertTrue(learned.personalTokenSuggestions("ca", null).contains("casa"))

        val snippets = SnippetStore(File(temp.root, "snippets_overlap.tsv"))
        val target = EditorFakeTarget("")
        var shown = emptyList<Suggestion>()
        val engine = KeyboardEngine(
            target = target,
            feedback = EmailSuggestionsTest.FakeConfig(learnFromTyping = true),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1000L },
            learned = learned,
            snippetStore = snippets,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) { shown = slots }
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("es")
        for (c in "casa") {
            val pt = grid.centres.getValue(c)
            engine.letter(c.toString(), pt.x, pt.y, grid)
        }
        assertTrue("Expected casa in strip: ${shown.map { it.text }}", shown.any { it.text == "casa" })
        engine.pickSuggestion("casa")
        // Normal word branch appends trailing space; personal branch would not.
        assertEquals("casa ", target.buffer.toString())
    }

    @Test fun spaceAndTypeIgnoreFailedCommitWithoutUpdatingState() {
        val learned = LearnedModel(File(temp.root, "learned_fail.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets_fail.tsv"))
        val target = EditorFakeTarget("hola")
        var shown: List<Suggestion> = listOf(Suggestion("prev", Suggestion.Kind.Word))
        val engine = KeyboardEngine(
            target = target,
            feedback = EmailSuggestionsTest.FakeConfig(learnFromTyping = true),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1000L },
            learned = learned,
            snippetStore = snippets,
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) { shown = slots }
        }
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        target.commitResult = false
        engine.space()
        assertEquals("hola", target.buffer.toString())
        assertTrue("Failed space commit must clear strip instead of calling afterSpace", shown.isEmpty())

        shown = listOf(Suggestion("prev", Suggestion.Kind.Word))
        engine.type("!")
        assertEquals("hola", target.buffer.toString())
        assertTrue("Failed type commit must clear strip instead of showing predictions", shown.isEmpty())
    }

    @Test fun spaceAndDeleteSelectionNotifyTextActivityWhenMutating() {
        val learned = LearnedModel(File(temp.root, "learned_activity.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets_activity.tsv"))
        val target = EditorFakeTarget("hola")
        var activityCount = 0
        val engine = buildEngine(
            target = target,
            learned = learned,
            snippetStore = snippets,
            onTextActivity = { activityCount++ },
        ) {}
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buffer.length
            initialSelEnd = target.buffer.length
        })
        engine.configureTyping()

        engine.space()
        assertEquals("hola ", target.buffer.toString())
        assertEquals(1, activityCount)

        target.commitResult = false
        engine.space()
        assertEquals("Failed space must not notify text activity", 1, activityCount)

        target.commitResult = true
        target.buffer.append("uno dos")
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buffer.length
            initialSelEnd = target.buffer.length
        })
        engine.configureTyping()
        activityCount = 0
        engine.deleteSlide()?.select(2)
        engine.deleteSelection()
        assertEquals(1, activityCount)
    }

    @Test fun clipboardSnippetExpansionBlockedInIncognitoAndSensitiveEditors() {
        val learned = LearnedModel(File(temp.root, "learned_clip_block.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets_clip_block.tsv"))
        snippets.put("cp", "VAL:{clipboard}", "Clip")

        val target = EditorFakeTarget("test ")
        val engine = KeyboardEngine(
            target = target,
            feedback = EmailSuggestionsTest.FakeConfig(learnFromTyping = false),
            layoutLanguage = { Spoken.Spanish },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1000L },
            learned = learned,
            snippetStore = snippets,
            clipboardText = { "SECRET-TOKEN" },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
        }

        // Normal field expands {clipboard}.
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()
        for (c in ";cp") engine.type(c.toString())
        engine.pickSuggestion("VAL:{clipboard}")
        assertEquals("test VAL:SECRET-TOKEN", target.buffer.toString())

        // Incognito field blocks {clipboard}.
        target.buffer.setLength(0)
        target.buffer.append("inc ")
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        })
        engine.configureTyping()
        for (c in ";cp") engine.type(c.toString())
        engine.pickSuggestion("VAL:{clipboard}")
        assertEquals("inc VAL:", target.buffer.toString())

        // Sensitive editor (OTP) blocks {clipboard}.
        target.buffer.setLength(0)
        target.buffer.append("otp ")
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "Código OTP"
        })
        engine.configureTyping()
        for (c in ";cp") engine.type(c.toString())
        engine.pickSuggestion("VAL:{clipboard}")
        assertEquals("otp VAL:", target.buffer.toString())
    }

    @Test fun activeSelectionBlocksDictationReplaceUndoAndAiNonSelectionUndo() {
        val learned = LearnedModel(File(temp.root, "learned_sel_guard.bin"))
        val snippets = SnippetStore(File(temp.root, "snippets_sel_guard.tsv"))
        val target = EditorFakeTarget("Hola")
        val engine = buildEngine(target, learned, snippets) {}

        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = target.buffer.length
            initialSelEnd = target.buffer.length
        })
        engine.configureTyping()

        val inserted = engine.insertDictation("Mundo", "es", aiUsedBeforeCursor = true)
        assertEquals(" Mundo", inserted)
        assertEquals("Hola Mundo", target.buffer.toString())

        // Simulate active selection via EditorFakeTarget.selected()
        target.selectedText = "Ho"
        assertFalse(engine.replaceLastDictation(inserted, " planeta"))
        assertFalse(engine.undoLastDictation(inserted))
        assertEquals("Hola Mundo", target.buffer.toString())

        // Non-matching active selection also blocks undoAiTextReplacement else branch
        assertFalse(
            engine.undoAiTextReplacement(
                TextRewriteController.UndoSnapshot(
                    originalText = "Viejo",
                    replacedText = "Mundo",
                    isSelection = false,
                ),
            ),
        )
        assertEquals("Hola Mundo", target.buffer.toString())

        // Simulate active selection via selStart != selEnd even when selected() is empty
        target.selectedText = ""
        engine.updateSelection(10, 10, 2, 6)
        assertFalse(engine.replaceLastDictation(inserted, " planeta"))
        assertFalse(engine.undoLastDictation(inserted))
        assertFalse(
            engine.undoAiTextReplacement(
                TextRewriteController.UndoSnapshot(
                    originalText = "Viejo",
                    replacedText = "Mundo",
                    isSelection = false,
                ),
            ),
        )
        assertEquals("Hola Mundo", target.buffer.toString())
    }

    @Test fun gifShareUrlValidationAndAzertyRowIndicesAreSafe() {
        assertTrue(MediaPanelView.isSafeGifShareUrl("https://giphy.com/gifs/abc"))
        assertTrue(MediaPanelView.isSafeGifShareUrl("https://media.giphy.com/media/abc.gif"))
        assertTrue(MediaPanelView.isSafeGifShareUrl("https://klipy.com/gifs/xyz"))
        assertTrue(MediaPanelView.isSafeGifShareUrl("https://static.klipy.com/a.gif"))
        assertFalse(MediaPanelView.isSafeGifShareUrl("http://giphy.com/gifs/abc"))
        assertFalse(MediaPanelView.isSafeGifShareUrl("https://user:pass@giphy.com/gifs/abc"))
        assertFalse(MediaPanelView.isSafeGifShareUrl("https://giphy.com:8443/gifs/abc"))
        assertFalse(MediaPanelView.isSafeGifShareUrl("https://evil.example/giphy.com"))
        assertFalse(MediaPanelView.isSafeGifShareUrl("javascript:alert(1)"))

        val frLines = KeyboardLetters.rows("fr")
        assertEquals('a', frLines[0][0])
        assertEquals('z', frLines[0][1])
        assertEquals('q', frLines[1][0])
    }
}
