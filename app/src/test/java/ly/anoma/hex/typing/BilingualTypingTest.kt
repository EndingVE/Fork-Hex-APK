package ly.anoma.hex.typing

import java.io.File
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BilingualTypingTest {
    @get:Rule val temp = TemporaryFolder()

    private fun model(code: String) =
        TypingModel.file(File("src/main/assets/typing/$code.hextm"), code)

    private fun grid(code: String): KeyGrid {
        val rows = KeyboardLetters.rows(code).take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = 100.0
        val pitchY = 150.0
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) {
                    put(c, KeyPoint((first + i + 0.5) * pitchX, (r + 0.5) * pitchY))
                }
            }
        }
        val space = KeyRect(2.5 * pitchX, 3.1 * pitchY, (columns - 2.5) * pitchX, 3.9 * pitchY)
        return KeyGrid(centres, pitchX, pitchY, space)
    }

    private fun TypingWord.typeSentence(g: KeyGrid, sentence: String): String {
        val out = StringBuilder()
        var current = StringBuilder()
        reset("")
        for (ch in sentence) {
            if (ch == ' ' || TypingWord.endsWord(ch)) {
                if (current.isNotEmpty()) {
                    val fix = finish(ch)
                    if (fix != null) {
                        val base = out.toString().dropLast(fix.original.length)
                        out.setLength(0)
                        out.append(base).append(fix.replacement)
                    }
                    current.setLength(0)
                }
                out.append(ch)
                reset(out.toString())
            } else if (ch.isLetter()) {
                val pt = g.centres[ch.lowercaseChar()]
                if (pt != null) letter(ch.toString(), pt.x, pt.y, g) else explicit(ch.toString())
                out.append(ch)
                current.append(ch)
            } else {
                out.append(ch)
                reset(out.toString())
            }
        }
        return out.toString()
    }

    @Test fun resolveSecondaryLanguageHandlesAutoNoneAndExplicit() {
        assertEquals("en", TypingPreferences.resolveSecondaryLanguage("es", "auto"))
        assertNull(TypingPreferences.resolveSecondaryLanguage("en", "auto"))
        assertNull(TypingPreferences.resolveSecondaryLanguage("fr", "auto"))
        assertNull(TypingPreferences.resolveSecondaryLanguage("es", "none"))
        assertNull(TypingPreferences.resolveSecondaryLanguage("es", ""))
        assertEquals("fr", TypingPreferences.resolveSecondaryLanguage("es", "fr"))
        assertNull(TypingPreferences.resolveSecondaryLanguage("es", "es"))
        assertEquals("en", TypingPreferences.resolveSecondaryLanguage("ES", "AUTO"))
    }

    @Test fun spanishEnglishCodeSwitchingPreservesEnglishTechnicalWords() {
        val es = model("es")
        val en = model("en")
        val g = grid("es")
        val word = TypingWord(SpatialDecoder(es), spatial = true, secondaryDecoder = SpatialDecoder(en))
        val sentence = "Voy a hacer un deploy del backend before the meeting "
        val result = word.typeSentence(g, sentence)
        assertEquals(sentence, result)
    }

    @Test fun languageInertiaClampsToBoundsAndDecaysAtSentenceBoundary() {
        val es = model("es")
        val en = model("en")
        val g = grid("es")
        val word = TypingWord(SpatialDecoder(es), spatial = true, secondaryDecoder = SpatialDecoder(en))

        // Spanish words push langPrior positive up to +2.5
        word.reset("")
        for (w in listOf("hacer", "trabajo", "tiempo", "gente", "mundo", "siempre", "ahora")) {
            for (c in w) {
                val pt = g.centres.getValue(c)
                word.letter(c.toString(), pt.x, pt.y, g)
            }
            word.finish(' ')
            assertEquals("es", word.lastWinningLanguage)
            word.reset("$w ")
        }
        assertTrue("Expected langPrior > 0, was ${word.langPrior}", word.langPrior > 0.0)
        assertTrue("Expected langPrior <= 2.5, was ${word.langPrior}", word.langPrior <= 2.5)

        val beforeBoundary = word.langPrior
        word.reset("Hola mundo. ")
        assertTrue("Expected langPrior to decay toward 0 at sentence boundary: $beforeBoundary -> ${word.langPrior}",
            word.langPrior < beforeBoundary)

        // English words push langPrior negative down to -2.5
        word.langPrior = 0.0
        for (w in listOf("deploy", "before", "meeting", "should", "through", "between", "because")) {
            for (c in w) {
                val pt = g.centres.getValue(c)
                word.letter(c.toString(), pt.x, pt.y, g)
            }
            word.finish(' ')
            assertEquals("en", word.lastWinningLanguage)
            word.reset("$w ")
        }
        assertTrue("Expected langPrior < 0, was ${word.langPrior}", word.langPrior < 0.0)
        assertTrue("Expected langPrior >= -2.5, was ${word.langPrior}", word.langPrior >= -2.5)

        word.langPrior = 99.0
        assertEquals(2.5, word.langPrior, 1e-9)
        word.langPrior = -99.0
        assertEquals(-2.5, word.langPrior, 1e-9)
    }

    @Test fun bilingualFlowDecoderScoresBothSpanishAndEnglishWithLanguageMetadata() {
        val es = model("es")
        val en = model("en")
        val g = grid("es")
        val flow = FlowDecoder(es, secondaryModel = en)

        val esCands = flow.decode(g, "hola".map { g.centres.getValue(it) })
        assertEquals("hola", esCands.first().text.lowercase())
        assertEquals("es", esCands.first().language)
        assertEquals("es", flow.lastWinningLanguage)

        val enCands = flow.decode(g, "meeting".map { g.centres.getValue(it) })
        assertEquals("meeting", enCands.first().text.lowercase())
        assertEquals("en", enCands.first().language)
        assertEquals("en", flow.lastWinningLanguage)

        val enheCands = flow.decode(g, "mañana".map { g.centres.getValue(it) })
        assertTrue("Expected mañana in ${enheCands.map { it.text }}", enheCands.any { it.text.lowercase() == "mañana" })
    }

    @Test fun correctionCarriesWinningLanguageForFixes() {
        val es = model("es")
        val en = model("en")
        val g = grid("es")
        val word = TypingWord(SpatialDecoder(es), spatial = true, secondaryDecoder = SpatialDecoder(en))

        word.reset("hola ")
        for (c in "tambien") {
            val pt = g.centres.getValue(c)
            word.letter(c.toString(), pt.x, pt.y, g)
        }
        val esFix = word.finish(' ')
        assertNotNull(esFix)
        assertEquals("también", esFix!!.replacement)
        assertEquals("es", esFix.language)

        word.reset("the ")
        for (c in "teh") {
            val pt = g.centres.getValue(c)
            word.letter(c.toString(), pt.x, pt.y, g)
        }
        val enFix = word.finish(' ')
        assertNotNull(enFix)
        assertEquals("the", enFix!!.replacement)
        assertEquals("en", enFix.language)
    }

    @Test fun curlyApostropheExtendedEndsWordAndHyphenatedPersonalWords() {
        assertEquals("don\u2019t", TypingWord.currentToken("hello don\u2019t"))
        assertEquals("l\u2019homme", TypingWord.currentToken("bonjour l\u2019homme"))
        for (mark in listOf('\u201D', '\u2019', ']', '}', '\u2026')) {
            assertTrue("Expected endsWord('$mark')", TypingWord.endsWord(mark))
        }

        val en = model("en")
        val pw = PersonalWords(
            en,
            listOf("wi-fi", "back-end", "-leading", "trailing-", "bad--dash", "123-456", "a@b.com", "https://x.com"),
            emptyMap(),
        )
        assertTrue(pw.owns("wi-fi"))
        assertTrue(pw.owns("back-end"))
        assertFalse(pw.owns("-leading"))
        assertFalse(pw.owns("trailing-"))
        assertFalse(pw.owns("bad--dash"))
        assertFalse(pw.owns("123-456"))
        assertFalse(pw.owns("a@b.com"))
        assertFalse(pw.owns("https://x.com"))
    }

    @Test fun learnedCorrectionRuleOverridesValidModelWordAtThreeSessionsAndCount() {
        val es = model("es")
        val g = grid("es")
        val lm = LearnedModel(File(temp.root, "override_valid.dat"))
        // Record correction on valid word "para" -> "pero" across 2 sessions (should NOT override yet)
        lm.recordCorrection("es", "para", "pero", source = "edit", sessionId = "s1", demoteFrom = false, isCommonFrom = true)
        lm.recordCorrection("es", "para", "pero", source = "edit", sessionId = "s2", demoteFrom = false, isCommonFrom = true)

        val word = TypingWord(SpatialDecoder(es), spatial = true, learned = lm)
        word.reset("hola ")
        for (c in "para") word.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        assertNull("2 sessions must not override valid model word", word.replacement())

        // 3rd session and 3rd count overrides valid model word
        lm.recordCorrection("es", "para", "pero", source = "edit", sessionId = "s3", demoteFrom = false, isCommonFrom = true)
        word.reset("hola ")
        for (c in "para") word.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        assertEquals("pero", word.replacement())
    }

    @Test fun predictionsScoreMergeUserBigramsAndModelNextWords() {
        val es = model("es")
        val lm = LearnedModel(File(temp.root, "pred_merge.dat"))
        repeat(6) { lm.recordWord("es", "mañana", previousWord = "hola", weight = 2) }
        val word = TypingWord(SpatialDecoder(es), spatial = true, learned = lm)
        val preds = word.predictions("hola ")
        assertEquals(3, preds.size)
        assertTrue("Expected learned bigram 'mañana' in $preds", preds.any { it.equals("mañana", ignoreCase = true) })
    }

    @Test fun spanishStaticFixesBeatRareEnglishLoanwordsWhilePreservingCommonEnglishRegion() {
        val es = model("es")
        val en = model("en")
        val g = grid("es")
        val word = TypingWord(SpatialDecoder(es), spatial = true, secondaryDecoder = SpatialDecoder(en))

        assertEquals("El próximo deploy será el viernes ", word.typeSentence(g, "El proximo deploy sera el viernes "))
        assertEquals("es", word.lastWinningLanguage)

        word.langPrior = 0.0
        for ((typed, expected) in listOf(
            "tenia" to "tenía",
            "ultimo" to "último",
            "ademas" to "además",
            "pagina" to "página",
            "musica" to "música",
        )) {
            word.reset("el ")
            for (c in typed) {
                val pt = g.centres.getValue(c)
                word.letter(c.toString(), pt.x, pt.y, g)
            }
            val fix = word.finish(' ')
            assertNotNull("Expected Spanish fix for '$typed'", fix)
            assertEquals("Expected '$expected' for '$typed'", expected, fix!!.replacement)
            assertEquals("Expected winning lang 'es' for '$typed'", "es", fix.language)
        }

        // Static fix updates langPrior toward Spanish ("tambien" -> "también").
        word.langPrior = 0.0
        word.reset("hola ")
        for (c in "tambien") {
            val pt = g.centres.getValue(c)
            word.letter(c.toString(), pt.x, pt.y, g)
        }
        val tambienFix = word.finish(' ')
        assertEquals("también", tambienFix?.replacement)
        assertTrue("Expected langPrior > 0 after 'tambien' -> 'también', was ${word.langPrior}", word.langPrior > 0.0)

        // Common English word "region" must stay unaccented in English context even at max Spanish inertia.
        word.langPrior = 0.0
        val regionResult = word.typeSentence(g, "The region deploy ")
        assertEquals("The region deploy ", regionResult)

        word.langPrior = 2.5
        for (prev in listOf("the ", "this ", "our ", "a ")) {
            word.langPrior = 2.5
            word.reset(prev)
            for (c in "region") {
                val pt = g.centres.getValue(c)
                word.letter(c.toString(), pt.x, pt.y, g)
            }
            assertNull("Expected '$prev" + "region' to stay English", word.finish(' '))
            assertEquals("en", word.lastWinningLanguage)
        }
    }

    @Test fun bilingualParityAppliesSecondaryCapitalsRevisionAndEnEsSpanishFixes() {
        val es = model("es")
        val en = model("en")
        val gEs = grid("es")
        val esEn = TypingWord(SpatialDecoder(es), spatial = true, secondaryDecoder = SpatialDecoder(en))

        // Secondary model capitals in ES+EN.
        for ((typed, expected) in listOf("monday" to "Monday", "friday" to "Friday", "london" to "London")) {
            esEn.langPrior = 0.0
            esEn.reset("see you ")
            for (c in typed) esEn.letter(c.toString(), gEs.centres.getValue(c).x, gEs.centres.getValue(c).y, gEs)
            val fix = esEn.finish(' ')
            assertEquals("Expected secondary capital for '$typed'", expected, fix?.replacement)
            assertEquals("Expected lang for '$typed'", if (typed == "london") "es" else "en", fix?.language)
        }

        // Secondary revision() in ES+EN.
        esEn.langPrior = 0.0
        assertEquals("it's good ", esEn.typeSentence(gEs, "its good "))
        esEn.langPrior = 0.0
        assertEquals("we'll see ", esEn.typeSentence(gEs, "well see "))

        // EN+ES spanishFixes rescue.
        val gEn = grid("en")
        val enEs = TypingWord(SpatialDecoder(en), spatial = true, secondaryDecoder = SpatialDecoder(es))
        for ((typed, expected) in listOf(
            "proximo" to "próximo",
            "tenia" to "tenía",
            "ultimo" to "último",
            "pagina" to "página",
        )) {
            enEs.langPrior = 0.0
            enEs.reset("el ")
            for (c in typed) enEs.letter(c.toString(), gEn.centres.getValue(c).x, gEn.centres.getValue(c).y, gEn)
            val fix = enEs.finish(' ')
            assertEquals("Expected EN+ES Spanish fix for '$typed'", expected, fix?.replacement)
            assertEquals("es", fix?.language)
        }
    }
}
