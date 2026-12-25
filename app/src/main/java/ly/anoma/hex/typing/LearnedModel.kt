package ly.anoma.hex.typing

import android.content.Context
import android.view.inputmethod.EditorInfo
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ln
import ly.anoma.hex.speech.EditorContextSanitizer
import ly.anoma.hex.speech.JsonLite

/**
 * 100% on-device learned language model (unigrams, bigrams, email addresses/domains,
 * explicitly pinned quick data, conservatively learned personal tokens, typing corrections,
 * word demotions, ASR aliases, style profile, and bounded correction event log).
 * Stored atomically in [file]; never uploads data, never records passwords,
 * NO_PERSONALIZED_LEARNING fields, short numeric secrets, or payment card numbers.
 */
internal class LearnedModel(
    private val file: File,
    private val background: Executor = Executor { it.run() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val legacyDir: File? = null,
) {
    data class QuickData(val label: String, val value: String)
    data class CorrectionRule(
        val language: String,
        val from: String,
        val to: String,
        val count: Int,
        val sessions: Int,
        val lastUsed: Long,
    )
    data class AsrAlias(
        val fromNormalized: String,
        val from: String,
        val to: String,
        val count: Int,
        val lastUsed: Long,
    )
    data class CorrectionEvent(
        val timestamp: Long,
        val source: String,
        val language: String,
        val from: String,
        val to: String,
        val rawAsr: String = "",
        val hexOutput: String = "",
        val userFinal: String = "",
        val asrModel: String = "",
    )
    data class BackupImportResult(
        val ok: Boolean,
        val importedCount: Int = 0,
        val error: String? = null,
    )

    private data class QuickEntry(val label: String, val value: String)
    private data class Unigram(var display: String, var count: Int, var lastUsed: Long)
    private data class Bigram(var count: Int, var lastUsed: Long)
    private data class EmailEntry(val email: String, var count: Int, var lastUsed: Long)
    private data class PersonalToken(
        val normalized: String,
        var display: String,
        var count: Int,
        var lastSessionId: String,
        var lastUsed: Long,
    )
    private data class CorrectionRuleEntry(
        var toDisplay: String,
        var count: Int,
        var sessions: Int,
        var lastSessionId: String,
        var lastUsed: Long,
    )
    private data class DemotionEntry(var count: Int, var lastUsed: Long)
    private data class AsrAliasEntry(
        val fromNormalized: String,
        var fromDisplay: String,
        var toDisplay: String,
        var count: Int,
        var lastUsed: Long,
        var sessions: Int = 1,
        var lastSessionId: String = "",
        var requireRepeat: Boolean = false,
    )

    private val lock = Any()
    private val ioLock = Any()
    private val unigrams = HashMap<String, HashMap<String, Unigram>>()
    private val bigrams = HashMap<String, HashMap<String, HashMap<String, Bigram>>>()
    private val emails = HashMap<String, EmailEntry>()
    private val domains = HashMap<String, Int>()
    private val quick = LinkedHashMap<String, QuickEntry>()
    private val personalTokens = HashMap<String, PersonalToken>()
    private val corrections = HashMap<String, HashMap<String, CorrectionRuleEntry>>()
    private val demotions = HashMap<String, HashMap<String, DemotionEntry>>()
    private val asrAliases = HashMap<String, AsrAliasEntry>()
    private var styleProfile = ""
    private val correctionEvents = ArrayDeque<CorrectionEvent>(MAX_CORRECTION_EVENTS)
    private val wordsByLength = HashMap<String, HashMap<Int, LinkedHashSet<String>>>()
    private var unigramCount = 0
    private var bigramCount = 0
    private var correctionCount = 0
    private var demotionCount = 0
    private var unigramPrunePending = false
    private var bigramPrunePending = false
    @Volatile internal var revision = 0
        private set
    @Volatile internal var lexiconRevision = 0
        private set
    @Volatile private var dirty = false
    @Volatile private var logDirty = false
    @Volatile private var loaded = false
    @Volatile private var loadFailed = false
    @Volatile private var loadFailCount = 0
    @Volatile private var loadRetryAtMs = 0L
    @Volatile private var loadPending = false
    @Volatile private var mainCreated = false
    @Volatile private var logCreated = false
    @Volatile private var flushQueued = false
    private var generation = 0

    private val correctionsLogFile: File
        get() = File(file.parentFile ?: File("."), CORRECTIONS_LOG_FILENAME)

    private class Parsed {
        val unigrams = HashMap<String, HashMap<String, Unigram>>()
        val bigrams = HashMap<String, HashMap<String, HashMap<String, Bigram>>>()
        val emails = HashMap<String, EmailEntry>()
        val quick = LinkedHashMap<String, QuickEntry>()
        val personalTokens = HashMap<String, PersonalToken>()
        val corrections = HashMap<String, HashMap<String, CorrectionRuleEntry>>()
        val demotions = HashMap<String, HashMap<String, DemotionEntry>>()
        val asrAliases = HashMap<String, AsrAliasEntry>()
        var styleProfile = ""
        val events = ArrayList<CorrectionEvent>()
    }

    internal fun now(): Long = clock()

    fun loadAsync() {
        if (loaded) return
        loadPending = true
        background.execute { loadSync() }
    }

    /** Reads and parses the whole file without holding [lock], then merges it into memory. Entries
     * written while the parse ran (for example an early keystroke) win over their older disk copy. */
    fun loadSync(force: Boolean = false) {
        if (!force && loaded) {
            synchronized(lock) { loadPending = false }
            return
        }
        val parsed = Parsed()
        val parts = ArrayList<String>(10)
        val startGen: Int
        var mainReadFailed = false
        var logReadFailed = false
        synchronized(ioLock) {
            if (force && (dirty || logDirty)) flush()
            startGen = synchronized(lock) { generation }
            if (legacyDir != null && legacyDir != file.parentFile) {
                migrateLegacyFile(File(legacyDir, LEARNED_FILENAME), file)
                migrateLegacyFile(File(legacyDir, CORRECTIONS_LOG_FILENAME), correctionsLogFile)
            }
            if (file.isFile) {
                try {
                    file.bufferedReader(Charsets.UTF_8).use { reader ->
                        val header = reader.readLine()
                        if (header != null && header.startsWith("HXLM\t")) {
                            reader.forEachLine { line ->
                                splitTabs(line, parts)
                                when (parts.firstOrNull()) {
                                    "U" -> if (parts.size >= 6) {
                                        val lang = parts[1]; val lower = parts[2]; val display = parts[3]
                                        val count = parts[4].toIntOrNull() ?: return@forEachLine
                                        val ts = parts[5].toLongOrNull() ?: 0L
                                        parsed.unigrams.getOrPut(lang) { HashMap() }[lower] = Unigram(display, count, ts)
                                    }
                                    "B" -> if (parts.size >= 6) {
                                        val lang = parts[1]; val prev = parts[2]; val next = parts[3]
                                        val count = parts[4].toIntOrNull() ?: return@forEachLine
                                        val ts = parts[5].toLongOrNull() ?: 0L
                                        parsed.bigrams.getOrPut(lang) { HashMap() }
                                            .getOrPut(prev) { HashMap() }[next] = Bigram(count, ts)
                                    }
                                    "E" -> if (parts.size >= 5) {
                                        val lower = parts[1]; val email = parts[2]
                                        val count = parts[3].toIntOrNull() ?: return@forEachLine
                                        val ts = parts[4].toLongOrNull() ?: 0L
                                        parsed.emails[lower] = EmailEntry(email, count, ts)
                                    }
                                    "Q" -> if (parts.size >= 3) {
                                        val label = parts[1].trim(); val value = parts[2].trim()
                                        val key = normalizedToken(value)
                                        if (label.isNotEmpty() && value.isNotEmpty() && key.isNotEmpty()) {
                                            parsed.quick[key] = QuickEntry(label, value)
                                        }
                                    }
                                    "T" -> if (parts.size >= 6) {
                                        val normalized = parts[1]; val display = parts[2]
                                        val count = parts[3].toIntOrNull() ?: return@forEachLine
                                        val session = parts[4]
                                        val ts = parts[5].toLongOrNull() ?: 0L
                                        if (acceptablePersonalToken(display, normalized)) {
                                            parsed.personalTokens[normalized] = PersonalToken(normalized, display, count, session, ts)
                                        }
                                    }
                                    "C" -> if (parts.size >= 8) {
                                        val lang = parts[1]; val fromLower = parts[2]; val toDisplay = parts[3]
                                        val count = parts[4].toIntOrNull() ?: return@forEachLine
                                        val sessions = parts[5].toIntOrNull() ?: return@forEachLine
                                        val lastSessionId = parts[6]
                                        val ts = parts[7].toLongOrNull() ?: 0L
                                        if (!isBlockedToken(fromLower) && !isBlockedToken(toDisplay)) {
                                            parsed.corrections.getOrPut(lang) { HashMap() }[fromLower] =
                                                CorrectionRuleEntry(toDisplay, count, sessions, lastSessionId, ts)
                                        }
                                    }
                                    "D" -> if (parts.size >= 5) {
                                        val lang = parts[1]; val lower = parts[2]
                                        val count = parts[3].toIntOrNull() ?: return@forEachLine
                                        val ts = parts[4].toLongOrNull() ?: 0L
                                        if (lower.isNotEmpty()) {
                                            parsed.demotions.getOrPut(lang) { HashMap() }[lower] = DemotionEntry(count, ts)
                                        }
                                    }
                                    "A" -> if (parts.size >= 6) {
                                        val fromNorm = parts[1]; val fromDisplay = parts[2]; val toDisplay = parts[3]
                                        val count = parts[4].toIntOrNull() ?: return@forEachLine
                                        val ts = parts[5].toLongOrNull() ?: 0L
                                        val sessions = parts.getOrNull(6)?.toIntOrNull() ?: 1
                                        val lastSessionId = parts.getOrNull(7).orEmpty()
                                        val requireRepeat = parts.getOrNull(8) == "1"
                                        if (fromNorm.isNotEmpty() && fromDisplay.isNotEmpty() && toDisplay.isNotEmpty()) {
                                            parsed.asrAliases[fromNorm] = AsrAliasEntry(
                                                fromNorm, fromDisplay, toDisplay, count, ts,
                                                sessions = sessions, lastSessionId = lastSessionId, requireRepeat = requireRepeat,
                                            )
                                        }
                                    }
                                    "S" -> if (parts.size >= 2) {
                                        parsed.styleProfile = sanitizeStyleProfile(parts[1])
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    mainReadFailed = true
                }
            }
            val logFile = correctionsLogFile
            if (logFile.isFile) {
                try {
                    logFile.bufferedReader(Charsets.UTF_8).use { reader ->
                        reader.forEachLine { line ->
                            splitTabs(line, parts)
                            if (parts.size >= 5) {
                                val ts = parts[0].toLongOrNull() ?: return@forEachLine
                                parsed.events.add(
                                    CorrectionEvent(
                                        timestamp = ts,
                                        source = parts[1],
                                        language = parts[2],
                                        from = parts[3],
                                        to = parts[4],
                                        rawAsr = parts.getOrNull(5).orEmpty(),
                                        hexOutput = parts.getOrNull(6).orEmpty(),
                                        userFinal = parts.getOrNull(7).orEmpty(),
                                        asrModel = parts.getOrNull(8).orEmpty(),
                                    )
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                    logReadFailed = true
                }
            }
        }
        synchronized(lock) {
            if (generation != startGen) {
                loadPending = false
                return
            }
            loadPending = false
            if (mainReadFailed || logReadFailed) {
                loadFailed = true
                loadFailCount = (loadFailCount + 1).coerceAtMost(10)
                val backoffMs = minOf(MAX_LOAD_RETRY_BACKOFF_MS, LOAD_RETRY_BASE_MS shl minOf(loadFailCount - 1, 6))
                loadRetryAtMs = clock() + backoffMs
            } else {
                loadFailed = false
                loadFailCount = 0
                loadRetryAtMs = 0L
                loaded = true
            }
            var lexiconChanged = false
            for ((lang, map) in parsed.unigrams) {
                val into = unigrams.getOrPut(lang) { HashMap() }
                for ((lower, incoming) in map) {
                    val current = into[lower]
                    if (current == null) {
                        into[lower] = incoming
                        if (incoming.count >= 2) lexiconChanged = true
                    } else if (incoming.lastUsed > current.lastUsed ||
                        (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                        val wasLearned = current.count >= 2
                        current.display = incoming.display; current.count = incoming.count; current.lastUsed = incoming.lastUsed
                        if (wasLearned != (current.count >= 2)) lexiconChanged = true
                    }
                }
            }
            for ((lang, prevMap) in parsed.bigrams) {
                val intoLang = bigrams.getOrPut(lang) { HashMap() }
                for ((prev, nextMap) in prevMap) {
                    val intoPrev = intoLang.getOrPut(prev) { HashMap() }
                    for ((next, incoming) in nextMap) {
                        val current = intoPrev[next]
                        if (current == null) intoPrev[next] = incoming
                        else if (incoming.lastUsed > current.lastUsed ||
                            (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                            current.count = incoming.count; current.lastUsed = incoming.lastUsed
                        }
                    }
                }
            }
            for ((lower, incoming) in parsed.emails) {
                val current = emails[lower]
                if (current == null) emails[lower] = incoming
                else if (incoming.lastUsed > current.lastUsed ||
                    (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                    current.count = incoming.count; current.lastUsed = incoming.lastUsed
                }
            }
            for ((key, incoming) in parsed.quick) if (key !in quick) quick[key] = incoming
            while (quick.size > MAX_QUICK_DATA) quick.remove(quick.keys.first())
            for ((key, incoming) in parsed.personalTokens) {
                val current = personalTokens[key]
                if (current == null) personalTokens[key] = incoming
                else if (incoming.lastUsed > current.lastUsed ||
                    (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                    current.display = incoming.display; current.count = incoming.count
                    current.lastSessionId = incoming.lastSessionId; current.lastUsed = incoming.lastUsed
                }
            }
            for ((lang, map) in parsed.corrections) {
                val into = corrections.getOrPut(lang) { HashMap() }
                for ((fromLower, incoming) in map) {
                    val current = into[fromLower]
                    if (current == null) into[fromLower] = incoming
                    else if (incoming.lastUsed > current.lastUsed ||
                        (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                        current.toDisplay = incoming.toDisplay; current.count = incoming.count
                        current.sessions = incoming.sessions; current.lastSessionId = incoming.lastSessionId
                        current.lastUsed = incoming.lastUsed
                    }
                }
            }
            for ((lang, map) in parsed.demotions) {
                val into = demotions.getOrPut(lang) { HashMap() }
                for ((lower, incoming) in map) {
                    val current = into[lower]
                    if (current == null) {
                        into[lower] = incoming
                        lexiconChanged = true
                    } else if (incoming.lastUsed > current.lastUsed ||
                        (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                        current.count = incoming.count; current.lastUsed = incoming.lastUsed
                        lexiconChanged = true
                    }
                }
            }
            val aliasTargetCounts = HashMap<String, Int>(asrAliases.size * 2 + parsed.asrAliases.size)
            for (existing in asrAliases.values) {
                val folded = fold(existing.toDisplay)
                aliasTargetCounts[folded] = (aliasTargetCounts[folded] ?: 0) + 1
            }
            for ((fromNorm, incoming) in parsed.asrAliases) {
                val toNorm = fold(incoming.toDisplay)
                val current = asrAliases[fromNorm]
                if (current == null) {
                    if (fromNorm != toNorm && !asrAliases.containsKey(toNorm) &&
                        (aliasTargetCounts[fromNorm] ?: 0) == 0
                    ) {
                        asrAliases[fromNorm] = incoming
                        aliasTargetCounts[toNorm] = (aliasTargetCounts[toNorm] ?: 0) + 1
                    }
                } else if (incoming.lastUsed > current.lastUsed ||
                    (incoming.lastUsed == current.lastUsed && incoming.count > current.count)
                ) {
                    val existingToNorm = fold(current.toDisplay)
                    if (toNorm != existingToNorm) {
                        if (fromNorm == toNorm || asrAliases.containsKey(toNorm) ||
                            (aliasTargetCounts[fromNorm] ?: 0) != 0
                        ) {
                            continue
                        }
                        val dec = (aliasTargetCounts[existingToNorm] ?: 1) - 1
                        if (dec <= 0) aliasTargetCounts.remove(existingToNorm) else aliasTargetCounts[existingToNorm] = dec
                        aliasTargetCounts[toNorm] = (aliasTargetCounts[toNorm] ?: 0) + 1
                    }
                    current.fromDisplay = incoming.fromDisplay; current.toDisplay = incoming.toDisplay
                    current.count = incoming.count; current.lastUsed = incoming.lastUsed
                    current.sessions = incoming.sessions; current.lastSessionId = incoming.lastSessionId
                    current.requireRepeat = incoming.requireRepeat
                }
            }
            if (styleProfile.isEmpty() && parsed.styleProfile.isNotEmpty()) {
                styleProfile = parsed.styleProfile
            }
            if (parsed.events.isNotEmpty()) {
                val inMem = correctionEvents.toList()
                correctionEvents.clear()
                for (ev in parsed.events) {
                    if (correctionEvents.size >= MAX_CORRECTION_EVENTS) correctionEvents.removeFirst()
                    correctionEvents.addLast(ev)
                }
                for (ev in inMem) {
                    if (correctionEvents.none {
                            it.timestamp == ev.timestamp && it.source == ev.source && it.from == ev.from && it.to == ev.to
                        }) {
                        if (correctionEvents.size >= MAX_CORRECTION_EVENTS) correctionEvents.removeFirst()
                        correctionEvents.addLast(ev)
                    }
                }
            }
            rebuildDomainsLocked()
            rebuildWordIndexLocked()
            rebuildAuxiliaryCountsLocked()
            revision++
            if (lexiconChanged) lexiconRevision++
        }
    }

    private fun indexUnigramLocked(language: String, lower: String) {
        wordsByLength.getOrPut(language) { HashMap() }
            .getOrPut(lower.length) { LinkedHashSet() }
            .add(lower)
    }

    private fun unindexUnigramLocked(language: String, lower: String) {
        val byLength = wordsByLength[language] ?: return
        val bucket = byLength[lower.length] ?: return
        bucket.remove(lower)
        if (bucket.isEmpty()) byLength.remove(lower.length)
    }

    private fun rebuildWordIndexLocked() {
        wordsByLength.clear()
        unigramCount = 0
        for ((lang, map) in unigrams) {
            unigramCount += map.size
            for (lower in map.keys) indexUnigramLocked(lang, lower)
        }
        bigramCount = bigrams.values.sumOf { m -> m.values.sumOf { it.size } }
        unigramPrunePending = unigramCount > trimLimit(MAX_UNIGRAMS)
        bigramPrunePending = bigramCount > trimLimit(MAX_BIGRAMS)
    }

    private fun rebuildAuxiliaryCountsLocked() {
        trimCorrectionsLocked()
        trimDemotionsLocked()
        trimAsrAliasesLocked()
    }

    private fun trimCorrectionsLocked() {
        correctionCount = corrections.values.sumOf { it.size }
        if (correctionCount <= MAX_CORRECTIONS) return
        val all = ArrayList<Triple<String, String, CorrectionRuleEntry>>(correctionCount)
        for ((lang, map) in corrections) {
            for ((k, v) in map) all.add(Triple(lang, k, v))
        }
        all.sortWith(compareBy<Triple<String, String, CorrectionRuleEntry>> { it.third.count }.thenBy { it.third.lastUsed })
        var i = 0
        while (correctionCount > MAX_CORRECTIONS && i < all.size) {
            val (lang, k, _) = all[i++]
            if (corrections[lang]?.remove(k) != null) correctionCount--
        }
    }

    private fun trimDemotionsLocked() {
        demotionCount = demotions.values.sumOf { it.size }
        if (demotionCount <= MAX_DEMOTIONS) return
        val all = ArrayList<Triple<String, String, DemotionEntry>>(demotionCount)
        for ((lang, map) in demotions) {
            for ((k, v) in map) all.add(Triple(lang, k, v))
        }
        all.sortWith(compareBy<Triple<String, String, DemotionEntry>> { it.third.count }.thenBy { it.third.lastUsed })
        var i = 0
        while (demotionCount > MAX_DEMOTIONS && i < all.size) {
            val (lang, k, _) = all[i++]
            if (demotions[lang]?.remove(k) != null) demotionCount--
        }
    }

    private fun trimAsrAliasesLocked() {
        if (asrAliases.size <= MAX_ASR_ALIASES) return
        val all = ArrayList(asrAliases.entries)
        all.sortWith(compareBy<Map.Entry<String, AsrAliasEntry>> { it.value.count }.thenBy { it.value.lastUsed })
        var i = 0
        while (asrAliases.size > MAX_ASR_ALIASES && i < all.size) {
            asrAliases.remove(all[i++].key)
        }
    }

    private fun evictOneCorrectionLocked() {
        var bestLang: String? = null
        var bestKey: String? = null
        var bestEntry: CorrectionRuleEntry? = null
        for ((lang, map) in corrections) {
            for ((k, v) in map) {
                val cur = bestEntry
                if (cur == null || v.count < cur.count || (v.count == cur.count && v.lastUsed < cur.lastUsed)) {
                    bestLang = lang; bestKey = k; bestEntry = v
                }
            }
        }
        if (bestLang != null && bestKey != null) {
            corrections[bestLang]?.remove(bestKey)
            correctionCount--
        }
    }

    private fun evictOneDemotionLocked() {
        var bestLang: String? = null
        var bestKey: String? = null
        var bestEntry: DemotionEntry? = null
        for ((lang, map) in demotions) {
            for ((k, v) in map) {
                val cur = bestEntry
                if (cur == null || v.count < cur.count || (v.count == cur.count && v.lastUsed < cur.lastUsed)) {
                    bestLang = lang; bestKey = k; bestEntry = v
                }
            }
        }
        if (bestLang != null && bestKey != null) {
            demotions[bestLang]?.remove(bestKey)
            demotionCount--
        }
    }

    private fun changed() {
        dirty = true
        scheduleFlush()
    }

    private fun changedLog() {
        logDirty = true
        scheduleFlush()
    }

    private fun isSimpleTitleCase(word: String): Boolean =
        word.isNotEmpty() && word[0].isUpperCase() && word.drop(1).none { it.isUpperCase() }

    fun recordWord(
        language: String,
        word: String,
        previousWord: String? = null,
        weight: Int = 1,
        sentenceStart: Boolean = false,
        clearDemotion: Boolean = false,
    ) {
        val clean = word.trim()
        if (isBlockedToken(clean) || EditorContextSanitizer.containsSensitive(clean)) return
        val lower = clean.lowercase()
        val storedDisplay = if (sentenceStart && isSimpleTitleCase(clean)) lower else clean
        val prevLower = previousWord?.trim()
            ?.takeUnless { isBlockedToken(it) || EditorContextSanitizer.containsSensitive(it) }
            ?.lowercase()
        val now = clock()
        synchronized(lock) {
            var lexiconChanged = false
            if (clearDemotion && demotions[language]?.remove(lower) != null) {
                demotionCount--
                lexiconChanged = true
            }
            val langMap = unigrams.getOrPut(language) { HashMap() }
            val existing = langMap[lower]
            if (existing != null) {
                val wasLearned = existing.count >= 2
                existing.count = (existing.count + weight).coerceAtMost(100_000)
                existing.lastUsed = now
                if (storedDisplay == lower) {
                    if (existing.display != lower && isSimpleTitleCase(existing.display)) {
                        existing.display = lower
                    }
                } else if (!sentenceStart && !isSimpleTitleCase(storedDisplay)) {
                    existing.display = storedDisplay
                }
                if (!wasLearned && existing.count >= 2) lexiconChanged = true
            } else {
                langMap[lower] = Unigram(storedDisplay, weight, now)
                unigramCount++
                indexUnigramLocked(language, lower)
                if (unigramCount > trimLimit(MAX_UNIGRAMS)) unigramPrunePending = true
                if (weight >= 2) lexiconChanged = true
            }
            if (prevLower != null && prevLower != lower) {
                val langBi = bigrams.getOrPut(language) { HashMap() }
                val nextMap = langBi.getOrPut(prevLower) { HashMap() }
                val bi = nextMap[lower]
                if (bi != null) {
                    bi.count = (bi.count + weight).coerceAtMost(100_000)
                    bi.lastUsed = now
                } else {
                    nextMap[lower] = Bigram(weight, now)
                    bigramCount++
                    if (bigramCount > trimLimit(MAX_BIGRAMS)) bigramPrunePending = true
                }
            }
            revision++
            if (lexiconChanged) lexiconRevision++
        }
        changed()
    }

    fun recordLiteralAcceptance(
        language: String,
        word: String,
        previousWord: String? = null,
        sentenceStart: Boolean = false,
    ) {
        recordWord(language, word, previousWord, weight = 3, sentenceStart = sentenceStart)
    }

    fun recordCorrection(
        language: String,
        from: String,
        to: String,
        previousWord: String? = null,
        source: String,
        sessionId: String = "",
        demoteFrom: Boolean = true,
        isCommonFrom: Boolean = false,
        recordEvent: Boolean = true,
        sentenceStart: Boolean = false,
    ) {
        val cleanFrom = from.trim()
        val cleanTo = to.trim()
        if (isBlockedToken(cleanFrom) || isBlockedToken(cleanTo)) return
        if (EditorContextSanitizer.containsSensitive(cleanFrom) || EditorContextSanitizer.containsSensitive(cleanTo)) return
        if (cleanFrom.equals(cleanTo, ignoreCase = false)) return
        val fromLower = cleanFrom.lowercase()
        val now = clock()
        synchronized(lock) {
            val langMap = corrections.getOrPut(language) { HashMap() }
            val existing = langMap[fromLower]
            if (existing != null && existing.toDisplay.equals(cleanTo, ignoreCase = true)) {
                existing.toDisplay = cleanTo
                existing.count = (existing.count + 1).coerceAtMost(100_000)
                existing.lastUsed = now
                if (sessionId.isNotEmpty() && sessionId != existing.lastSessionId) {
                    existing.sessions = (existing.sessions + 1).coerceAtMost(100_000)
                    existing.lastSessionId = sessionId
                }
            } else {
                if (existing == null && correctionCount >= MAX_CORRECTIONS) evictOneCorrectionLocked()
                val sessions = if (sessionId.isNotEmpty()) 1 else 0
                langMap[fromLower] = CorrectionRuleEntry(cleanTo, 1, sessions, sessionId, now)
                if (existing == null) correctionCount++
            }
            revision++
        }
        changed()
        recordWord(language, cleanTo, previousWord, weight = if (source == "edit") 2 else 3, sentenceStart = sentenceStart)
        if (demoteFrom && !isCommonFrom && !cleanFrom.equals(cleanTo, ignoreCase = true)) {
            demoteWord(language, cleanFrom, penalty = if (source == "undo") 2 else 1)
        }
        if (recordEvent && source.isNotEmpty()) {
            recordCorrectionEvent(CorrectionEvent(now, source, language, cleanFrom, cleanTo))
        }
    }

    private fun isActiveAliasLocked(entry: AsrAliasEntry): Boolean = !entry.requireRepeat || entry.sessions >= 2

    fun recordAsrAlias(from: String, to: String, isCommonFrom: Boolean = false, sessionId: String = ""): Boolean {
        val cleanFrom = from.trim()
        val cleanTo = to.trim()
        if (cleanFrom.length !in 2..64 || cleanTo.length !in 2..64) return false
        val fromWords = cleanFrom.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val toWords = cleanTo.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (fromWords.size !in 1..6 || toWords.isEmpty()) return false
        if (isCommonFrom && fromWords.size == 1) return false
        if (hasDisallowedAliasContent(cleanFrom, fromWords) || hasDisallowedAliasContent(cleanTo, toWords)) return false
        if (EditorContextSanitizer.containsSensitive(cleanFrom) || EditorContextSanitizer.containsSensitive(cleanTo)) return false
        val fromNorm = fold(cleanFrom)
        val toNorm = fold(cleanTo)
        if (fromNorm.isEmpty() || toNorm.isEmpty() || fromNorm == toNorm) return false
        val needsRepeat = isCommonFrom && fromWords.size > 1
        val now = clock()
        synchronized(lock) {
            if (asrAliases.containsKey(toNorm)) return false
            if (asrAliases.values.any { fold(it.toDisplay) == fromNorm }) return false
            val existing = asrAliases[fromNorm]
            if (existing != null) {
                existing.fromDisplay = cleanFrom
                existing.toDisplay = cleanTo
                existing.count = (existing.count + 1).coerceAtMost(100_000)
                existing.lastUsed = now
                if (sessionId.isNotEmpty() && sessionId != existing.lastSessionId) {
                    existing.sessions = (existing.sessions + 1).coerceAtMost(100_000)
                    existing.lastSessionId = sessionId
                } else if (sessionId.isEmpty() && existing.requireRepeat) {
                    existing.sessions = (existing.sessions + 1).coerceAtMost(100_000)
                }
                if (!needsRepeat) existing.requireRepeat = false
            } else {
                if (asrAliases.size >= MAX_ASR_ALIASES) {
                    val victim = asrAliases.entries.minWithOrNull(
                        compareBy<Map.Entry<String, AsrAliasEntry>> { it.value.count }.thenBy { it.value.lastUsed }
                    )?.key
                    if (victim != null) asrAliases.remove(victim)
                }
                asrAliases[fromNorm] = AsrAliasEntry(
                    fromNormalized = fromNorm,
                    fromDisplay = cleanFrom,
                    toDisplay = cleanTo,
                    count = 1,
                    lastUsed = now,
                    sessions = 1,
                    lastSessionId = sessionId,
                    requireRepeat = needsRepeat,
                )
            }
            revision++
        }
        changed()
        return true
    }

    fun removeAsrAlias(from: String) {
        val key = fold(from.trim())
        if (key.isEmpty()) return
        val removed = synchronized(lock) { asrAliases.remove(key) != null }
        if (removed) changed()
    }

    fun asrAliases(): List<AsrAlias> = synchronized(lock) {
        asrAliases.values
            .filter(::isActiveAliasLocked)
            .sortedWith(compareByDescending<AsrAliasEntry> { it.count }.thenByDescending { it.lastUsed })
            .map { AsrAlias(it.fromNormalized, it.fromDisplay, it.toDisplay, it.count, it.lastUsed) }
    }

    fun asrAliasMap(): Map<String, String> = synchronized(lock) {
        asrAliases.values
            .filter(::isActiveAliasLocked)
            .sortedWith(compareByDescending<AsrAliasEntry> { it.count }.thenByDescending { it.lastUsed })
            .associate { it.fromNormalized to it.toDisplay }
    }

    fun asrCanonicalTerms(limit: Int = 30): List<String> = synchronized(lock) {
        asrAliases.values
            .filter(::isActiveAliasLocked)
            .sortedWith(compareByDescending<AsrAliasEntry> { it.count }.thenByDescending { it.lastUsed })
            .map { it.toDisplay }
            .distinct()
            .take(limit)
    }

    /** Combines active ASR canonical terms with top learned unigrams for [language],
     * deduplicated case-insensitively and bounded by [limit]. */
    fun topPersonalTerms(language: String, limit: Int = 40): List<String> {
        if (limit <= 0) return emptyList()
        synchronized(lock) {
            val out = ArrayList<String>(minOf(limit, 64))
            val seen = HashSet<String>()
            fun addTerm(term: String): Boolean {
                val clean = term.trim()
                if (clean.isEmpty()) return false
                if (!seen.add(clean.lowercase(Locale.ROOT))) return false
                out.add(clean)
                return out.size >= limit
            }
            val aliases = asrAliases.values
                .filter(::isActiveAliasLocked)
                .sortedWith(compareByDescending<AsrAliasEntry> { it.count }.thenByDescending { it.lastUsed })
            for (alias in aliases) {
                if (addTerm(alias.toDisplay)) return out
            }
            val langMap = unigrams[language] ?: return out
            val sortedUnigrams = langMap.entries.asSequence()
                .filter { it.value.count >= 2 && !isDemotedLocked(language, it.key) }
                .sortedWith(compareByDescending<Map.Entry<String, Unigram>> { it.value.count }
                    .thenByDescending { it.value.lastUsed })
            for (entry in sortedUnigrams) {
                if (addTerm(entry.value.display)) return out
            }
            return out
        }
    }

    fun typingCorrections(language: String? = null): List<CorrectionRule> = synchronized(lock) {
        val out = ArrayList<CorrectionRule>()
        if (language != null) {
            corrections[language]?.forEach { (fromLower, e) ->
                out.add(CorrectionRule(language, fromLower, e.toDisplay, e.count, e.sessions, e.lastUsed))
            }
        } else {
            for ((lang, map) in corrections) {
                for ((fromLower, e) in map) {
                    out.add(CorrectionRule(lang, fromLower, e.toDisplay, e.count, e.sessions, e.lastUsed))
                }
            }
        }
        out.sortWith(compareByDescending<CorrectionRule> { it.count }.thenByDescending { it.lastUsed })
        out
    }

    fun removeTypingCorrection(language: String, from: String) {
        val key = from.trim().lowercase()
        val removed = synchronized(lock) {
            val removedEntry = corrections[language]?.remove(key) != null
            if (removedEntry) correctionCount--
            removedEntry
        }
        if (removed) changed()
    }

    fun correctionTarget(language: String, typed: String): String? {
        val lower = typed.lowercase()
        synchronized(lock) {
            val entry = corrections[language]?.get(lower) ?: return null
            if (entry.count < 2 || entry.sessions < 2) return null
            if (isDemotedLocked(language, entry.toDisplay)) return null
            return entry.toDisplay
        }
    }

    fun correctionSuggestion(language: String, typed: String): String? {
        val lower = typed.lowercase()
        synchronized(lock) {
            val entry = corrections[language]?.get(lower) ?: return null
            if (entry.count < 1) return null
            if (isDemotedLocked(language, entry.toDisplay)) return null
            return entry.toDisplay
        }
    }

    fun demoteWord(language: String, word: String, penalty: Int = 1) {
        val clean = word.trim()
        if (clean.isEmpty() || penalty <= 0) return
        val lower = clean.lowercase()
        val now = clock()
        synchronized(lock) {
            val langDem = demotions.getOrPut(language) { HashMap() }
            val existing = langDem[lower]
            if (existing != null) {
                existing.count = (existing.count + penalty).coerceAtMost(100_000)
                existing.lastUsed = now
            } else {
                if (demotionCount >= MAX_DEMOTIONS) evictOneDemotionLocked()
                langDem[lower] = DemotionEntry(penalty.coerceAtMost(100_000), now)
                demotionCount++
            }
            val langUni = unigrams[language]
            val u = langUni?.get(lower)
            if (u != null) {
                val nextCount = u.count - penalty
                if (nextCount <= 0) {
                    langUni.remove(lower)
                    unindexUnigramLocked(language, lower)
                    unigramCount--
                } else {
                    u.count = nextCount
                }
            }
            revision++
            lexiconRevision++
        }
        changed()
    }

    fun demotionPenalty(language: String, word: String): Double {
        val lower = word.lowercase()
        synchronized(lock) {
            val count = demotions[language]?.get(lower)?.count ?: return 0.0
            return minOf(8.0, 2.0 * count)
        }
    }

    private fun isDemotedLocked(language: String, word: String): Boolean =
        (demotions[language]?.get(word.lowercase())?.count ?: 0) >= 2

    fun isDemoted(language: String, word: String): Boolean = synchronized(lock) {
        isDemotedLocked(language, word)
    }

    fun recordCorrectionEvent(event: CorrectionEvent) {
        val redacted = redactCorrectionEvent(event)
        synchronized(lock) {
            while (correctionEvents.size >= MAX_CORRECTION_EVENTS) correctionEvents.removeFirst()
            correctionEvents.addLast(redacted)
        }
        changedLog()
    }

    fun recentCorrections(limit: Int = 50): List<CorrectionEvent> = synchronized(lock) {
        correctionEvents.asReversed().take(limit)
    }

    /** Removes only the first event matching `(timestamp, source, language, from, to)`. */
    fun removeCorrectionEvent(event: CorrectionEvent) {
        val removed = synchronized(lock) {
            val iter = correctionEvents.iterator()
            while (iter.hasNext()) {
                val cur = iter.next()
                if (cur.timestamp == event.timestamp &&
                    cur.source == event.source &&
                    cur.language == event.language &&
                    cur.from == event.from &&
                    cur.to == event.to
                ) {
                    iter.remove()
                    return@synchronized true
                }
            }
            false
        }
        if (removed) changedLog()
    }

    /** Removes only the first event with matching [timestamp]. Prefer [removeCorrectionEvent] with the full event. */
    fun removeCorrectionEvent(timestamp: Long) {
        val removed = synchronized(lock) {
            val iter = correctionEvents.iterator()
            while (iter.hasNext()) {
                if (iter.next().timestamp == timestamp) {
                    iter.remove()
                    return@synchronized true
                }
            }
            false
        }
        if (removed) changedLog()
    }

    fun pendingConsolidationEvents(sinceTimestamp: Long, limit: Int = 30): List<CorrectionEvent> = synchronized(lock) {
        correctionEvents.asSequence().filter { it.timestamp > sinceTimestamp }.take(limit).toList()
    }

    fun pendingConsolidationCount(sinceTimestamp: Long): Int = synchronized(lock) {
        correctionEvents.count { it.timestamp > sinceTimestamp }
    }

    fun styleProfile(): String = synchronized(lock) { styleProfile }

    fun setStyleProfile(profile: String) {
        if (EditorContextSanitizer.containsSensitive(profile)) return
        val clean = sanitizeStyleProfile(profile)
        val updated = synchronized(lock) {
            if (styleProfile == clean) false
            else {
                styleProfile = clean
                true
            }
        }
        if (updated) changed()
    }

    fun recordEmail(raw: String) {
        val clean = raw.trim()
        if (!EMAIL_REGEX.matches(clean)) return
        val lower = clean.lowercase()
        val domain = lower.substringAfter('@')
        val now = clock()
        synchronized(lock) {
            val existing = emails[lower]
            if (existing != null) {
                existing.count = (existing.count + 1).coerceAtMost(100_000)
                existing.lastUsed = now
            } else {
                if (emails.size >= MAX_EMAILS) {
                    val victim = emails.entries.minByOrNull { it.value.count * 1_000_000_000L + it.value.lastUsed }?.key
                    if (victim != null) emails.remove(victim)
                }
                emails[lower] = EmailEntry(clean, 1, now)
            }
            domains[domain] = (domains[domain] ?: 0) + 1
        }
        changed()
    }

    /** A safe numeric or alphanumeric personal identifier (cédula/RIF/account/phone), never a short
     * one-time secret or a Luhn-valid payment card number. Counts at most once per session. */
    fun recordPersonalToken(raw: String, sessionId: String) {
        val display = raw.trim().trim(*TOKEN_WRAPPERS)
        val normalized = normalizedToken(display)
        if (!acceptablePersonalToken(display, normalized) || sessionId.isEmpty()) return
        val now = clock()
        synchronized(lock) {
            val existing = personalTokens[normalized]
            if (existing != null) {
                existing.display = display
                existing.lastUsed = now
                if (existing.lastSessionId != sessionId) {
                    existing.count = (existing.count + 1).coerceAtMost(100_000)
                    existing.lastSessionId = sessionId
                }
            } else {
                if (personalTokens.size >= MAX_PERSONAL_TOKENS) {
                    val victim = personalTokens.entries.minWithOrNull(
                        compareBy<Map.Entry<String, PersonalToken>> { it.value.count }.thenBy { it.value.lastUsed })?.key
                    if (victim != null) personalTokens.remove(victim)
                }
                personalTokens[normalized] = PersonalToken(normalized, display, 1, sessionId, now)
            }
        }
        changed()
    }

    fun recordPersonalToken(raw: String, sessionId: Long) = recordPersonalToken(raw, sessionId.toString())

    fun quickData(): List<QuickData> = synchronized(lock) {
        quick.values.map { QuickData(it.label, it.value) }
    }

    fun putQuickData(label: String, value: String) {
        val cleanLabel = label.trim().take(40)
        val cleanValue = value.trim().take(160)
        val key = normalizedToken(cleanValue)
        if (cleanLabel.isEmpty() || cleanValue.isEmpty() || key.isEmpty()) return
        synchronized(lock) {
            quick.remove(key)
            while (quick.size >= MAX_QUICK_DATA) quick.remove(quick.keys.first())
            quick[key] = QuickEntry(cleanLabel, cleanValue)
        }
        changed()
    }

    fun removeQuickData(value: String) {
        val key = normalizedToken(value)
        val removed = synchronized(lock) { quick.remove(key) != null }
        if (removed) changed()
    }

    fun isLearned(language: String, word: String): Boolean {
        val lower = word.lowercase()
        synchronized(lock) {
            if (isDemotedLocked(language, lower)) return false
            val entry = unigrams[language]?.get(lower) ?: return false
            return entry.count >= 2
        }
    }

    fun unigramBonus(language: String, word: String): Double {
        val lower = word.lowercase()
        synchronized(lock) {
            val entry = unigrams[language]?.get(lower) ?: return 0.0
            if (entry.count < 2) return 0.0
            return minOf(4.5, 0.7 * ln(1.0 + entry.count))
        }
    }

    fun bigramBonus(language: String, previous: String?, word: String): Double {
        val prev = previous?.lowercase() ?: return 0.0
        val lower = word.lowercase()
        synchronized(lock) {
            val entry = bigrams[language]?.get(prev)?.get(lower) ?: return 0.0
            if (entry.count < 2) return 0.0
            return minOf(4.0, 0.85 * ln(1.0 + entry.count))
        }
    }

    fun display(language: String, lower: String): String? = synchronized(lock) {
        unigrams[language]?.get(lower.lowercase())?.display
    }

    fun allWords(language: String): List<Pair<String, Int>> = synchronized(lock) {
        unigrams[language]?.values?.filter { it.count >= 2 }?.map { it.display to it.count }.orEmpty()
    }

    /** Learned (`count >= 2`), non-demoted words for [language] fetched under one lock acquisition. */
    fun activeWords(language: String): List<String> = synchronized(lock) {
        val langMap = unigrams[language] ?: return emptyList()
        langMap.entries.asSequence()
            .filter { it.value.count >= 2 && !isDemotedLocked(language, it.key) }
            .map { it.value.display }
            .toList()
    }

    /** Learned words of exactly [length], selected through the length index so decoders do not copy
     * and scan the whole learned lexicon for every key or glide. */
    fun wordsOfLength(language: String, length: Int): List<Pair<String, Int>> = synchronized(lock) {
        val keys = wordsByLength[language]?.get(length) ?: return emptyList()
        val langMap = unigrams[language] ?: return emptyList()
        keys.asSequence()
            .mapNotNull { langMap[it] }
            .filter { it.count >= 2 }
            .map { it.display to it.count }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() })
            .toList()
    }

    fun nextWords(language: String, previous: String?, limit: Int = 3): List<String> {
        val prev = previous?.lowercase()
        synchronized(lock) {
            val langUni = unigrams[language].orEmpty()
            if (!prev.isNullOrEmpty()) {
                val row = bigrams[language]?.get(prev)
                if (!row.isNullOrEmpty()) {
                    return row.entries
                        .filter { it.value.count >= 2 && !isDemotedLocked(language, it.key) }
                        .sortedWith(compareByDescending<Map.Entry<String, Bigram>> { it.value.count }
                            .thenByDescending { it.value.lastUsed })
                        .take(limit)
                        .map { (nextLower, _) -> langUni[nextLower]?.display ?: nextLower }
                }
            }
            return emptyList()
        }
    }

    fun completions(language: String, prefix: String, limit: Int = 3): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val lower = prefix.lowercase()
        synchronized(lock) {
            val langUni = unigrams[language] ?: return emptyList()
            return langUni.entries.asSequence()
                .filter { it.value.count >= 2 && it.key.startsWith(lower) && it.key.length > lower.length && !isDemotedLocked(language, it.key) }
                .sortedWith(compareByDescending<Map.Entry<String, Unigram>> { it.value.count }
                    .thenByDescending { it.value.lastUsed })
                .take(limit)
                .map { it.value.display }
                .toList()
        }
    }

    /** Email completions. With an @ in the prefix, complete emails the prefix already matches come
     * first; domain completions follow. Without one, both pinned quick-data emails and learned emails
     * are searched. */
    fun emailSuggestions(prefix: String, limit: Int = 3): List<String> {
        val trimmed = prefix.trim()
        val lower = trimmed.lowercase()
        synchronized(lock) {
            val pinned = quick.values.asSequence().map { it.value }.filter { EMAIL_REGEX.matches(it) }.toList()
            val learnedMatches = emails.values.asSequence()
                .filter { lower.isEmpty() || it.email.lowercase().startsWith(lower) }
                .sortedWith(compareByDescending<EmailEntry> { it.count }.thenByDescending { it.lastUsed })
                .map { it.email }
                .toList()
            val full = LinkedHashSet<String>()
            for (email in pinned) if (lower.isEmpty() || email.lowercase().startsWith(lower)) full.add(email)
            full.addAll(learnedMatches)
            if ('@' !in trimmed) return full.take(limit)
            val result = LinkedHashSet<String>()
            result.addAll(full)
            val domainPrefix = trimmed.substringAfter('@').lowercase()
            val userDomains = domains.entries.sortedByDescending { it.value }.map { it.key }
            val combined = (userDomains + DEFAULT_DOMAINS).distinct()
                .filter { it.startsWith(domainPrefix) && it != domainPrefix }
            result.addAll(combined)
            return result.take(limit)
        }
    }

    /** Personal data suggestions: pinned quick data first, then promoted auto-learned tokens, then
     * emails. A non-empty prefix matches values or quick-data labels; an empty one is driven by a
     * trigger word such as "correo", "cédula", "cuenta" or "teléfono". */
    fun personalTokenSuggestions(prefix: String, contextWord: String?, limit: Int = 3): List<String> {
        synchronized(lock) {
            val out = LinkedHashSet<String>()
            val normalizedPrefix = normalizedToken(prefix)
            if (normalizedPrefix.length >= 2) {
                val foldedPrefix = fold(prefix)
                for ((_, entry) in quick) {
                    val valueKey = normalizedToken(entry.value)
                    val digitKey = valueKey.filter { it.isDigit() }
                    if (valueKey.startsWith(normalizedPrefix) || digitKey.startsWith(normalizedPrefix) ||
                        fold(entry.label).startsWith(foldedPrefix)) out.add(entry.value)
                }
                personalTokens.values.asSequence()
                    .filter {
                        it.count >= 2 && (it.normalized.startsWith(normalizedPrefix) ||
                            it.normalized.filter { c -> c.isDigit() }.startsWith(normalizedPrefix))
                    }
                    .sortedWith(compareByDescending<PersonalToken> { it.count }.thenByDescending { it.lastUsed })
                    .forEach { out.add(it.display) }
                if (prefix.all { it.isLetterOrDigit() || it in "@._+-" }) {
                    for (email in emailCandidatesLocked(prefix)) out.add(email)
                }
                return out.take(limit)
            }
            if (prefix.isNotEmpty()) return emptyList()
            val trigger = fold(contextWord.orEmpty().trim().trimEnd(':').trim())
            if (trigger.isEmpty()) return emptyList()
            when {
                trigger in EMAIL_TRIGGERS -> {
                    for ((_, entry) in quick) if (EMAIL_REGEX.matches(entry.value)) out.add(entry.value)
                    for (email in emailCandidatesLocked("")) out.add(email)
                }
                trigger in ID_TRIGGERS -> {
                    for ((_, entry) in quick) if (labelMatches(entry.label, ID_LABELS)) out.add(entry.value)
                    personalTokens.values.asSequence()
                        .filter { it.count >= 2 && isIdLike(it.normalized) }
                        .sortedWith(compareByDescending<PersonalToken> { it.count }.thenByDescending { it.lastUsed })
                        .forEach { out.add(it.display) }
                }
                trigger in ACCOUNT_TRIGGERS -> {
                    for ((_, entry) in quick) if (labelMatches(entry.label, ACCOUNT_LABELS)) out.add(entry.value)
                    personalTokens.values.asSequence()
                        .filter { it.count >= 2 && it.normalized.count { c -> c.isDigit() } >= 10 }
                        .sortedWith(compareByDescending<PersonalToken> { it.count }.thenByDescending { it.lastUsed })
                        .forEach { out.add(it.display) }
                }
                trigger in PHONE_TRIGGERS -> {
                    for ((_, entry) in quick) if (labelMatches(entry.label, PHONE_LABELS)) out.add(entry.value)
                    personalTokens.values.asSequence()
                        .filter { it.count >= 2 && it.normalized.count { c -> c.isDigit() } in 7..15 }
                        .sortedWith(compareByDescending<PersonalToken> { it.count }.thenByDescending { it.lastUsed })
                        .forEach { out.add(it.display) }
                }
            }
            return out.take(limit)
        }
    }

    private fun emailCandidatesLocked(prefix: String): List<String> {
        val lower = prefix.lowercase()
        val pinned = quick.values.asSequence().map { it.value }.filter {
            EMAIL_REGEX.matches(it) && (lower.isEmpty() || it.lowercase().startsWith(lower))
        }.toList()
        val learned = emails.values.asSequence()
            .filter { lower.isEmpty() || it.email.lowercase().startsWith(lower) }
            .sortedWith(compareByDescending<EmailEntry> { it.count }.thenByDescending { it.lastUsed })
            .map { it.email }
        return (pinned + learned).distinct()
    }

    /** Coalesce writes during continuous typing: the first change schedules one flush two seconds
     * out, and the rest of the burst rides on it. */
    fun scheduleFlush() {
        if (!dirty && !logDirty) return
        synchronized(lock) {
            if ((!dirty && !logDirty) || flushQueued) return
            flushQueued = true
        }
        FLUSH_SCHEDULER.schedule({
            synchronized(lock) { flushQueued = false }
            flush()
        }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    /** Flush soon on the model's background executor, without blocking a UI lifecycle callback. */
    fun flushAsync() {
        if (!dirty && !logDirty) return
        background.execute { flush() }
    }

    /** Executes/awaits a flush on the model's background executor bounded by [timeoutMs]. */
    fun flushBlocking(timeoutMs: Long = 250L): Boolean {
        if (timeoutMs <= 0L) {
            flush()
            return !dirty && !logDirty
        }
        val latch = CountDownLatch(1)
        val completed = try {
            background.execute {
                try {
                    flush()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
        return completed && !dirty && !logDirty
    }

    /** Exports non-secret learned state (aliases, corrections, unigrams, demotions, styleProfile) as strict JSON. */
    fun exportBackupJson(): String = synchronized(lock) {
        buildString {
            append("{\"schema\":")
            append(JsonLite.quote(BACKUP_SCHEMA))
            append(",\"version\":")
            append(BACKUP_VERSION)
            append(",\"exportedAt\":")
            append(clock())
            append(",\"styleProfile\":")
            append(JsonLite.quote(sanitizeStyleProfile(styleProfile)))
            append(",\"unigrams\":[")
            var first = true
            for ((lang, map) in unigrams) {
                for ((_, u) in map) {
                    if (isBlockedToken(u.display)) continue
                    if (!first) append(',')
                    first = false
                    append("{\"lang\":").append(JsonLite.quote(lang))
                        .append(",\"word\":").append(JsonLite.quote(u.display))
                        .append(",\"count\":").append(u.count)
                        .append(",\"lastUsed\":").append(u.lastUsed)
                        .append('}')
                }
            }
            append("],\"corrections\":[")
            first = true
            for ((lang, map) in corrections) {
                for ((fromLower, c) in map) {
                    if (isBlockedToken(fromLower) || isBlockedToken(c.toDisplay)) continue
                    if (!first) append(',')
                    first = false
                    append("{\"lang\":").append(JsonLite.quote(lang))
                        .append(",\"from\":").append(JsonLite.quote(fromLower))
                        .append(",\"to\":").append(JsonLite.quote(c.toDisplay))
                        .append(",\"count\":").append(c.count)
                        .append(",\"sessions\":").append(c.sessions)
                        .append(",\"lastSessionId\":").append(JsonLite.quote(c.lastSessionId))
                        .append(",\"lastUsed\":").append(c.lastUsed)
                        .append('}')
                }
            }
            append("],\"demotions\":[")
            first = true
            for ((lang, map) in demotions) {
                for ((lower, d) in map) {
                    if (!first) append(',')
                    first = false
                    append("{\"lang\":").append(JsonLite.quote(lang))
                        .append(",\"word\":").append(JsonLite.quote(lower))
                        .append(",\"count\":").append(d.count)
                        .append(",\"lastUsed\":").append(d.lastUsed)
                        .append('}')
                }
            }
            append("],\"asrAliases\":[")
            first = true
            for (a in asrAliases.values) {
                if (!first) append(',')
                first = false
                append("{\"from\":").append(JsonLite.quote(a.fromDisplay))
                    .append(",\"to\":").append(JsonLite.quote(a.toDisplay))
                    .append(",\"count\":").append(a.count)
                    .append(",\"lastUsed\":").append(a.lastUsed)
                    .append(",\"sessions\":").append(a.sessions)
                    .append(",\"lastSessionId\":").append(JsonLite.quote(a.lastSessionId))
                    .append(",\"requireRepeat\":").append(a.requireRepeat)
                    .append('}')
            }
            append("]}")
        }
    }

    /** Strictly validates and merges a JSON backup produced by [exportBackupJson]. Rejects unknown keys,
     * wrong schema/version, malformed records, and sensitive tokens. */
    fun importBackupJson(raw: String): BackupImportResult {
        if (raw.isBlank() || raw.length > MAX_BACKUP_JSON_CHARS) {
            return BackupImportResult(ok = false, error = "Invalid backup size")
        }
        if (hasInvalidBackupStructure(raw)) {
            return BackupImportResult(ok = false, error = "Invalid backup structure")
        }
        val root = runCatching { JsonLite.parse(raw, maxNodes = 50_000) }.getOrElse {
            return BackupImportResult(ok = false, error = "Invalid JSON: ${it.message}")
        } as? Map<*, *> ?: return BackupImportResult(ok = false, error = "Backup root must be an object")

        if (root.keys.any { it !in BACKUP_ALLOWED_KEYS }) {
            return BackupImportResult(ok = false, error = "Unexpected top-level key")
        }
        if (root["schema"] != BACKUP_SCHEMA) {
            return BackupImportResult(ok = false, error = "Unsupported backup schema")
        }
        val version = asExactInt(root["version"], 1, 1)
            ?: return BackupImportResult(ok = false, error = "Unsupported backup version")
        if (version != BACKUP_VERSION) {
            return BackupImportResult(ok = false, error = "Unsupported backup version")
        }
        if (root.containsKey("exportedAt") && asNonNegativeLong(root["exportedAt"]) == null) {
            return BackupImportResult(ok = false, error = "Invalid exportedAt")
        }

        val nowMs = clock()
        val parsedStyle = if (root.containsKey("styleProfile")) {
            val s = root["styleProfile"] as? String ?: return BackupImportResult(ok = false, error = "Invalid styleProfile")
            if (hasControlOrBidi(s)) return BackupImportResult(ok = false, error = "Invalid styleProfile characters")
            if (EditorContextSanitizer.containsSensitive(s)) {
                return BackupImportResult(ok = false, error = "Sensitive content in styleProfile")
            }
            EditorContextSanitizer.sanitizeStyleProfile(s, MAX_STYLE_PROFILE_CHARS)
        } else null

        val parsedUnigrams = ArrayList<UnigramRow>()
        if (root.containsKey("unigrams")) {
            val list = root["unigrams"] as? List<*> ?: return BackupImportResult(ok = false, error = "Invalid unigrams array")
            if (list.size > MAX_UNIGRAMS) return BackupImportResult(ok = false, error = "Too many unigrams")
            for (item in list) {
                val obj = item as? Map<*, *> ?: return BackupImportResult(ok = false, error = "Invalid unigram entry")
                if (obj.keys.any { it !in BACKUP_UNIGRAM_KEYS }) {
                    return BackupImportResult(ok = false, error = "Unexpected unigram key")
                }
                val lang = (obj["lang"] as? String)?.trim()?.takeIf { it.length in 1..16 && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid unigram lang")
                val word = (obj["word"] as? String)?.trim()?.takeIf { it.isNotEmpty() && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid unigram word")
                val count = asExactInt(obj["count"], 1, 100_000)
                    ?: return BackupImportResult(ok = false, error = "Invalid unigram count")
                val lastUsed = asNonNegativeLong(obj["lastUsed"])?.let { minOf(it, nowMs) }
                    ?: return BackupImportResult(ok = false, error = "Invalid unigram lastUsed")
                if (!isBlockedToken(word) && !EditorContextSanitizer.containsSensitive(word)) {
                    parsedUnigrams.add(UnigramRow(lang, word.lowercase(Locale.ROOT), word, count, lastUsed))
                }
            }
        }

        val parsedCorrections = ArrayList<CorrectionRow>()
        if (root.containsKey("corrections")) {
            val list = root["corrections"] as? List<*> ?: return BackupImportResult(ok = false, error = "Invalid corrections array")
            if (list.size > MAX_CORRECTIONS) return BackupImportResult(ok = false, error = "Too many corrections")
            for (item in list) {
                val obj = item as? Map<*, *> ?: return BackupImportResult(ok = false, error = "Invalid correction entry")
                if (obj.keys.any { it !in BACKUP_CORRECTION_KEYS }) {
                    return BackupImportResult(ok = false, error = "Unexpected correction key")
                }
                val lang = (obj["lang"] as? String)?.trim()?.takeIf { it.length in 1..16 && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid correction lang")
                val from = (obj["from"] as? String)?.trim()?.takeIf { it.isNotEmpty() && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid correction from")
                val to = (obj["to"] as? String)?.trim()?.takeIf { it.isNotEmpty() && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid correction to")
                val count = asExactInt(obj["count"], 1, 100_000)
                    ?: return BackupImportResult(ok = false, error = "Invalid correction count")
                val sessions = asExactInt(obj["sessions"], 0, 100_000)
                    ?: return BackupImportResult(ok = false, error = "Invalid correction sessions")
                val lastSessionId = if (obj.containsKey("lastSessionId")) {
                    val sid = obj["lastSessionId"] as? String
                        ?: return BackupImportResult(ok = false, error = "Invalid correction lastSessionId")
                    if (sid.length > MAX_BACKUP_SESSION_ID_CHARS || hasControlOrBidi(sid)) {
                        return BackupImportResult(ok = false, error = "Invalid correction lastSessionId")
                    }
                    sid
                } else ""
                val lastUsed = asNonNegativeLong(obj["lastUsed"])?.let { minOf(it, nowMs) }
                    ?: return BackupImportResult(ok = false, error = "Invalid correction lastUsed")
                if (!isBlockedToken(from) && !isBlockedToken(to) &&
                    !EditorContextSanitizer.containsSensitive(from) && !EditorContextSanitizer.containsSensitive(to)
                ) {
                    parsedCorrections.add(
                        CorrectionRow(lang, from.lowercase(Locale.ROOT), to, count, sessions, sanitize(lastSessionId), lastUsed)
                    )
                }
            }
        }

        val parsedDemotions = ArrayList<DemotionRow>()
        if (root.containsKey("demotions")) {
            val list = root["demotions"] as? List<*> ?: return BackupImportResult(ok = false, error = "Invalid demotions array")
            if (list.size > MAX_DEMOTIONS) return BackupImportResult(ok = false, error = "Too many demotions")
            for (item in list) {
                val obj = item as? Map<*, *> ?: return BackupImportResult(ok = false, error = "Invalid demotion entry")
                if (obj.keys.any { it !in BACKUP_DEMOTION_KEYS }) {
                    return BackupImportResult(ok = false, error = "Unexpected demotion key")
                }
                val lang = (obj["lang"] as? String)?.trim()?.takeIf { it.length in 1..16 && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid demotion lang")
                val word = (obj["word"] as? String)?.trim()?.lowercase(Locale.ROOT)
                    ?.takeIf { it.length in 1..64 && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid demotion word")
                val count = asExactInt(obj["count"], 1, 100_000)
                    ?: return BackupImportResult(ok = false, error = "Invalid demotion count")
                val lastUsed = asNonNegativeLong(obj["lastUsed"])?.let { minOf(it, nowMs) }
                    ?: return BackupImportResult(ok = false, error = "Invalid demotion lastUsed")
                if (!isBlockedToken(word) && !EditorContextSanitizer.containsSensitive(word)) {
                    parsedDemotions.add(DemotionRow(lang, word, count, lastUsed))
                }
            }
        }

        val parsedAliases = ArrayList<AliasRow>()
        if (root.containsKey("asrAliases")) {
            val list = root["asrAliases"] as? List<*> ?: return BackupImportResult(ok = false, error = "Invalid asrAliases array")
            if (list.size > MAX_ASR_ALIASES) return BackupImportResult(ok = false, error = "Too many asrAliases")
            for (item in list) {
                val obj = item as? Map<*, *> ?: return BackupImportResult(ok = false, error = "Invalid alias entry")
                if (obj.keys.any { it !in BACKUP_ALIAS_KEYS }) {
                    return BackupImportResult(ok = false, error = "Unexpected alias key")
                }
                val from = (obj["from"] as? String)?.trim()?.takeIf { it.length in 2..64 && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid alias from")
                val to = (obj["to"] as? String)?.trim()?.takeIf { it.length in 2..64 && !hasControlOrBidi(it) }
                    ?: return BackupImportResult(ok = false, error = "Invalid alias to")
                val count = asExactInt(obj["count"], 1, MAX_BACKUP_ALIAS_COUNT)
                    ?: return BackupImportResult(ok = false, error = "Invalid alias count")
                val lastUsed = asNonNegativeLong(obj["lastUsed"])?.let { minOf(it, nowMs) }
                    ?: return BackupImportResult(ok = false, error = "Invalid alias lastUsed")
                if (obj.containsKey("sessions")) {
                    asExactInt(obj["sessions"], 1, 100_000)
                        ?: return BackupImportResult(ok = false, error = "Invalid alias sessions")
                }
                val lastSessionId = if (obj.containsKey("lastSessionId")) {
                    val sid = obj["lastSessionId"] as? String
                        ?: return BackupImportResult(ok = false, error = "Invalid alias lastSessionId")
                    if (sid.length > MAX_BACKUP_SESSION_ID_CHARS || hasControlOrBidi(sid)) {
                        return BackupImportResult(ok = false, error = "Invalid alias lastSessionId")
                    }
                    sid
                } else ""
                if (obj.containsKey("requireRepeat") && obj["requireRepeat"] !is Boolean) {
                    return BackupImportResult(ok = false, error = "Invalid alias requireRepeat")
                }
                val fromWords = from.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                val toWords = to.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                val fromNorm = fold(from)
                val toNorm = fold(to)
                if (fromWords.size in 1..6 && toWords.isNotEmpty() && fromNorm.isNotEmpty() && toNorm.isNotEmpty() &&
                    fromNorm != toNorm &&
                    !hasDisallowedAliasContent(from, fromWords) && !hasDisallowedAliasContent(to, toWords) &&
                    !EditorContextSanitizer.containsSensitive(from) && !EditorContextSanitizer.containsSensitive(to)
                ) {
                    parsedAliases.add(
                        AliasRow(
                            fromNormalized = fromNorm,
                            from = sanitize(from),
                            to = sanitize(to),
                            count = count.coerceAtMost(MAX_BACKUP_ALIAS_COUNT),
                            lastUsed = lastUsed,
                            sessions = 1,
                            lastSessionId = sanitize(lastSessionId).ifEmpty { "import" },
                            requireRepeat = true,
                        )
                    )
                }
            }
        }

        var imported = 0
        var lexiconChanged = false
        synchronized(lock) {
            for (u in parsedUnigrams) {
                val langMap = unigrams.getOrPut(u.lang) { HashMap() }
                val existing = langMap[u.lower]
                if (existing == null) {
                    langMap[u.lower] = Unigram(u.display, u.count, u.lastUsed)
                    imported++
                    if (u.count >= 2) lexiconChanged = true
                } else if (u.lastUsed > existing.lastUsed || (u.lastUsed == existing.lastUsed && u.count > existing.count)) {
                    val wasLearned = existing.count >= 2
                    existing.display = u.display
                    existing.count = u.count
                    existing.lastUsed = u.lastUsed
                    imported++
                    if (wasLearned != (existing.count >= 2)) lexiconChanged = true
                }
            }
            for (c in parsedCorrections) {
                val langMap = corrections.getOrPut(c.lang) { HashMap() }
                val existing = langMap[c.fromLower]
                if (existing == null) {
                    langMap[c.fromLower] = CorrectionRuleEntry(c.toDisplay, c.count, c.sessions, c.lastSessionId, c.lastUsed)
                    imported++
                } else if (c.lastUsed > existing.lastUsed || (c.lastUsed == existing.lastUsed && c.count > existing.count)) {
                    existing.toDisplay = c.toDisplay
                    existing.count = c.count
                    existing.sessions = c.sessions
                    existing.lastSessionId = c.lastSessionId
                    existing.lastUsed = c.lastUsed
                    imported++
                }
            }
            for (d in parsedDemotions) {
                val langMap = demotions.getOrPut(d.lang) { HashMap() }
                val existing = langMap[d.lower]
                if (existing == null) {
                    langMap[d.lower] = DemotionEntry(d.count, d.lastUsed)
                    imported++
                    lexiconChanged = true
                } else if (d.lastUsed > existing.lastUsed || (d.lastUsed == existing.lastUsed && d.count > existing.count)) {
                    existing.count = d.count
                    existing.lastUsed = d.lastUsed
                    imported++
                    lexiconChanged = true
                }
            }
            val aliasTargetCounts = HashMap<String, Int>(asrAliases.size * 2 + parsedAliases.size)
            for (existing in asrAliases.values) {
                val folded = fold(existing.toDisplay)
                aliasTargetCounts[folded] = (aliasTargetCounts[folded] ?: 0) + 1
            }
            for (a in parsedAliases) {
                val toNorm = fold(a.to)
                val existing = asrAliases[a.fromNormalized]
                if (existing == null) {
                    if (a.fromNormalized != toNorm && !asrAliases.containsKey(toNorm) &&
                        (aliasTargetCounts[a.fromNormalized] ?: 0) == 0
                    ) {
                        asrAliases[a.fromNormalized] = AsrAliasEntry(
                            fromNormalized = a.fromNormalized,
                            fromDisplay = a.from,
                            toDisplay = a.to,
                            count = a.count,
                            lastUsed = a.lastUsed,
                            sessions = 1,
                            lastSessionId = a.lastSessionId,
                            requireRepeat = true,
                        )
                        aliasTargetCounts[toNorm] = (aliasTargetCounts[toNorm] ?: 0) + 1
                        imported++
                    }
                } else if (a.lastUsed > existing.lastUsed || (a.lastUsed == existing.lastUsed && a.count > existing.count)) {
                    val existingToNorm = fold(existing.toDisplay)
                    if (toNorm != existingToNorm) {
                        if (a.fromNormalized == toNorm || asrAliases.containsKey(toNorm) ||
                            (aliasTargetCounts[a.fromNormalized] ?: 0) != 0
                        ) {
                            continue
                        }
                        val dec = (aliasTargetCounts[existingToNorm] ?: 1) - 1
                        if (dec <= 0) aliasTargetCounts.remove(existingToNorm) else aliasTargetCounts[existingToNorm] = dec
                        aliasTargetCounts[toNorm] = (aliasTargetCounts[toNorm] ?: 0) + 1
                    }
                    existing.fromDisplay = a.from
                    existing.toDisplay = a.to
                    existing.count = a.count
                    existing.lastUsed = a.lastUsed
                    existing.sessions = 1
                    existing.lastSessionId = a.lastSessionId
                    existing.requireRepeat = true
                    imported++
                }
            }
            if (!parsedStyle.isNullOrEmpty()) {
                styleProfile = parsedStyle
                imported++
            }
            rebuildWordIndexLocked()
            rebuildAuxiliaryCountsLocked()
            if (imported > 0) {
                revision++
                if (lexiconChanged) lexiconRevision++
            }
        }
        if (imported > 0) changed()
        return BackupImportResult(ok = true, importedCount = imported)
    }

    private data class UnigramRow(val lang: String, val lower: String, val display: String, val count: Int, val lastUsed: Long)
    private data class BigramRow(val lang: String, val prev: String, val next: String, val count: Int, val lastUsed: Long)
    private data class EmailRow(val lower: String, val email: String, val count: Int, val lastUsed: Long)
    private data class QuickRow(val label: String, val value: String)
    private data class TokenRow(val normalized: String, val display: String, val count: Int, val session: String, val lastUsed: Long)
    private data class CorrectionRow(
        val lang: String,
        val fromLower: String,
        val toDisplay: String,
        val count: Int,
        val sessions: Int,
        val lastSessionId: String,
        val lastUsed: Long,
    )
    private data class DemotionRow(val lang: String, val lower: String, val count: Int, val lastUsed: Long)
    private data class AliasRow(
        val fromNormalized: String,
        val from: String,
        val to: String,
        val count: Int,
        val lastUsed: Long,
        val sessions: Int,
        val lastSessionId: String,
        val requireRepeat: Boolean,
    )

    private class Snapshot {
        val unigrams = ArrayList<UnigramRow>()
        val bigrams = ArrayList<BigramRow>()
        val emails = ArrayList<EmailRow>()
        val quick = ArrayList<QuickRow>()
        val tokens = ArrayList<TokenRow>()
        val corrections = ArrayList<CorrectionRow>()
        val demotions = ArrayList<DemotionRow>()
        val aliases = ArrayList<AliasRow>()
        var styleProfile = ""
    }

    fun flush() {
        var reschedule = false
        synchronized(ioLock) {
            if (loadFailed && !loaded && clock() >= loadRetryAtMs) {
                loadSync(force = false)
            }
            val existingOnDisk = (!mainCreated && file.isFile) || (!logCreated && correctionsLogFile.isFile)
            if (loadFailed || (!loaded && (loadPending || existingOnDisk))) {
                if (loadPending && !loadFailed) reschedule = true
                return@synchronized
            }
            var writeMain = false
            var writeLog = false
            val snap = Snapshot()
            var eventsSnap: List<CorrectionEvent> = emptyList()
            synchronized(lock) {
                writeMain = dirty || unigramPrunePending || bigramPrunePending
                writeLog = logDirty
                if (!writeMain && !writeLog) return@synchronized
                if (writeMain) {
                    if (unigramPrunePending) {
                        val trimmed = trimUnigramsLocked()
                        revision++
                        if (trimmed) lexiconRevision++
                        unigramPrunePending = false
                    }
                    if (bigramPrunePending) {
                        trimBigramsLocked()
                        bigramPrunePending = false
                    }
                    // Copy the primitive rows while mutations are stopped, then release readers for the much
                    // slower string building and atomic file replace below.
                    for ((lang, map) in unigrams) {
                        for ((lower, u) in map) snap.unigrams.add(UnigramRow(lang, lower, u.display, u.count, u.lastUsed))
                    }
                    for ((lang, prevMap) in bigrams) {
                        for ((prev, nextMap) in prevMap) {
                            for ((next, b) in nextMap) snap.bigrams.add(BigramRow(lang, prev, next, b.count, b.lastUsed))
                        }
                    }
                    for ((lower, e) in emails) snap.emails.add(EmailRow(lower, e.email, e.count, e.lastUsed))
                    for ((_, q) in quick) snap.quick.add(QuickRow(q.label, q.value))
                    for ((_, t) in personalTokens) snap.tokens.add(TokenRow(t.normalized, t.display, t.count, t.lastSessionId, t.lastUsed))
                    for ((lang, map) in corrections) {
                        for ((fromLower, c) in map) {
                            snap.corrections.add(CorrectionRow(lang, fromLower, c.toDisplay, c.count, c.sessions, c.lastSessionId, c.lastUsed))
                        }
                    }
                    for ((lang, map) in demotions) {
                        for ((lower, d) in map) snap.demotions.add(DemotionRow(lang, lower, d.count, d.lastUsed))
                    }
                    for (a in asrAliases.values) {
                        snap.aliases.add(
                            AliasRow(a.fromNormalized, a.fromDisplay, a.toDisplay, a.count, a.lastUsed, a.sessions, a.lastSessionId, a.requireRepeat)
                        )
                    }
                    snap.styleProfile = styleProfile
                    dirty = false
                }
                if (writeLog) {
                    eventsSnap = correctionEvents.toList()
                    logDirty = false
                }
            }
            if (writeMain) {
                val snapshot = buildString {
                    append("HXLM\t2\n")
                    for (u in snap.unigrams) {
                        append("U\t").append(sanitize(u.lang)).append('\t').append(sanitize(u.lower))
                            .append('\t').append(sanitize(u.display)).append('\t')
                            .append(u.count).append('\t').append(u.lastUsed).append('\n')
                    }
                    for (b in snap.bigrams) {
                        append("B\t").append(sanitize(b.lang)).append('\t').append(sanitize(b.prev))
                            .append('\t').append(sanitize(b.next)).append('\t')
                            .append(b.count).append('\t').append(b.lastUsed).append('\n')
                    }
                    for (e in snap.emails) {
                        append("E\t").append(sanitize(e.lower)).append('\t').append(sanitize(e.email))
                            .append('\t').append(e.count).append('\t').append(e.lastUsed).append('\n')
                    }
                    for (q in snap.quick) {
                        append("Q\t").append(sanitize(q.label)).append('\t').append(sanitize(q.value)).append('\n')
                    }
                    for (t in snap.tokens) {
                        append("T\t").append(sanitize(t.normalized)).append('\t').append(sanitize(t.display)).append('\t')
                            .append(t.count).append('\t').append(sanitize(t.session)).append('\t').append(t.lastUsed).append('\n')
                    }
                    for (c in snap.corrections) {
                        append("C\t").append(sanitize(c.lang)).append('\t').append(sanitize(c.fromLower)).append('\t')
                            .append(sanitize(c.toDisplay)).append('\t').append(c.count).append('\t').append(c.sessions)
                            .append('\t').append(sanitize(c.lastSessionId)).append('\t').append(c.lastUsed).append('\n')
                    }
                    for (d in snap.demotions) {
                        append("D\t").append(sanitize(d.lang)).append('\t').append(sanitize(d.lower))
                            .append('\t').append(d.count).append('\t').append(d.lastUsed).append('\n')
                    }
                    for (a in snap.aliases) {
                        append("A\t").append(sanitize(a.fromNormalized)).append('\t').append(sanitize(a.from))
                            .append('\t').append(sanitize(a.to)).append('\t').append(a.count).append('\t').append(a.lastUsed)
                        if (a.requireRepeat || a.sessions > 1 || a.lastSessionId.isNotEmpty()) {
                            append('\t').append(a.sessions).append('\t').append(sanitize(a.lastSessionId))
                                .append('\t').append(if (a.requireRepeat) 1 else 0)
                        }
                        append('\n')
                    }
                    if (snap.styleProfile.isNotEmpty()) {
                        append("S\t").append(sanitizeStyleProfile(snap.styleProfile)).append('\n')
                    }
                }
                if (writeAtomic(file, snapshot)) mainCreated = true
                else synchronized(lock) { dirty = true }
            }
            if (writeLog) {
                val logText = buildString {
                    for (rawEv in eventsSnap) {
                        val ev = redactCorrectionEvent(rawEv)
                        append(ev.timestamp).append('\t')
                            .append(sanitize(ev.source)).append('\t')
                            .append(sanitize(ev.language)).append('\t')
                            .append(sanitize(ev.from)).append('\t')
                            .append(sanitize(ev.to)).append('\t')
                            .append(sanitize(ev.rawAsr)).append('\t')
                            .append(sanitize(ev.hexOutput)).append('\t')
                            .append(sanitize(ev.userFinal)).append('\t')
                            .append(sanitize(ev.asrModel)).append('\n')
                    }
                }
                if (writeAtomic(correctionsLogFile, logText)) logCreated = true
                else synchronized(lock) { logDirty = true }
            }
        }
        if (reschedule) scheduleFlush()
    }

    private fun writeAtomic(target: File, content: String): Boolean {
        val parent = target.parentFile
        val tmp = File(parent, target.name + ".tmp")
        return try {
            parent?.mkdirs()
            java.io.FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                false
            } else {
                true
            }
        } catch (_: Exception) {
            try { tmp.delete() } catch (_: Exception) {}
            false
        }
    }

    /** Clears typing history only. Explicit quick data is the user's own pinned list and survives. */
    fun clear() {
        synchronized(ioLock) {
            val hasQuick: Boolean
            synchronized(lock) {
                generation++
                revision++
                lexiconRevision++
                unigrams.clear()
                bigrams.clear()
                emails.clear()
                domains.clear()
                personalTokens.clear()
                corrections.clear()
                demotions.clear()
                asrAliases.clear()
                styleProfile = ""
                correctionEvents.clear()
                wordsByLength.clear()
                unigramCount = 0
                bigramCount = 0
                correctionCount = 0
                demotionCount = 0
                unigramPrunePending = false
                bigramPrunePending = false
                loadPending = false
                loadFailed = false
                loadFailCount = 0
                loadRetryAtMs = 0L
                loaded = true
                logDirty = false
                logCreated = false
                hasQuick = quick.isNotEmpty()
                dirty = hasQuick
                if (!hasQuick) mainCreated = false
            }
            try {
                correctionsLogFile.delete()
                File(correctionsLogFile.parentFile, correctionsLogFile.name + ".tmp").delete()
            } catch (_: Exception) {
            }
            if (hasQuick) {
                flush()
            } else {
                try {
                    file.delete()
                    File(file.parentFile, file.name + ".tmp").delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun rebuildDomainsLocked() {
        domains.clear()
        for ((lower, e) in emails) {
            val domain = lower.substringAfter('@', "")
            if (domain.isNotEmpty()) domains[domain] = (domains[domain] ?: 0) + e.count
        }
    }

    private fun trimUnigramsLocked(): Boolean {
        var total = unigramCount
        if (total <= trimLimit(MAX_UNIGRAMS)) return false
        val all = ArrayList<Triple<String, String, Unigram>>(total)
        for ((lang, map) in unigrams) for ((k, v) in map) all.add(Triple(lang, k, v))
        all.sortWith(compareBy<Triple<String, String, Unigram>> { it.third.count }.thenBy { it.third.lastUsed })
        var i = 0
        var removed = false
        while (total > MAX_UNIGRAMS && i < all.size) {
            val (lang, k, _) = all[i++]
            unigrams[lang]?.remove(k)
            unindexUnigramLocked(lang, k)
            unigramCount--
            total--
            removed = true
        }
        return removed
    }

    private fun trimBigramsLocked() {
        var total = bigramCount
        if (total <= trimLimit(MAX_BIGRAMS)) return
        val all = ArrayList<Pair<Triple<String, String, String>, Bigram>>(total)
        for ((lang, m) in bigrams) for ((p, nm) in m) for ((n, b) in nm) all.add(Triple(lang, p, n) to b)
        all.sortWith(compareBy<Pair<Triple<String, String, String>, Bigram>> { it.second.count }.thenBy { it.second.lastUsed })
        var i = 0
        while (total > MAX_BIGRAMS && i < all.size) {
            val (key, _) = all[i++]
            bigrams[key.first]?.get(key.second)?.remove(key.third)
            bigramCount--
            total--
        }
    }

    private fun sanitize(s: String): String {
        var first = -1
        for (i in s.indices) {
            val c = s[i]
            if (c == '\t' || c == '\n' || c == '\r') { first = i; break }
        }
        if (first < 0) return s
        val out = StringBuilder(s.length)
        out.append(s, 0, first)
        for (i in first until s.length) {
            val c = s[i]
            out.append(if (c == '\t' || c == '\n' || c == '\r') ' ' else c)
        }
        return out.toString()
    }

    private fun sanitizeStyleProfile(s: String): String =
        EditorContextSanitizer.sanitizeStyleProfile(s, MAX_STYLE_PROFILE_CHARS)

    private fun splitTabs(line: String, out: ArrayList<String>) {
        out.clear()
        var start = 0
        while (true) {
            val tab = line.indexOf('\t', start)
            if (tab < 0) {
                out.add(line.substring(start))
                return
            }
            out.add(line.substring(start, tab))
            start = tab + 1
        }
    }

    private fun trimLimit(maximum: Int) = maximum + maximum / 10

    companion object {
        const val MAX_UNIGRAMS = 5_000
        const val MAX_BIGRAMS = 10_000
        const val MAX_EMAILS = 500
        const val MAX_QUICK_DATA = 50
        const val MAX_PERSONAL_TOKENS = 200
        const val MAX_CORRECTIONS = 1_000
        const val MAX_DEMOTIONS = 1_000
        const val MAX_ASR_ALIASES = 150
        const val MAX_CORRECTION_EVENTS = 500
        private const val MAX_STYLE_PROFILE_CHARS = 320
        private const val LEARNED_FILENAME = "hex_learned_v1.dat"
        private const val CORRECTIONS_LOG_FILENAME = "hex_corrections_v1.tsv"
        private const val FLUSH_DELAY_MS = 2_000L
        private const val LOAD_RETRY_BASE_MS = 1_000L
        private const val MAX_LOAD_RETRY_BACKOFF_MS = 60_000L
        private const val BACKUP_SCHEMA = "hex_learned_backup"
        private const val BACKUP_VERSION = 1
        private const val MAX_BACKUP_JSON_CHARS = 2_000_000
        private const val MAX_BACKUP_CONTAINERS = 50_000
        private const val MAX_BACKUP_SESSION_ID_CHARS = 64
        private const val MAX_BACKUP_ALIAS_COUNT = 1_000
        private const val MAX_EXACT_DOUBLE_LONG = 9_007_199_254_740_991.0
        private val BACKUP_ALLOWED_KEYS = setOf(
            "schema", "version", "exportedAt", "styleProfile", "unigrams", "corrections", "demotions", "asrAliases",
        )
        private val BACKUP_UNIGRAM_KEYS = setOf("lang", "word", "count", "lastUsed")
        private val BACKUP_CORRECTION_KEYS = setOf("lang", "from", "to", "count", "sessions", "lastSessionId", "lastUsed")
        private val BACKUP_DEMOTION_KEYS = setOf("lang", "word", "count", "lastUsed")
        private val BACKUP_ALIAS_KEYS = setOf("from", "to", "count", "lastUsed", "sessions", "lastSessionId", "requireRepeat")
        private val FULL_REDACT_FIELD_REGEX = Regex(
            """(?is)(?:-----BEGIN [A-Z0-9 -]*PRIVATE KEY|\b(?:set-)?cookie\s*:\s*(?:[^=\r\n;,\s]+\s*=|(?:PHPSESSID|JSESSIONID|SESSIONID|SID|CSRF|XSRF|__Host-|__Secure-|auth|session|token)(?:\b|_))|\bauthorization\s*:|\bx-api-key\s*:|\b(?:seed\s+(?:phrases?|words?)|mnemonic\s+(?:phrases?|words?)|passphrase\s+\S+\s+\S+|recovery\s+(?:backup\s+)?(?:codes?|keys?|phrases?|words?)|recovery\s+\d{4,}|frase\s+semilla)\b|\b(?:mnemonic|passphrase)\s*[:=])""",
        )
        val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val HEX_TOKEN_REGEX = Regex("^[0-9a-fA-F]{16,}$")
        private val DOMAIN_OR_PATH_REGEX = Regex(
            "(?i)^(?:[a-z0-9-]+\\.)+(?:com|org|net|io|ai|dev|app|co|es|de|no|uk|gov|edu|me|ly|tv|info|biz)(?:[/?#].*)?$"
        )
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val API_KEY_PREFIXES = arrayOf(
            "sk-",
            "sk_live_",
            "sk_test_",
            "ghp_",
            "gho_",
            "github_pat_",
            "glpat-",
            "npm_",
            "hf_",
            "AIza",
            "AKIA",
            "xoxb-",
            "xoxa-",
            "xoxp-",
            "xoxr-",
            "xoxs-",
            "xoxc-",
            "xoxe-",
            "xoxd-",
            "xox",
            "eyJ",
        )
        val DEFAULT_DOMAINS = listOf("gmail.com", "outlook.com", "hotmail.com", "icloud.com", "yahoo.com")
        private val TOKEN_WRAPPERS = charArrayOf('(', ')', '<', '>', '[', ']', '?', '!', ',', ';', ':', '"', '\'')
        private val SENSITIVE_SEPARATORS = Regex("[_-]+")
        private val CAMEL_LOWER_UPPER = Regex("""([\p{Ll}])([\p{Lu}])""")
        private val CAMEL_ACRONYM_WORD = Regex("""([\p{Lu}]+)([\p{Lu}][\p{Ll}])""")
        private val LETTER_DIGIT = Regex("""([\p{L}])(\d)""")
        private val DIGIT_LETTER = Regex("""(\d)([\p{L}])""")
        private val SENSITIVE = Regex(
            """(?iu)(?:\b(?:passwords?|pass\s+words?|passwort|mot\s+de\s+passe|codice|passord|cartes?|kreditkarte|senhas?|wachtwoord|has[lł]o|passcodes?|pins?|otps?|cvv|cvc|2\s*fa|tokens?|claves?|c[oó]digos?|secrets?|tarjetas?|credit\s*cards?|cards?|contrase[nñ]as?|contrasenas?|nips?|totp|mfa|seeds?(?:\s+(?:phrases?|words?))?|mnemonics?|passphrases?|iban|ccv|recovery(?:\s+(?:backup\s+)?(?:codes?|keys?|phrases?|words?))?|one[- ]time|ssn|routing|swift|bearer|api\s+keys?|bank\s+accounts?|security\s+codes?|frases?\s+semilla)\b|\bverif\w*|\bauth(?:enticat\w*|oriz\w*|\s+codes?|\s+tokens?)?\b|\b(?:(?:backup|respaldo)\s+(?:codes?|keys?|phrases?|words?|c[oó]digos?|claves?|frases?)|(?:codes?|keys?|c[oó]digos?|claves?)\s+de\s+respaldo)\b)""",
        )
        private val SENSITIVE_AUTOFILL_HINTS = Regex(
            """(?i)(?:passwords?|pass\s*words?|passwort|mot[-_ ]?de[-_ ]?passe|codice|passord|one[-_ ]?time|credit\s*cards?|card\s*number|card\s*expiration|bank\s*accounts?|passcodes?|security\s*codes?|\b(?:otps?|2\s*fa|mfa|totp|pins?|cvv|cvc|csc|cartes?|iban|routing|secrets?|tokens?|claves?|c[oó]digos?|tarjetas?|cards?|contrase[nñ]as?|contrasenas?|seeds?|mnemonics?|passphrases?|api\s*keys?)\b)""",
        )
        private val EMAIL_TRIGGERS = setOf("correo", "email", "mail", "e-mail")
        private val ID_TRIGGERS = setOf("cedula", "ci", "dni", "rut", "rif", "documento")
        private val ACCOUNT_TRIGGERS = setOf("cuenta", "banco", "transferencia", "pago", "pagomovil", "iban", "clabe")
        private val PHONE_TRIGGERS = setOf("telefono", "cel", "celular", "whatsapp", "numero")
        private val ID_LABELS = setOf("cedula", "ci", "dni", "rut", "rif", "documento", "id")
        private val ACCOUNT_LABELS = setOf("cuenta", "banco", "bank", "pago", "pagomovil", "iban", "clabe", "transferencia")
        private val PHONE_LABELS = setOf("telefono", "phone", "cel", "celular", "whatsapp", "numero")
        private val FLUSH_SCHEDULER = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "Hex learned-model flush").apply { isDaemon = true }
        }
        private val sharedLock = Any()
        private var sharedModel: LearnedModel? = null
        private val sharedExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Hex learned model").apply { isDaemon = true }
        }

        init {
            FLUSH_SCHEDULER.removeOnCancelPolicy = true
        }

        fun file(context: Context) = File(context.noBackupFilesDir, LEARNED_FILENAME)

        /** The process-wide copy shared by the IME and Settings, so quick-data edits never overwrite
         * typing history with a stale snapshot. */
        fun shared(context: Context): LearnedModel = synchronized(sharedLock) {
            sharedModel ?: run {
                val app = context.applicationContext
                LearnedModel(file(app), sharedExecutor, legacyDir = app.filesDir).also {
                    sharedModel = it
                    it.loadAsync()
                }
            }
        }

        private fun migrateLegacyFile(legacy: File, target: File) {
            try {
                if (!legacy.isFile || target.exists()) return
                target.parentFile?.mkdirs()
                if (!legacy.renameTo(target)) {
                    val tmp = File(target.parentFile, target.name + ".tmp")
                    legacy.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
                    if (tmp.renameTo(target)) legacy.delete() else tmp.delete()
                }
            } catch (_: Exception) {
            }
        }

        fun isBlockedToken(word: String): Boolean {
            if (word.isBlank() || word.length > 32) return true
            if (word.any(Char::isWhitespace)) return true
            if ('@' in word || '/' in word || "://" in word) return true
            val lower = word.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")) return true
            if (DOMAIN_OR_PATH_REGEX.matches(lower)) return true
            val digits = word.count { it.isDigit() }
            if (digits >= 4 || word.all { it.isDigit() }) return true
            return word.none { it.isLetter() }
        }

        private fun hasDisallowedAliasContent(s: String, words: List<String>): Boolean {
            if ('@' in s) return true
            val lower = s.lowercase()
            if ("http://" in lower || "https://" in lower || "www." in lower) return true
            if (s.count { it.isDigit() } >= 4) return true
            if (words.any { w -> w.all { it.isDigit() } }) return true
            return s.none { it.isLetter() }
        }

        fun normalizedToken(raw: String) = raw.filter { it.isLetterOrDigit() }.lowercase()

        fun fold(raw: String): String = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
            .filter { it !in '\u0300'..'\u036f' }

        private fun labelMatches(label: String, needles: Set<String>): Boolean {
            val folded = fold(label)
            return needles.any { fold(it) in folded }
        }

        private fun isIdLike(normalized: String): Boolean {
            val digits = normalized.count { it.isDigit() }
            val letters = normalized.count { it.isLetter() }
            return normalized.length in 7..12 && digits >= 7 && letters <= 2
        }

        private fun luhnValid(digits: String): Boolean {
            var sum = 0
            var double = false
            for (i in digits.indices.reversed()) {
                var d = digits[i] - '0'
                if (double) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                double = !double
            }
            return sum % 10 == 0
        }

        private fun acceptablePersonalToken(display: String, normalized: String): Boolean {
            if (display.isEmpty() || normalized.length !in 7..34) return false
            if (UUID_REGEX.matches(display)) return false
            if (API_KEY_PREFIXES.any { display.startsWith(it) }) return false
            val digits = normalized.count { it.isDigit() }
            if (digits < 7) return false
            // Pure 7–12 digit runs are frequently OTP or recovery codes; formatted IDs and pinned quick data still work.
            if (display.all { it.isDigit() } && display.length in 7..12) return false
            // Hex tokens >= 16 chars require at least one hex letter so 16–20 digit bank accounts stay allowed.
            if (HEX_TOKEN_REGEX.matches(normalized) && normalized.any { it in 'a'..'f' }) return false
            val letters = normalized.count { it.isLetter() }
            val hasUpper = display.any { it.isUpperCase() }
            val hasLower = display.any { it.isLowerCase() }
            if (' ' !in display && '.' !in display) {
                if (display.length >= 16 && hasUpper && hasLower && digits > 0) return false
                if (display.length >= 8 && hasUpper && letters >= 2 && digits >= 2) {
                    if ('-' !in display || (hasUpper && hasLower) || (letters >= 3 && digits >= 4)) return false
                }
            }
            if (normalized.all { it.isDigit() } && normalized.length in 13..19 && luhnValid(normalized)) return false
            return true
        }

        private fun hasInvalidBackupStructure(raw: String): Boolean {
            var inString = false
            var escaped = false
            var containers = 0
            var i = 0
            val len = raw.length
            while (i < len) {
                val c = raw[i]
                if (c.isHighSurrogate()) {
                    if (i + 1 >= len || !raw[i + 1].isLowSurrogate()) return true
                    i += 2
                    escaped = false
                    continue
                }
                if (c.isLowSurrogate()) return true
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inString = false
                    }
                } else {
                    if (c == '"') {
                        inString = true
                    } else if (c == '{' || c == '[') {
                        containers++
                        if (containers > MAX_BACKUP_CONTAINERS) return true
                    }
                }
                i++
            }
            return false
        }

        private fun hasControlOrBidi(s: String): Boolean =
            EditorContextSanitizer.containsInvisibleOrControl(s)

        private fun redactEventField(text: String): String {
            if (text.isEmpty()) return ""
            if (FULL_REDACT_FIELD_REGEX.containsMatchIn(text)) return "[REDACTED]"
            if (!EditorContextSanitizer.containsSensitive(text)) return text
            val redacted = EditorContextSanitizer.sanitizeBeforeCursor(
                text,
                maxChars = maxOf(text.length * 2, text.length + 32),
            ).orEmpty()
            return if (EditorContextSanitizer.containsSensitive(redacted)) "[REDACTED]" else redacted
        }

        private fun redactCorrectionEvent(event: CorrectionEvent): CorrectionEvent = event.copy(
            from = redactEventField(event.from),
            to = redactEventField(event.to),
            rawAsr = redactEventField(event.rawAsr),
            hexOutput = redactEventField(event.hexOutput),
            userFinal = redactEventField(event.userFinal),
        )

        private fun asExactInt(raw: Any?, min: Int, max: Int): Int? {
            val d = raw as? Double ?: return null
            if (!d.isFinite() || d % 1.0 != 0.0 || d < min || d > max) return null
            return d.toInt()
        }

        private fun asNonNegativeLong(raw: Any?): Long? {
            val d = raw as? Double ?: return null
            if (!d.isFinite() || d % 1.0 != 0.0 || d < 0.0 || d > MAX_EXACT_DOUBLE_LONG) return null
            return d.toLong()
        }

        private fun normalizeSensitiveFieldText(raw: CharSequence): String =
            EditorContextSanitizer.foldHomoglyphs(
                EditorContextSanitizer.normalizeForPrompt(raw.toString())
            )
                .replace(SENSITIVE_SEPARATORS, " ")
                .replace(CAMEL_LOWER_UPPER, "$1 $2")
                .replace(CAMEL_ACRONYM_WORD, "$1 $2")
                .replace(LETTER_DIGIT, "$1 $2")
                .replace(DIGIT_LETTER, "$1 $2")

        /** Whether autofill hints indicate a credential, payment card, bank account, or OTP field. */
        fun hasSensitiveAutofillHints(hints: Array<String>?): Boolean {
            if (hints.isNullOrEmpty()) return false
            return hints.any { hint ->
                if (hint.isBlank()) return@any false
                val normalized = normalizeSensitiveFieldText(hint)
                SENSITIVE_AUTOFILL_HINTS.containsMatchIn(hint) ||
                    SENSITIVE_AUTOFILL_HINTS.containsMatchIn(normalized) ||
                    SENSITIVE.containsMatchIn(normalized)
            }
        }

        /** Whether a field's own metadata says it receives a secret or one-time code. Used to stop
         * personal-data recording even when the app forgot to mark the field as a password. */
        fun isSensitiveEditor(info: EditorInfo?): Boolean {
            info ?: return false
            val pieces = ArrayList<CharSequence>(4)
            info.hintText?.let(pieces::add)
            info.label?.let(pieces::add)
            info.fieldName?.let(pieces::add)
            info.privateImeOptions?.let(pieces::add)
            return pieces.any { piece ->
                SENSITIVE.containsMatchIn(normalizeSensitiveFieldText(piece))
            }
        }
    }
}
