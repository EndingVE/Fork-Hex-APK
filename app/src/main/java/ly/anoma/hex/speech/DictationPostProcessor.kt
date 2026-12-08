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
        asrModel: SpeechModel? = null,
    ): RewriteResult {
        if (raw.isBlank()) return RewriteResult("", rawAsr = "", asrModel = asrModel)
        val rawTrimmed = raw.trim()
        val input = if (options.vocabulary.isNotEmpty() || options.aliases.isNotEmpty()) {
            VocabularySpelling.apply(options.vocabulary, raw, isCommonWord, options.aliases)
        } else {
            raw
        }
        var rewriteFailure: FallbackReason? = null
        if (rewriter != null && RewritePolicy.shouldRewrite(input, options)) {
            val prepared = input.trim()
            onStructuring()
            val rewritten = rewriter.rewriteDetailed(prepared, options, cancel)
            if (cancel.cancelled) {
                return RewriteResult("", fallbackReason = FallbackReason.Cancelled, rawAsr = rawTrimmed, asrModel = asrModel)
            }
            rewriteFailure = rewritten.fallbackReason
            if (!rewritten.text.isNullOrBlank()) {
                val finalText = SpokenText.finishRewritten(rewritten.text, options)
                if (finalText.isNotEmpty()) {
                    return RewriteResult(
                        text = finalText,
                        aiUsedContext = rewritten.aiUsedContext,
                        rawAsr = rawTrimmed,
                        asrModel = asrModel,
                    )
                }
                rewriteFailure = rewriteFailure ?: FallbackReason.InvalidResponse
            }
        }
        return RewriteResult(
            text = SpokenText.format(input, options, alreadySpelled = true),
            fallbackReason = rewriteFailure,
            rawAsr = rawTrimmed,
            asrModel = asrModel,
        )
    }
}
