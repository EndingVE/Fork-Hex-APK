package ly.anoma.hex.typing

import java.io.File
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpanishFixesTest {
    private fun esModel() = TypingModel.file(File("src/main/assets/typing/es.hextm"), "es")

    private fun esGrid(): KeyGrid {
        val rows = KeyboardLetters.rows("es").take(3)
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

    @Test fun spanishFixesCoverRequiredAccentsAndTranspositionsWithoutHomographs() {
        val expected = mapOf(
            "tambien" to "también",
            "despues" to "después",
            "aqui" to "aquí",
            "asi" to "así",
            "ahi" to "ahí",
            "alli" to "allí",
            "ademas" to "además",
            "todavia" to "todavía",
            "habia" to "había",
            "tenia" to "tenía",
            "dificil" to "difícil",
            "facil" to "fácil",
            "rapido" to "rápido",
            "ultimo" to "último",
            "proximo" to "próximo",
            "telefono" to "teléfono",
            "pagina" to "página",
            "musica" to "música",
            "codigo" to "código",
            "algun" to "algún",
            "ningun" to "ningún",
            "estan" to "están",
            "estara" to "estará",
            "comun" to "común",
            "region" to "región",
            "accion" to "acción",
            "informacion" to "información",
            "direccion" to "dirección",
            "solucion" to "solución",
            "qeu" to "que",
            "poruqe" to "porque",
            "proque" to "porque",
            "cuadno" to "cuando",
            "ahroa" to "ahora",
            "peudo" to "puedo",
        )
        for ((wrong, right) in expected) {
            assertEquals("Expected fix for '$wrong'", right, spanishFixes[wrong])
        }
        assertNull("Homograph 'publico' must stay excluded", spanishFixes["publico"])
        assertNull("Homograph 'numero' must stay excluded", spanishFixes["numero"])
    }

    @Test fun encliticValidatorAcceptsValidSpanishFormsAndRejectsGarbage() {
        val model = esModel()
        for (valid in listOf("dámelo", "hacérselo", "decirme", "dígame", "vámonos")) {
            assertTrue("Expected valid Spanish enclitic: $valid", isValidSpanishEnclitic(valid, model))
        }
        for (invalid in listOf("zxrlo", "tntme", "abc", "qwertyse")) {
            assertFalse("Expected invalid Spanish enclitic: $invalid", isValidSpanishEnclitic(invalid, model))
        }
    }

    @Test fun contextWordsUseEndingPunctuationAndExpandedSpanishTriggers() {
        val model = esModel()
        val g = esGrid()
        val w = TypingWord(SpatialDecoder(model), spatial = true)

        // mi / mí with ending punctuation
        assertEquals("mí", ContextWords.choice(model, "mi", "para", null, startsSentence = false, ending = '.'))
        assertEquals("mí", ContextWords.choice(model, "mi", "para", null, startsSentence = false, ending = ','))
        assertNull(ContextWords.choice(model, "mi", "para", "casa", startsSentence = false, ending = ' '))

        // mas / más with ending != null
        assertEquals("más", ContextWords.choice(model, "mas", null, null, startsSentence = false, ending = ' '))
        assertEquals("más", ContextWords.choice(model, "mas", null, null, startsSentence = false, ending = '!'))

        // esta / está triggers
        assertEquals("está", ContextWords.choice(model, "esta", "no", null, startsSentence = false, ending = '.'))
        assertEquals("está", ContextWords.choice(model, "esta", "ya", "listo", startsSentence = false, ending = ' '))
        assertEquals("está", ContextWords.choice(model, "esta", "aquí", null, startsSentence = false, ending = ' '))
        assertEquals("está", ContextWords.choice(model, "esta", "dónde", null, startsSentence = false, ending = ' '))
        assertNull(ContextWords.choice(model, "esta", "no", "vez", startsSentence = false, ending = ' '))

        // si / sí triggers
        assertEquals("sí", ContextWords.choice(model, "si", null, null, startsSentence = true, ending = ','))
        assertEquals("sí", ContextWords.choice(model, "si", "que", null, startsSentence = false, ending = '.'))
        assertEquals("sí", ContextWords.choice(model, "si", "por", "mismo", startsSentence = false, ending = ' '))
        assertNull(ContextWords.choice(model, "si", "por", "acaso", startsSentence = false, ending = ' '))

        // el / él triggers (expanded verbs & prepositions)
        assertEquals("él", ContextWords.choice(model, "el", null, "cree", startsSentence = true, ending = ' '))
        assertEquals("él", ContextWords.choice(model, "el", "para", null, startsSentence = false, ending = '.'))

        // Inverted mark clause tracking through TypingWord.finish(ending)
        w.reset("¿")
        for (c in "que") w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        assertEquals("qué", w.finish(' ')?.replacement)

        w.reset("¡")
        for (c in "cuanto") w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        assertEquals("cuánto", w.finish(' ')?.replacement)

        // Ending punctuation passed from TypingWord.finish(ending)
        w.reset("para ")
        for (c in "mi") w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        assertEquals("mí", w.finish('.')?.replacement)
    }

    @Test fun spatialDecoderFixesMananaEspanolEnbcasaAndProtectsTildePairs() {
        val model = esModel()
        val g = esGrid()
        val decoder = SpatialDecoder(model)

        fun tapsOf(text: String) = text.map { c ->
            val pt = g.centres.getValue(c)
            decoder.score(g, pt.x, pt.y)
        }

        assertEquals("mañana", decoder.decide("manana", tapsOf("manana"), -1, false).replace)
        assertEquals("español", decoder.decide("espanol", tapsOf("espanol"), -1, false).replace)

        val enbcasa = decoder.decide("enbcasa", tapsOf("enbcasa"), -1, false)
        assertEquals("en casa", enbcasa.replace)

        for (protectedWord in listOf("ano", "pena", "seno", "cana")) {
            val dec = decoder.decide(protectedWord, tapsOf(protectedWord), -1, false)
            assertFalse("Protected pair '$protectedWord' must not flip to ñ: ${dec.replace}",
                dec.replace?.contains('ñ') == true)
        }
    }

    @Test fun bilingualLoanwordAccentsResolveToSpanishWithoutHijackingEnglishRegion() {
        val es = esModel()
        val en = TypingModel.file(File("src/main/assets/typing/en.hextm"), "en")
        val g = esGrid()
        val w = TypingWord(SpatialDecoder(es), spatial = true, secondaryDecoder = SpatialDecoder(en))

        for (raw in listOf("proximo", "tenia", "ultimo", "ademas", "pagina", "musica")) {
            w.langPrior = 0.0
            w.reset("el ")
            for (c in raw) {
                val pt = g.centres.getValue(c)
                w.letter(c.toString(), pt.x, pt.y, g)
            }
            val fix = w.finish(' ')
            assertEquals("Expected Spanish accent for '$raw'", spanishFixes[raw], fix?.replacement)
            assertEquals("es", fix?.language)
        }

        // High-frequency English "region" stays unaccented after "the ".
        w.langPrior = -0.6
        w.reset("The ")
        for (c in "region") {
            val pt = g.centres.getValue(c)
            w.letter(c.toString(), pt.x, pt.y, g)
        }
        assertNull("English 'region' must not be turned into 'región'", w.finish(' '))

        // Even with max Spanish inertia (+2.5), "the region" stays English while "la region"/"esta region" get accented.
        w.langPrior = 2.5
        w.reset("the ")
        for (c in "region") {
            val pt = g.centres.getValue(c)
            w.letter(c.toString(), pt.x, pt.y, g)
        }
        assertNull("English 'the region' must stay unaccented even at langPrior=+2.5", w.finish(' '))
        assertEquals("en", w.lastWinningLanguage)

        for (prev in listOf("la ", "esta ")) {
            w.langPrior = 2.5
            w.reset(prev)
            for (c in "region") {
                val pt = g.centres.getValue(c)
                w.letter(c.toString(), pt.x, pt.y, g)
            }
            assertEquals("región", w.finish(' ')?.replacement)
        }
    }

    @Test fun aunAfterYSkipsAccentBeforeConcessiveFollowers() {
        val model = esModel()
        for (follower in listOf("cuando", "así", "asi", "con", "sin", "los", "las")) {
            assertNull(
                "Expected 'y aun $follower' to keep 'aun' unaccented",
                ContextWords.choice(model, "aun", "y", follower, startsSentence = false, ending = ' '),
            )
        }
        assertEquals("aún", ContextWords.choice(model, "aun", "y", null, startsSentence = false, ending = ' '))
        assertEquals("aún", ContextWords.choice(model, "aun", "y", "no", startsSentence = false, ending = ' '))
        assertEquals("aún", ContextWords.choice(model, "aun", "no", "cuando", startsSentence = false, ending = ' '))
    }
}
