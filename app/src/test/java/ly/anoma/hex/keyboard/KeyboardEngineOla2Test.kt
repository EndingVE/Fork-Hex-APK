package ly.anoma.hex.keyboard

import android.net.Uri
import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.ByteArrayInputStream
import java.io.File
import ly.anoma.hex.media.GifItem
import ly.anoma.hex.media.GifVariant
import ly.anoma.hex.speech.AiEditorContext
import ly.anoma.hex.speech.DictationLanguage
import ly.anoma.hex.speech.DictationPostProcessor
import ly.anoma.hex.speech.FallbackReason
import ly.anoma.hex.speech.RewriteCancel
import ly.anoma.hex.speech.SpeechOptions
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.speech.Style
import ly.anoma.hex.speech.TranscriptRewriter
import ly.anoma.hex.typing.EmojiFrequencyStore
import ly.anoma.hex.typing.EmojiLexicon
import ly.anoma.hex.typing.EmojiPrediction
import ly.anoma.hex.typing.EmojiPredictor
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.KeyPoint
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

class KeyboardEngineOla2Test {
    @get:Rule val temp = TemporaryFolder()

    private class MediaFakeTarget(var text: String = "") : KeyboardTextTarget {
        var beforeCalls = 0
        var lastMime: String? = null
        var lastUri: Uri? = null
        var commitContentResult = true
        override val connected = true
        override fun before(length: Int): String {
            beforeCalls++
            return text.takeLast(length)
        }
        override fun after(length: Int) = ""
        override fun selected() = ""
        override fun capsMode(mask: Int) = 0
        override fun commit(text: String): Boolean {
            this.text += text
            return true
        }
        override fun commitContent(uri: Uri, mimeType: String, description: String, linkUri: Uri?): Boolean {
            lastUri = uri
            lastMime = mimeType
            return commitContentResult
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

    private fun newPredictor(file: File? = null): EmojiPredictor {
        val lexicon = EmojiLexicon.load(
            ByteArrayInputStream("cafe\t☕,👍\namor\t❤️\nfuego\t🔥\n".toByteArray(Charsets.UTF_8)),
        )
        return EmojiPredictor(lexicon, EmojiFrequencyStore(file))
    }

    private fun newEngine(
        target: KeyboardTextTarget,
        language: Spoken = Spoken.Spanish,
        learnFromTyping: Boolean = true,
        predictor: EmojiPredictor? = null,
        onEmojiPrediction: (EmojiPrediction?) -> Unit = {},
    ): KeyboardEngine {
        val engine = KeyboardEngine(
            target = target,
            feedback = EmailSuggestionsTest.FakeConfig(learnFromTyping = learnFromTyping),
            layoutLanguage = { language },
            loadDecoder = { SpatialDecoder(EmailSuggestionsTest.model(it)) },
            clock = { 1000L },
            emojiPredictor = { predictor },
        )
        engine.surface = object : KeyboardSurface {
            override fun showPage(page: KeyboardPage) {}
            override fun suggestions(slots: List<Suggestion>) {}
            override fun emojiPrediction(prediction: EmojiPrediction?) {
                onEmojiPrediction(prediction)
            }
        }
        return engine
    }

    @Test fun dictationContextRespectsPrivacyFlagsAndReadsSnapshotOnce() {
        val target = MediaFakeTarget("hola quiero enviar este correo ")
        val engine = newEngine(target)

        // Normal multiline field: allows cloud rewrite, reads localBeforeCursor once, keeps hint/label, never packageName.
        engine.startInput(EditorInfo().apply {
            packageName = "com.google.android.gm"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hintText = "Write message"
            label = "Body"
        })
        target.beforeCalls = 0
        val normal = engine.dictationContext(maxBeforeChars = 360)
        assertEquals(1, target.beforeCalls)
        assertTrue(normal.allowCloudRewrite)
        assertEquals(AiEditorContext.Email, normal.editorContext)
        assertEquals("hola quiero enviar este correo ", normal.localBeforeCursor)
        assertEquals("Write message", normal.fieldHint)
        assertEquals("Body", normal.fieldLabel)
        assertTrue(engine.allowNetworkMedia)

        // Password field: everything null, allowCloudRewrite false, zero before() reads.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hintText = "Password"
            label = "Secret"
        })
        target.beforeCalls = 0
        val secure = engine.dictationContext()
        assertEquals(0, target.beforeCalls)
        assertFalse(secure.allowCloudRewrite)
        assertNull(secure.localBeforeCursor)
        assertNull(secure.fieldHint)
        assertNull(secure.fieldLabel)
        assertFalse(engine.allowNetworkMedia)

        // IME_FLAG_NO_PERSONALIZED_LEARNING: no localBeforeCursor, no cloud rewrite, no metadata, no network media.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            hintText = "Incognito search"
            label = "Search"
        })
        val incognito = engine.dictationContext()
        assertFalse(incognito.allowCloudRewrite)
        assertNull(incognito.localBeforeCursor)
        assertNull(incognito.fieldHint)
        assertNull(incognito.fieldLabel)
        assertFalse(engine.allowNetworkMedia)

        // Sensitive editor (OTP hint): no cloud rewrite, no metadata, no network media, localBeforeCursor still allowed locally.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "Código OTP"
            label = "Verification"
        })
        val sensitive = engine.dictationContext()
        assertFalse(sensitive.allowCloudRewrite)
        assertNotNull(sensitive.localBeforeCursor)
        assertNull(sensitive.fieldHint)
        assertNull(sensitive.fieldLabel)
        assertFalse(engine.allowNetworkMedia)
    }

    @Test fun isCommonWordAndPostProcessorPhoneticCheckWorkWithLoadedModels() {
        val target = MediaFakeTarget()
        val engine = newEngine(target, language = Spoken.Spanish)
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        assertTrue(engine.isCommonWord("es", "casa"))
        assertTrue(engine.isCommonWord("es", "CASA"))
        assertFalse(engine.isCommonWord("es", "bocalia"))

        val fakeRewriter = object : TranscriptRewriter {
            var seenInput: String? = null
            override fun rewrite(transcript: String, options: SpeechOptions, cancel: RewriteCancel): String? {
                seenInput = transcript
                return "La Vocalia suena hoy en casa."
            }
        }
        val opts = SpeechOptions(
            style = Style.Polished,
            spoken = DictationLanguage.Spanish,
            clean = false,
            translate = false,
            vocabulary = listOf("Vocalia"),
            aiRewrite = true,
            allowCloudRewrite = true,
        )
        val result = DictationPostProcessor.processDetailed(
            raw = "la bocalia suena hoy en casa",
            options = opts,
            rewriter = fakeRewriter,
            cancel = RewriteCancel(),
            isCommonWord = { word -> engine.isCommonWord("es", word) },
        )
        assertEquals("la Vocalia suena hoy en casa", fakeRewriter.seenInput)
        assertEquals("La Vocalia suena hoy en casa.", result.text)
    }

    @Test fun insertDictationSkipsContinuingOnlyWhenAiUsedContext() {
        val target = MediaFakeTarget("quiero ver ")
        val engine = newEngine(target, language = Spoken.English)
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        engine.insertDictation("The plan works.", "en", aiUsedContext = false)
        assertEquals("quiero ver the plan works.", target.text)

        target.text = "quiero ver "
        engine.insertDictation("The plan works.", "en", aiUsedContext = true)
        assertEquals("quiero ver The plan works.", target.text)
    }

    @Test fun offlineEmojiPredictionTriggersOnTokenAndSpaceAndRespectsPrivacyOnPick() {
        val freqFile = File(temp.root, "emoji_freq.tsv")
        val predictor = newPredictor(freqFile)
        val target = MediaFakeTarget()
        var latestPrediction: EmojiPrediction? = null
        val engine = newEngine(
            target = target,
            language = Spoken.Spanish,
            learnFromTyping = true,
            predictor = predictor,
            onEmojiPrediction = { latestPrediction = it },
        )
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("es")
        for (c in "cafe") {
            val pt = grid.centres.getValue(c)
            engine.letter(c.toString(), pt.x, pt.y, grid)
        }
        assertEquals("☕", latestPrediction?.emoji)

        // Delete clears emoji prediction.
        engine.delete()
        assertNull(latestPrediction)

        // Retype 'e', then space: post-space prediction triggers from previous word.
        val ePt = grid.centres.getValue('e')
        engine.letter("e", ePt.x, ePt.y, grid)
        engine.space()
        assertEquals("☕", latestPrediction?.emoji)

        // Pick emoji after space: commits "👍 " without extra leading space, learns frequency.
        engine.pickEmoji("👍")
        assertEquals("café 👍 ", target.text)
        assertNull(latestPrediction)
        assertEquals(1, EmojiFrequencyStore(freqFile).count("👍"))

        // Pick emoji right after non-space text: prepends leading space and records pick.
        target.text = "hola"
        engine.pickEmoji("🔥")
        assertEquals("hola 🔥 ", target.text)
        assertEquals(1, EmojiFrequencyStore(freqFile).count("🔥"))

        // No personalized learning field: pickEmoji still inserts, but does NOT increment frequency.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        })
        engine.configureTyping()
        engine.pickEmoji("🔥")
        assertEquals(1, EmojiFrequencyStore(freqFile).count("🔥"))
    }

    @Test fun letterWithNearKeysSharesSingleBeforeSnapshotIpc() {
        val target = MediaFakeTarget()
        val engine = newEngine(target, language = Spoken.English)
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        engine.configureTyping()

        val grid = EmailSuggestionsTest.grid("en")
        target.beforeCalls = 0
        val pt = grid.centres.getValue('h')
        engine.letter("h", pt.x, pt.y, grid, near = mapOf('g' to 2.0, 'j' to 2.5), keys = grid.centres.keys)
        assertEquals(1, target.beforeCalls)
    }

    @Test fun contentMimeTypesAndGifVariantSelectionPreferWebpThenGif() {
        val target = MediaFakeTarget()
        val engine = newEngine(target)
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            contentMimeTypes = arrayOf("image/png", "image/webp", "image/gif")
        })
        assertEquals(listOf("image/webp", "image/gif"), engine.acceptedImageMimeTypes)

        val item = GifItem(
            id = "1",
            title = "Cat",
            previewWebp = GifVariant("https://cdn.klipy.com/p.webp", "image/webp", 200, 150, 1000),
            previewGif = GifVariant("https://cdn.klipy.com/p.gif", "image/gif", 200, 150, 2000),
            shareWebp = GifVariant("https://cdn.klipy.com/s.webp", "image/webp", 400, 300, 3000),
            shareGif = GifVariant("https://cdn.klipy.com/s.gif", "image/gif", 400, 300, 5000),
            shareUrl = "https://klipy.com/gifs/cat",
        )
        assertEquals("image/webp", MediaPanelView.selectShareVariant(item, engine.acceptedImageMimeTypes)?.mimeType)
        assertEquals("image/gif", MediaPanelView.selectShareVariant(item, listOf("image/gif"))?.mimeType)
        assertEquals("image/webp", MediaPanelView.selectShareVariant(item, listOf("image/*"))?.mimeType)
        assertNull(MediaPanelView.selectShareVariant(item, emptyList()))
        assertNull(MediaPanelView.selectShareVariant(item, listOf("image/png")))

        // Password/private fields block network media even when the editor declares GIF MIME types.
        engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            contentMimeTypes = arrayOf("image/gif")
        })
        assertFalse(engine.allowNetworkMedia)
        assertEquals(listOf("image/gif"), engine.acceptedImageMimeTypes)
    }
}
