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
        aiRewrite: Boolean = true,
        allowCloudRewrite: Boolean = true,
        lowercase: Boolean = false,
        endWithPeriod: Boolean = true,
        vocabulary: List<String> = emptyList(),
        aiPreset: AiPreset = AiPreset.Auto,
        editorContext: AiEditorContext = AiEditorContext.General,
    ) = SpeechOptions(
        spoken = DictationLanguage.Spanish,
        translate = false,
        lowercase = lowercase,
        endWithPeriod = endWithPeriod,
        vocabulary = vocabulary,
        aiRewrite = aiRewrite,
        allowCloudRewrite = allowCloudRewrite,
        aiPreset = aiPreset,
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

    @Test fun bypassesRewriterForShortUtterancesAndIncognito() {
        val fake = FakeRewriter { "SHOULD NOT BE CALLED" }
        var structuringCalled = false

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

    @Test fun localFallbackAlwaysRunsAutomaticCleanupWhenAiRewriteIsOff() {
        val fake = FakeRewriter { "SHOULD NOT BE CALLED" }
        val out = DictationPostProcessor.process(
            raw = "¿El martes, perdón, el miércoles?",
            options = opts(aiRewrite = false),
            rewriter = fake,
            cancel = RewriteCancel(),
        )
        assertEquals(0, fake.calls)
        assertEquals("¿El miércoles?", out)
    }

    @Test fun checklistPresetFallsBackToLocalNotesWhenCloudIsUnavailable() {
        val fake = FakeRewriter { "SHOULD NOT BE CALLED" }
        val out = DictationPostProcessor.process(
            raw = "buy milk. call Sam.",
            options = opts(aiPreset = AiPreset.Checklist, allowCloudRewrite = false),
            rewriter = fake,
            cancel = RewriteCancel(),
        )
        assertEquals(0, fake.calls)
        assertEquals("- Buy milk\n- Call Sam", out)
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

    @Test fun singleLineLocalFallbackCollapsesAccidentalNewlinesIntoSpaces() {
        assertEquals(
            "First line. Second line.",
            SpokenText.format("first line\nsecond line", opts(editorContext = AiEditorContext.SingleLine)),
        )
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

    @Test fun processDetailedPropagatesRawAsrAndAsrModelOnAiAndFallbackPaths() {
        val aiFake = FakeRewriter { "Texto mejorado por IA." }
        val ai = DictationPostProcessor.processDetailed(
            raw = "  eh texto para la nube por favor  ",
            options = opts(),
            rewriter = aiFake,
            cancel = RewriteCancel(),
            asrModel = SpeechModel.Orukeet,
        )
        assertEquals("Texto mejorado por IA.", ai.text)
        assertEquals("eh texto para la nube por favor", ai.rawAsr)
        assertEquals(SpeechModel.Orukeet, ai.asrModel)

        val fallback = DictationPostProcessor.processDetailed(
            raw = "  hola que tal  ",
            options = opts(),
            rewriter = aiFake,
            cancel = RewriteCancel(),
            asrModel = SpeechModel.CohereNano,
        )
        assertEquals("Hola que tal.", fallback.text)
        assertEquals("hola que tal", fallback.rawAsr)
        assertEquals(SpeechModel.CohereNano, fallback.asrModel)
    }

    @Test fun recognizerDecodeDetailedDefaultDelegatesToDecode() {
        val recognizer = object : Recognizer {
            override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? =
                "hola mundo"
        }
        val decoded = recognizer.decodeDetailed(ShortArray(4), 0, 4, 4, "es", false, null, 1L)
        assertEquals(DecodeResult("hola mundo", SpeechModel.WhisperTiny), decoded)
    }

    @Test fun formatSkipsDuplicateFillerPassAndPreservesUhOh() {
        val enOpts = SpeechOptions(spoken = DictationLanguage.English, aiRewrite = false)
        assertEquals("Uh oh.", SpokenText.format("uh oh", enOpts))
        assertEquals("Um, yes.", SpokenText.style("um, yes", LocalFormat.Prose, "en", alreadyCleaned = true))
        assertEquals("Yes.", SpokenText.style("um, yes", LocalFormat.Prose, "en", alreadyCleaned = false))
    }

    @Test fun finishRewrittenLowercasesBeforeRestoringExactVocabularyWithoutAliases() {
        val opts = opts(lowercase = true, vocabulary = listOf("OpenCode")).copy(
            aliases = mapOf("anoma" to "AnomaRenamed"),
        )
        assertEquals("hola OpenCode y anoma.", SpokenText.finishRewritten("Hola opencode y anoma.", opts))
    }

    @Test fun continuingSentenceSkipsLeadingSpanishInvertedPunctuation() {
        assertEquals("¿cómo estás?", SpokenText.continuingSentence("¿Cómo estás?") { it == "cómo" })
        assertEquals("¡hola!", SpokenText.continuingSentence("¡Hola!") { it == "hola" })
    }

    @Test fun spanishNotesCleanupListsAndPunctuationSupportAddedCommands() {
        assertEquals(
            "Tareas:\n- [ ] Comprar leche\n- [ ] Llamar a Ana",
            SpokenText.style("Tareas:\n- y luego comprar leche.\n- además llamar a Ana.", LocalFormat.Notes, "es", alreadyCleaned = true),
        )
        assertEquals("juan@gmail.com", SpokenCleanup.symbols("juan arroba gmail punto com", "es"))
        assertEquals("usuario juan arroba hex", SpokenCleanup.symbols("usuario juan arroba hex", "es"))
        assertEquals(
            "Usuario juan@hex.",
            SpokenText.format("usuario juan arroba hex", opts(aiRewrite = false).copy(spokenPunctuation = true)),
        )
        assertEquals("Prueba 1, 2, 3.", SpokenCleanup.counts("Prueba uno, dos, tres.", "es"))
        assertEquals("Yo quiero ir", SpokenCleanup.clean("Yo yo quiero ir", "es"))
        assertEquals("nos vemos el 14, no no, el 15", SpokenCleanup.clean("nos vemos el 14, no no, el 15", "es"))

        assertEquals("lista:\n1. Pan\n2. Leche", SpokenLists.format("lista, punto uno pan. punto dos leche", "es"))
        assertEquals("lista, punto pan. punto leche", SpokenLists.format("lista, punto pan. punto leche", "es"))
        assertEquals("lista:\n- Pan\n- Leche", SpokenLists.format("lista ítem pan ítem leche", "es"))
        assertEquals("lista:\n- Pan\n- Leche", SpokenLists.format("lista bullet pan bullet leche", "es"))
        assertEquals("lista:\n- Pan\n- Leche", SpokenLists.format("lista, guion medio pan. guion medio leche", "es"))
        assertEquals("punto y coma y punto clave", SpokenLists.format("punto y coma y punto clave", "es"))

        assertEquals("hola — mundo", SpokenPunctuation.format("hola raya mundo", "es"))
        assertEquals("hola — mundo", SpokenPunctuation.format("hola guion largo mundo", "es"))
        assertEquals("pre-pago", SpokenPunctuation.format("pre guion pago", "es"))
        assertEquals("[nota]", SpokenPunctuation.format("abrir corchete nota cerrar corchete", "es"))
        assertEquals("entrada/salida", SpokenPunctuation.format("entrada barra diagonal salida", "es"))
        assertEquals("$50 €20 10%", SpokenPunctuation.format("signo de dólar 50 signo de euro 20 10 por ciento", "es"))
        assertEquals("«hola»", SpokenPunctuation.format("abrir comillas angulares hola cerrar comillas angulares", "es"))
        assertEquals("¡genial!", SpokenPunctuation.format("abrir admiración genial cerrar admiración", "es"))
        assertEquals("Dijo “hola\nmundo”.", SpokenPunctuation.format("Dijo comillas hola\nmundo comillas.", "es"))
    }

    @Test fun lineBreaksRunWithPunctuationEvenWhenListsDisabledAndHonorNarrowedFollowers() {
        val esOpts = opts(aiRewrite = false).copy(formatLists = false, spokenPunctuation = true)
        assertEquals(
            "Hola,\nQué tal.",
            SpokenText.format("hola coma nueva línea qué tal", esOpts),
        )
        assertEquals(
            "Listo.\nEs importante.",
            SpokenText.format("listo nueva línea es importante", esOpts),
        )
        assertEquals(
            "Listo.\n\nPara mañana.",
            SpokenText.format("listo nuevo párrafo para mañana", esOpts),
        )
        assertEquals(
            "una nueva línea de metro",
            SpokenLists.breaking("una nueva línea de metro", "es"),
        )
        val enOpts = SpeechOptions(
            spoken = DictationLanguage.English,
            aiRewrite = false,
            formatLists = false,
            spokenPunctuation = true,
        )
        assertEquals(
            "Hello.\nThat works.",
            SpokenText.format("hello new line that works", enOpts),
        )
        assertEquals(
            "Done.\n\nFor tomorrow.",
            SpokenText.format("done new paragraph for tomorrow", enOpts),
        )
    }

    @Test fun sentenceStartsSkipOpenersAndRespectNonTitleAbbreviations() {
        assertEquals(
            "El Dr. García etc. y más.",
            SpokenText.style("El Dr. garcía etc. y más", LocalFormat.Prose, "es", alreadyCleaned = true),
        )
        assertEquals(
            "¿Qué tal?",
            SpokenText.style("¿qué tal?", LocalFormat.Prose, "es", alreadyCleaned = true),
        )
        assertEquals(
            "«Hola»",
            SpokenText.style("«hola»", LocalFormat.Prose, "es", endsWithPeriod = false, alreadyCleaned = true),
        )
        for (opener in listOf("¿", "¡", "«", "—", "–", "“", "‘", "\"", "(", "[")) {
            assertTrue("Expected startsSentence($opener) to be true", SpokenText.startsSentence(opener))
        }
        assertFalse(SpokenText.startsSentence("El etc. "))
        assertFalse(SpokenText.startsSentence("ver pág. "))
        assertFalse(SpokenText.startsSentence("ej. "))
        assertTrue(SpokenText.startsSentence("Dr. "))
        assertEquals(
            "¿Cómo estás?",
            SpokenText.continuing("¿Cómo estás?", "¿", "es"),
        )
        assertEquals("¿etc.", SpokenText.droppingFinalFullStop("¿etc."))
        assertEquals(
            "P. ej. hola.",
            SpokenText.style("p. ej. hola", LocalFormat.Prose, "es", alreadyCleaned = true),
        )
    }

}
