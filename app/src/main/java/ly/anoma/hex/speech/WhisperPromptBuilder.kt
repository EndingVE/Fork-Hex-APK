package ly.anoma.hex.speech

/** Builds Whisper's bounded initial prompt from local-only context and custom vocabulary. */
internal object WhisperPromptBuilder {
    private const val MAX_PROMPT_CHARS = 480
    private const val MAX_VOCABULARY_CHARS = 280
    private const val MAX_CONTEXT_CHARS = 120
    private const val SPANISH_SEED = "Español con tildes y signos ¿? ¡!."

    fun build(options: SpeechOptions): String? {
        val parts = ArrayList<String>(3)
        if (!options.translate && options.spoken == DictationLanguage.Spanish) parts += SPANISH_SEED

        val vocabulary = boundedVocabulary(options.vocabulary)
        if (vocabulary.isNotEmpty()) parts += "Términos: $vocabulary"

        val context = options.localBeforeCursor?.let(::tailAtWordBoundary).orEmpty()
        if (context.isNotBlank()) parts += context

        return parts.joinToString(" ")
            .take(MAX_PROMPT_CHARS)
            .trim()
            .ifEmpty { null }
    }

    private fun boundedVocabulary(terms: List<String>): String {
        val out = StringBuilder()
        for (raw in terms) {
            val term = raw.trim()
            if (term.isEmpty()) continue
            val added = if (out.isEmpty()) term.length else term.length + 2
            if (out.length + added > MAX_VOCABULARY_CHARS) break
            if (out.isNotEmpty()) out.append(", ")
            out.append(term)
        }
        return out.toString()
    }

    private fun tailAtWordBoundary(text: String): String {
        if (text.length <= MAX_CONTEXT_CHARS) return text
        var start = text.length - MAX_CONTEXT_CHARS
        if (start > 0 && !text[start - 1].isWhitespace()) {
            var boundary = start
            while (boundary < text.length && text[boundary] != ' ' && text[boundary] != '\n' && text[boundary] != '\r') boundary++
            start = if (boundary < text.length) boundary + 1 else start
        }
        return text.substring(start)
    }
}
