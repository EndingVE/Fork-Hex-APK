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
        for (valid in listOf(
            "dame", "dime", "hazlo", "ponlo", "tenlo", "venlo", "verlo", "hacerlo",
            "decirte", "decirme", "dámelo", "hacérselo", "dígame", "cuéntame", "vámonos",
            "diciéndome", "haciéndolo",
        )) {
            assertTrue("Expected valid Spanish enclitic: $valid", isValidSpanishEnclitic(valid, model))
        }
        for (invalid in listOf(
            "zxrlo", "tntme", "abc", "qwertyse",
            "enla", "conla", "porla", "parala", "nome", "nose", "nolo",
            "quete", "quese", "comote", "yame", "todolo",
            "hablame", "sientate", "acuerdate", "cuentame", "digame",
            "llamame", "mirame", "escuchame", "ayudame",
        )) {
            assertFalse("Expected invalid Spanish enclitic: $invalid", isValidSpanishEnclitic(invalid, model))
        }
    }

    @Test fun encliticFixesImperativesAndSplitsClosedClassPairs() {
        val model = esModel()
        val g = esGrid()
        val w = TypingWord(SpatialDecoder(model), spatial = true)
        val imperativeFixes = mapOf(
            "hablame" to "háblame",
            "sientate" to "siéntate",
            "acuerdate" to "acuérdate",
            "cuentame" to "cuéntame",
            "digame" to "dígame",
            "llamame" to "llámame",
            "mirame" to "mírame",
            "escuchame" to "escúchame",
            "ayudame" to "ayúdame",
        )
        for ((typed, expected) in imperativeFixes) {
            w.reset("hola ")
            for (c in typed) w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
            assertEquals("Expected imperative fix for '$typed'", expected, w.finish(' ')?.replacement)
        }

        val splits = mapOf(
            "enla" to "en la",
            "conla" to "con la",
            "porla" to "por la",
            "parala" to "para la",
            "nome" to "no me",
            "nose" to "no se",
            "nolo" to "no lo",
            "quete" to "que te",
            "quese" to "que se",
            "yame" to "ya me",
            "todolo" to "todo lo",
        )
        for ((typed, expected) in splits) {
            w.reset("hola ")
            for (c in typed) w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
            assertEquals("Expected split for '$typed'", expected, w.finish(' ')?.replacement)
        }
        // "comote" is no longer protected as an enclitic (isValidSpanishEnclitic == false);
        // spatial decoding corrects it (to "comité", a 1-key neighbor of "comote", or "como te").
        w.reset("hola ")
        for (c in "comote") w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        val comoteFix = w.finish(' ')?.replacement
        assertTrue("Expected 'comote' to be corrected (not protected), got $comoteFix", comoteFix == "como te" || comoteFix == "comité")
    }

    @Test fun invertedClauseAndTeRulesAvoidFalseAccents() {
        val model = esModel()
        val g = esGrid()
        val w = TypingWord(SpatialDecoder(model), spatial = true)

        for ((before, typed, expected) in listOf(
            Triple("¿por ", "que", "qué"),
            Triple("¿a ", "donde", "dónde"),
            Triple("¿con ", "quien", "quién"),
            Triple("¿y ", "como", "cómo"),
            Triple("¿para ", "que", "qué"),
            Triple("¿de ", "donde", "dónde"),
            Triple("¿desde ", "cuando", "cuándo"),
            Triple("¿hacia ", "donde", "dónde"),
            Triple("¿con ", "quienes", "quiénes"),
            Triple("¿", "cuanta", "cuánta"),
            Triple("¿", "cuantos", "cuántos"),
            Triple("¿", "cuantas", "cuántas"),
            Triple("¿", "cuales", "cuáles"),
        )) {
            w.reset(before)
            for (c in typed) w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
            assertEquals("Expected '$expected' after '$before'", expected, w.finish(' ')?.replacement)
        }

        w.reset("¿crees ")
        for (c in "que") w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
        assertNull("Conjunction in '¿crees que ' must stay unaccented", w.finish(' '))

        // "te" vs "té"
        for (prev in listOf("tu", "el", "este", "ese")) {
            assertNull(
                "Expected '$prev te ' (next=null) to stay unaccented",
                ContextWords.choice(model, "te", prev, null, startsSentence = false, ending = ' '),
            )
        }
        assertEquals("té", ContextWords.choice(model, "te", "un", null, startsSentence = false, ending = ' '))
        assertEquals("té", ContextWords.choice(model, "te", "de", null, startsSentence = false, ending = ' '))
        for (mod in listOf("verde", "negro", "rojo", "blanco", "helado", "caliente", "frío", "frio", "con")) {
            assertEquals(
                "Expected 'te $mod' -> 'té'",
                "té",
                ContextWords.choice(model, "te", null, mod, startsSentence = false, ending = ' '),
            )
        }
        assertEquals("té", ContextWords.choice(model, "te", "el", null, startsSentence = false, ending = '.'))
        assertEquals("té", ContextWords.choice(model, "te", "mi", null, startsSentence = false, ending = ','))

        for ((input, expected) in listOf(
            "tu te vas" to "tú te vas ",
            "el te dijo" to "el te dijo ",
            "este te gusta" to "este te gusta ",
        )) {
            val words = input.split(' ')
            val sb = StringBuilder()
            for (part in words) {
                w.reset(sb.toString())
                for (c in part) w.letter(c.toString(), g.centres.getValue(c).x, g.centres.getValue(c).y, g)
                val fix = w.finish(' ')
                if (fix != null) {
                    val base = sb.toString().dropLast(fix.original.length)
                    sb.setLength(0)
                    sb.append(base).append(fix.replacement)
                } else {
                    sb.append(part)
                }
                sb.append(' ')
            }
            val result = sb.toString()
            assertFalse("Expected 'te' (never 'té') in '$result'", result.contains(" té "))
            assertEquals(expected, result)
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
        assertNull(
            "Expected live 'y aun ' (next=null, ending=' ') to stay unaccented",
            ContextWords.choice(model, "aun", "y", null, startsSentence = false, ending = ' '),
        )
        assertEquals("aún", ContextWords.choice(model, "aun", "y", null, startsSentence = false, ending = '.'))
        assertEquals("aún", ContextWords.choice(model, "aun", "y", "no", startsSentence = false, ending = ' '))
        assertEquals("aún", ContextWords.choice(model, "aun", "no", "cuando", startsSentence = false, ending = ' '))
    }
}
