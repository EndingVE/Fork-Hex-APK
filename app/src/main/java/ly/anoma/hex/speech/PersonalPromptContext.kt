package ly.anoma.hex.speech

/** Local personal writing context passed into prompt construction and bypass checks. */
internal data class PersonalPromptContext(
    val vocabulary: List<String> = emptyList(),
    val learnedTerms: List<String> = emptyList(),
    val aliases: Map<String, String> = emptyMap(),
    val styleProfile: String = "",
)
