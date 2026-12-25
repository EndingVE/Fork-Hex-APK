package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperPromptBuilderTest {
    private fun options(
        spoken: DictationLanguage = DictationLanguage.Spanish,
        translate: Boolean = false,
        vocabulary: List<String> = emptyList(),
        learnedTerms: List<String> = emptyList(),
        aliases: Map<String, String> = emptyMap(),
        localBeforeCursor: String? = null,
        cloudBeforeCursor: String? = null,
    ) = SpeechOptions(
        spoken = spoken,
        translate = translate,
        vocabulary = vocabulary,
        learnedTerms = learnedTerms,
        aliases = aliases,
        localBeforeCursor = localBeforeCursor,
        cloudBeforeCursor = cloudBeforeCursor,
    )

    @Test fun combinesSpanishSeedVocabularyAndLocalContextWithinBudget() {
        val prompt = WhisperPromptBuilder.build(
            options(
                vocabulary = listOf("OpenCode", "Hex"),
                localBeforeCursor = "Estoy redactando la parte anterior y ahora",
            ),
        ).orEmpty()
        assertTrue(prompt.length <= 480)
        assertTrue(prompt.contains("Español con tildes"))
        assertTrue(prompt.contains("¿? ¡!"))
        assertTrue(prompt.contains(" Términos: OpenCode, Hex"))
        assertTrue(prompt.endsWith("Estoy redactando la parte anterior y ahora"))
    }

    @Test fun vocabularyIsBoundedTo280CharsAndPromptTo480() {
        val terms = (1..30).map { "TérminoVocabulario%02d".format(it) }
        val prompt = WhisperPromptBuilder.build(options(vocabulary = terms, localBeforeCursor = "x".repeat(200))).orEmpty()
        assertTrue(prompt.length <= 480)
        val vocabularySection = prompt.substringAfter(" Términos: ").substringBefore(" x")
        assertTrue(vocabularySection.length <= 280)
        assertFalse(prompt.contains("TérminoVocabulario30"))
    }

    @Test fun usesOnlyTheLast120ContextCharsAtAWordBoundary() {
        val context = "prefacio " + "x".repeat(130) + " cierre visible"
        val prompt = WhisperPromptBuilder.build(options(localBeforeCursor = context)).orEmpty()
        val contextSection = prompt.substringAfter("Español con tildes y signos ¿? ¡!. ")
        assertTrue(contextSection.length <= 120)
        assertTrue(contextSection.endsWith("cierre visible"))
        assertFalse(contextSection.startsWith("xxx"))
    }

    @Test fun translationAndOtherLanguagesOmitTheSpanishSeedAndCloudContextIsNeverUsed() {
        val translated = WhisperPromptBuilder.build(options(translate = true, localBeforeCursor = "contexto")).orEmpty()
        assertFalse(translated.contains("Español con tildes"))
        assertTrue(translated.endsWith("contexto"))

        val english = WhisperPromptBuilder.build(options(spoken = DictationLanguage.English))
        assertNull(english)

        val onlyCloud = WhisperPromptBuilder.build(options(cloudBeforeCursor = "solamente nube")).orEmpty()
        assertFalse(onlyCloud.contains("solamente nube"))
    }

    @Test fun learnedTermsIncludedAndDeduplicatedInside280CharsWithoutAliasKeys() {
        val learned = (1..25).map { "TérminoAprendido%02d".format(it) }
        val prompt = WhisperPromptBuilder.build(
            options(
                spoken = DictationLanguage.English,
                vocabulary = listOf("OpenCode", "Hex"),
                learnedTerms = listOf("opencode", "Vocalia") + learned,
                aliases = mapOf("misheard_from" to "Vocalia"),
            ),
        ).orEmpty()
        assertTrue(prompt.contains("OpenCode, Hex, Vocalia"))
        assertFalse(prompt.contains("misheard_from"))
        assertFalse(prompt.contains(", opencode,"))
        val vocabSection = prompt.substringAfter("Términos: ")
        assertTrue(vocabSection.length <= 280)
        assertFalse(prompt.contains("TérminoAprendido25"))
    }

    @Test fun sanitizesLocalContextAndOmitsSpanishSeedForSingleLine() {
        val prompt = WhisperPromptBuilder.build(
            options(
                spoken = DictationLanguage.Spanish,
                localBeforeCursor = "usa sk-abcd1234efgh5678 y 4111 1111 1111 1111 <tag>",
            ).copy(editorContext = AiEditorContext.SingleLine),
        ).orEmpty()
        assertFalse(prompt.contains("Español con tildes"))
        assertFalse(prompt.contains("sk-abcd"))
        assertFalse(prompt.contains("4111"))
        assertTrue(prompt.contains("[REDACTED]"))
        assertTrue(prompt.contains("‹tag›"))
    }

    @Test fun bilingualDictationAddsCompactSeedExceptWhenTranslatingOrSingleLine() {
        val bilingual = WhisperPromptBuilder.build(
            options(spoken = DictationLanguage.English).copy(bilingualDictation = true),
        ).orEmpty()
        assertTrue(bilingual.contains("Español"))
        assertTrue(bilingual.contains("English"))
        assertTrue(bilingual.length <= 480)

        val translating = WhisperPromptBuilder.build(
            options(translate = true).copy(bilingualDictation = true),
        )
        assertNull(translating)

        val singleLine = WhisperPromptBuilder.build(
            options(spoken = DictationLanguage.Spanish).copy(
                bilingualDictation = true,
                editorContext = AiEditorContext.SingleLine,
            ),
        )
        assertNull(singleLine)
    }
}
