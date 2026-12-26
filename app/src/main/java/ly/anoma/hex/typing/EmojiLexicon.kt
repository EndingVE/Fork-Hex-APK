package ly.anoma.hex.typing

import java.io.InputStream

/** Offline keyword-to-emoji lexicon. The TSV is ASCII-folded and sorted; lookups binary-search the
 * keyword array and return the stored immutable emoji list without building a new result. */
internal class EmojiLexicon private constructor(
    private val exact: HashMap<String, List<String>>,
    private val keywords: Array<String>,
) {
    internal data class Match(val emojis: List<String>, val matchedByPrefix: Boolean)

    val size get() = keywords.size

    /** Emojis for an exact keyword, or for its completion when the folded token is at least four
     * letters and either matches one keyword or all matching keywords share the same primary emoji
     * (returning the shortest match's emojis). [token] must already be lowercase ASCII as produced
     * by [foldAscii]. */
    fun lookupFoldedMatch(token: String): Match? {
        exact[token]?.let { return Match(it, matchedByPrefix = false) }
        if (token.length < 4 || keywords.isEmpty()) return null
        val at = lowerBound(token)
        if (at >= keywords.size || !keywords[at].startsWith(token)) return null
        val firstList = exact[keywords[at]] ?: return null
        if (at + 1 >= keywords.size || !keywords[at + 1].startsWith(token)) {
            return Match(firstList, matchedByPrefix = true)
        }
        val primary = firstList.firstOrNull() ?: return null
        var shortestKey = keywords[at]
        var shortestList = firstList
        var i = at + 1
        while (i < keywords.size && keywords[i].startsWith(token)) {
            val k = keywords[i]
            val list = exact[k] ?: return null
            if (list.firstOrNull() != primary) return null
            if (k.length < shortestKey.length) {
                shortestKey = k
                shortestList = list
            }
            i++
        }
        return Match(shortestList, matchedByPrefix = true)
    }

    fun lookupFolded(token: String): List<String>? = lookupFoldedMatch(token)?.emojis

    /** Folding is the caller's one normalization step; after it, [lookupFolded] itself allocates no result. */
    fun lookup(token: String): List<String>? = foldAscii(token)?.let(::lookupFolded)

    fun exact(token: String): List<String>? = exact[token]

    private fun lowerBound(token: String): Int {
        var lo = 0
        var hi = keywords.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (keywords[mid] < token) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        fun load(input: InputStream): EmojiLexicon {
            val entries = LinkedHashMap<String, List<String>>()
            input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank() || line.startsWith('#')) continue
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    val keyword = line.substring(0, tab).trim()
                    val emojis = line.substring(tab + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (keyword.isEmpty() || emojis.isEmpty() || foldAscii(keyword) != keyword) continue
                    entries[keyword] = ((entries[keyword] ?: emptyList()) + emojis).distinct()
                }
            }
            val sorted = entries.keys.sorted()
            val exact = HashMap<String, List<String>>(entries.size * 2)
            for (key in sorted) exact[key] = entries.getValue(key)
            return EmojiLexicon(exact, sorted.toTypedArray())
        }

        /** Lowercase ASCII folding for the Spanish/English keyword surface. Returns null when the
         * token has no letters eligible for the lexicon; combining-accent input is handled through
         * the common precomposed Latin-1 forms without a Normalizer allocation. */
        fun foldAscii(raw: String): String? {
            var start = 0
            var end = raw.length
            while (start < end && raw[start].isWhitespace()) start++
            while (end > start && raw[end - 1].isWhitespace()) end--
            if (start == end) return null

            var simple = true
            for (i in start until end) {
                val c = raw[i]
                if (c in 'A'..'Z' || c.code >= 0xC0) {
                    simple = false
                    break
                }
            }
            if (simple) return if (start == 0 && end == raw.length) raw else raw.substring(start, end)

            val out = StringBuilder(end - start)
            for (i in start until end) {
                val c = raw[i]
                if (c in '\u0300'..'\u036f') continue
                val folded = when (c) {
                    'á', 'à', 'ä', 'â', 'ā', 'ã', 'Á', 'À', 'Ä', 'Â', 'Ā', 'Ã' -> 'a'
                    'é', 'è', 'ë', 'ê', 'ē', 'É', 'È', 'Ë', 'Ê', 'Ē' -> 'e'
                    'í', 'ì', 'ï', 'î', 'ī', 'Í', 'Ì', 'Ï', 'Î', 'Ī' -> 'i'
                    'ó', 'ò', 'ö', 'ô', 'ō', 'õ', 'Ó', 'Ò', 'Ö', 'Ô', 'Ō', 'Õ' -> 'o'
                    'ú', 'ù', 'ü', 'û', 'ū', 'Ú', 'Ù', 'Ü', 'Û', 'Ū' -> 'u'
                    'ñ', 'Ñ' -> 'n'
                    'ç', 'Ç' -> 'c'
                    else -> c.lowercaseChar()
                }
                out.append(folded)
            }
            return out.toString()
        }
    }
}
