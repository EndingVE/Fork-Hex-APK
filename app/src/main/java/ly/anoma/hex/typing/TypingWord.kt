package ly.anoma.hex.typing

/** What a space or closing mark does to the text before the cursor: [original], which that text
 * ends with, becomes [replacement]; the space or mark goes in after it. [original] may hold the
 * word before too ("well se" ... "well see" -> "we'll see"). */
internal data class Correction(val original: String, val replacement: String, val language: String = "")

/** One slot of the suggestion strip. [Kind.Typed] keeps what was typed as typed; [Kind.Fix] is what
 * space will put in its place (shown highlighted); [Kind.Word] a completion or another reading;
 * [Kind.Next] a word that may follow, offered after a space. */
internal data class Suggestion(val text: String, val kind: Kind) {
    enum class Kind { Typed, Fix, Word, Next }
}

/** The current word, and the one a space just finished while the next is typed. Both the keyboard
 * and replay feed the real tap at each letter. */
internal class TypingWord(
    val decoder: SpatialDecoder,
    val spatial: Boolean,
    @Volatile var learned: LearnedModel? = null,
    secondaryDecoder: SpatialDecoder? = null,
) {
    private val model = decoder.model
    @Volatile var secondaryDecoder: SpatialDecoder? = secondaryDecoder
        set(value) {
            if (value !== field) {
                field = value
                field?.learned = learned
                secondaryTaps.clear()
                secondaryDecision = null
                secondaryPrevious = value?.model?.context(previousText.orEmpty()) ?: -1
            }
        }
    init {
        decoder.learned = learned
        secondaryDecoder?.learned = learned
    }
    var token = ""
        private set
    private var previous = -1
    private var secondaryPrevious = -1
    private var undoneLiteral = false
    private val taps = ArrayList<SpatialDecoder.Tap>()
    private val secondaryTaps = ArrayList<SpatialDecoder.Tap>()
    private var decision: SpatialDecoder.Decision? = null
    private var secondaryDecision: SpatialDecoder.Decision? = null
    // The text before the word, the word before it (lowercase, null after punctuation) and
    // whether the word starts a sentence.
    private var before = ""
    private var previousText: String? = null
    private var sentenceStart = true
    private var invertedMark: Char? = null
    /** Log-odds inertia in [-2.5, +2.5] nats: positive favors primary, negative favors secondary. */
    var langPrior: Double = 0.0
        set(value) { field = value.coerceIn(-2.5, 2.5) }
    /** Language of the most recent bilingual/primary decision. */
    var lastWinningLanguage: String = model.language
        private set
    /** The word a space finished, as it reads and as typed, with its taps and its space tap, while the
     * next word may still revise or join it; [anchor] is the text before the cursor right after its space. */
    private class Finished(val text: String, val typed: String, val taps: List<SpatialDecoder.Tap>?,
                           val space: SpatialDecoder.Tap?, val reach: Double, val anchor: String)
    private var pending: Finished? = null
    private var finished: Finished? = null
    var suggestSwearWords = false
        set(value) {
            if (value != field) { field = value; decision = null }
        }
    /** Starts a word after `before`. The word a space just finished stays revisable only when
     * `before` is still the text it left; an empty `before` keeps it for the next call. */
    fun reset(before: String = "") {
        token = ""; taps.clear(); secondaryTaps.clear(); decision = null; secondaryDecision = null; undoneLiteral = false
        this.before = before
        previousText = previousWord(before).takeIf { it.isNotEmpty() }
        previous = model.context(previousText.orEmpty())
        secondaryPrevious = secondaryDecoder?.model?.context(previousText.orEmpty()) ?: -1
        sentenceStart = startsSentence(before)
        if (before.isNotEmpty() && sentenceStart) {
            langPrior = (langPrior * 0.5).let { if (kotlin.math.abs(it) < 0.05) 0.0 else it }
        }
        invertedMark = findOpenInvertedMark(before)
        finished = null
        if (before.isEmpty()) return
        finished = pending?.takeIf { sameText(before, it.anchor) }
        pending = null
    }
    fun restored(text: String, before: String, undone: Boolean = false) {
        reset(before)
        token = text
        undoneLiteral = undone
    }
    /** Up to three words for the strip between words (iOS #2125): at a sentence's start three common
     * first words, after a comma or other mid-sentence mark words that start a clause, after a word
     * the likeliest next words from the word pairs with the language's commonest words filling the
     * rest; nothing after a handle, path, number or a second space, or before a space is typed.
     * `before` is the text before the cursor; a bare word counts as one just finished. Capitalised
     * as shift would be, by default at a sentence's start. */
    fun predictions(before: String, capitalize: Boolean? = null): List<String> {
        val text = if (before.lastOrNull()?.let { it.isLetter() || it == '\'' } == true) "$before " else before
        val words = when {
            startsSentence(text) -> sentenceStarters[model.language]
            !text.last().isWhitespace() -> return emptyList()
            text.dropLast(1).lastOrNull()?.let { it in midSentenceMarks } == true -> clauseStarters[model.language]
            else -> {
                val finished = currentToken(text.dropLast(1)) ?: return emptyList()
                val previous = finished.lowercase()
                val index = model.context(previous)
                val userNext = learned?.nextWords(model.language, previous, 6).orEmpty()
                val next = if (index >= 0) model.nextWords(index, suggestSwearWords, fill = false) else emptyList()
                val merged = LinkedHashMap<String, Double>()
                for (w in userNext + next) {
                    val key = w.lowercase()
                    if (key == previous || model.neverSuggest.blocks(key, suggestSwearWords, index)) continue
                    if (key in merged) continue
                    val baseCost = model.cost(key, previous) ?: 11.0
                    val bonus = learned?.bigramBonus(model.language, previous, key) ?: 0.0
                    val penalty = learned?.demotionPenalty(model.language, key) ?: 0.0
                    merged[key] = baseCost - bonus + penalty
                }
                val displayByKey = HashMap<String, String>()
                for (w in userNext + next) displayByKey.putIfAbsent(w.lowercase(), w)
                val ranked = merged.entries.sortedBy { it.value }.map { displayByKey[it.key] ?: it.key }
                (ranked + commonWords[model.language].orEmpty()).filter {
                    it.lowercase() != previous && !model.neverSuggest.blocks(it.lowercase(), suggestSwearWords, index)
                }
            }
        }.orEmpty()
        val upper = capitalize ?: startsSentence(text)
        val out = ArrayList<String>(3)
        for (w in words) {
            val shown = if (upper) w.replaceFirstChar { it.uppercase() } else displayed(stripStrayCapital(w))
            if (out.none { it.equals(shown, ignoreCase = true) }) out.add(shown)
            if (out.size == 3) break
        }
        return out
    }

    // A model word as the strip shows it: English "i" and its contractions with their capital, and
    // a name the books nearly always capitalise ("monday" -> "Monday").
    private fun displayed(word: String): String {
        if (model.language == "en" && (word == "i" || word.startsWith("i'"))) return "I" + word.drop(1)
        return capitalisedName(word) ?: word
    }

    /** The strip while a word is typed (iOS AutocorrectEngine.suggestions): what was typed
     * ([Suggestion.Kind.Typed]), then what space will put in ([Suggestion.Kind.Fix]) or the likeliest
     * candidate, then the runner-up. An unfinished word that space leaves alone (no word yet, "th")
     * gets three candidates instead. Candidates: a suggest-only English contraction ("ill" ->
     * "I'll"), the likeliest completions of a 1–3 letter word after the word before, then, for a
     * word of three letters or more, the decoder's other readings of the taps before completions by
     * frequency (after two letters the word is usually unfinished: completions first). Never what was
     * typed again. [autocorrect] off: no fix and no readings, completions only. */
    fun strip(autocorrect: Boolean = true): List<Suggestion> {
        if (token.length !in 1..MAX_LENGTH) return emptyList()
        val typed = Suggestion(token, Suggestion.Kind.Typed)
        // Your shortcut: what you typed and its phrase, which space puts in whatever autocorrect does.
        decoder.personal?.shortcut(token)?.let { return listOf(typed, Suggestion(it, Suggestion.Kind.Fix)) }
        val fix = if (autocorrect) replacement() else null
        val pool = ArrayList<String>(4)
        val lower = token.lowercase()
        val showTyped = fix != null || blocked(token) || knows(lower)
        val size = if (showTyped) 2 else 3
        fun add(s: String) {
            if (pool.size < size && !s.equals(token, ignoreCase = true) && pool.none { it.equals(s, ignoreCase = true) } &&
                !blocked(s)) pool.add(s)
        }
        fix?.let { pool.add(it) }
        if (fix == null) {
            learned?.correctionSuggestion(model.language, token)?.let { add(matchCase(token, it)) }
            if (autocorrect && model.language == "en") suggestOnly[lower]?.let { add(matchCase(token, it)) }
        }
        // Your own word, completed once two letters match, before the dictionary's: a word you added is
        // likelier what you mean than a reading's runner-up ("zor" offers "Zorbex" beside the fix "or").
        val personalCompletions = if (token.length >= 2) decoder.personal?.completions(token).orEmpty() else emptyList()
        val learnedCompletions = if (token.length >= 2) learned?.completions(model.language, token, 3).orEmpty() else emptyList()
        personalCompletions.firstOrNull()?.let { add(yours(it)) }
        learnedCompletions.firstOrNull()?.let { add(casedLearned(it)) }
        val short = if (token.length <= 3) model.completionsAfter(lower, previous, suggestSwearWords).map { shown(model.text(it)) } else emptyList()
        if (fix == null) short.firstOrNull { s -> pool.none { it.equals(s, ignoreCase = true) } }?.let(::add)
        val readings = autocorrect && spatial && token.length >= 2 && !protected()
        fun reading(text: String) = if (decoder.personal?.owns(text) == true) yours(text) else shown(text)
        if (readings && token.length >= 3) for (r in decision().readings) add(reading(r.text))
        for (s in short) add(s)
        // Your own words before the rest of the dictionary's (iOS lists UILexicon terms with them).
        personalCompletions.forEach { add(yours(it)) }
        learnedCompletions.forEach { add(casedLearned(it)) }
        for (w in model.completions(lower, suggestSwearWords, previous)) add(shown(model.text(w)))
        if (readings && token.length < 3) for (r in decision().readings) add(reading(r.text))
        if (pool.isEmpty()) return listOf(typed)
        val first = if (fix != null) Suggestion(fix, Suggestion.Kind.Fix) else Suggestion(pool[0], Suggestion.Kind.Word)
        val words = listOf(first) + pool.drop(1).map { Suggestion(it, Suggestion.Kind.Word) }
        return if (showTyped) listOf(typed) + words else words
    }

    // A candidate cased as the word was typed, with the capital the strip shows for names.
    private fun shown(word: String): String {
        val clean = stripStrayCapital(word)
        return matchCase(token, if (token.firstOrNull()?.isUpperCase() == true) clean else displayed(clean))
    }
    fun letter(text: String, x: Double, y: Double, grid: KeyGrid) {
        token += text; decision = null; secondaryDecision = null
        if (spatial && !undoneLiteral && taps.size < MAX_LENGTH) {
            taps.add(decoder.score(grid, x, y))
            secondaryDecoder?.let { secondaryTaps.add(it.score(grid, x, y)) }
        }
    }
    fun explicit(text: String) {
        token += text; taps.clear(); secondaryTaps.clear(); decision = null; secondaryDecision = null
    }
    fun pop() {
        if (token.isEmpty()) return
        if (taps.size == token.length) taps.removeAt(taps.lastIndex)
        if (secondaryTaps.size == token.length) secondaryTaps.removeAt(secondaryTaps.lastIndex)
        token = token.dropLast(1); decision = null; secondaryDecision = null
        if (token.isEmpty()) {
            taps.clear()
            secondaryTaps.clear()
            undoneLiteral = false
        }
    }
    private fun decision(): SpatialDecoder.Decision {
        decoder.learned = learned
        return decision ?: decoder.decide(token.lowercase(), taps, previous, suggestSwearWords, previousText).also { decision = it }
    }
    private fun secondaryDecision(): SpatialDecoder.Decision? {
        val sec = secondaryDecoder ?: return null
        sec.learned = learned
        return secondaryDecision ?: sec.decide(token.lowercase(), secondaryTaps, secondaryPrevious, suggestSwearWords, previousText)
            .also { secondaryDecision = it }
    }
    // Your own words are always yours to offer, as iOS offers UILexicon terms.
    private fun blocked(spelling: String) = model.neverSuggest.blocks(spelling.lowercase(), suggestSwearWords, previous) &&
        decoder.personal?.owns(spelling) != true
    /** The key a touch near a key's edge presses (iOS FullKeyboardEngine.key(at:), #2091): the key it
     * landed on ([hit]), or a neighbouring letter whose touch area is within [REACH] of it and which
     * is enough likelier to come next in the word, by the word list ("th" then a touch on the e/d
     * border types e). [near] gives each neighbouring letter's distance from the touch to its touch
     * area, in dp (iOS's points), only those under [REACH]; [keys] is every letter on the keyboard,
     * so a letter without a key of its own counts as its base letter's (é as e). Only while
     * autocorrect is on in an ordinary text field, never with caps lock; the keyboard decides that. */
    fun likelierKey(before: String, hit: Char, near: Map<Char, Double>, keys: Collection<Char>): Char {
        if (near.isEmpty()) return hit
        val token = currentToken(before)
        if (token == null && before.lastOrNull()?.let { it.isLetterOrDigit() || it == '\'' } == true) return hit
        val continuations = model.continuations((token ?: "").lowercase()) ?: return hit
        val keyed = keys.mapTo(HashSet()) { model.code(it.lowercaseChar()) }
        val mass = DoubleArray(continuations.size)
        for (code in 1 until continuations.size) if (continuations[code] > 0)
            mass[if (code in keyed) code else model.bases[code]] += continuations[code]
        val total = mass.sum()
        fun odds(c: Char) = model.code(c.lowercaseChar()).takeIf { it != 0 }?.let { kotlin.math.ln(mass[it] + total * 1e-4) }
        var best = hit
        var bestScore = odds(hit) ?: return hit
        for ((c, distance) in near) {
            if (distance >= REACH) continue
            val score = (odds(c) ?: continue) - ODDS_PER_DP * distance
            if (score > bestScore) { best = c; bestScore = score }
        }
        return if (hit.isUpperCase()) best.uppercaseChar() else best
    }

    /** Whether a letter typed after `before` starts a word the keyboard should read: after a space or
     * an opening mark (`boundary`), and in French and Italian also right after an elided article
     * or pronoun ("l'", "qu'", "dell'"), so "l'hpmme" is read as "homme" after "l'". */
    fun startsWord(before: String): Boolean {
        if (boundary(before.lastOrNull())) return true
        val elisions = ELISIONS[model.language] ?: return false
        if (before.lastOrNull() != '\'' && before.lastOrNull() != '\u2019') return false
        val prefix = before.dropLast(1).takeLastWhile { it.isLetter() }.lowercase()
        return prefix in elisions && before.dropLast(1 + prefix.length).lastOrNull().let { boundary(it) }
    }

    /** Your text replacement whose shortcut ends `before` (the text before the cursor), from the personal
     * dictionary: on space, a closing mark or return, put it in before anything else, autocorrect on
     * or off (iOS #2152, #2173). Null when no shortcut ends the text. */
    fun textReplacement(before: String): Correction? = decoder.personal?.replacement(before)
    // A capitalised word of yours that is also an ordinary lowercase word ("Will", "Bill") stays
    // lowercase when typed so, as iOS's withoutStrayCapital.
    private fun ordinary(word: String) = word.lowercase().let {
        (model.index(it) >= 0 || model.known(it)) && (model.capitals?.percent(it) ?: -1) < 95
    }
    private fun isSimpleTitleCase(word: String) =
        word.isNotEmpty() && word[0].isUpperCase() && word.drop(1).none { it.isUpperCase() }
    private fun stripStrayCapital(word: String): String =
        if (isSimpleTitleCase(word) && ordinary(word)) word.lowercase() else word
    private fun casedLearned(word: String): String = matchCase(token, stripStrayCapital(word))
    private fun yours(word: String): String =
        if (token.firstOrNull()?.isUpperCase() != true && word.drop(1).none { it.isUpperCase() } && ordinary(word)) word.lowercase()
        else matchCase(token, word)
    fun literalChip(suggestions: List<String>) = token.takeIf { it.isNotEmpty() && (suggestions.isEmpty() || blocked(it)) }
    private fun protected() = token.drop(1).any { it.isUpperCase() } ||
        (token.lowercase() in shorthand)
    private fun cased(s: String) = if (token.firstOrNull()?.isUpperCase() == true) s.replaceFirstChar { it.uppercase() } else s
    private fun wordLmCost(d: SpatialDecoder, lower: String, prevIdx: Int, prevText: String?): Double {
        val m = d.model
        val idx = m.index(lower)
        val listed = if (idx < 0) m.validCost(lower) else null
        val isEnclitic = isValidSpanishEnclitic(lower, m)
        val isLearnedWord = learned?.isLearned(m.language, lower) == true
        val base = when {
            idx >= 0 -> m.languageCost(prevIdx, idx)
            listed != null -> listed
            m.known(lower) || isEnclitic -> 15.0
            isLearnedWord -> 11.0
            else -> 22.0
        }
        val bonus = (learned?.unigramBonus(m.language, lower) ?: 0.0) +
            (learned?.bigramBonus(m.language, prevText, lower) ?: 0.0) -
            (learned?.demotionPenalty(m.language, lower) ?: 0.0)
        return base - bonus
    }

    private fun knowsIn(d: SpatialDecoder, lower: String): Boolean {
        val m = d.model
        return m.index(lower) >= 0 || m.known(lower) ||
            learned?.isLearned(m.language, lower) == true ||
            isValidSpanishEnclitic(lower, m)
    }

    private fun learnedRuleOverride(language: String, lower: String, isValidModelWord: Boolean): String? {
        val target = learned?.correctionTarget(language, token)?.takeUnless(::blocked) ?: return null
        if (!isValidModelWord) return matchCase(token, target)
        val rule = learned?.typingCorrections(language)?.firstOrNull { it.from.equals(lower, ignoreCase = true) }
        return if (rule != null && rule.sessions >= 3 && rule.count >= 3) matchCase(token, target) else null
    }

    private fun applyStaticFix(language: String, lower: String, allCaps: Boolean): String? {
        val map = when (language) {
            "en" -> englishFixes
            "es" -> spanishFixes
            else -> return null
        }
        return map[lower]?.takeUnless(::blocked)?.let {
            if (allCaps) {
                if (token.length >= 3) it.uppercase() else null
            } else cased(it)
        }
    }

    private fun invertedClausePrev(textBefore: String): String? {
        val trimmed = textBefore.trimEnd()
        return when {
            trimmed.endsWith('¿') -> "¿"
            trimmed.endsWith('¡') -> "¡"
            invertedMark != null -> invertedMark.toString()
            else -> null
        }
    }

    private fun formatSpatialFix(targetDecoder: SpatialDecoder, fix: String): String {
        val base = if (decoder.personal?.owns(fix) == true) yours(fix) else casedLearned(fix)
        val learnedDisplay = learned?.display(targetDecoder.model.language, base.lowercase())
            ?.takeIf { d -> d.equals(base, ignoreCase = true) }
            ?.let(::casedLearned)
        val chosen = if (learnedDisplay != null &&
            (learnedDisplay.drop(1).any { c -> c.isUpperCase() } || !ordinary(learnedDisplay))) {
            learnedDisplay
        } else {
            base
        }
        // A missed space after English "i" ("iwant") gives "I want", as "i" alone does.
        if (targetDecoder.model.language == "en" && ' ' in chosen) {
            return chosen.split(' ').joinToString(" ") { if (it == "i") "I" else it }
        }
        // German's model is lowercase: a noun it corrects to takes its capital ("hsus" -> "Haus").
        return if (targetDecoder.model.language == "de" && ' ' !in chosen) capitalisedIn(targetDecoder.model, chosen) ?: chosen else chosen
    }

    /** What space puts in place of the word alone, or null. */
    fun replacement(ending: Char? = null): String? {
        lastWinningLanguage = model.language
        if (token.isEmpty()) return null
        decoder.learned = learned
        secondaryDecoder?.learned = learned
        val personal = decoder.personal
        personal?.shortcut(token)?.let { return it }
        // Your own word: never corrected into another, and spelled your way ("github" -> "GitHub").
        personal?.index(token)?.takeIf { it >= 0 }?.let { return yours(personal.text(it)).takeIf { s -> s != token } }
        val lower = token.lowercase()
        val sec = secondaryDecoder?.takeIf { it.model.language != model.language }
        val blockedPrimary = blocked(token)
        val secKnows = sec != null && (sec.model.index(lower) >= 0 || sec.model.known(lower))
        if (undoneLiteral || (blockedPrimary && !secKnows)) return null
        val allCaps = token.length >= 2 && token.all { it.isUpperCase() }
        if (token.drop(1).any { it.isUpperCase() } && !allCaps) return null
        if (lower in shorthand) return null
        // Learned correction rules fire on OOV words at 2+ sessions/count, and on valid model words at 3+ sessions/count.
        learnedRuleOverride(model.language, lower, model.index(lower) >= 0)?.let { return it }
        if (sec != null) {
            learnedRuleOverride(sec.model.language, lower, sec.model.index(lower) >= 0)?.let {
                lastWinningLanguage = sec.model.language
                return it
            }
        }
        // Bilingual dual-model scoring when a secondary language decoder is active.
        if (sec != null) {
            val pCore = model.index(lower) >= 0
            val sCore = sec.model.index(lower) >= 0
            if (!pCore && !sCore) {
                applyStaticFix(model.language, lower, allCaps)?.let {
                    lastWinningLanguage = model.language
                    return it
                }
                applyStaticFix(sec.model.language, lower, allCaps)?.let {
                    lastWinningLanguage = sec.model.language
                    return it
                }
            }
            val pKnown = knowsIn(decoder, lower)
            val sKnown = knowsIn(sec, lower)
            val pCost = wordLmCost(decoder, lower, previous, previousText)
            val sCost = wordLmCost(sec, lower, secondaryPrevious, previousText)
            val pEff = pCost - langPrior * 0.5
            val sEff = sCost + langPrior * 0.5
            val esDecoder = when {
                model.language == "es" -> decoder
                sec.model.language == "es" -> sec
                else -> null
            }
            if (esDecoder != null && lower in spanishFixes) {
                val otherDecoder = if (esDecoder === decoder) sec else decoder
                val esPrev = if (esDecoder === decoder) previous else secondaryPrevious
                val esSign = if (esDecoder === decoder) 1.0 else -1.0
                val otherUnigramCost = otherDecoder.model.index(lower).takeIf { it >= 0 }
                    ?.let { otherDecoder.model.languageCost(-1, it) }
                    ?: otherDecoder.model.validCost(lower)
                val otherEff = if (otherDecoder === decoder) pEff else sEff
                val esFix = spanishFixes[lower]
                val esFixCost = esFix?.let {
                    wordLmCost(esDecoder, it.lowercase(), esPrev, previousText) - langPrior * 0.5 * esSign
                } ?: Double.POSITIVE_INFINITY
                if (otherDecoder.model.language == "en" && otherUnigramCost != null && otherUnigramCost < 14.5 &&
                    previousText?.lowercase() in ENGLISH_STRONG_PREV
                ) {
                    lastWinningLanguage = otherDecoder.model.language
                    return null
                }
                if (otherUnigramCost == null || otherUnigramCost >= 14.5 || esFixCost < otherEff) {
                    applyStaticFix("es", lower, allCaps)?.let {
                        lastWinningLanguage = "es"
                        return it
                    }
                }
            }
            if (!sKnown && pKnown && pEff <= sEff) {
                lastWinningLanguage = model.language
            } else if (sKnown && (!pKnown || sEff < pEff)) {
                lastWinningLanguage = sec.model.language
                val secInInvertedClause = sec.model.language == "es" && invertedClausePrev(before) != null
                val ctxPrev = previousText ?: if (sec.model.language == "es") invertedClausePrev(before) else null
                if (!allCaps && '\'' !in token) ContextWords.choice(
                    sec.model, token, ctxPrev, null, sentenceStart, ending,
                    inInvertedClause = secInInvertedClause,
                )?.takeUnless(::blocked)?.let { return it }
                applyStaticFix(sec.model.language, lower, allCaps)?.let { return it }
                if (!allCaps) capitalisedIn(sec.model, token)?.let { return it }
                return null
            } else if (!pKnown && !sKnown) {
                if (allCaps || !spatial) return null
                // Do not clobber valid Spanish enclitics or learned words.
                if (isValidSpanishEnclitic(lower, model) || isValidSpanishEnclitic(lower, sec.model)) return null
                if (capitalised(token) == null && capitalisedIn(sec.model, token) == null &&
                    (learned?.isLearned(model.language, token) == true || learned?.isLearned(sec.model.language, token) == true)) {
                    return null
                }
                val pDec = decision()
                val sDec = secondaryDecision()
                val pBest = pDec.readings.firstOrNull()?.cost?.minus(langPrior * 0.5) ?: Double.POSITIVE_INFINITY
                val sBest = sDec?.readings?.firstOrNull()?.cost?.plus(langPrior * 0.5) ?: Double.POSITIVE_INFINITY
                return if (sDec != null && sDec.replace != null && (pDec.replace == null || sBest < pBest)) {
                    lastWinningLanguage = sec.model.language
                    sDec.replace.takeUnless { learned?.isDemoted(sec.model.language, it) == true }?.let { formatSpatialFix(sec, it) }
                } else {
                    lastWinningLanguage = model.language
                    pDec.replace?.takeUnless { learned?.isDemoted(model.language, it) == true }?.let { formatSpatialFix(decoder, it) }
                        ?: capitalised(token)
                        ?: capitalisedIn(sec.model, token)?.also { lastWinningLanguage = sec.model.language }
                }
            }
        }
        // A word the same letters spell with an apostrophe or an accent, or one that sounds alike,
        // chosen by the word before when it says so clearly ("yes id" -> "yes I'd", "the id" stays).
        val inInvertedClause = model.language == "es" && invertedClausePrev(before) != null
        val ctxPrev = previousText ?: if (model.language == "es") invertedClausePrev(before) else null
        if (!allCaps && '\'' !in token) ContextWords.choice(
            model, token, ctxPrev, null, sentenceStart, ending,
            inInvertedClause = inInvertedClause,
        )?.takeUnless(::blocked)?.let { return it }
        applyStaticFix(model.language, lower, allCaps)?.let { return it }
        if (allCaps || !spatial) return null
        // Protect valid Spanish enclitics (e.g. "dámelo", "hacérselo", "vámonos") from false typo decoding.
        if (isValidSpanishEnclitic(lower, model)) return null
        // Protect learned words outside the bundled dictionary from spatial typo decoding without
        // suppressing dictionary words, English/Spanish fixes, context choices, or capitalized names.
        if (model.index(lower) < 0 && capitalised(token) == null &&
            learned?.isLearned(model.language, token) == true) return null
        // A name, day or place typed in lowercase takes its capital ("mary" -> "Mary"), and so does a
        // German noun ("haus" -> "Haus"), as the capitals list beside the model says.
        val fix = decision().replace?.takeUnless { learned?.isDemoted(model.language, it) == true }
            ?.let { formatSpatialFix(decoder, it) } ?: return capitalised(token)
        return fix
    }

    private fun capitalisedName(word: String): String? {
        if (word.length < 2 || word != word.lowercase() || (model.capitals?.percent(word) ?: -1) < 95) return null
        val first = word.first().uppercase()
        return if (first.length == 1) first + word.drop(1) else null
    }

    // `word` with its capital when it is all lowercase and the books nearly always write it with one
    // (95%), or, in German, half the time after an article or determiner ("das leben"); else null.
    private fun capitalised(word: String): String? = capitalisedIn(model, word)

    private fun capitalisedIn(targetModel: TypingModel, word: String): String? {
        if (word.length < 2 || word != word.lowercase()) return null
        val share = targetModel.capitals?.percent(word) ?: return null
        if (share < 95 && !(targetModel.language == "de" && share >= 50 && previousText in germanDeterminers)) return null
        val first = word.first().uppercase()
        return if (first.length == 1) first + word.drop(1) else null
    }

    /** What a space (or a closing mark, [ending]) does as it finishes the word: the word's own fix,
     * the word before revised now that this one follows ("well see" -> "we'll see"), or both words
     * joined when the space between them was tapped for a letter ("deli ate" -> "delicate"). Null
     * leaves the text as typed. [space] is where the space bar was tapped, in [grid]'s coordinates.
     * Call it once per space or mark, then `reset` with the text after it. */
    fun finish(ending: Char = ' ', space: KeyPoint? = null, grid: KeyGrid? = null): Correction? {
        val word = finished
        finished = null; pending = null
        if (token.isEmpty() || (ending == '.' && token.lowercase() in abbreviations)) return null
        var result: Correction? = null
        var priorWordLower = token.lowercase()
        if (word?.taps != null && word.space != null && spatial && !undoneLiteral && taps.size == token.length &&
            listOf(word.typed, token).none { it.lowercase() in shorthand || decoder.personal?.owns(it) == true }) {
            val prev = previousWord(before.dropLast(word.text.length + 1)).takeIf { it.isNotEmpty() }
            decoder.merge(word.typed.lowercase(), word.taps, word.space, word.reach, token.lowercase(), taps,
                model.context(prev.orEmpty()), knows(word.typed), knows(token), suggestSwearWords)?.let { merged ->
                lastWinningLanguage = model.language
                priorWordLower = merged.lowercase()
                result = Correction(word.text + " " + token, matchCase(word.typed, merged), model.language)
            }
        }
        if (result == null) {
            val fix = replacement(ending = ending)
            if (fix != null && ' ' !in fix) priorWordLower = fix.lowercase()
            val now = fix ?: token
            val revised = if (word != null && '\'' !in word.typed) revision(word.text, now) else null
            if (fix != null || revised != null)
                result = Correction(
                    (if (revised != null) word!!.text + " " else "") + token,
                    (revised?.let { "$it " } ?: "") + now,
                    lastWinningLanguage,
                )
        }
        updateLangPrior(priorWordLower)
        if (ending == ' ') remember(result, space, grid)
        return result
    }

    private fun updateLangPrior(lower: String) {
        val sec = secondaryDecoder?.takeIf { it.model.language != model.language } ?: return
        val pKnown = knowsIn(decoder, lower)
        val sKnown = knowsIn(sec, lower)
        val pCost = wordLmCost(decoder, lower, previous, previousText)
        val sCost = wordLmCost(sec, lower, secondaryPrevious, previousText)
        val delta = when {
            lastWinningLanguage == model.language && (pKnown && !sKnown || sCost - pCost > 1.5) -> 0.6
            lastWinningLanguage == sec.model.language && (sKnown && !pKnown || pCost - sCost > 1.5) -> -0.6
            lastWinningLanguage == model.language && sCost > pCost -> 0.1
            lastWinningLanguage == sec.model.language && pCost > sCost -> -0.1
            else -> 0.0
        }
        if (delta != 0.0) langPrior = (langPrior + delta).coerceIn(-2.5, 2.5)
    }

    // The word before, revised now that `next` follows it, or null: words the context decides
    // (`ContextWords`); a word typed with its own apostrophe never gets here.
    private fun revision(text: String, next: String): String? {
        val sec = secondaryDecoder?.takeIf { it.model.language != model.language }
        val targetModel = if (sec != null && lastWinningLanguage == sec.model.language && ContextWords.decides(sec.model.language)) {
            sec.model
        } else {
            model
        }
        if (!ContextWords.decides(targetModel.language) || text.isEmpty() || (targetModel.language == "en" && text.length < 2)) return null
        if (text == text.uppercase() && text != text.lowercase() && !text.startsWith("I'")) return null
        val rest = before.dropLast(text.length + 1)
        val prev = previousWord(rest).takeIf { it.isNotEmpty() }
            ?: if (targetModel.language == "es") {
                val trimmed = rest.trimEnd()
                when {
                    trimmed.endsWith('¿') -> "¿"
                    trimmed.endsWith('¡') -> "¡"
                    else -> null
                }
            } else null
        val inInverted = targetModel.language == "es" && findOpenInvertedMark(rest) != null
        val choice = ContextWords.choice(
            targetModel, text, prev, next.substringBefore(' ').lowercase(), startsSentence(rest),
            inInvertedClause = inInverted,
        ) ?: return null
        return choice.takeUnless { targetModel.neverSuggest.blocks(it.lowercase(), suggestSwearWords, targetModel.context(prev.orEmpty())) }
    }

    private fun knows(spelling: String) = spelling.lowercase().let {
        model.index(it) >= 0 || model.known(it) || it in shorthand ||
            (decoder.personal?.index(it) ?: -1) >= 0 || learned?.isLearned(model.language, it) == true
    }

    // Keeps the word this space finished for the next word's revision or join. After a split or a
    // join it reads other letters than were typed: kept as it reads, without taps.
    private fun remember(result: Correction?, space: KeyPoint?, grid: KeyGrid?) {
        val full = before + token
        val after = (if (result == null) full else full.dropLast(result.original.length) + result.replacement) + " "
        val text = after.dropLast(1).takeLastWhile { it.isLetter() || it == '\'' || it == '\u2019' }
        if (text.isEmpty()) return
        val sameLetters = text.count { it != '\'' && it != '\u2019' } == token.length
        val wordTaps = if (sameLetters && spatial && !undoneLiteral && taps.size == token.length) ArrayList(taps) else null
        val spaceTap = if (wordTaps != null && space != null && grid != null) decoder.score(grid, space.x, space.y) else null
        val reach = if (spaceTap != null) decoder.rowCost(grid!!, space!!.x, space.y) else Double.POSITIVE_INFINITY
        pending = Finished(text, if (sameLetters) token else text, wordTaps, spaceTap, reach, after)
    }
    fun suggestions(): List<String> {
        if (token.length !in 1..MAX_LENGTH) return emptyList()
        val options = LinkedHashMap<String, Int>()
        for (w in model.completions(token.lowercase(), suggestSwearWords, previous)) options[model.text(w)] = model.frequencyCost(w)
        if (spatial && options.size < 3 && token.length >= 2 && !protected()) for (r in decision().readings)
            options.putIfAbsent(r.text, r.frequency)
        return options.entries.sortedWith(compareBy<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(3).map { cased(it.key) }
    }
    companion object {
        const val MAX_LENGTH = 32
        /** How far past its own touch area a likelier letter may reach, in dp, and the nats of odds
         * (ln of how many times likelier) it needs for each dp it claims (iOS letterReach, letterOddsPerPoint). */
        const val REACH = 5.0
        const val ODDS_PER_DP = .8
        // Words the strip offers in place of these, but space never puts in: each is a word too.
        private val ENGLISH_STRONG_PREV = setOf(
            "the", "this", "that", "our", "their", "your", "my", "each", "every", "a", "an",
        )
        private val suggestOnly = mapOf("ill" to "I'll", "id" to "I'd", "were" to "we're", "wed" to "we'd",
            "well" to "we'll", "its" to "it's", "lets" to "let's", "hell" to "he'll", "shell" to "she'll")
        // Hex's own short lists, as iOS: a sentence's common first words, a clause's after a comma, and
        // the commonest words for next-word slots the model can't fill.
        private val sentenceStarters = mapOf("en" to listOf("I", "the", "I'm"), "es" to listOf("yo", "el", "la"),
            "de" to listOf("ich", "das", "die"), "nb" to listOf("jeg", "det", "vi"))
        private val clauseStarters = mapOf("en" to listOf("I", "but", "and"), "es" to listOf("que", "pero", "y"),
            "de" to listOf("und", "aber", "ich"), "nb" to listOf("og", "men", "jeg"))
        private val commonWords = mapOf("en" to listOf("the", "to", "and", "a", "I", "of"),
            "es" to listOf("de", "que", "y", "la", "el", "en"), "de" to listOf("und", "die", "der", "ich", "ist", "das"),
            "nb" to listOf("og", "i", "det", "er", "på", "som"))
        private val midSentenceMarks = ",;:)\"'\u201D\u2019\u2014"
        /** The word right before the cursor, or null inside a handle, path, address or number. */
        fun currentToken(before: CharSequence): String? {
            var start = before.length
            while (start > 0) {
                val c = before[start - 1]
                if (c.isLetter() || ((c == '\'' || c == '\u2019') && start < before.length && start >= 2 && before[start - 2].isLetter())) start-- else break
            }
            if (start == before.length) return null
            if (start > 0 && before[start - 1].let { it in "@/.#_-:" || it.isDigit() }) return null
            return before.substring(start).takeIf { it.first().isLetter() }
        }
        /** Marks that close a word and correct it as space does. */
        fun endsWord(c: Char) = c in ",.!?;:)\"\u201D\u2019]}\u2026"
        private fun findOpenInvertedMark(before: String): Char? {
            for (i in before.lastIndex downTo 0) {
                val c = before[i]
                if (c == '¿' || c == '¡') return c
                if (c == '?' || c == '!' || c == '.' || c == '\n') return null
            }
            return null
        }
        private const val OPENING_MARKS = "¿¡«—–\u201C\u2018\"(["
        // A period after these makes an abbreviation ("approx.", "etc."), never a typo or sentence end.
        private val abbreviations = ("approx appt apt assn asst ave av blvd cf co corp dept dr dra eg e.g ej est etc fig govt " +
            "ie i.e inc jr lb lbs ltd misc mr mrs ms mt no nr num núm oz pag pág pp prof pt rd sr sra srta st tel ud uds vol vs wk yr").split(' ').toSet()
        private fun isInitialChain(token: String): Boolean {
            if ('.' !in token) return false
            val parts = token.split('.')
            return parts.size >= 2 && parts.all { it.length == 1 && it[0].isLetter() }
        }
        // Whether the next word starts a sentence: the start, a new line, or . ! ? (and closing quotes
        // or brackets) and a space, skipping opening marks and ignoring abbreviations / initial chains.
        fun startsSentence(before: String): Boolean {
            if (before.isEmpty()) return true
            val trimmedOpenings = before.trimEnd { it in OPENING_MARKS }
            if (trimmedOpenings.isEmpty()) return true
            val last = trimmedOpenings.last()
            if (last == '\n') return true
            if (!last.isWhitespace()) return false
            var rest = trimmedOpenings.trimEnd { (it.isWhitespace() && it != '\n') || it in OPENING_MARKS }
            val written = rest.lastOrNull() ?: return true
            if (written == '\n') return true
            rest = rest.trimEnd { it in "\"')]\u201D\u2019" }
            val mark = rest.lastOrNull() ?: return false
            if (mark == '!' || mark == '?') return true
            if (mark != '.') return false
            val beforeDot = rest.dropLast(1)
            val prevToken = beforeDot.takeLastWhile { !it.isWhitespace() && it !in OPENING_MARKS && it !in "\"')]\u201D\u2019" }.lowercase()
            if (prevToken in abbreviations || isInitialChain(prevToken)) return false
            return true
        }
        // After these German writes the noun with a capital ("das Haus", "im Haus", "mein Haus"), so
        // a word the books write both ways is a noun here (iOS GermanCapitals.determiners).
        private val germanDeterminers = ("der die das den dem des ein eine einen einem einer eines kein keine keinen keinem " +
            "keiner keines mein meine meinen meinem meiner meines dein deine deinen deinem deiner deines sein seine " +
            "seinen seinem seiner seines ihre ihren ihrem ihrer ihres unser unsere unseren unserem unserer unseres euer " +
            "eure euren eurem eurer eures dies dieser diese dieses diesem diesen jeder jede jedes jedem jeden im in am " +
            "zum zur vom beim ins ans").split(' ').toSet()
        // Hosts give a window of the text: compare its last 64 characters once both are that long.
        private fun sameText(a: String, b: String) =
            if (a.length >= 64 && b.length >= 64) a.takeLast(64) == b.takeLast(64) else a == b
        // `target` cased as `typed` was: all capitals, or a capital first letter.
        private fun matchCase(typed: String, target: String) = when {
            typed.length >= 2 && typed.all { it.isUpperCase() } -> target.uppercase()
            typed.firstOrNull()?.isUpperCase() == true -> target.replaceFirstChar { it.uppercase() }
            else -> target
        }
        private val shorthand = "ok okay ty thx pls plz tmrw tbh idk imo imho lol lmao omg brb btw afaik fyi nvm rn irl jk np yw smh ikr ngl fr gg dm pr prs ci ui ux ios macos api apis url urls json sql ssh cli gpu cpu ram sdk backend frontend devops hex wisp seer rune kit gonna wanna gotta kinda sorta yeah yep nope nah hey yo".split(' ').toSet()
        // The word before the cursor, lowercase; an elided one without its apostrophe ("l'" as "l").
        fun previousWord(before: String) = before.trimEnd().takeLastWhile { it.isLetter() || it == '\'' || it == '\u2019' }
            .lowercase().replace('\u2019', '\'').trimEnd('\'')
        // The articles and pronouns French and Italian elide before a vowel; a word starts after them.
        private val ELISIONS = mapOf(
            "fr" to setOf("c", "d", "j", "l", "m", "n", "s", "t", "qu", "jusqu", "lorsqu", "puisqu", "quoiqu", "presqu"),
            "it" to setOf("c", "d", "l", "m", "n", "s", "t", "v", "un", "all", "dall", "dell", "nell", "sull", "coll",
                "quest", "quell", "bell", "sant", "tutt", "nessun", "buon"))
        fun boundary(c: Char?) = c == null || c.isWhitespace() || c in "([{“‘\",;!?:¿¡«—–"
    }
}
