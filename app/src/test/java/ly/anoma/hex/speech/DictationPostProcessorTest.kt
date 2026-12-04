package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationPostProcessorTest {
    private class FakeRewriter(private val answer: (String) -> String?) : TranscriptRewriter {
        var calls = 0
        var lastInput: String? = null
        override fun rewrite(transcript: String, options: SpeechOptions, cancel: RewriteCancel): String? {
            calls++
            lastInput = transcript
            return answer(transcript)
        }
    }

    private fun opts(
        style: Style = Style.Polished,
        aiRewrite: Boolean = true,
        allowCloudRewrite: Boolean = true,
        lowercase: Boolean = false,
        endWithPeriod: Boolean = true,
        vocabulary: List<String> = emptyList(),
        editorContext: AiEditorContext = AiEditorContext.General,
    ) = SpeechOptions(
        style = style,
        spoken = DictationLanguage.Spanish,
        clean = false,
        translate = false,
        lowercase = lowercase,
        endWithPeriod = endWithPeriod,
        vocabulary = vocabulary,
        aiRewrite = aiRewrite,
        allowCloudRewrite = allowCloudRewrite,
        editorContext = editorContext,
    )

    @Test fun appliesVocabularyBeforeAndAfterRewriteAndHonorsDeterministicPostFlags() {
        val fake = FakeRewriter { "el sistema opencode funciona bien." }
        var structuringCalled = false
        val out = DictationPostProcessor.process(
            raw = "el sistema open code funciona muy bien hoy",
            options = opts(lowercase = false, endWithPeriod = false, vocabulary = listOf("OpenCode")),
            rewriter = fake,
            cancel = RewriteCancel(),
            onStructuring = { structuringCalled = true },
        )
        assertTrue(structuringCalled)
        assertEquals(1, fake.calls)
        assertEquals("el sistema OpenCode funciona muy bien hoy", fake.lastInput)
        assertEquals("el sistema OpenCode funciona bien", out)
    }

    @Test fun appliesLowercaseAfterAiRewrite() {
        val fake = FakeRewriter { "Hola, cómo estás." }
        val out = DictationPostProcessor.process(
            raw = "eh hola como estas por alla",
            options = opts(lowercase = true),
            rewriter = fake,
            cancel = RewriteCancel(),
        )
        assertEquals("hola, cómo estás.", out)
    }

    @Test fun fallsBackToSpokenTextWhenRewriterReturnsNullOrBlank() {
        val fake = FakeRewriter { null }
        val out = DictationPostProcessor.process(
            raw = "eh hola mundo esto es una prueba",
            options = opts(),
            rewriter = fake,
            cancel = RewriteCancel(),
        )
        assertEquals(1, fake.calls)
        assertEquals(SpokenText.format("eh hola mundo esto es una prueba", opts()), out)

        val blankFake = FakeRewriter { "   " }
        val outBlank = DictationPostProcessor.process(
            raw = "eh hola mundo esto es una prueba",
            options = opts(),
            rewriter = blankFake,
            cancel = RewriteCancel(),
        )
        assertEquals(SpokenText.format("eh hola mundo esto es una prueba", opts()), outBlank)
    }

    @Test fun bypassesRewriterForVerbatimShortUtterancesAndIncognito() {
        val fake = FakeRewriter { "SHOULD NOT BE CALLED" }
        var structuringCalled = false

        val verbatim = DictationPostProcessor.process(
            raw = "hola mundo esto es una prueba",
            options = opts(style = Style.Verbatim),
            rewriter = fake,
            cancel = RewriteCancel(),
            onStructuring = { structuringCalled = true },
        )
        assertEquals(0, fake.calls)
        assertFalse(structuringCalled)
        assertEquals("hola mundo esto es una prueba", verbatim)

        val short = DictationPostProcessor.process(
            raw = "hola que tal",
            options = opts(),
            rewriter = fake,
            cancel = RewriteCancel(),
            onStructuring = { structuringCalled = true },
        )
        assertEquals(0, fake.calls)
        assertFalse(structuringCalled)
        assertEquals("Hola que tal.", short)

        val incognito = DictationPostProcessor.process(
            raw = "hola mundo esto es una prueba",
            options = opts(allowCloudRewrite = false),
            rewriter = fake,
            cancel = RewriteCancel(),
            onStructuring = { structuringCalled = true },
        )
        assertEquals(0, fake.calls)
        assertFalse(structuringCalled)
        assertEquals("Hola mundo esto es una prueba.", incognito)
    }

    @Test fun singleLineRewriteCollapsesAccidentalNewlinesIntoSpaces() {
        val fake = FakeRewriter { "Primera línea.\n\nSegunda línea." }
        val out = DictationPostProcessor.process(
            raw = "eh primera línea y también segunda línea por favor",
            options = opts(editorContext = AiEditorContext.SingleLine),
            rewriter = fake,
            cancel = RewriteCancel(),
        )
        assertEquals("Primera línea. Segunda línea.", out)
    }

    @Test fun continuingPreservesCapitalOnMultilineAndListBlocksButNotMidSentenceText() {
        assertEquals(
            "First item.\nSecond item.",
            SpokenText.continuing("First item.\nSecond item.", "and", "en"),
        )
        assertEquals("- Buy milk", SpokenText.continuing("- Buy milk", "and", "en"))
        assertEquals("- [ ] Buy milk", SpokenText.continuing("- [ ] Buy milk", "and", "en"))
        assertEquals("the plan", SpokenText.continuing("The plan", "and", "en"))
    }

    @Test fun processDetailedReportsAiContextAndFallbackReason() {
        val contextualFake = object : TranscriptRewriter {
            override fun rewrite(transcript: String, options: SpeechOptions, cancel: RewriteCancel): String? = "unused"
            override fun rewriteDetailed(transcript: String, options: SpeechOptions, cancel: RewriteCancel): RewriteResult =
                RewriteResult("Respuesta estructurada.", aiUsedContext = true)
        }
        val ai = DictationPostProcessor.processDetailed(
            raw = "eh hola mundo esto es una prueba",
            options = opts(),
            rewriter = contextualFake,
            cancel = RewriteCancel(),
        )
        assertEquals("Respuesta estructurada.", ai.text)
        assertTrue(ai.aiUsedContext)
        assertEquals(null, ai.fallbackReason)

        val failingFake = object : TranscriptRewriter {
            override fun rewrite(transcript: String, options: SpeechOptions, cancel: RewriteCancel): String? = null
            override fun rewriteDetailed(transcript: String, options: SpeechOptions, cancel: RewriteCancel): RewriteResult =
                RewriteResult(null, fallbackReason = FallbackReason.Timeout)
        }
        val local = DictationPostProcessor.processDetailed(
            raw = "eh hola mundo esto es una prueba",
            options = opts(),
            rewriter = failingFake,
            cancel = RewriteCancel(),
        )
        assertEquals(SpokenText.format("eh hola mundo esto es una prueba", opts()), local.text)
        assertFalse(local.aiUsedContext)
        assertEquals(FallbackReason.Timeout, local.fallbackReason)
    }

    @Test fun smartLocalBypassDoesNotCallRewriterOrStructuringCallback() {
        val fake = FakeRewriter { "SHOULD NOT BE CALLED" }
        var structuringCalled = false
        val out = DictationPostProcessor.process(
            raw = "hola que tal",
            options = opts(),
            rewriter = fake,
            cancel = RewriteCancel(),
            onStructuring = { structuringCalled = true },
        )
        assertEquals(0, fake.calls)
        assertFalse(structuringCalled)
        assertEquals("Hola que tal.", out)
    }

}
