package ly.anoma.hex.keyboard

/** Where spaces go, as Gboard puts them (black box, Pixel 8 emulator, API 36), and iPhone Hex where
 * Gboard differs for the worse. */
internal object SpaceRules {
    /** Two spaces this close together after a word become ". " (Gboard: 0.87 s did, 1.07 s didn't). */
    const val DOUBLE_SPACE_MS = 950L

    /** Marks that take the space a picked suggestion typed ("Hello" picked, then "," gives "Hello,"). */
    const val CLAUSE_MARKS = ",.!?;:)]}»”’…"

    /** What goes against the word before rather than after a space a pick held (iPhone Hex's joiners). */
    const val JOINERS = ",.!?;:)]}'-/\"»…"

    /** Whether ". " may replace the space that ends [before]: follows a letter, digit, or closing
     * quote/bracket, while skipping URLs, emails, paths, and tokens containing internal periods. */
    fun periodFits(before: String): Boolean {
        if (before.length < 2 || before.last() != ' ') return false
        val prev = before[before.length - 2]
        if (!prev.isLetterOrDigit() && prev !in ")]\"»”’") return false
        var start = before.length - 2
        while (start > 0 && !before[start - 1].isWhitespace()) start--
        val token = before.substring(start, before.length - 1)
        if ("://" in token || '@' in token || '/' in token) return false
        val core = token.trimEnd(')', ']', '"', '»', '”', '’')
        return '.' !in core
    }

    /** Whether the text after the cursor already separates the word before it from what follows: a
     * space (not a line break) or a closing mark. A picked word then holds its space (iPhone Hex
     * #2214): Gboard steps over the space instead, and a word typed next joins the one after it. */
    fun separates(after: String?): Boolean {
        val first = after?.firstOrNull() ?: return false
        if (first.isWhitespace()) return first != '\n'
        return first in ".,!?;:)]}\"'»…"
    }
}
