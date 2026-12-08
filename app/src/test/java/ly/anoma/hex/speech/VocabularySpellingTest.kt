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

    @Test fun aliasesSupportOneToSixTokensAndRespectPrecedence() {
        val aliases = mapOf(
            "bocalia" to "Vocalia",
            "open cote" to "OpenCode",
            "uno dos tres cuatro cinco seis" to "SixTokenPhrase",
            "siete palabras distintas que no deben coincidir" to "IgnoredSeven",
        )
        assertEquals(
            "uso OpenCode y Vocalia y SixTokenPhrase y siete palabras distintas que no deben coincidir",
            VocabularySpelling.apply(
                terms = emptyList(),
                text = "uso open cote y bocalia y uno dos tres cuatro cinco seis y siete palabras distintas que no deben coincidir",
                isCommonWord = noCommonWords,
                aliases = aliases,
            ),
        )

        // Exact vocabulary > explicit alias > fuzzyMatch
        val precedenceAliases = mapOf(
            "open code" to "WrongAlias",
            "zorilo" to "AliasZorillo",
        )
        assertEquals(
            "uso OpenCode y AliasZorillo y Zorillo",
            VocabularySpelling.apply(
                terms = listOf("OpenCode", "Zorillo"),
                text = "uso open code y zorilo y zorlilo",
                isCommonWord = noCommonWords,
                aliases = precedenceAliases,
            ),
        )
    }

    @Test fun sanitizeAliasesEnforcesSafetyAndDepthOneDag() {
        val raw = linkedMapOf(
            "vocalia" to "Vocalia",           // self-loop under foldDiacritics
            "open code" to "OpenCode",        // collides with exact vocabulary
            "hola" to "HolaMundo",            // common single word
            "user@mail.com" to "User",        // @
            "https://evil.com" to "Evil",     // URL
            "12345" to "Numbers",             // all digits
            "uno" to "dos",
            "dos" to "tres",                  // chain uno -> dos -> tres rejected
            "alfa" to "beta",
            "beta" to "alfa",                 // cycle alfa <-> beta rejected
            "bocalia" to "Vocalia",           // valid
            "bo calia" to "Vocalia",          // converging valid
        )
        val sanitized = VocabularySpelling.sanitizeAliases(
            raw = raw,
            vocabulary = listOf("OpenCode"),
            isCommonWord = { it == "hola" },
        )
        assertEquals(
            mapOf(
                "uno" to "dos",
                "alfa" to "beta",
                "bocalia" to "Vocalia",
                "bo calia" to "Vocalia",
            ),
            sanitized,
        )
    }

    @Test fun compiledIndexCacheHandlesAlternatingKeysConsistently() {
        val termsA = listOf("OpenCode")
        val aliasesA = mapOf("bocalia" to "Vocalia")
        val termsB = listOf("Anoma")
        val aliasesB = mapOf("bocalia" to "OtherTerm")

        assertEquals("OpenCode Vocalia", VocabularySpelling.apply(termsA, "open code bocalia", noCommonWords, aliasesA))
        assertEquals("Anoma OtherTerm", VocabularySpelling.apply(termsB, "anoma bocalia", noCommonWords, aliasesB))
        assertEquals("OpenCode Vocalia", VocabularySpelling.apply(termsA, "open code bocalia", aliasesA))
    }

}
