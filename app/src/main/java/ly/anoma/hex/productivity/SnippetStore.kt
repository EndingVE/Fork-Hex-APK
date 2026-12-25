package ly.anoma.hex.productivity

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import ly.anoma.hex.typing.EmojiLexicon
import ly.anoma.hex.typing.LearnedModel

internal data class SnippetEntry(
    val trigger: String,
    val expansion: String,
    val label: String = "",
)

internal data class SnippetMatch(
    val rawTrigger: String,
    val expansion: String,
    val label: String,
)

internal data class ResolvedSnippet(
    val text: String,
    val cursorOffset: Int,
)

/**
 * Stores user-defined `;trigger` text snippets atomically in [file] and resolves
 * `;trigger` expansions against custom snippets first, then [LearnedModel.QuickData].
 */
internal class SnippetStore(
    private val file: File,
) {
    private val lock = Any()
    private val ioLock = Any()
    private val entries = LinkedHashMap<String, SnippetEntry>()

    init {
        load()
    }

    fun put(trigger: String, expansion: String, label: String = "") {
        val norm = normalizeTrigger(trigger) ?: return
        val cleanExpansion = expansion.trimEnd()
        if (cleanExpansion.isBlank()) return
        val cleanLabel = label.trim()
        val snap = synchronized(lock) {
            entries[norm] = SnippetEntry(trigger = norm, expansion = cleanExpansion, label = cleanLabel)
            entries.values.toList()
        }
        persist(snap)
    }

    /** Convenience helper that normalizes a `;`-prefixed trigger and validates non-blank fields. */
    fun upsertQuickSnippet(trigger: String, expansion: String, label: String = ""): Boolean {
        val norm = normalizeTrigger(trigger) ?: return false
        val cleanExpansion = expansion.trimEnd()
        if (cleanExpansion.isBlank()) return false
        val cleanLabel = label.trim()
        val snap = synchronized(lock) {
            entries[norm] = SnippetEntry(trigger = norm, expansion = cleanExpansion, label = cleanLabel)
            entries.values.toList()
        }
        persist(snap)
        return true
    }

    fun remove(trigger: String) {
        val norm = normalizeTrigger(trigger) ?: return
        val snap = synchronized(lock) {
            if (entries.remove(norm) == null) return@synchronized null
            entries.values.toList()
        }
        snap?.let(::persist)
    }

    fun list(): List<SnippetEntry> = synchronized(lock) {
        entries.values.toList()
    }

    fun match(
        beforeCursor: String,
        quickData: List<LearnedModel.QuickData> = emptyList(),
    ): SnippetMatch? {
        if (beforeCursor.isEmpty()) return null
        var boundaryIdx = -1
        for (i in beforeCursor.indices.reversed()) {
            if (isTriggerBoundary(beforeCursor[i])) {
                boundaryIdx = i
                break
            }
        }
        val token = beforeCursor.substring(boundaryIdx + 1)
        if (!token.startsWith(';')) return null
        val afterSemi = token.substring(1)
        if (afterSemi.length < MIN_TRIGGER_LEN) return null
        val query = normalizeTrigger(afterSemi) ?: return null

        synchronized(lock) {
            entries[query]?.let { exact ->
                return SnippetMatch(
                    rawTrigger = token,
                    expansion = exact.expansion,
                    label = exact.label.ifEmpty { exact.trigger },
                )
            }
            if (query.length >= MIN_PREFIX_LEN) {
                var prefixMatch: SnippetEntry? = null
                var ambiguous = false
                for (entry in entries.values) {
                    if (entry.trigger.startsWith(query)) {
                        if (prefixMatch == null) {
                            prefixMatch = entry
                        } else {
                            ambiguous = true
                            break
                        }
                    }
                }
                if (ambiguous) return null
                if (prefixMatch != null) {
                    return SnippetMatch(
                        rawTrigger = token,
                        expansion = prefixMatch.expansion,
                        label = prefixMatch.label.ifEmpty { prefixMatch.trigger },
                    )
                }
            }
        }

        return matchQuickData(token, query, quickData)
    }

    private fun matchQuickData(
        rawToken: String,
        query: String,
        quickData: List<LearnedModel.QuickData>,
    ): SnippetMatch? {
        if (quickData.isEmpty()) return null

        val compactExactHits = ArrayList<LearnedModel.QuickData>(1)
        val wordExactHits = ArrayList<LearnedModel.QuickData>(2)
        val prefixHits = ArrayList<LearnedModel.QuickData>(2)

        for (qd in quickData) {
            if (qd.label.isBlank() || qd.value.isBlank()) continue
            val folded = EmojiLexicon.foldAscii(qd.label) ?: continue
            val words = folded.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            val compact = words.joinToString("")

            if (compact == query) {
                compactExactHits.add(qd)
            } else if (words.any { it == query }) {
                wordExactHits.add(qd)
            } else if (query.length >= MIN_PREFIX_LEN &&
                (compact.startsWith(query) || words.any { it.startsWith(query) })
            ) {
                prefixHits.add(qd)
            }
        }

        val hit = when {
            compactExactHits.size == 1 -> compactExactHits[0]
            compactExactHits.isEmpty() && wordExactHits.size == 1 -> wordExactHits[0]
            compactExactHits.isEmpty() && wordExactHits.isEmpty() && prefixHits.size == 1 -> prefixHits[0]
            else -> null
        } ?: return null

        return SnippetMatch(
            rawTrigger = rawToken,
            expansion = hit.value,
            label = hit.label,
        )
    }

    private fun load() {
        val loaded = LinkedHashMap<String, SnippetEntry>()
        synchronized(ioLock) {
            if (!file.isFile) return
            try {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    var firstLine = true
                    for (line in lines) {
                        if (firstLine) {
                            firstLine = false
                            if (line.startsWith("$FILE_HEADER\t")) continue
                        }
                        if (line.isBlank()) continue
                        val parts = line.split('\t')
                        if (parts.size < 2) continue
                        val trigger = normalizeTrigger(parts[0]) ?: continue
                        val expansion = ClipboardStore.unescapeTsv(parts[1])
                        if (expansion.isBlank()) continue
                        val label = if (parts.size >= 3) ClipboardStore.unescapeTsv(parts[2]).trim() else ""
                        loaded[trigger] = SnippetEntry(trigger = trigger, expansion = expansion, label = label)
                    }
                }
            } catch (_: Exception) {
                // Corrupt lines are ignored safely.
            }
        }
        synchronized(lock) {
            entries.clear()
            entries.putAll(loaded)
        }
    }

    private fun persist(snapshot: List<SnippetEntry>) {
        synchronized(ioLock) {
            if (snapshot.isEmpty()) {
                try {
                    file.delete()
                    File(file.parentFile, file.name + ".tmp").delete()
                } catch (_: Exception) {
                }
                return
            }
            val content = buildString {
                append(FILE_HEADER).append('\t').append(FILE_VERSION).append('\n')
                for (entry in snapshot) {
                    append(entry.trigger).append('\t')
                        .append(ClipboardStore.escapeTsv(entry.expansion)).append('\t')
                        .append(ClipboardStore.escapeTsv(entry.label)).append('\n')
                }
            }
            ClipboardStore.writeAtomic(file, content)
        }
    }

    companion object {
        const val MIN_TRIGGER_LEN = 2
        const val MAX_TRIGGER_LEN = 24
        const val MIN_PREFIX_LEN = 3

        private const val SNIPPETS_FILENAME = "snippets.tsv"
        private const val FILE_HEADER = "HXSNP"
        private const val FILE_VERSION = 1
        private const val TRIGGER_BOUNDARY_CHARS = "([{\"',:¿¡—"
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9_]+""")
        private val PLACEHOLDER_REGEX = Regex("""\{(date|time|clipboard|cursor)\}""")

        /**
         * Resolves dynamic placeholders in a snippet expansion in a single pass:
         * `{date}` (`yyyy-MM-dd`), `{time}` (`HH:mm`), `{clipboard}` (empty when [secure] or null),
         * and `{cursor}` (stripped from output; returns its UTF-16 offset, defaulting to `text.length`).
         */
        fun resolveExpansion(
            expansion: String,
            nowMs: Long = System.currentTimeMillis(),
            clipboardText: String? = null,
            secure: Boolean = false,
        ): ResolvedSnippet {
            if ('{' !in expansion) return ResolvedSnippet(text = expansion, cursorOffset = expansion.length)
            var cursorOffset = -1
            val out = StringBuilder(expansion.length + 16)
            var lastEnd = 0
            for (match in PLACEHOLDER_REGEX.findAll(expansion)) {
                out.append(expansion, lastEnd, match.range.first)
                when (match.groupValues[1]) {
                    "date" -> out.append(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs)))
                    "time" -> out.append(SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs)))
                    "clipboard" -> if (!secure && clipboardText != null) out.append(clipboardText)
                    "cursor" -> if (cursorOffset < 0) cursorOffset = out.length
                }
                lastEnd = match.range.last + 1
            }
            out.append(expansion, lastEnd, expansion.length)
            val text = out.toString()
            return ResolvedSnippet(
                text = text,
                cursorOffset = if (cursorOffset >= 0) cursorOffset else text.length,
            )
        }

        private fun isTriggerBoundary(c: Char): Boolean =
            c.isWhitespace() || c in TRIGGER_BOUNDARY_CHARS

        private val sharedLock = Any()
        @Volatile private var sharedStore: SnippetStore? = null

        fun shared(context: Context): SnippetStore =
            sharedStore ?: synchronized(sharedLock) {
                sharedStore ?: SnippetStore(
                    File(context.applicationContext.noBackupFilesDir, SNIPPETS_FILENAME),
                ).also { sharedStore = it }
            }

        fun normalizeTrigger(raw: String): String? {
            val folded = EmojiLexicon.foldAscii(raw) ?: return null
            val stripped = folded.trimStart(';')
            if (stripped.length !in MIN_TRIGGER_LEN..MAX_TRIGGER_LEN) return null
            for (c in stripped) {
                if (c !in 'a'..'z' && c !in '0'..'9' && c != '_') return null
            }
            return stripped
        }
    }
}
