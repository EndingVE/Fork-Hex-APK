package ly.anoma.hex.keyboard

import ly.anoma.hex.speech.EditorContextSanitizer
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingWord

/**
 * Observes local keyboard/dictation edits from already-read surrounding snapshots (zero extra
 * Binder IPC) and promotes stable corrections, word demotions, and ASR aliases into [LearnedModel].
 */
internal class EditObserver(
    private val learned: LearnedModel,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val isCommonLookup: (language: String, word: String) -> Boolean = { _, _ -> false },
) {
    private data class PendingEdit(
        val baseWord: String,
        val prevWord: String?,
        val anchorPrefix: String,
        val language: String,
        val sessionId: String,
        val startedAt: Long,
    )

    private data class DictationSpan(
        val anchorBefore: String,
        val anchorAfter: String,
        val hexOutput: String,
        val rawAsr: String,
        val asrModelId: String,
        val language: String,
        val sessionId: String,
        val expiresAt: Long,
    )

    var lastStableBefore: String = ""
        private set
    var lastStableAfter: String = ""
        private set
    private var pendingEdit: PendingEdit? = null
    private var dictationSpan: DictationSpan? = null

    fun reset() {
        lastStableBefore = ""
        lastStableAfter = ""
        pendingEdit = null
        dictationSpan = null
    }

    fun onPassiveSnapshot(before: String, after: String) {
        lastStableBefore = before.takeLast(MAX_BEFORE_CHARS)
        lastStableAfter = after.take(MAX_AFTER_CHARS)
    }

    fun onDeleteStarted(before: String, after: String, language: String, sessionId: String) {
        onPassiveSnapshot(before, after)
        val cur = pendingEdit
        if (cur == null) {
            val word = TypingWord.currentToken(before) ?: return
            if (word.length < 2) return
            val prefixBeforeWord = before.dropLast(word.length)
            val anchorPrefix = prefixBeforeWord.takeLast(MAX_ANCHOR_PREFIX)
            val prevWord = TypingWord.previousWord(prefixBeforeWord).takeIf { it.isNotEmpty() }
            pendingEdit = PendingEdit(word, prevWord, anchorPrefix, language, sessionId, clock())
            return
        }
        val tail = TypingWord.currentToken(before).orEmpty()
        val prefixNow = before.dropLast(tail.length)
        val crossedBoundary = if (cur.anchorPrefix.isNotEmpty()) {
            !prefixNow.endsWith(cur.anchorPrefix) || tail.isEmpty()
        } else {
            prefixNow.isNotEmpty() || tail.isEmpty()
        }
        if (crossedBoundary || clock() - cur.startedAt > EDIT_TIMEOUT_MS) pendingEdit = null
    }

    fun onBulkDelete() {
        pendingEdit = null
    }

    fun onWordCommitted(beforeAfterWord: String, language: String, sessionId: String) {
        val pending = pendingEdit ?: return
        pendingEdit = null
        if (clock() - pending.startedAt > EDIT_TIMEOUT_MS) return
        val to = extractCommittedAfterAnchor(beforeAfterWord, pending.anchorPrefix) ?: return
        val from = pending.baseWord
        if (to.isEmpty() || from.equals(to, ignoreCase = false)) return
        if (LearnedModel.isBlockedToken(from) || LearnedModel.isBlockedToken(to)) return
        val fl = from.lowercase()
        val tl = to.lowercase()
        val dl = damerauLevenshtein(fl, tl)
        val maxDist = maxOf(2, minOf(fl.length, tl.length) / 2)
        if (dl > maxDist) return
        learned.recordCorrection(
            language = pending.language,
            from = from,
            to = to,
            previousWord = pending.prevWord,
            source = "edit",
            sessionId = sessionId,
            demoteFrom = true,
            isCommonFrom = isCommonLookup(pending.language, from),
        )
    }

    fun onExplicitCorrection(
        language: String,
        from: String,
        to: String,
        prevWord: String?,
        source: String,
        sessionId: String,
        sentenceStart: Boolean = false,
    ) {
        pendingEdit = null
        learned.recordCorrection(
            language = language,
            from = from,
            to = to,
            previousWord = prevWord,
            source = source,
            sessionId = sessionId,
            demoteFrom = true,
            isCommonFrom = isCommonLookup(language, from),
            sentenceStart = sentenceStart,
        )
    }

    /** Undoing an autocorrection demotes non-common wrong suggestions and logs the undo without
     * registering an inverted replacement rule (e.g. "hello" -> "hellp"). */
    fun onUndoRecorded(language: String, replacement: String, typed: String) {
        pendingEdit = null
        val cleanReplacement = replacement.trim()
        val cleanTyped = typed.trim()
        if (cleanReplacement.isEmpty() || cleanTyped.isEmpty()) return
        if (!isCommonLookup(language, cleanReplacement) && !cleanReplacement.equals(cleanTyped, ignoreCase = true)) {
            learned.demoteWord(language, cleanReplacement, penalty = 2)
        }
        learned.recordCorrectionEvent(
            LearnedModel.CorrectionEvent(
                timestamp = learned.now(),
                source = "undo",
                language = language,
                from = cleanReplacement,
                to = cleanTyped,
            )
        )
    }

    fun onDictationInserted(
        anchorBefore: String,
        hexOutput: String,
        rawAsr: String,
        asrModelId: String,
        language: String,
        sessionId: String,
        anchorAfter: String = "",
    ) {
        dictationSpan = DictationSpan(
            anchorBefore = anchorBefore.takeLast(MAX_DICTATION_ANCHOR),
            anchorAfter = anchorAfter.take(MAX_DICTATION_ANCHOR),
            hexOutput = hexOutput,
            rawAsr = rawAsr,
            asrModelId = asrModelId,
            language = language,
            sessionId = sessionId,
            expiresAt = clock() + DICTATION_TTL_MS,
        )
    }

    fun resolveDictation(currentFullBefore: String) {
        val lang = dictationSpan?.language.orEmpty()
        resolveDictation(currentFullBefore) { word -> isCommonLookup(lang, word) }
    }

    fun resolveDictation(currentFullBefore: String, isCommonWord: (String) -> Boolean) {
        val span = dictationSpan ?: return
        dictationSpan = null
        if (clock() > span.expiresAt) return
        var editedSpan: String
        if (span.anchorBefore.isEmpty()) {
            editedSpan = currentFullBefore
            if (span.anchorAfter.isNotEmpty()) {
                val endIdx = editedSpan.lastIndexOf(span.anchorAfter)
                if (endIdx > 0 || (endIdx == 0 && editedSpan == span.anchorAfter)) {
                    editedSpan = editedSpan.substring(0, endIdx)
                }
            }
        } else {
            val occurrences = ArrayList<Int>()
            var searchFrom = 0
            while (true) {
                val found = currentFullBefore.indexOf(span.anchorBefore, searchFrom)
                if (found < 0) break
                occurrences.add(found)
                searchFrom = found + 1
            }
            if (occurrences.isEmpty()) return
            if (occurrences.size > 1 && span.anchorAfter.isNotEmpty()) {
                val expectedLen = span.hexOutput.trim().length
                var bestSlice: String? = null
                var bestDiff = Int.MAX_VALUE
                for (occ in occurrences) {
                    val start = occ + span.anchorBefore.length
                    val endIdx = currentFullBefore.indexOf(span.anchorAfter, start)
                    if (endIdx > start || (endIdx == start && expectedLen == 0)) {
                        val slice = currentFullBefore.substring(start, endIdx)
                        val diff = kotlin.math.abs(slice.trim().length - expectedLen)
                        if (diff <= bestDiff) {
                            bestDiff = diff
                            bestSlice = slice
                        }
                    }
                }
                editedSpan = bestSlice ?: run {
                    val tail = currentFullBefore.substring(occurrences.last() + span.anchorBefore.length)
                    val endIdx = tail.lastIndexOf(span.anchorAfter)
                    if (endIdx > 0 || (endIdx == 0 && tail == span.anchorAfter)) tail.substring(0, endIdx) else tail
                }
            } else {
                val tail = currentFullBefore.substring(occurrences.last() + span.anchorBefore.length)
                editedSpan = if (span.anchorAfter.isNotEmpty()) {
                    val endIdx = tail.lastIndexOf(span.anchorAfter)
                    if (endIdx > 0 || (endIdx == 0 && tail == span.anchorAfter)) tail.substring(0, endIdx) else tail
                } else {
                    tail
                }
            }
        }
        val hexOut = span.hexOutput.trim()
        val userFinal = editedSpan.trim()
        if (hexOut.isEmpty() || userFinal.isEmpty() || hexOut == userFinal) return

        val hexTokens = tokenize(hexOut)
        val userTokens = tokenize(userFinal)
        if (hexTokens.isEmpty() || userTokens.isEmpty() || hexTokens.size > MAX_LCS_TOKENS || userTokens.size > MAX_LCS_TOKENS) return

        val anchors = lcsAnchors(hexTokens, userTokens)
        val total = maxOf(hexTokens.size, userTokens.size)
        if ((total - anchors.size) * 10 > total * 6) return

        // Trim pure follow-up tokens typed after the dictation's last unchanged word.
        val lastAnchor = anchors.lastOrNull()
        val boundedUserFinal = if (lastAnchor != null && lastAnchor.first == hexTokens.size - 1 && lastAnchor.second < userTokens.size - 1) {
            userTokens.subList(0, lastAnchor.second + 1).joinToString(" ")
        } else {
            userFinal
        }

        val redactedRawAsr = sanitizeEventText(span.rawAsr)
        val redactedHexOut = sanitizeEventText(hexOut)
        val redactedUserFinal = sanitizeEventText(boundedUserFinal)
        val safeHexTokens = tokenize(redactedHexOut).toSet()
        val safeUserTokens = tokenize(redactedUserFinal).toSet()

        val pairs = ArrayList<Pair<String, String>>()
        var prevI = -1
        var prevJ = -1
        val bounds = anchors + (hexTokens.size to userTokens.size)
        for ((ai, aj) in bounds) {
            val i0 = prevI + 1
            val j0 = prevJ + 1
            val fromCount = ai - i0
            val toCount = aj - j0
            val pair = when {
                fromCount == 1 && toCount == 1 -> hexTokens[i0] to userTokens[j0]
                fromCount == 2 && toCount == 1 -> "${hexTokens[i0]} ${hexTokens[i0 + 1]}" to userTokens[j0]
                fromCount == 1 && toCount == 2 -> hexTokens[i0] to "${userTokens[j0]} ${userTokens[j0 + 1]}"
                else -> null
            }
            if (pair != null && pair.first != pair.second) {
                val fromWords = pair.first.split(' ')
                val toWords = pair.second.split(' ')
                val survivedRedaction = fromWords.all { it in safeHexTokens } && toWords.all { it in safeUserTokens }
                val fromBlocked = fromWords.any { LearnedModel.isBlockedToken(it) }
                val toBlocked = toWords.any { LearnedModel.isBlockedToken(it) }
                val sensitivePair = EditorContextSanitizer.containsSensitive(pair.first) ||
                    EditorContextSanitizer.containsSensitive(pair.second)
                if (survivedRedaction && !sensitivePair && !fromBlocked && !toBlocked) {
                    pairs.add(pair)
                    val isCommon = fromWords.isNotEmpty() && fromWords.all { isCommonWord(it.lowercase()) }
                    learned.recordAsrAlias(pair.first, pair.second, isCommonFrom = isCommon, sessionId = span.sessionId)
                    if (' ' !in pair.first && ' ' !in pair.second) {
                        val prevTok = if (j0 > 0) userTokens[j0 - 1].takeIf { it in safeUserTokens } else null
                        learned.recordCorrection(
                            language = span.language,
                            from = pair.first,
                            to = pair.second,
                            previousWord = prevTok,
                            source = "dictation",
                            sessionId = span.sessionId,
                            demoteFrom = true,
                            isCommonFrom = isCommon,
                            recordEvent = false,
                        )
                    } else {
                        for (w in toWords) {
                            if (!LearnedModel.isBlockedToken(w)) learned.recordWord(span.language, w, weight = 2)
                        }
                    }
                }
            }
            prevI = ai
            prevJ = aj
        }
        if (pairs.isNotEmpty()) {
            learned.recordCorrectionEvent(
                LearnedModel.CorrectionEvent(
                    timestamp = learned.now(),
                    source = "dictation",
                    language = span.language,
                    from = pairs.first().first,
                    to = pairs.first().second,
                    rawAsr = redactedRawAsr,
                    hexOutput = redactedHexOut,
                    userFinal = redactedUserFinal,
                    asrModel = span.asrModelId,
                )
            )
        }
    }

    fun onEditorAction(currentBefore: String = lastStableBefore + lastStableAfter) {
        val pending = pendingEdit
        if (pending != null) {
            onWordCommitted(currentBefore, pending.language, pending.sessionId)
        }
        if (dictationSpan != null) {
            resolveDictation(currentBefore)
        }
    }

    private fun sanitizeEventText(text: String): String =
        if (text.isEmpty()) "" else EditorContextSanitizer.sanitizeBeforeCursor(text, maxChars = maxOf(text.length * 2, text.length + 32)).orEmpty()

    fun onExternalClearOrLeave() = onExternalClearOrLeave { word ->
        val lang = pendingEdit?.language ?: dictationSpan?.language.orEmpty()
        isCommonLookup(lang, word)
    }

    fun onExternalClearOrLeave(isCommonWord: (String) -> Boolean) {
        val pending = pendingEdit
        if (pending != null) {
            onWordCommitted(lastStableBefore, pending.language, pending.sessionId)
        }
        if (dictationSpan != null) {
            resolveDictation(lastStableBefore + lastStableAfter, isCommonWord)
        }
    }

    private fun extractCommittedAfterAnchor(text: String, anchorPrefix: String): String? {
        val tail = if (anchorPrefix.isEmpty()) {
            text.trim()
        } else {
            val idx = text.lastIndexOf(anchorPrefix)
            if (idx < 0) return null
            text.substring(idx + anchorPrefix.length).trim()
        }
        if (tail.isEmpty() || tail.any { it.isWhitespace() }) return null
        return tail.trim(*PUNCT_TRIM)
    }

    private fun tokenize(text: String): List<String> =
        text.split(WHITESPACE_REGEX)
            .mapNotNull { raw -> raw.trim(*PUNCT_TRIM).takeIf { it.isNotEmpty() } }

    private fun lcsAnchors(a: List<String>, b: List<String>): List<Pair<Int, Int>> {
        val n = a.size
        val m = b.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (a[i].equals(b[j], ignoreCase = true)) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        val out = ArrayList<Pair<Int, Int>>(dp[0][0])
        var i = 0; var j = 0
        while (i < n && j < m) {
            when {
                a[i].equals(b[j], ignoreCase = true) -> { out.add(i to j); i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        return out
    }

    private fun damerauLevenshtein(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var best = minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    best = minOf(best, dp[i - 2][j - 2] + 1)
                }
                dp[i][j] = best
            }
        }
        return dp[a.length][b.length]
    }

    private companion object {
        const val MAX_BEFORE_CHARS = 240
        const val MAX_AFTER_CHARS = 64
        const val MAX_ANCHOR_PREFIX = 32
        const val MAX_DICTATION_ANCHOR = 48
        const val MAX_LCS_TOKENS = 60
        const val EDIT_TIMEOUT_MS = 60_000L
        const val DICTATION_TTL_MS = 60_000L
        val WHITESPACE_REGEX = Regex("\\s+")
        val PUNCT_TRIM = charArrayOf('.', ',', '!', '?', ';', ':', '"', '\'', '(', ')', '[', ']', '{', '}', '¿', '¡', '“', '”', '’', '…', '-')
    }
}
