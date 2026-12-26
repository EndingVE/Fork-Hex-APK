package ly.anoma.hex.productivity

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import ly.anoma.hex.speech.EditorContextSanitizer

internal data class ClipboardEntry(
    val id: String,
    val text: String,
    val timestampMs: Long,
    val pinned: Boolean,
    val otpCode: String?,
)

internal data class OtpCandidate(
    val code: String,
    val expiresAtMs: Long,
)

/**
 * Privacy-first clipboard store:
 * - Recent clips live strictly in RAM (max 20, 60-minute TTL).
 * - Pinned clips persist atomically in [pinnedFile] (max 30, TSV-escaped).
 * - Rejects sensitive clips (OS EXTRA_IS_SENSITIVE, >4000 chars, payment cards, API tokens/keys).
 * - Tracks detected OTP codes with a 2-minute TTL.
 */
internal class ClipboardStore(
    private val pinnedFile: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun interface Listener {
        fun onClipboardChanged()
    }

    private val lock = Any()
    private val ioLock = Any()
    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hex clipboard persist").apply { isDaemon = true }
    }
    private val recentsList = ArrayList<ClipboardEntry>()
    private val pinnedList = ArrayList<ClipboardEntry>()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val idSeq = AtomicLong(0L)
    private val loadDone = CountDownLatch(1)
    private val pendingRemovals = HashSet<String>()
    private var clearedBeforeLoad = false
    @Volatile private var loaded = false
    private var currentOtp: OtpCandidate? = null

    init {
        persistExecutor.execute { loadPinned() }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun observePrimaryClip(clip: ClipData?, context: Context? = null) {
        if (clip == null || clip.itemCount <= 0) return
        val desc = clip.description
        if (isSensitiveClip(desc, "x")) return
        var primaryText: String? = null
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val itemText = item.text?.toString()
                ?: item.htmlText?.let(::stripHtmlToText)?.takeIf { it.isNotBlank() }
                ?: if (shouldCoerceItemToText(context != null, item.htmlText != null, item.uri != null)) {
                    item.coerceToText(context)?.toString()
                } else null
            if (itemText.isNullOrBlank()) continue
            if (isSensitiveClip(desc, itemText)) return
            if (primaryText == null) primaryText = itemText
        }
        if (primaryText != null) {
            recordText(primaryText, sensitive = false)
        }
    }

    fun recordText(rawText: String, sensitive: Boolean = false) {
        if (sensitive || isSensitiveClip(null, rawText)) return
        val now = clock()
        val otp = OtpDetector.extractOtp(rawText)
        var changed = false

        synchronized(lock) {
            pruneExpiredRecentsLocked(now)

            val pinnedMatchIdx = pinnedList.indexOfFirst { it.text == rawText }
            if (pinnedMatchIdx >= 0) {
                if (otp != null) {
                    currentOtp = OtpCandidate(code = otp, expiresAtMs = now + OTP_TTL_MS)
                    changed = true
                }
            } else {
                recentsList.removeAll { it.text == rawText }
                val entry = ClipboardEntry(
                    id = nextId(now),
                    text = rawText,
                    timestampMs = now,
                    pinned = false,
                    otpCode = otp,
                )
                recentsList.add(0, entry)
                while (recentsList.size > MAX_RECENTS) {
                    recentsList.removeAt(recentsList.lastIndex)
                }
                if (otp != null) {
                    currentOtp = OtpCandidate(code = otp, expiresAtMs = now + OTP_TTL_MS)
                }
                changed = true
            }
        }

        if (changed) notifyListeners()
    }

    fun activeOtp(): OtpCandidate? {
        val now = clock()
        synchronized(lock) {
            val otp = currentOtp ?: return null
            if (now >= otp.expiresAtMs) {
                currentOtp = null
                return null
            }
            return otp
        }
    }

    fun dismissOtp() {
        val changed = synchronized(lock) {
            val had = currentOtp != null
            currentOtp = null
            had
        }
        if (changed) notifyListeners()
    }

    fun pin(id: String) {
        var shouldPersist = false
        synchronized(lock) {
            val idx = recentsList.indexOfFirst { it.id == id }
            if (idx < 0) return
            val candidate = recentsList[idx]
            if (candidate.otpCode != null ||
                OtpDetector.detectAlphanumericOtp(candidate.text) != null ||
                isSensitiveClip(null, candidate.text)
            ) return
            val entry = recentsList.removeAt(idx).copy(pinned = true)
            pinnedList.removeAll { it.id == id || it.text == entry.text }
            pinnedList.add(0, entry)
            while (pinnedList.size > MAX_PINNED) {
                pinnedList.removeAt(pinnedList.lastIndex)
            }
            if (!loaded) pendingRemovals.remove(id)
            shouldPersist = true
        }
        if (shouldPersist) {
            persistPinnedAsync()
            notifyListeners()
        }
    }

    fun unpin(id: String) {
        val now = clock()
        var shouldPersist = false
        synchronized(lock) {
            val idx = pinnedList.indexOfFirst { it.id == id }
            if (idx < 0) return
            val removed = pinnedList.removeAt(idx).copy(pinned = false)
            if (!loaded) pendingRemovals.add(id)
            pruneExpiredRecentsLocked(now)
            if (now - removed.timestampMs < RECENT_TTL_MS && recentsList.none { it.text == removed.text }) {
                recentsList.add(0, removed)
                recentsList.sortByDescending { it.timestampMs }
                while (recentsList.size > MAX_RECENTS) {
                    recentsList.removeAt(recentsList.lastIndex)
                }
            }
            shouldPersist = true
        }
        if (shouldPersist) {
            persistPinnedAsync()
            notifyListeners()
        }
    }

    fun delete(id: String) {
        var changed = false
        var shouldPersist = false
        synchronized(lock) {
            if (recentsList.removeAll { it.id == id }) {
                changed = true
            }
            if (pinnedList.removeAll { it.id == id }) {
                changed = true
                shouldPersist = true
            }
            if (!loaded) pendingRemovals.add(id)
        }
        if (shouldPersist) persistPinnedAsync()
        if (changed) notifyListeners()
    }

    fun clearPinned() {
        val had = synchronized(lock) {
            val nonEmpty = pinnedList.isNotEmpty()
            pinnedList.clear()
            if (!loaded) {
                clearedBeforeLoad = true
                pendingRemovals.clear()
            }
            nonEmpty
        }
        if (had || !loaded) {
            persistPinnedAsync()
            if (had) notifyListeners()
        }
    }

    fun clearRecents() {
        val changed = synchronized(lock) {
            val had = recentsList.isNotEmpty() || currentOtp != null
            recentsList.clear()
            currentOtp = null
            had
        }
        if (changed) notifyListeners()
    }

    fun recents(): List<ClipboardEntry> {
        val now = clock()
        synchronized(lock) {
            pruneExpiredRecentsLocked(now)
            return recentsList.toList()
        }
    }

    fun pinned(): List<ClipboardEntry> = synchronized(lock) {
        pinnedList.toList()
    }

    fun allEntries(): List<ClipboardEntry> {
        val now = clock()
        synchronized(lock) {
            pruneExpiredRecentsLocked(now)
            val result = ArrayList<ClipboardEntry>(pinnedList.size + recentsList.size)
            result.addAll(pinnedList)
            result.addAll(recentsList)
            return result
        }
    }

    /** Case-insensitive substring search across pinned and recent entries, preserving order. */
    fun search(query: String): List<ClipboardEntry> {
        val needle = query.trim()
        if (needle.isEmpty()) return allEntries()
        return allEntries().filter { it.text.contains(needle, ignoreCase = true) }
    }

    private fun pruneExpiredRecentsLocked(now: Long) {
        recentsList.removeAll { now - it.timestampMs >= RECENT_TTL_MS }
    }

    private fun nextId(now: Long): String = "c_${now}_${idSeq.incrementAndGet()}"

    private fun notifyListeners() {
        for (listener in listeners) {
            listener.onClipboardChanged()
        }
    }

    private fun loadPinned() {
        val diskEntries = ArrayList<ClipboardEntry>()
        try {
            synchronized(ioLock) {
                if (!pinnedFile.isFile) return@synchronized
                try {
                    pinnedFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        var firstLine = true
                        for (line in lines) {
                            if (firstLine) {
                                firstLine = false
                                if (line.startsWith("$FILE_HEADER\t")) continue
                            }
                            if (line.isBlank()) continue
                            val parts = line.split('\t')
                            if (parts.size < 4) continue
                            val id = parts[0].trim()
                            val ts = parts[1].toLongOrNull() ?: continue
                            if (parts[2].isNotBlank()) continue
                            val text = unescapeTsv(parts[3])
                            if (id.isEmpty() || text.isBlank() ||
                                OtpDetector.detectAlphanumericOtp(text) != null ||
                                isSensitiveClip(null, text)
                            ) continue
                            diskEntries.add(
                                ClipboardEntry(
                                    id = id,
                                    text = text,
                                    timestampMs = ts,
                                    pinned = true,
                                    otpCode = null,
                                ),
                            )
                            if (diskEntries.size >= MAX_PINNED) break
                        }
                    }
                } catch (_: Exception) {
                    // Corrupt lines are ignored safely.
                }
            }
            var added = false
            synchronized(lock) {
                if (!clearedBeforeLoad) {
                    for (entry in diskEntries) {
                        if (pinnedList.size >= MAX_PINNED) break
                        if (entry.id in pendingRemovals) continue
                        if (pinnedList.any { it.id == entry.id || it.text == entry.text }) continue
                        pinnedList.add(entry)
                        added = true
                    }
                }
                pendingRemovals.clear()
                loaded = true
            }
            if (added) notifyListeners()
        } finally {
            loadDone.countDown()
        }
    }

    internal fun awaitLoaded(timeoutMs: Long = 2_000L): Boolean =
        loadDone.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)

    internal fun flushNow() {
        persistExecutor.submit {}.get()
    }

    fun flushBlocking(timeoutMs: Long = 250L): Boolean {
        if (timeoutMs <= 0L) {
            val snap = synchronized(lock) { pinnedList.toList() }
            persistPinned(snap)
            return true
        }
        val latch = CountDownLatch(1)
        return try {
            persistExecutor.execute { latch.countDown() }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
    }

    private fun persistPinnedAsync() {
        persistExecutor.execute {
            val snap = synchronized(lock) { pinnedList.toList() }
            persistPinned(snap)
        }
    }

    private fun persistPinned(entries: List<ClipboardEntry>) {
        synchronized(ioLock) {
            if (entries.isEmpty()) {
                try {
                    pinnedFile.delete()
                    File(pinnedFile.parentFile, pinnedFile.name + ".tmp").delete()
                } catch (_: Exception) {
                }
                return
            }
            val content = buildString {
                append(FILE_HEADER).append('\t').append(FILE_VERSION).append('\n')
                for (entry in entries) {
                    append(sanitizeField(entry.id)).append('\t')
                        .append(entry.timestampMs).append('\t')
                        .append(sanitizeField(entry.otpCode.orEmpty())).append('\t')
                        .append(escapeTsv(entry.text)).append('\n')
                }
            }
            writeAtomic(pinnedFile, content)
        }
    }

    companion object {
        const val MAX_RECENTS = 20
        const val MAX_PINNED = 30
        const val RECENT_TTL_MS = 60L * 60L * 1000L
        const val OTP_TTL_MS = 2L * 60L * 1000L
        const val MAX_CLIP_CHARS = 4000
        internal const val MAX_HTML_INPUT_CHARS = MAX_CLIP_CHARS * 8

        private const val PINNED_FILENAME = "pinned_clips.tsv"
        private const val FILE_HEADER = "HXCLIP"
        private const val FILE_VERSION = 1
        private const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"

        private val CARD_CANDIDATE_REGEX = Regex("""(?<!\d)\d(?:[ \u00A0.\-\u2013]?\d){12,18}(?!\d)""")
        private val BEARER_TOKEN_REGEX = Regex("""\bBearer\s+[A-Za-z0-9\-._~+/=]{8,}""", RegexOption.IGNORE_CASE)
        private val CVV_LABEL_REGEX = Regex(
            """\b(?:cvv|cvc|ccv|csc|cod\.?\s*seguridad|c[oó]digo\s+de\s+seguridad)\b\s*[:=\-]?\s*\d{3,4}\b""",
            RegexOption.IGNORE_CASE,
        )
        private val LABELED_SECRET_REGEX = Regex(
            """\b(?:contrase[nñ]a|clave|pin|nip|cvv|cvc|ccv|token|password|passcode|secret|api[- ]?key)\s*[:=]\s*\S+""",
            RegexOption.IGNORE_CASE,
        )
        private val URL_USERINFO_REGEX = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s/@]+@[^\s/]+""")
        private val TOKEN_DELIMITERS = charArrayOf(
            ' ', '\t', '\n', '\r', '=', ':', '"', '\'', '(', ')', '<', '>', ',',
            ';', '[', ']', '{', '}', '?', '&', '/', '|', '\\',
        )
        private val SECRET_PREFIXES = arrayOf(
            "sk-",
            "sk_live_",
            "sk_test_",
            "ghp_",
            "gho_",
            "ghs_",
            "ghu_",
            "ghr_",
            "github_pat_",
            "glpat-",
            "npm_",
            "hf_",
            "AIza",
            "AKIA",
            "ASIA",
            "xoxb-",
            "xoxa-",
            "xoxp-",
            "xoxr-",
            "xoxs-",
            "xoxc-",
            "xoxe-",
            "xoxd-",
            "xapp-",
            "whsec_",
        )
        private val HTML_ENTITY_REGEX = Regex("""&(?:#x([0-9A-Fa-f]+)|#(\d+)|(nbsp|amp|lt|gt|quot|apos));""")

        private val sharedLock = Any()
        @Volatile private var sharedStore: ClipboardStore? = null

        fun shared(context: Context): ClipboardStore =
            sharedStore ?: synchronized(sharedLock) {
                sharedStore ?: ClipboardStore(
                    File(context.applicationContext.noBackupFilesDir, PINNED_FILENAME),
                ).also { sharedStore = it }
            }

        internal fun shouldCoerceItemToText(hasContext: Boolean, hasHtmlText: Boolean, hasUri: Boolean): Boolean =
            hasContext && !hasUri

        private fun isBlockBreakTag(trimmedLower: String): Boolean {
            if (trimmedLower.startsWith("br") &&
                (trimmedLower.length == 2 || trimmedLower.substring(2).trim() == "/")
            ) {
                return true
            }
            if (!trimmedLower.startsWith('/')) return false
            val name = trimmedLower.substring(1).trim()
            return name == "p" || name == "div" || name == "li" || name == "tr" ||
                (name.length == 2 && name[0] == 'h' && name[1] in '1'..'6')
        }

        internal fun stripHtmlToText(html: String): String {
            if (html.isEmpty() || html.length > MAX_HTML_INPUT_CHARS) return ""
            var cleaned = EditorContextSanitizer.stripTagBlocks(html, "<script", "</script>", dropUnclosed = true)
            cleaned = EditorContextSanitizer.stripTagBlocks(cleaned, "<style", "</style>", dropUnclosed = true)
            val stripped = StringBuilder(cleaned.length)
            var i = 0
            while (i < cleaned.length) {
                val ch = cleaned[i]
                if (ch == '<') {
                    val close = cleaned.indexOf('>', startIndex = i + 1)
                    if (close < 0) break
                    val tagInner = cleaned.substring(i + 1, close).trim().lowercase(java.util.Locale.ROOT)
                    if (isBlockBreakTag(tagInner)) {
                        stripped.append('\n')
                    }
                    i = close + 1
                } else {
                    stripped.append(ch)
                    i++
                }
            }
            val decoded = HTML_ENTITY_REGEX.replace(stripped.toString()) { match ->
                val hex = match.groupValues[1]
                val dec = match.groupValues[2]
                val named = match.groupValues[3]
                when {
                    hex.isNotEmpty() -> hex.toIntOrNull(16)?.let { cp ->
                        if (Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) {
                            String(Character.toChars(cp))
                        } else {
                            match.value
                        }
                    } ?: match.value
                    dec.isNotEmpty() -> dec.toIntOrNull()?.let { cp ->
                        if (Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) {
                            String(Character.toChars(cp))
                        } else {
                            match.value
                        }
                    } ?: match.value
                    named.equals("nbsp", ignoreCase = true) -> " "
                    named.equals("amp", ignoreCase = true) -> "&"
                    named.equals("lt", ignoreCase = true) -> "<"
                    named.equals("gt", ignoreCase = true) -> ">"
                    named.equals("quot", ignoreCase = true) -> "\""
                    named.equals("apos", ignoreCase = true) -> "'"
                    else -> match.value
                }
            }
            return decoded.trim()
        }

        internal fun readSensitiveExtraSafely(description: ClipDescription): Boolean = try {
            val extras = description.extras ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
            } else {
                extras.getBoolean(EXTRA_IS_SENSITIVE_COMPAT, false)
            }
        } catch (_: RuntimeException) {
            true
        }

        fun isSensitiveClip(description: ClipDescription?, text: String): Boolean {
            if (description != null && readSensitiveExtraSafely(description)) {
                return true
            }
            if (text.isBlank() || text.length > MAX_CLIP_CHARS) return true
            if (EditorContextSanitizer.containsSensitive(text)) return true
            if (URL_USERINFO_REGEX.containsMatchIn(text)) return true
            if ("-----BEGIN" in text) return true
            if (BEARER_TOKEN_REGEX.containsMatchIn(text)) return true
            if (CVV_LABEL_REGEX.containsMatchIn(text)) return true
            if (LABELED_SECRET_REGEX.containsMatchIn(text)) return true
            if (looksLikePasswordToken(text.trim())) return true

            for (match in CARD_CANDIDATE_REGEX.findAll(text)) {
                val digits = match.value.filter { it.isDigit() }
                if (digits.length in 13..19 && luhnValid(digits)) {
                    return true
                }
            }

            for (token in text.split(*TOKEN_DELIMITERS)) {
                if (token.isEmpty()) continue
                if (SECRET_PREFIXES.any { prefix -> token.startsWith(prefix) && token.length >= prefix.length + 3 }) {
                    return true
                }
                if (token.startsWith("eyJ") && token.length >= 12 &&
                    token.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' || it == '=' }
                ) {
                    return true
                }
            }

            return false
        }

        private fun looksLikePasswordToken(trimmed: String): Boolean {
            if (OtpDetector.extractOtp(trimmed) != null) return false
            return EditorContextSanitizer.isPasswordLikeSingleToken(trimmed)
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

        internal fun escapeTsv(raw: String): String {
            val out = StringBuilder(raw.length)
            for (c in raw) {
                when (c) {
                    '\\' -> out.append("\\\\")
                    '\t' -> out.append("\\t")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    else -> out.append(c)
                }
            }
            return out.toString()
        }

        internal fun unescapeTsv(escaped: String): String {
            if ('\\' !in escaped) return escaped
            val out = StringBuilder(escaped.length)
            var i = 0
            while (i < escaped.length) {
                val c = escaped[i]
                if (c == '\\' && i + 1 < escaped.length) {
                    when (escaped[i + 1]) {
                        '\\' -> { out.append('\\'); i += 2; continue }
                        't' -> { out.append('\t'); i += 2; continue }
                        'n' -> { out.append('\n'); i += 2; continue }
                        'r' -> { out.append('\r'); i += 2; continue }
                    }
                }
                out.append(c)
                i++
            }
            return out.toString()
        }

        private fun sanitizeField(raw: String): String =
            raw.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

        internal fun writeAtomic(target: File, content: String): Boolean {
            val tmp = File(target.parentFile, target.name + ".tmp")
            return try {
                target.parentFile?.mkdirs()
                FileOutputStream(tmp).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                true
            } catch (_: Exception) {
                try { tmp.delete() } catch (_: Exception) {}
                false
            }
        }
    }
}
