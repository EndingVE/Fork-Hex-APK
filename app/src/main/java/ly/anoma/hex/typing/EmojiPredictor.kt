package ly.anoma.hex.typing

import java.io.File

/** The winning emoji plus the ranked candidate list that produced it. */
internal data class EmojiPrediction(
    val emoji: String,
    val candidates: List<String>,
    val keyword: String,
    val score: Float,
    val matchedByPrefix: Boolean = false,
) {
    val emojis: List<String> get() = candidates
    val alternatives: List<String> get() = candidates.drop(1)
}

/** Tiny on-device frequency table for chosen emojis. File persistence is optional so the predictor
 * remains a pure JVM type in unit tests and learning can be disabled by sharing no store at all. */
internal class EmojiFrequencyStore(private val file: File? = null) {
    private val lock = Any()
    private val ioLock = Any()
    private val counts = HashMap<String, Int>()
    private var maximum = 0

    init {
        if (file?.isFile == true) {
            try {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val tab = line.lastIndexOf('\t')
                        if (tab <= 0) continue
                        val count = line.substring(tab + 1).toIntOrNull() ?: continue
                        val emoji = line.substring(0, tab)
                        if (emoji.isNotEmpty() && count > 0) {
                            if (counts.size >= MAX_ENTRIES && emoji !in counts) continue
                            counts[emoji] = count
                            maximum = maxOf(maximum, count)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun count(emoji: String): Int = synchronized(lock) { counts[emoji] ?: 0 }
    fun maxCount(): Int = synchronized(lock) { maximum }

    fun increment(emoji: String) {
        if (emoji.isEmpty()) return
        synchronized(ioLock) {
            val snapshot: String
            synchronized(lock) {
                if (emoji !in counts && counts.size >= MAX_ENTRIES) {
                    val victim = counts.entries
                        .minWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenBy { it.key })?.key
                    if (victim != null) counts.remove(victim)
                }
                val next = ((counts[emoji] ?: 0) + 1).coerceAtMost(100_000)
                counts[emoji] = next
                maximum = maxOf(maximum, next)
                snapshot = buildString {
                    for ((e, count) in counts) append(e).append('\t').append(count).append('\n')
                }
            }
            val target = file ?: return
            try {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(snapshot, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(snapshot, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 200
    }
}

/** Offline predictive emoji engine. It offers an emoji for a finished or partly typed keyword, or
 * immediately after a space from the previous word, while never learning from fields that decline
 * personalized learning. */
internal class EmojiPredictor(
    private val lexicon: EmojiLexicon,
    private val frequencies: EmojiFrequencyStore = EmojiFrequencyStore(),
) {
    fun predict(
        currentToken: String,
        previousWord: String?,
        afterSpace: Boolean,
        canLearn: Boolean,
        language: String = "en",
    ): EmojiPrediction? {
        val foldedCurrent = EmojiLexicon.foldAscii(currentToken)
        val usePrevious = afterSpace && foldedCurrent.isNullOrEmpty()
        val source = if (usePrevious) previousWord.orEmpty() else currentToken
        val folded = EmojiLexicon.foldAscii(source) ?: return null
        if (!eligible(folded, language)) return null
        val match = lexicon.lookupFoldedMatch(folded) ?: return null
        val matches = match.emojis
        if (matches.isEmpty()) return null

        val localMax = if (canLearn) matches.maxOf { frequencies.count(it) } else 0
        val ranked = ArrayList<Pair<String, Float>>(matches.size)
        for ((index, emoji) in matches.withIndex()) {
            val normalizedFrequency = if (canLearn && localMax > 0) {
                frequencies.count(emoji).toFloat() / localMax.toFloat()
            } else 0f
            val baseOrder = 1f - index * 0.1f
            ranked.add(emoji to baseOrder + FREQUENCY_WEIGHT * normalizedFrequency)
        }
        val sorted = ranked.sortedByDescending { it.second }
        val best = sorted.first()
        return EmojiPrediction(
            best.first,
            sorted.map { it.first },
            folded,
            best.second,
            matchedByPrefix = match.matchedByPrefix,
        )
    }

    fun recordPick(emoji: String, canLearn: Boolean) {
        if (canLearn) frequencies.increment(emoji)
    }

    private fun eligible(folded: String, language: String): Boolean {
        if (folded.length < 2) return false
        if (folded == "http" || folded == "https" || folded == "www") return false
        val stoplist = LANGUAGE_STOPLIST[language.lowercase()]
        if (stoplist != null && folded in stoplist) return false
        return folded.all { it in 'a'..'z' }
    }

    private companion object {
        const val FREQUENCY_WEIGHT = 0.35f
        val LANGUAGE_STOPLIST = mapOf(
            "es" to setOf("son", "si", "sal", "no", "red", "pan", "fin"),
        )
    }
}
