package ly.anoma.hex.typing

import java.nio.ByteBuffer

/** How often the books write each word with a capital (`<lang>.capitals`, beside the model): one
 * `word<TAB>percent` line per lowercase word, sorted by its UTF-8 bytes, memory-mapped and searched
 * in place. It lists the model's words written with a capital at least half the time, and names
 * outside the model (`benchmark/typing/build-capitals.py`); German's is iOS's `de.capitals`. */
internal class Capitals(private val data: ByteBuffer) {
    /** The capitalised share (50–100) of `word`, lowercase, or -1 when the list doesn't have it. */
    fun percent(word: String): Int {
        val limit = data.limit()
        if (limit <= 0) return -1
        val key = word.toByteArray(Charsets.UTF_8)
        var lo = 0
        var hi = limit
        while (lo < hi) {
            var at = (lo + hi) ushr 1
            while (at > lo && at > 0 && data.get(at - 1) != NEWLINE) at--
            var tab = at
            while (tab < limit && data.get(tab) != TAB && data.get(tab) != NEWLINE) tab++
            if (tab >= limit || data.get(tab) != TAB) return -1
            var end = tab
            while (end < limit && data.get(end) != NEWLINE) end++
            var cmp = 0
            for (i in 0 until minOf(key.size, tab - at)) {
                cmp = (data.get(at + i).toInt() and 255) - (key[i].toInt() and 255)
                if (cmp != 0) break
            }
            if (cmp == 0) cmp = (tab - at) - key.size
            if (cmp == 0) {
                if (tab + 1 >= end) return -1
                var value = 0
                for (i in tab + 1 until end) {
                    val d = data.get(i) - ZERO
                    if (d !in 0..9) return -1
                    value = value * 10 + d
                }
                return value
            }
            if (cmp < 0) lo = end + 1 else hi = at
        }
        return -1
    }

    private companion object {
        const val NEWLINE: Byte = 10
        const val TAB: Byte = 9
        const val ZERO: Byte = 48
    }
}
