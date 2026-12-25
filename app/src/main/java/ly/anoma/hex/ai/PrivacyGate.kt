package ly.anoma.hex.ai

internal data class PrivacyGate(
    val secure: Boolean,
    val incognito: Boolean = false,
    val sensitiveEditor: Boolean = false,
    val allowCloud: Boolean,
) {
    val permitsCloud: Boolean
        get() = allowCloud && !secure && !incognito && !sensitiveEditor
}
