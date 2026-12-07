package ly.anoma.hex.typing

import android.content.Context
import android.view.inputmethod.EditorInfo
import java.io.File
import java.text.Normalizer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ln

/**
 * 100% on-device learned language model (unigrams, bigrams, email addresses/domains,
 * explicitly pinned quick data, and conservatively learned personal tokens). Stored atomically
 * in [file]; never uploads data, never records passwords, NO_PERSONALIZED_LEARNING fields,
 * short numeric secrets, or payment card numbers.
 */
internal class LearnedModel(
    private val file: File,
    private val background: Executor = Executor { it.run() },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class QuickData(val label: String, val value: String)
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

    private val lock = Any()
    private val ioLock = Any()
    private val unigrams = HashMap<String, HashMap<String, Unigram>>()
    private val bigrams = HashMap<String, HashMap<String, HashMap<String, Bigram>>>()
    private val emails = HashMap<String, EmailEntry>()
    private val domains = HashMap<String, Int>()
    private val quick = LinkedHashMap<String, QuickEntry>()
    private val personalTokens = HashMap<String, PersonalToken>()
    private val wordsByLength = HashMap<String, HashMap<Int, LinkedHashSet<String>>>()
    private var unigramCount = 0
    private var bigramCount = 0
    private var unigramPrunePending = false
    private var bigramPrunePending = false
    @Volatile internal var revision = 0
        private set
    @Volatile private var dirty = false
    @Volatile private var loaded = false
    @Volatile private var flushQueued = false
    private var generation = 0

    private class Parsed {
        val unigrams = HashMap<String, HashMap<String, Unigram>>()
        val bigrams = HashMap<String, HashMap<String, HashMap<String, Bigram>>>()
        val emails = HashMap<String, EmailEntry>()
        val quick = LinkedHashMap<String, QuickEntry>()
        val personalTokens = HashMap<String, PersonalToken>()
    }

    fun loadAsync() {
        background.execute { loadSync() }
    }

    /** Reads and parses the whole file without holding [lock], then merges it into memory. Entries
     * written while the parse ran (for example an early keystroke) win over their older disk copy. */
    fun loadSync(force: Boolean = false) {
        if (!force && loaded) return
        val parsed = Parsed()
        if (file.isFile) {
            try {
                file.bufferedReader(Charsets.UTF_8).use { reader ->
                    val header = reader.readLine()
                    if (header != null && header.startsWith("HXLM\t")) {
                        reader.forEachLine { line ->
                            val parts = line.split('\t')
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
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Corrupt lines are ignored safely.
            }
        }
        synchronized(lock) {
            loaded = true
            for ((lang, map) in parsed.unigrams) {
                val into = unigrams.getOrPut(lang) { HashMap() }
                for ((lower, incoming) in map) {
                    val current = into[lower]
                    if (current == null) into[lower] = incoming
                    else if (incoming.lastUsed > current.lastUsed ||
                        (incoming.lastUsed == current.lastUsed && incoming.count > current.count)) {
                        current.display = incoming.display; current.count = incoming.count; current.lastUsed = incoming.lastUsed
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
            rebuildDomainsLocked()
            rebuildWordIndexLocked()
            revision++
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

    private fun changed() {
        dirty = true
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
    ) {
        val clean = word.trim()
        if (isBlockedToken(clean)) return
        val lower = clean.lowercase()
        val storedDisplay = if (sentenceStart && isSimpleTitleCase(clean)) lower else clean
        val prevLower = previousWord?.trim()?.takeUnless(::isBlockedToken)?.lowercase()
        val now = clock()
        synchronized(lock) {
            val langMap = unigrams.getOrPut(language) { HashMap() }
            val existing = langMap[lower]
            if (existing != null) {
                existing.count = (existing.count + weight).coerceAtMost(100_000)
                existing.lastUsed = now
                if (storedDisplay == lower) {
                    if (existing.display != lower && isSimpleTitleCase(existing.display)) {
                        existing.display = lower
                    }
                } else if (!sentenceStart && !isSimpleTitleCase(storedDisplay)) {
                    existing.display = storedDisplay
                }
            } else {
                langMap[lower] = Unigram(storedDisplay, weight, now)
                unigramCount++
                indexUnigramLocked(language, lower)
                if (unigramCount > trimLimit(MAX_UNIGRAMS)) unigramPrunePending = true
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
                        .filter { it.value.count >= 2 }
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
                .filter { it.value.count >= 2 && it.key.startsWith(lower) && it.key.length > lower.length }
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
        if (!dirty) return
        synchronized(lock) {
            if (!dirty || flushQueued) return
            flushQueued = true
        }
        FLUSH_SCHEDULER.schedule({
            synchronized(lock) { flushQueued = false }
            flush()
        }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    /** Flush soon on the model's background executor, without blocking a UI lifecycle callback. */
    fun flushAsync() {
        if (!dirty) return
        background.execute { flush() }
    }

    private data class UnigramRow(val lang: String, val lower: String, val display: String, val count: Int, val lastUsed: Long)
    private data class BigramRow(val lang: String, val prev: String, val next: String, val count: Int, val lastUsed: Long)
    private data class EmailRow(val lower: String, val email: String, val count: Int, val lastUsed: Long)
    private data class QuickRow(val label: String, val value: String)
    private data class TokenRow(val normalized: String, val display: String, val count: Int, val session: String, val lastUsed: Long)

    private class Snapshot {
        val unigrams = ArrayList<UnigramRow>()
        val bigrams = ArrayList<BigramRow>()
        val emails = ArrayList<EmailRow>()
        val quick = ArrayList<QuickRow>()
        val tokens = ArrayList<TokenRow>()
    }

    fun flush() {
        synchronized(ioLock) {
            val snap = Snapshot()
            synchronized(lock) {
                if (!dirty && !unigramPrunePending && !bigramPrunePending) return
                if (unigramPrunePending) {
                    trimUnigramsLocked()
                    revision++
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
                dirty = false
            }
            val snapshot = buildString {
                append("HXLM\t1\n")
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
            }
            try {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(snapshot, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(snapshot, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
                synchronized(lock) { dirty = true }
            }
        }
    }

    /** Clears typing history only. Explicit quick data is the user's own pinned list and survives. */
    fun clear() {
        val hasQuick: Boolean
        synchronized(lock) {
            generation++
            revision++
            unigrams.clear()
            bigrams.clear()
            emails.clear()
            domains.clear()
            personalTokens.clear()
            wordsByLength.clear()
            unigramCount = 0
            bigramCount = 0
            unigramPrunePending = false
            bigramPrunePending = false
            hasQuick = quick.isNotEmpty()
            dirty = hasQuick
        }
        if (hasQuick) flush() else synchronized(ioLock) {
            try {
                file.delete()
                File(file.parentFile, file.name + ".tmp").delete()
            } catch (_: Exception) {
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

    private fun trimUnigramsLocked() {
        var total = unigramCount
        if (total <= trimLimit(MAX_UNIGRAMS)) return
        val all = ArrayList<Triple<String, String, Unigram>>(total)
        for ((lang, map) in unigrams) for ((k, v) in map) all.add(Triple(lang, k, v))
        all.sortWith(compareBy<Triple<String, String, Unigram>> { it.third.count }.thenBy { it.third.lastUsed })
        var i = 0
        while (total > MAX_UNIGRAMS && i < all.size) {
            val (lang, k, _) = all[i++]
            unigrams[lang]?.remove(k)
            unindexUnigramLocked(lang, k)
            unigramCount--
            total--
        }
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

    private fun trimLimit(maximum: Int) = maximum + maximum / 10

    companion object {
        const val MAX_UNIGRAMS = 5_000
        const val MAX_BIGRAMS = 10_000
        const val MAX_EMAILS = 500
        const val MAX_QUICK_DATA = 50
        const val MAX_PERSONAL_TOKENS = 200
        private const val FLUSH_DELAY_MS = 2_000L
        val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        val DEFAULT_DOMAINS = listOf("gmail.com", "outlook.com", "hotmail.com", "icloud.com", "yahoo.com")
        private val TOKEN_WRAPPERS = charArrayOf('(', ')', '<', '>', '[', ']', '?', '!', ',', ';', ':', '"', '\'')
        private val SENSITIVE = Regex("(password|passcode|pin|otp|cvv|cvc|2fa|token|clave|c[oó]digo|verif|secret|tarjeta|card)", RegexOption.IGNORE_CASE)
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

        fun file(context: Context) = File(context.filesDir, "hex_learned_v1.dat")

        /** The process-wide copy shared by the IME and Settings, so quick-data edits never overwrite
         * typing history with a stale snapshot. */
        fun shared(context: Context): LearnedModel = synchronized(sharedLock) {
            sharedModel ?: LearnedModel(file(context.applicationContext), sharedExecutor).also {
                sharedModel = it
                it.loadAsync()
            }
        }

        fun isBlockedToken(word: String): Boolean {
            if (word.isBlank() || word.length > 32) return true
            if ('@' in word) return true
            val digits = word.count { it.isDigit() }
            if (digits >= 4 || word.all { it.isDigit() }) return true
            return word.none { it.isLetter() }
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
            val digits = normalized.count { it.isDigit() }
            if (digits < 7) return false
            if (normalized.all { it.isDigit() } && normalized.length in 13..19 && luhnValid(normalized)) return false
            return true
        }

        /** Whether a field's own metadata says it receives a secret or one-time code. Used to stop
         * personal-data recording even when the app forgot to mark the field as a password. */
        fun isSensitiveEditor(info: EditorInfo?): Boolean {
            info ?: return false
            val pieces = ArrayList<CharSequence>(5)
            info.hintText?.let(pieces::add)
            info.label?.let(pieces::add)
            info.fieldName?.let(pieces::add)
            // EditorInfo has carried autofill hints under a few implementation shapes across API
            // levels; reflect both the field and a getter so compiling against every SDK stays safe.
            try {
                val field = info.javaClass.getField("autofillHints")
                (field.get(info) as? Array<*>)?.forEach { (it as? CharSequence)?.let(pieces::add) }
            } catch (_: Exception) {
            }
            try {
                val method = info.javaClass.methods.firstOrNull { it.name == "getAutofillHints" && it.parameterCount == 0 }
                (method?.invoke(info) as? Array<*>)?.forEach { (it as? CharSequence)?.let(pieces::add) }
            } catch (_: Exception) {
            }
            return pieces.any { SENSITIVE.containsMatchIn(it) }
        }
    }
}
