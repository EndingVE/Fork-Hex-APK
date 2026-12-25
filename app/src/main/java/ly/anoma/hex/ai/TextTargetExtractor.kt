package ly.anoma.hex.ai

import ly.anoma.hex.speech.AiConfig

internal data class TargetAnchor(
    val sessionId: Long = 0L,
    val packageName: String = "",
    val fieldId: Int = 0,
    val selStart: Int = -1,
    val selEnd: Int = -1,
)

internal data class ExtractedTarget(
    val text: String,
    val isSelection: Boolean,
    val deleteBeforeCount: Int,
    val leadingWhitespace: String,
    val trailingWhitespace: String,
    val tooLong: Boolean = false,
    val anchor: TargetAnchor = TargetAnchor(),
    val truncatedParagraph: Boolean = false,
    val hasAfterCursor: Boolean = false,
    val selectionUnreadable: Boolean = false,
    val deleteAfterCount: Int = 0,
)

internal object TextTargetExtractor {
    private val whitespace = Regex("\\s+")

    fun extract(
        selectedText: String?,
        beforeCursor: String,
        maxChars: Int = 600,
        afterCursor: String = "",
        selStart: Int = -1,
        selEnd: Int = -1,
        anchor: TargetAnchor = TargetAnchor(),
    ): ExtractedTarget? {
        if (maxChars <= 0) return null

        if (selStart >= 0 && selEnd >= 0 && selStart != selEnd && selectedText == null) {
            return ExtractedTarget(
                text = "",
                isSelection = true,
                deleteBeforeCount = 0,
                leadingWhitespace = "",
                trailingWhitespace = "",
                anchor = anchor,
                selectionUnreadable = true,
            )
        }

        if (!selectedText.isNullOrBlank()) {
            if (selectedText.length > maxChars) {
                return ExtractedTarget(
                    text = "",
                    isSelection = true,
                    deleteBeforeCount = 0,
                    leadingWhitespace = "",
                    trailingWhitespace = "",
                    tooLong = true,
                    anchor = anchor,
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
                anchor = anchor,
            )
        }

        val lastNewline = beforeCursor.lastIndexOf('\n')
        val beforeParagraph = if (lastNewline >= 0) beforeCursor.substring(lastNewline + 1) else beforeCursor

        val hasAfterCursor = afterCursor.isNotEmpty()
        val afterParagraph = if (hasAfterCursor) {
            val firstNewline = afterCursor.indexOf('\n')
            if (firstNewline >= 0) afterCursor.substring(0, firstNewline) else afterCursor
        } else {
            ""
        }

        if (beforeParagraph.isEmpty() && afterParagraph.isEmpty()) return null
        if ((beforeParagraph + afterParagraph).isBlank()) return null

        val includeAfter: String
        val beforeBudget: Int
        val truncatedParagraph: Boolean
        if (beforeParagraph.length + afterParagraph.length <= maxChars) {
            includeAfter = afterParagraph
            beforeBudget = beforeParagraph.length
            truncatedParagraph = false
        } else if (afterParagraph.isNotEmpty() && afterParagraph.length < maxChars && afterParagraph.length <= maxChars / 2) {
            includeAfter = afterParagraph
            beforeBudget = maxChars - afterParagraph.length
            truncatedParagraph = true
        } else {
            includeAfter = ""
            beforeBudget = maxChars
            truncatedParagraph = beforeParagraph.length > maxChars || afterParagraph.isNotEmpty()
        }

        val beforeSlice = sliceTailAtBoundary(beforeParagraph, beforeBudget)
        val combined = beforeSlice + includeAfter
        if (combined.isBlank()) return null

        val parts = splitOuterWhitespace(combined) ?: return null
        if (!meetsMinimum(parts.core)) return null
        return ExtractedTarget(
            text = parts.core,
            isSelection = false,
            deleteBeforeCount = beforeSlice.length,
            leadingWhitespace = parts.leading,
            trailingWhitespace = parts.trailing,
            anchor = anchor,
            truncatedParagraph = truncatedParagraph,
            hasAfterCursor = hasAfterCursor,
            deleteAfterCount = includeAfter.length,
        )
    }

    private fun sliceTailAtBoundary(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var start = text.length - maxChars
        if (start > 0 && isInsideSurrogatePair(text, start)) {
            start++
        }
        if (start < text.length && !text[start - 1].isWhitespace()) {
            var boundary = start
            while (boundary < text.length && !text[boundary].isWhitespace()) {
                boundary++
            }
            if (boundary < text.length) {
                start = boundary + 1
            }
        }
        if (start > 0 && start < text.length && isInsideSurrogatePair(text, start)) {
            start++
        }
        return if (start >= text.length) "" else text.substring(start)
    }

    private fun isInsideSurrogatePair(text: String, index: Int): Boolean =
        index > 0 &&
            index < text.length &&
            Character.isLowSurrogate(text[index]) &&
            Character.isHighSurrogate(text[index - 1])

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
