package ly.anoma.hex.speech

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

/** iOS's VocabularySpelling and CustomVocabularySettings.sanitize. Rewrites words a transcript
 * likely misheard to the vocabulary's spelling, matching across case, spaces, tabs, a single hyphen
 * and possessive apostrophes, and never changing anything outside a matched span. The listed
 * spelling is kept exactly, even at a sentence start. A term that spells its own boundaries
 * ("iPhone 7", "X-ray") matches them exactly, and a compound ("WeChat") also matches the plain
 * phrase ("we chat"). A word with its own apostrophe only matches a term that has one.
 * Characters are grapheme clusters, as in Swift. */
internal object VocabularySpelling {
    const val maxTermCount = 100
    const val maxTermLength = 64
    private const val maxWindow = 4
    private const val maxAliasTokens = 6
    private val quotes = setOf("'", "’", "‘", "\"", "“", "”", "`")
    private val urlPattern = Regex("(?i)(?:https?://|www\\.|\\S+://)")
    private val spaceRun = Regex("\\s+")

    private class Spelling(val text: String, val apostrophe: Boolean, val compound: Boolean)
    private class Word(val start: Int, val end: Int, val key: String, val apostrophe: Boolean,
        val possessive: String?, val stemKey: String?, val stemApostrophe: Boolean)
    private class Match(val count: Int, val spelling: String, val possessive: String?)
    private class Fuzzy(val key: String, val phonetic: String, val spelling: Spelling)
    private data class CacheKey(val terms: List<String>, val aliases: Map<String, String>)
    private class CompiledIndex(
        val glued: Map<String, Spelling>,
        val phrases: Map<List<String>, Spelling>,
        val fuzzy: List<Fuzzy>,
        val aliasGlued: Map<String, Spelling>,
        val aliasPhrases: Map<List<String>, Spelling>,
        val windowLimit: Int,
    )

    private val cacheLock = Any()
    private var cacheFirst: Pair<CacheKey, CompiledIndex>? = null
    private var cacheSecond: Pair<CacheKey, CompiledIndex>? = null

    /** The letters and digits that decide whether two terms are the same word, so a term is
     * judged the same way in settings, the editor and dictation. */
    fun normalizedKey(term: String) = normalize(term)

    /** Trims each term and drops blanks, terms over 64 characters, terms whose key is shorter
     * than two characters, duplicate keys, and anything past the 100-term limit. */
    fun sanitize(rawTerms: List<String>): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>()
        for (raw in rawTerms) {
            val term = raw.trim()
            if (term.isEmpty() || length(term) > maxTermLength) continue
            val key = normalize(term)
            if (length(key) < 2 || !seen.add(key)) continue
            result += term
            if (result.size == maxTermCount) break
        }
        return result
    }

    fun apply(terms: List<String>, text: String, aliases: Map<String, String> = emptyMap()): String =
        applyInternal(terms, text, null, aliases)

    /** Exact spelling plus a deliberately narrow Spanish phonetic rescue for uncommon words. */
    fun apply(terms: List<String>, text: String, isCommonWord: (String) -> Boolean): String =
        applyInternal(terms, text, isCommonWord, emptyMap())

    fun apply(
        terms: List<String>,
        text: String,
        isCommonWord: ((String) -> Boolean)?,
        aliases: Map<String, String>,
    ): String = applyInternal(terms, text, isCommonWord, aliases)

    internal fun sanitizeAliases(
        raw: Map<String, String>,
        vocabulary: List<String>,
        isCommonWord: ((String) -> Boolean)? = null,
    ): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val vocabKeys = HashSet<String>(vocabulary.size)
        for (term in vocabulary) {
            val trimmed = term.trim()
            if (trimmed.isEmpty()) continue
            val key = normalize(trimmed)
            if (length(key) >= 2) vocabKeys.add(key)
        }
        val accepted = LinkedHashMap<String, String>()
        val seenFoldedFrom = HashSet<String>()
        val acceptedSources = HashSet<String>()
        val acceptedTargets = HashSet<String>()
        for ((rawFrom, rawTo) in raw) {
            val from = rawFrom.trim()
            val to = rawTo.trim()
            if (from.isEmpty() || to.isEmpty()) continue
            if (length(from) > maxTermLength || length(to) > maxTermLength) continue
            if ('@' in from || '@' in to || urlPattern.containsMatchIn(from) || urlPattern.containsMatchIn(to)) continue
            val fromWords = termWordKeys(from)
            if (fromWords.isEmpty() || fromWords.size > maxAliasTokens) continue
            val fromKey = normalize(from)
            val toKey = normalize(to)
            if (length(fromKey) < 2 || length(toKey) < 2) continue
            if (fromKey.all(Char::isDigit) || toKey.all(Char::isDigit)) continue
            val foldedFrom = spaceRun.replace(foldDiacritics(from), " ").trim()
            val foldedTo = spaceRun.replace(foldDiacritics(to), " ").trim()
            if (foldedFrom == foldedTo) continue
            if (fromKey in vocabKeys) continue
            if (isCommonWord != null && fromWords.size == 1 &&
                (isCommonWord(from.lowercase(Locale.ROOT)) || isCommonWord(fromWords[0]))
            ) continue
            if (foldedFrom in acceptedTargets || foldedTo in acceptedSources) continue
            if (!seenFoldedFrom.add(foldedFrom)) continue
            accepted[from] = to
            acceptedSources.add(foldedFrom)
            acceptedTargets.add(foldedTo)
        }
        return accepted
    }

    private fun compiledIndex(terms: List<String>, aliases: Map<String, String>): CompiledIndex {
        val key = CacheKey(terms, aliases)
        synchronized(cacheLock) {
            cacheFirst?.let { if (it.first == key) return it.second }
            cacheSecond?.let {
                if (it.first == key) {
                    cacheSecond = cacheFirst
                    cacheFirst = it
                    return it.second
                }
            }
        }
        val built = buildIndex(terms, aliases)
        synchronized(cacheLock) {
            val stored = CacheKey(terms.toList(), LinkedHashMap(aliases)) to built
            cacheFirst?.let { if (it.first == key) return it.second }
            cacheSecond = cacheFirst
            cacheFirst = stored
        }
        return built
    }

    private fun buildIndex(terms: List<String>, aliases: Map<String, String>): CompiledIndex {
        val glued = HashMap<String, Spelling>()
        val phrases = HashMap<List<String>, Spelling>()
        val fuzzy = ArrayList<Fuzzy>()
        for (term in terms) {
            val key = normalize(term)
            if (length(key) < 2 || key in glued) continue
            val spelling = Spelling(term, graphemes(term).any(::apostrophe), compound(term))
            glued[key] = spelling
            val keys = termWordKeys(term)
            if (keys.size > 1) phrases[keys] = spelling
            if (length(key) >= 5) {
                fuzzy += Fuzzy(key, phoneticKey(key), spelling)
            }
        }
        val aliasGlued = HashMap<String, Spelling>()
        val aliasPhrases = HashMap<List<String>, Spelling>()
        var maxAliasCount = 0
        for ((rawFrom, rawTo) in aliases) {
            val from = rawFrom.trim()
            val to = rawTo.trim()
            if (from.isEmpty() || to.isEmpty()) continue
            val fromKey = normalize(from)
            if (length(fromKey) < 2) continue
            val fromKeys = termWordKeys(from)
            if (fromKeys.isEmpty() || fromKeys.size > maxAliasTokens) continue
            val spelling = Spelling(to, graphemes(to).any(::apostrophe), compound(to))
            if (fromKeys.size > 1) {
                if (fromKeys !in aliasPhrases) aliasPhrases[fromKeys] = spelling
            } else if (fromKey !in aliasGlued) {
                aliasGlued[fromKey] = spelling
            }
            maxAliasCount = maxOf(maxAliasCount, fromKeys.size)
        }
        val windowLimit = maxOf(maxWindow, maxAliasCount.coerceAtMost(maxAliasTokens))
        return CompiledIndex(glued, phrases, fuzzy, aliasGlued, aliasPhrases, windowLimit)
    }

    private fun applyInternal(
        terms: List<String>,
        text: String,
        isCommonWord: ((String) -> Boolean)?,
        aliases: Map<String, String>,
    ): String {
        if ((terms.isEmpty() && aliases.isEmpty()) || text.isEmpty()) return text
        val index = compiledIndex(terms, aliases)
        if (index.glued.isEmpty() && index.aliasGlued.isEmpty() && index.aliasPhrases.isEmpty()) return text
        val words = words(text)
        if (words.isEmpty()) return text

        val out = StringBuilder(text.length)
        var copied = 0
        var i = 0
        while (i < words.size) {
            val m = match(i, words, text, index, isCommonWord)
            if (m == null) { i++; continue }
            val last = i + m.count - 1
            out.append(text, copied, words[i].start).append(m.spelling).append(m.possessive ?: "")
            copied = words[last].end
            i = last + 1
        }
        return out.append(text, copied, text.length).toString()
    }

    private fun match(
        i: Int,
        words: List<Word>,
        text: String,
        index: CompiledIndex,
        isCommonWord: ((String) -> Boolean)?,
    ): Match? {
        for (count in minOf(index.windowLimit, words.size - i) downTo 1) {
            if (!joinable(i, count, words, text)) continue
            val window = words.subList(i, i + count)
            val keys = window.map { it.key }
            val apostrophe = window.any { it.apostrophe }
            val last = window.last()
            val possessive = last.possessive
            val stemKeys = last.stemKey?.let { keys.dropLast(1) + it }
            val stemApostrophe = window.dropLast(1).any { it.apostrophe } || last.stemApostrophe
            val canGlue = count == 1 || keys.none { length(it) < 2 }
            val joinedKey = if (canGlue) keys.joinToString("") else ""
            val joinedStemKey = if (canGlue && stemKeys != null && possessive != null) stemKeys.joinToString("") else null

            // 1. Exact vocabulary
            if (count <= maxWindow) {
                if (count > 1) {
                    index.phrases[keys]?.takeIf { accepts(it, apostrophe, false) }?.let { return Match(count, it.text, null) }
                    if (stemKeys != null && possessive != null) index.phrases[stemKeys]
                        ?.takeIf { accepts(it, stemApostrophe, false) }?.let { return Match(count, it.text, possessive) }
                }
                if (canGlue) {
                    index.glued[joinedKey]
                        ?.takeIf { accepts(it, apostrophe, count > 1) }?.let { return Match(count, it.text, null) }
                    if (joinedStemKey != null) index.glued[joinedStemKey]
                        ?.takeIf { accepts(it, stemApostrophe, count > 1) }?.let { return Match(count, it.text, possessive) }
                }
            }

            // 2. Explicit alias
            if (count > 1) {
                index.aliasPhrases[keys]?.takeIf { accepts(it, apostrophe, false) }?.let { return Match(count, it.text, null) }
                if (stemKeys != null && possessive != null) index.aliasPhrases[stemKeys]
                    ?.takeIf { accepts(it, stemApostrophe, false) }?.let { return Match(count, it.text, possessive) }
            }
            if (canGlue) {
                index.aliasGlued[joinedKey]
                    ?.takeIf { accepts(it, apostrophe, count > 1) }?.let { return Match(count, it.text, null) }
                if (joinedStemKey != null) index.aliasGlued[joinedStemKey]
                    ?.takeIf { accepts(it, stemApostrophe, count > 1) }?.let { return Match(count, it.text, possessive) }
            }

            // 3. Narrow fuzzy phonetic rescue
            if (count <= maxWindow && canGlue) {
                fuzzyMatch(count, window, text, index.fuzzy, isCommonWord)?.let { return it }
            }
        }
        return null
    }

    private fun fuzzyMatch(
        count: Int,
        window: List<Word>,
        text: String,
        fuzzy: List<Fuzzy>,
        isCommonWord: ((String) -> Boolean)?,
    ): Match? {
        if (fuzzy.isEmpty() || isCommonWord == null) return null
        if (window.any { it.possessive != null || it.apostrophe }) return null
        val tokens = window.map { text.substring(it.start, it.end).lowercase(Locale.ROOT) }
        if (tokens.any(isCommonWord)) return null
        val joined = window.joinToString("") { it.key }
        val phonetic = phoneticKey(joined)
        val hit = fuzzy.firstOrNull { withinOneDamerau(joined, it.key) || phonetic == it.phonetic }
        return hit?.let { Match(count, it.spelling.text, null) }
    }

    /** True only for one substitution, insertion, deletion, or adjacent transposition. */
    internal fun withinOneDamerau(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++; j++
                continue
            }
            edits++
            if (edits > 1) return false
            if (i + 1 < a.length && j + 1 < b.length && a[i + 1] == b[j] && a[i] == b[j + 1]) {
                i += 2; j += 2
            } else if (a.length > b.length) {
                i++
            } else if (b.length > a.length) {
                j++
            } else {
                i++; j++
            }
        }
        return edits + (a.length - i) + (b.length - j) <= 1
    }

    internal fun foldDiacritics(text: String): String {
        val normalized = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return buildString(normalized.length) {
            for (c in normalized) {
                if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) append(c)
            }
        }
    }

    /** Bounded Spanish sound folding for ASR near-misses: b/v, c/s/z, ll/y and g/j. */
    private fun phoneticKey(key: String): String {
        val folded = foldDiacritics(key).replace("ll", "y")
        return buildString(folded.length) {
            for (c in folded) {
                append(
                    when (c) {
                        'v' -> 'b'
                        'c', 'z' -> 's'
                        'g' -> 'j'
                        else -> c
                    }
                )
            }
        }
    }

    // "she'll" never matches "Shell"; a possessive goes through its stem, whose apostrophe is
    // tracked separately. Gluing ordinary words together is only safe for a compound term.
    private fun accepts(s: Spelling, apostrophe: Boolean, needsCompound: Boolean) =
        (!apostrophe || s.apostrophe) && (!needsCompound || s.compound)

    private fun joinable(i: Int, count: Int, words: List<Word>, text: String) = (i + 1 until i + count).all { n ->
        val gap = text.substring(words[n - 1].end, words[n].start)
        gap == "-" || gap.all { it == ' ' || it == '\t' }
    }

    private fun words(text: String): List<Word> {
        val words = ArrayList<Word>()
        val it = BreakIterator.getCharacterInstance().apply { setText(text) }
        var wordStart = -1
        var start = it.first()
        var end = it.next()
        while (end != BreakIterator.DONE) {
            val g = text.substring(start, end)
            if (letter(g) || number(g) || apostrophe(g)) { if (wordStart < 0) wordStart = start }
            else if (wordStart >= 0) { addWord(text, wordStart, start, words); wordStart = -1 }
            start = end
            end = it.next()
        }
        if (wordStart >= 0) addWord(text, wordStart, text.length, words)
        return words
    }

    private fun addWord(text: String, from: Int, to: Int, words: MutableList<Word>) {
        var s = from
        var e = to
        while (s < e && text[s].toString() in quotes) s++
        while (s < e && text[e - 1].toString() in quotes) e--
        if (s >= e) return
        val word = text.substring(s, e)
        val key = normalize(word)
        if (key.isEmpty()) return
        val suffix = listOf("'s", "’s").firstOrNull(word::endsWith)
        val stem = suffix?.let { word.dropLast(it.length) }
        val stemKey = stem?.let(::normalize)?.takeIf(String::isNotEmpty)
        words += Word(s, e, key, word.any { apostrophe(it.toString()) }, suffix.takeIf { stemKey != null }, stemKey,
            stemKey != null && stem.any { apostrophe(it.toString()) })
    }

    /** Splits a term on its own spaces and hyphens, so "iPhone 7", "Plan B" and "X-ray" match
     * one-letter words exactly where the term puts them. */
    private fun termWordKeys(term: String): List<String> {
        val parts = mutableListOf(StringBuilder())
        for (g in graphemes(term)) if (space(g) || g == "-") parts += StringBuilder() else parts.last().append(g)
        return parts.map { normalize(it.toString()) }.filter(String::isNotEmpty)
    }

    /** Said as one word: a space, a hyphen, a digit, or a capital after a lowercase letter
     * ("OpenCode", "iPhone 17"). */
    private fun compound(term: String): Boolean {
        var previous: String? = null
        for (g in graphemes(term)) {
            if (space(g) || g == "-" || number(g)) return true
            if (previous != null && lowercase(previous) && uppercase(g)) return true
            previous = g
        }
        return false
    }

    // Swift compares strings by canonical equivalence, so keys are NFC.
    private fun normalize(text: String) = Normalizer.normalize(
        graphemes(text.lowercase(Locale.ROOT)).filter { letter(it) || number(it) }.joinToString(""), Normalizer.Form.NFC)

    private fun length(s: String) = graphemes(s).size

    private fun graphemes(s: String): List<String> {
        val it = BreakIterator.getCharacterInstance().apply { setText(s) }
        val out = ArrayList<String>()
        var start = it.first()
        var end = it.next()
        while (end != BreakIterator.DONE) { out += s.substring(start, end); start = end; end = it.next() }
        return out
    }

    private fun letter(g: String) = Character.isAlphabetic(g.codePointAt(0))
    private fun number(g: String) = Character.getType(g.codePointAt(0)).toByte().let {
        it == Character.DECIMAL_DIGIT_NUMBER || it == Character.LETTER_NUMBER || it == Character.OTHER_NUMBER
    }
    private fun space(g: String) = g[0].isWhitespace()
    private fun apostrophe(g: String) = g == "'" || g == "’"
    private fun lowercase(g: String) = g.lowercase(Locale.ROOT) == g && g.uppercase(Locale.ROOT) != g
    private fun uppercase(g: String) = g.uppercase(Locale.ROOT) == g && g.lowercase(Locale.ROOT) != g
}
