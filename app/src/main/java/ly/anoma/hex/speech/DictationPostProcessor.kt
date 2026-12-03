package ly.anoma.hex.speech

internal object DictationPostProcessor {
    fun process(
        raw: String,
        options: SpeechOptions,
        rewriter: TranscriptRewriter?,
        cancel: RewriteCancel,
        onStructuring: () -> Unit = {},
    ): String {
        if (raw.isBlank()) return ""
        if (rewriter != null && RewritePolicy.shouldRewrite(raw, options)) {
            val prepared = VocabularySpelling.apply(options.vocabulary, raw.trim())
            onStructuring()
            val rewritten = rewriter.rewrite(prepared, options, cancel)
            if (cancel.cancelled) return ""
            if (!rewritten.isNullOrBlank()) {
                val finalText = SpokenText.finishRewritten(rewritten, options)
                if (finalText.isNotEmpty()) return finalText
            }
        }
        return SpokenText.format(raw, options)
    }
}
