package ly.anoma.hex.speech

internal object DictationPostProcessor {
    fun process(
        raw: String,
        options: SpeechOptions,
        rewriter: TranscriptRewriter?,
        cancel: RewriteCancel,
        onStructuring: () -> Unit = {},
        isCommonWord: ((String) -> Boolean)? = null,
    ): String = processDetailed(raw, options, rewriter, cancel, onStructuring, isCommonWord).text.orEmpty()

    fun processDetailed(
        raw: String,
        options: SpeechOptions,
        rewriter: TranscriptRewriter?,
        cancel: RewriteCancel,
        onStructuring: () -> Unit = {},
        isCommonWord: ((String) -> Boolean)? = null,
    ): RewriteResult {
        if (raw.isBlank()) return RewriteResult("")
        val input = if (isCommonWord != null && options.vocabulary.isNotEmpty()) {
            VocabularySpelling.apply(options.vocabulary, raw, isCommonWord)
        } else {
            raw
        }
        var rewriteFailure: FallbackReason? = null
        if (rewriter != null && RewritePolicy.shouldRewrite(raw, options)) {
            val prepared = if (isCommonWord != null) {
                input.trim()
            } else {
                VocabularySpelling.apply(options.vocabulary, raw.trim())
            }
            onStructuring()
            val rewritten = rewriter.rewriteDetailed(prepared, options, cancel)
            if (cancel.cancelled) return RewriteResult("", fallbackReason = FallbackReason.Cancelled)
            rewriteFailure = rewritten.fallbackReason
            if (!rewritten.text.isNullOrBlank()) {
                val finalText = SpokenText.finishRewritten(rewritten.text, options)
                if (finalText.isNotEmpty()) {
                    return RewriteResult(finalText, aiUsedContext = rewritten.aiUsedContext)
                }
                rewriteFailure = rewriteFailure ?: FallbackReason.InvalidResponse
            }
        }
        return RewriteResult(SpokenText.format(input, options), fallbackReason = rewriteFailure)
    }
}
