package ly.anoma.hex.ai

import ly.anoma.hex.speech.AiConfig

internal data class ExtractedTarget(
    val text: String,
    val isSelection: Boolean,
    val deleteBeforeCount: Int,
    val leadingWhitespace: String,
    val trailingWhitespace: String,
    val tooLong: Boolean = false,
)

internal object TextTargetExtractor {
    private val whitespace = Regex("\\s+")

    fun extract(
        selectedText: String?,
        beforeCursor: String,
        maxChars: Int = 600,
    ): ExtractedTarget? {
        if (maxChars <= 0) return null

        if (!selectedText.isNullOrBlank()) {
            if (selectedText.length > maxChars) {
                return ExtractedTarget(
                    text = "",
                    isSelection = true,
                    deleteBeforeCount = 0,
                    leadingWhitespace = "",
                    trailingWhitespace = "",
                    tooLong = true,
                )
            }
            val parts = splitOuterWhitespace(selectedText) ?: return null
            if (!meetsMinimum(parts.core)) return null
            return ExtractedTarget(
                text = parts.core,
                isSelection = true,
                deleteBeforeCount = 0,
                leadingWhitespace = parts.leading,
                trailingWhitespace = parts.trailing,
            )
        }

        if (beforeCursor.isEmpty()) return null
        val lastNewline = beforeCursor.lastIndexOf('\n')
        val paragraph = if (lastNewline >= 0) beforeCursor.substring(lastNewline + 1) else beforeCursor
        if (paragraph.isBlank()) return null

        val slice = if (paragraph.length <= maxChars) {
            paragraph
        } else {
            var start = paragraph.length - maxChars
            if (start > 0 && !paragraph[start - 1].isWhitespace()) {
                var boundary = start
                while (boundary < paragraph.length && !paragraph[boundary].isWhitespace()) {
                    boundary++
                }
                if (boundary < paragraph.length) {
                    start = boundary + 1
                }
            }
            paragraph.substring(start)
        }

        val parts = splitOuterWhitespace(slice) ?: return null
        if (!meetsMinimum(parts.core)) return null
        return ExtractedTarget(
            text = parts.core,
            isSelection = false,
            deleteBeforeCount = slice.length,
            leadingWhitespace = parts.leading,
            trailingWhitespace = parts.trailing,
        )
    }

    private data class OuterParts(val leading: String, val core: String, val trailing: String)

    private fun splitOuterWhitespace(text: String): OuterParts? {
        val firstNonWs = text.indexOfFirst { !it.isWhitespace() }
        if (firstNonWs < 0) return null
        val lastNonWs = text.indexOfLast { !it.isWhitespace() }
        return OuterParts(
            leading = text.substring(0, firstNonWs),
            core = text.substring(firstNonWs, lastNonWs + 1),
            trailing = text.substring(lastNonWs + 1),
        )
    }

    private fun meetsMinimum(text: String): Boolean {
        if (text.none(Char::isLetter)) return false
        val words = text.split(whitespace).count { it.isNotEmpty() }
        if (words >= AiConfig.MIN_WORDS_FOR_AI) return true
        val nonSpaceChars = text.count { !it.isWhitespace() }
        return nonSpaceChars >= 4
    }
}
