package ly.anoma.hex.keyboard

/** A slide left from delete, as on Gboard (black box, Pixel 8 emulator, API 36): past [start] the
 * word before the cursor is selected, one more every [step]; sliding back selects fewer, and lifting
 * deletes what is selected, or nothing. A press that moved more than [cancel] left types no delete. */
internal class DeleteGesture(private val start: Float, private val step: Float, private val cancel: Float, private val stillSlop: Float) {
    private var originX = 0f
    private var farthest = 0f
    private var moved = 0f
    fun down(x: Float) { originX = x; farthest = 0f; moved = 0f }
    /** How many words the finger asks for now. */
    fun move(x: Float): Int {
        val distance = originX - x
        farthest = maxOf(farthest, distance)
        moved = maxOf(moved, kotlin.math.abs(distance))
        return if (distance < start) 0 else ((distance - start) / step).toInt() + 1
    }
    /** Held still enough to repeat (Gboard stops repeating once the finger moves). */
    val still get() = moved < stillSlop
    /** Lifted without selecting: whether it still counts as a tap on delete. */
    val tap get() = farthest < cancel
}

/** Selects whole words back from the cursor while a delete slide runs. Words are what Option-Delete
 * takes on a Mac: the spaces and punctuation before the cursor go with the word in front of them. */
internal class DeleteSlide(private val target: KeyboardTextTarget, private val cursor: Int, before: String) {
    private val lengths = wordLengths(before)
    var words = 0
        private set

    fun select(count: Int) {
        val next = count.coerceIn(0, lengths.size)
        if (next == words) return
        words = next
        val start = if (next == 0) cursor.coerceAtLeast(0) else (cursor - lengths[next - 1]).coerceAtLeast(0)
        target.setSelection(start, cursor.coerceAtLeast(0))
    }

    companion object {
        /** The UTF-16 length of the last character of [before] as people see it (a grapheme cluster). */
        fun lastCharacter(before: String): Int {
            if (before.isEmpty()) return 0
            var start = 0
            var end = nextClusterEnd(before, 0)
            while (end < before.length) { start = end; end = nextClusterEnd(before, end) }
            return end - start
        }
        /** UTF-16 offsets that end each visible character, in order. Covers surrogate pairs,
         * combining marks, emoji modifiers and variation selectors, regional-indicator flags, and
         * zero-width-joiner chains. Android and recent host JVMs disagree about newer emoji, so the
         * keyboard uses this small deterministic subset of UAX #29. */
        fun clusterEnds(text: String): IntArray {
            val out = ArrayList<Int>()
            var at = 0
            while (at < text.length) { at = nextClusterEnd(text, at); out.add(at) }
            return out.toIntArray()
        }
        private fun extend(cp: Int): Boolean {
            val type = Character.getType(cp)
            return cp in 0x1F3FB..0x1F3FF || cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF ||
                cp in 0xE0020..0xE007F ||
                type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt()
        }
        private fun nextClusterEnd(text: String, start: Int): Int {
            var i = start
            var cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp in 0x1F1E6..0x1F1FF && i < text.length && text.codePointAt(i) in 0x1F1E6..0x1F1FF)
                i += Character.charCount(text.codePointAt(i))
            while (i < text.length) {
                cp = text.codePointAt(i)
                if (extend(cp)) { i += Character.charCount(cp); continue }
                if (cp == 0x200D && i + 1 < text.length) {
                    i += 1
                    val joined = text.codePointAt(i)
                    i += Character.charCount(joined)
                    continue
                }
                break
            }
            return i
        }
        /** Cumulative UTF-16 lengths of the last words of [before], nearest first. */
        fun wordLengths(before: String): IntArray {
            val out = ArrayList<Int>()
            var i = before.length
            while (i > 0) {
                while (i > 0 && !isWordCharacter(before, i)) i = previous(before, i)
                while (i > 0 && isWordCharacter(before, i)) i = previous(before, i)
                out.add(before.length - i)
            }
            return out.toIntArray()
        }
        private fun previous(text: String, i: Int) = if (i >= 2 && Character.isLowSurrogate(text[i - 1]) && Character.isHighSurrogate(text[i - 2])) i - 2 else i - 1
        /** Letters, digits, emoji and the apostrophe inside "don't" belong to a word. */
        private fun isWordCharacter(text: String, end: Int): Boolean {
            val c = text.codePointBefore(end)
            return Character.isLetterOrDigit(c) || c == '_'.code || c == '\''.code || c == '’'.code ||
                Character.getType(c) == Character.OTHER_SYMBOL.toInt() || Character.getType(c) == Character.NON_SPACING_MARK.toInt()
        }
    }
}
