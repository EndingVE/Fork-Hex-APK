package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Test

class VocabularySpellingTest {
    private val noCommonWords: (String) -> Boolean = { false }

    @Test fun exactApplyKeepsTheOriginalNonPhoneticContract() {
        assertEquals("uso OpenCode hoy", VocabularySpelling.apply(listOf("OpenCode"), "uso open code hoy"))
        assertEquals("uso bocalia hoy", VocabularySpelling.apply(listOf("Vocalia"), "uso bocalia hoy"))
    }

    @Test fun phoneticApplyRepairsOneDamerauEditForLongVocabularyTerms() {
        assertEquals("el Zorillo salta", VocabularySpelling.apply(listOf("Zorillo"), "el zorilo salta", noCommonWords))
        assertEquals("el Zorillo salta", VocabularySpelling.apply(listOf("Zorillo"), "el zorlilo salta", noCommonWords))
    }

    @Test fun phoneticApplyCoversSpanishConfusableLetters() {
        assertEquals("la Vocalia suena", VocabularySpelling.apply(listOf("Vocalia"), "la bocalia suena", noCommonWords))
        assertEquals("la Cebolla suena", VocabularySpelling.apply(listOf("Cebolla"), "la sebolla suena", noCommonWords))
        assertEquals("la Yerma suena", VocabularySpelling.apply(listOf("Yerma"), "la llerma suena", noCommonWords))
        assertEquals("la Jirafa suena", VocabularySpelling.apply(listOf("Jirafa"), "la girafa suena", noCommonWords))
    }

    @Test fun phoneticApplySkipsCommonWordsShortTermsAndDistantMisses() {
        assertEquals(
            "las botas suenan",
            VocabularySpelling.apply(listOf("Votas"), "las botas suenan") { it == "botas" },
        )
        assertEquals(
            "las Votas suenan",
            VocabularySpelling.apply(listOf("Votas"), "las botas suenan") { false },
        )
        assertEquals("una boz", VocabularySpelling.apply(listOf("Voz"), "una boz", noCommonWords))
        assertEquals("la bacalia suena", VocabularySpelling.apply(listOf("Vocalia"), "la bacalia suena", noCommonWords))
    }

    @Test fun phoneticReplacementStillKeepsTheListedSpellingExactly() {
        assertEquals(
            "escribe BalsAmoPro aquí",
            VocabularySpelling.apply(listOf("BalsAmoPro"), "escribe valsamopro aquí", noCommonWords),
        )
    }
    @Test fun phoneticApplyCanRepairASpokenMultiwordOrCompoundTerm() {
        assertEquals(
            "uso OpenCode hoy",
            VocabularySpelling.apply(listOf("OpenCode"), "uso open cote hoy", noCommonWords),
        )
        assertEquals(
            "uso Open Code hoy",
            VocabularySpelling.apply(listOf("Open Code"), "uso open cote hoy", noCommonWords),
        )
    }

}
