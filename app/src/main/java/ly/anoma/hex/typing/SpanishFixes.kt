package ly.anoma.hex.typing

import java.text.Normalizer

// Unambiguous missing-accent spellings and common transpositions for Spanish.
// Ambiguous verb/noun homographs (e.g. "publico", "numero", "esta", "como") are intentionally excluded.
internal val spanishFixes = mapOf(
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

// Compound double-pronoun suffixes checked before single-pronoun suffixes.
private val spanishEncliticSuffixes = listOf(
    "melo", "mela", "melos", "melas",
    "telo", "tela", "telos", "telas",
    "selo", "sela", "selos", "selas",
    "noslo", "nosla", "noslos", "noslas",
    "oslo", "osla", "oslos", "oslas",
    "nos", "los", "las", "les",
    "me", "te", "se", "le", "lo", "la", "os",
)

private fun stripAccentsEs(s: String): String {
    var hasNonAscii = false
    for (i in s.indices) if (s[i].code > 127) { hasNonAscii = true; break }
    if (!hasNonAscii) return s
    return Normalizer.normalize(s, Normalizer.Form.NFD).filter { it !in '\u0300'..'\u036f' }
}

/**
 * Lightweight Spanish enclitic pronoun validator (e.g. "dámelo", "hacérselo", "decirme",
 * "dígame", "vámonos") so valid verb+pronoun forms absent from the bundled lexicon are not
 * falsely autocorrected into unrelated words.
 */
internal fun isValidSpanishEnclitic(word: String, model: TypingModel): Boolean {
    if (model.language != "es") return false
    val lower = word.lowercase()
    if (lower.length < 4 || lower.any { !it.isLetter() }) return false
    fun stemKnown(stem: String): Boolean {
        if (stem.length < 2) return false
        if (model.index(stem) >= 0) return true
        val plain = stripAccentsEs(stem)
        return plain != stem && model.index(plain) >= 0
    }
    for (suffix in spanishEncliticSuffixes) {
        if (!lower.endsWith(suffix)) continue
        val stemLen = lower.length - suffix.length
        if (stemLen < 2) continue
        val stem = lower.substring(0, stemLen)
        val plainStem = stripAccentsEs(stem)
        val last = plainStem.last()
        if (last !in "aeiourn" && last != 'd') continue
        // Imperative 1st-person plural drops final 's' before "nos" ("vámonos" -> "vamos").
        if (suffix == "nos" && plainStem.endsWith("mo") && stemKnown(plainStem + "s")) return true
        // Common infinitive + pronoun ("decirme", "hacérselo", "contarme", "verlo") or verb stem ("dámelo", "dígame").
        if (stemKnown(stem)) return true
        if (last == 'r' && plainStem.length >= 3 && stemKnown(plainStem)) return true
    }
    return false
}
