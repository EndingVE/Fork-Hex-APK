package ly.anoma.hex.speech

/** Builds Whisper's bounded initial prompt from local-only context and custom vocabulary. */
internal object WhisperPromptBuilder {
    private const val MAX_PROMPT_CHARS = 480
    private const val MAX_VOCABULARY_CHARS = 280
    private const val MAX_CONTEXT_CHARS = 120
    private const val SPANISH_SEED = "Español con tildes y signos ¿? ¡!."
    private const val BILINGUAL_SEED = "Español con tildes ¿? ¡! and English technical terms."

    fun build(options: SpeechOptions): String? {
        val parts = ArrayList<String>(3)
        if (!options.translate && options.editorContext != AiEditorContext.SingleLine) {
            when {
                options.bilingualDictation -> parts += BILINGUAL_SEED
                options.spoken == DictationLanguage.Spanish -> parts += SPANISH_SEED
            }
        }

        val vocabulary = boundedVocabulary(options.vocabulary, options.learnedTerms)
        if (vocabulary.isNotEmpty()) parts += "Términos: $vocabulary"

        val context = options.localBeforeCursor
            ?.let { EditorContextSanitizer.sanitizeBeforeCursor(it) }
            ?.let { EditorContextSanitizer.tailAtWordBoundary(it, MAX_CONTEXT_CHARS) }
            .orEmpty()
        if (context.isNotBlank()) parts += context

        return parts.joinToString(" ")
            .take(MAX_PROMPT_CHARS)
            .trim()
            .ifEmpty { null }
    }

    private fun boundedVocabulary(terms: List<String>, learnedTerms: List<String>): String {
        val out = StringBuilder()
        val seen = HashSet<String>()
        for (raw in terms.asSequence() + learnedTerms.asSequence()) {
            val term = raw.trim()
            if (term.isEmpty()) continue
            val key = VocabularySpelling.normalizedKey(term)
            if (key.isEmpty() || !seen.add(key)) continue
            val added = if (out.isEmpty()) term.length else term.length + 2
            if (out.length + added > MAX_VOCABULARY_CHARS) break
            if (out.isNotEmpty()) out.append(", ")
            out.append(term)
        }
        return out.toString()
    }
}
