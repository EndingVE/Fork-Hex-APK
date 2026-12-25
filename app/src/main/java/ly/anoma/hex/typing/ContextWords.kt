package ly.anoma.hex.typing

/** Words the words around them decide rather than the taps (iOS `AutocorrectEngine.contextChoice`,
 * #2144), scored with the model's word pairs. English: the same letters with and without an
 * apostrophe ("id" or "I'd", "its" or "it's") and words that sound alike ("your", "there", "then");
 * "were" and "we're" aren't here, the pairs can't tell them apart. French and Italian: the same
 * letters with and without an accent, both words ("a" or "à", "ou" or "où", Italian "e" or "è"),
 * which iOS leaves to its dictionary. */
internal object ContextWords {
    private val groups = mapOf(
        "en" to listOf(
            listOf("id", "I'd"), listOf("ill", "I'll"), listOf("hell", "he'll"), listOf("shell", "she'll"),
            listOf("wed", "we'd"), listOf("lets", "let's"), listOf("well", "we'll"),
            listOf("its", "it's"), listOf("your", "you're"), listOf("there", "their", "they're"), listOf("then", "than"),
        ),
        "fr" to listOf(listOf("a", "à"), listOf("ou", "où"), listOf("la", "là"), listOf("ca", "ça"), listOf("du", "dû"),
            listOf("sur", "sûr")),
        "it" to listOf(listOf("e", "è"), listOf("la", "là"), listOf("li", "lì"), listOf("da", "dà"), listOf("ne", "né"),
            listOf("se", "sé")),
        "es" to listOf(
            listOf("si", "sí"), listOf("tu", "tú"), listOf("el", "él"), listOf("mi", "mí"),
            listOf("se", "sé"), listOf("te", "té"), listOf("mas", "más"), listOf("esta", "está"),
            listOf("como", "cómo"), listOf("que", "qué"), listOf("quien", "quién"),
            listOf("quienes", "quiénes"), listOf("cual", "cuál"), listOf("cuales", "cuáles"),
            listOf("donde", "dónde"), listOf("cuando", "cuándo"),
            listOf("cuanto", "cuánto"), listOf("cuanta", "cuánta"),
            listOf("cuantos", "cuántos"), listOf("cuantas", "cuántas"),
            listOf("aun", "aún"), listOf("de", "dé"),
            listOf("este", "esté"), listOf("ano", "año"),
        ),
    )
    private val groupOf = groups.mapValues { (_, list) -> list.flatMap { group -> group.map { it.lowercase() to group } }.toMap() }
    // The pairs barely spell contractions (the books split "I'd" into "I" and "'d"), so a
    // contraction is scored as the words it stands for.
    private val expansions = mapOf(
        "i'd" to listOf(listOf("i", "would"), listOf("i", "had")), "i'll" to listOf(listOf("i", "will")),
        "he'll" to listOf(listOf("he", "will")), "she'll" to listOf(listOf("she", "will")),
        "we'd" to listOf(listOf("we", "would"), listOf("we", "had")), "let's" to listOf(listOf("let", "us")),
        "we'll" to listOf(listOf("we", "will")), "it's" to listOf(listOf("it", "is"), listOf("it", "has")),
        "you're" to listOf(listOf("you", "are")), "they're" to listOf(listOf("they", "are")),
    )
    // Nats the better word must win by, with the word before only and once the next word is known
    // too; changing only an apostrophe needs less than changing letters.
    private const val PREVIOUS_MARGIN = 3.0
    private const val NEXT_MARGIN = 1.5
    private const val LETTER_PREVIOUS_MARGIN = 6.0
    private const val LETTER_NEXT_MARGIN = 3.0
    private const val UNKNOWN = 15.0
    // Sentences start with "I'd" and "It's" far more often than the word list alone says.
    private const val SENTENCE_START = 3.0
    // "will", "would", "had" and "us" are followed by thousands of words in the pairs: a next word
    // that never follows one is evidence against the contraction ("till hell freezes").
    private const val MISSING_FOLLOWER = 5.0
    private val richFollowers = setOf("will", "would", "had", "us")
    private fun fold(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).filter { it !in '\u0300'..'\u036f' }

    /** Whether [language] has words its context decides. */
    fun decides(language: String) = language in groups

    private fun cost(model: TypingModel, word: String, previous: String?, next: String?, startsSentence: Boolean): Double {
        val expanded = if (model.language == "en") expansions[word.lowercase()] else null
        var best = Double.POSITIVE_INFINITY
        for (words in expanded ?: listOf(listOf(word.lowercase()))) {
            var cost = model.cost(words[0], previous) ?: UNKNOWN
            for (k in 1 until words.size) cost += model.cost(words[k], words[k - 1]) ?: UNKNOWN
            if (next != null) {
                val last = words.last()
                cost += model.cost(next, last) ?: UNKNOWN
                if (last in richFollowers && !model.hasPair(last, next)) cost += MISSING_FOLLOWER
            }
            best = minOf(best, cost)
        }
        return if (expanded != null && startsSentence) best - SENTENCE_START else best
    }

    // Spanish's accent pairs carry grammar more reliably than a small bigram corpus does. These
    // rules only fire in constructions that are not meaningfully ambiguous; everything else still
    // falls through to the pair-cost choice below.
    private val spanishSecondPerson = setOf("vienes", "tienes", "estas", "estás", "eres", "vas", "haces", "puedes",
        "quieres", "sabes", "dices", "hablas", "llegas", "entras", "miras", "comes", "bebes", "escribes")
    private val spanishThirdPersonVerbs = setOf(
        "viene", "vino", "está", "esta", "es", "va", "fue", "era", "estaba", "tiene", "tuvo",
        "hace", "hizo", "dijo", "dice", "habla", "habló", "puede", "pudo", "quiere", "quiso",
        "sabe", "supo", "llega", "llegó", "entra", "entró", "mira", "miró", "come", "comió",
        "bebe", "bebió", "escribe", "escribió", "vive", "vivió", "trabaja", "trabajó",
        "cree", "piensa", "siente", "busca", "necesita", "toma", "da", "dio", "ve", "vio",
        "oye", "oyó", "pone", "puso", "sale", "salió", "vuelve", "volvió", "queda", "quedó",
        "llama", "llamó", "lleva", "llevó", "deja", "dejó", "sigue", "siguió", "empieza",
        "termina", "ayuda", "usa", "manda", "envía", "compra", "vende", "abre", "cierra",
        "corre", "camina", "duerme", "espera", "recuerda", "olvida", "explica", "pregunta",
        "responde", "no", "también", "tampoco", "ya", "nunca", "siempre", "todavía",
    )
    private val spanishPrepositions = setOf("a", "de", "para", "por", "con", "sin", "sobre", "según", "hacia", "entre", "contra")
    private val spanishAffirmationVerbs = setOf("dijo", "dice", "dijeron", "dicen", "afirmó", "afirma", "respondió",
        "responde", "contestó", "contesta", "asintió", "confirmó", "confirma")
    private val spanishPredicateWords = setOf("bien", "mal", "mejor", "peor", "aquí", "ahí", "alli", "allí", "lista", "listo",
        "cansada", "cansado", "contenta", "contento", "en", "con", "sin", "muy", "tan", "ya", "todavia", "todavía")
    private val spanishEstaNounFollowers = setOf(
        "casa", "noche", "mañana", "semana", "vez", "ciudad", "mujer", "persona", "hora", "tarde",
        "parte", "forma", "cosa", "vida", "idea", "mesa", "calle", "puerta", "gente", "foto",
    )
    private val spanishEstaStrongPrev = setOf("cómo", "dónde", "quién", "qué", "aquí", "ahí", "allí")
    private val spanishEstaClausePrev = setOf("no", "ya", "todavía", "siempre")
    private val spanishMiNonNominalFollowers = setOf(
        "y", "o", "u", "e", "ni", "pero", "sino", "porque", "aunque", "que", "cuando", "donde", "como", "si",
        "a", "de", "del", "al", "en", "con", "sin", "por", "para", "sobre", "hacia", "hasta", "desde",
        "no", "sí", "me", "te", "se", "le", "lo", "la", "es", "son", "fue", "era", "está", "estaba", "va", "voy",
        "también", "tampoco", "ya", "aún", "solo", "sólo", "mismo", "misma",
    )
    private val spanishAunConcessiveFollowers = setOf("cuando", "así", "asi", "con", "sin", "los", "las")
    private val spanishTeaModifiers = setOf("verde", "negro", "rojo", "blanco", "helado", "caliente", "frío", "frio", "con")
    private val spanishTeaDeterminers = setOf("un", "el", "este", "ese", "mi", "tu", "su")
    private val spanishInterrogativeContext = setOf("preguntó", "pregunta", "preguntas", "sé", "¿", "¡")
    private val spanishInvertedClausePrev = setOf(
        "¿", "¡", "por", "a", "con", "de", "y", "para", "desde", "hacia", "o", "en", "sin", "entre", "sobre", "hasta", "pero", "ni",
    )
    private fun isClosingPunct(c: Char?) = c != null && c != ' ' && c in ".,;:!?)\"\u201D\u2019]}\u2026"
    private fun spanishChoice(
        lower: String,
        previous: String?,
        next: String?,
        ending: Char? = null,
        inInvertedClause: Boolean = false,
    ): String? {
        val punctEnd = isClosingPunct(ending)
        val inInterrogative = previous in spanishInterrogativeContext ||
            previous?.startsWith("¿") == true || previous?.startsWith("¡") == true
        val invertedInterrogative = inInvertedClause && (
            previous == null || previous in spanishInvertedClausePrev ||
                previous.startsWith("¿") || previous.startsWith("¡")
            )
        val whAccent = invertedInterrogative || (inInterrogative && (previous == "¿" || previous == "¡" || previous in setOf("preguntó", "pregunta", "preguntas", "sé")))
        return when (lower) {
            "si" -> when {
                previous in spanishAffirmationVerbs -> "sí"
                ending == ',' -> "sí"
                previous == "que" && (punctEnd || next in setOf("o", "pero", "claro", "por", "también", "tampoco")) -> "sí"
                previous == "por" && next in setOf("mismo", "misma", "mismos", "mismas", "solo", "sola", "solos", "solas") -> "sí"
                punctEnd && previous != "por" && previous != "y" && ending != null && ending in ".!?" -> "sí"
                else -> null
            }
            "tu" -> if (next in spanishSecondPerson) "tú" else null
            "el" -> when {
                next in spanishThirdPersonVerbs -> "él"
                previous in spanishPrepositions && (punctEnd ||
                    (next != null && (next.firstOrNull()?.let { it in ".,;:!?)\"" } == true || next in spanishMiNonNominalFollowers))) -> "él"
                else -> null
            }
            "mi" -> if (previous in spanishPrepositions && (punctEnd ||
                (next != null && (next.firstOrNull()?.let { it in ".,;:!?)\"" } == true || next in spanishMiNonNominalFollowers)))
            ) "mí" else null
            "se" -> if (previous == "yo") "sé" else null
            "te" -> if (
                previous == "un" ||
                previous == "de" ||
                next in spanishTeaModifiers ||
                (punctEnd && previous in spanishTeaDeterminers)
            ) "té" else null
            "mas" -> if (next != null || ending != null) "más" else null
            "esta" -> when {
                previous in spanishEstaStrongPrev -> "está"
                next in spanishPredicateWords -> "está"
                previous in spanishEstaClausePrev && (punctEnd || (next != null && next !in spanishEstaNounFollowers)) -> "está"
                previous in setOf("él", "ella", "usted") && next !in spanishEstaNounFollowers -> "está"
                else -> null
            }
            "este" -> if (previous in setOf("que", "cuando", "aunque", "ojalá", "mientras", "donde") &&
                (punctEnd || next in spanishPredicateWords)
            ) "esté" else null
            "aun" -> if (
                previous == "no" ||
                (previous == "y" && (punctEnd || (next != null && next !in spanishAunConcessiveFollowers))) ||
                next in setOf("no", "está", "esta", "es", "son", "hay", "tiene", "más", "mas", "mejor")
            ) "aún" else null
            "como" -> if (inInterrogative || invertedInterrogative) "cómo" else null
            "que" -> if (invertedInterrogative || previous == "¿" || previous == "¡" || previous?.startsWith("¿") == true || previous?.startsWith("¡") == true) "qué" else null
            "quien" -> if (whAccent) "quién" else null
            "quienes" -> if (whAccent) "quiénes" else null
            "cual" -> if (whAccent) "cuál" else null
            "cuales" -> if (whAccent) "cuáles" else null
            "donde" -> if (whAccent) "dónde" else null
            "cuando" -> if (whAccent) "cuándo" else null
            "cuanto" -> if (whAccent) "cuánto" else null
            "cuanta" -> if (whAccent) "cuánta" else null
            "cuantos" -> if (whAccent) "cuántos" else null
            "cuantas" -> if (whAccent) "cuántas" else null
            else -> null
        }
    }

    /** The word of `word`'s group the words around it make clearly likelier, cased as `word`, or
     * null to keep it. `previous` and `next` are lowercase, null when unknown. */
    fun choice(
        model: TypingModel,
        word: String,
        previous: String?,
        next: String?,
        startsSentence: Boolean,
        ending: Char? = null,
        inInvertedClause: Boolean = false,
    ): String? {
        val lower = word.lowercase()
        val group = groupOf[model.language]?.get(lower) ?: return null
        if (model.language == "es") {
            spanishChoice(lower, previous?.lowercase(), next?.lowercase(), ending, inInvertedClause)?.let { chosen ->
                return if (word.first().isUpperCase()) chosen.replaceFirstChar { it.uppercase() } else chosen
            }
        }
        val own = cost(model, word, previous, next, startsSentence)
        var best: String? = null
        var bestCost = Double.POSITIVE_INFINITY
        for (other in group) {
            if (other.lowercase() == lower) continue
            val c = cost(model, other, previous, next, startsSentence)
            if (c < bestCost) { best = other; bestCost = c }
        }
        best ?: return null
        val sameLetters = fold(best.replace("'", "").lowercase()) == fold(lower.replace("'", ""))
        val margin = when {
            sameLetters -> if (next == null) PREVIOUS_MARGIN else NEXT_MARGIN
            else -> if (next == null) LETTER_PREVIOUS_MARGIN else LETTER_NEXT_MARGIN
        }
        if (own - bestCost < margin) return null
        // A capital first letter carries over (a sentence's start), except the I of "I'd", which comes off.
        val startsWithI = word.startsWith("I'") && word.drop(2).all { it.isLowerCase() }
        return if (word.first().isUpperCase() && !startsWithI) best.replaceFirstChar { it.uppercase() } else best
    }
}
