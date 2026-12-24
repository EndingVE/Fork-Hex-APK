package ly.anoma.hex.productivity

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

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
    private var currentOtp: OtpCandidate? = null

    init {
        loadPinned()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun observePrimaryClip(clip: ClipData?) {
        if (clip == null || clip.itemCount <= 0) return
        val text = clip.getItemAt(0)?.text?.toString() ?: return
        val sensitive = isSensitiveClip(clip.description, text)
        recordText(text, sensitive)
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
        var pinnedSnap: List<ClipboardEntry>? = null
        synchronized(lock) {
            val idx = recentsList.indexOfFirst { it.id == id }
            if (idx < 0) return
            if (recentsList[idx].otpCode != null) return
            val entry = recentsList.removeAt(idx).copy(pinned = true)
            pinnedList.removeAll { it.id == id || it.text == entry.text }
            pinnedList.add(0, entry)
            while (pinnedList.size > MAX_PINNED) {
                pinnedList.removeAt(pinnedList.lastIndex)
            }
            pinnedSnap = pinnedList.toList()
        }
        pinnedSnap?.let {
            persistPinnedAsync(it)
            notifyListeners()
        }
    }

    fun unpin(id: String) {
        val now = clock()
        var pinnedSnap: List<ClipboardEntry>? = null
        synchronized(lock) {
            val idx = pinnedList.indexOfFirst { it.id == id }
            if (idx < 0) return
            val removed = pinnedList.removeAt(idx).copy(pinned = false)
            pruneExpiredRecentsLocked(now)
            if (now - removed.timestampMs < RECENT_TTL_MS && recentsList.none { it.text == removed.text }) {
                recentsList.add(0, removed)
                recentsList.sortByDescending { it.timestampMs }
                while (recentsList.size > MAX_RECENTS) {
                    recentsList.removeAt(recentsList.lastIndex)
                }
            }
            pinnedSnap = pinnedList.toList()
        }
        pinnedSnap?.let {
            persistPinnedAsync(it)
            notifyListeners()
        }
    }

    fun delete(id: String) {
        var changed = false
        var pinnedSnap: List<ClipboardEntry>? = null
        synchronized(lock) {
            if (recentsList.removeAll { it.id == id }) {
                changed = true
            }
            if (pinnedList.removeAll { it.id == id }) {
                changed = true
                pinnedSnap = pinnedList.toList()
            }
        }
        pinnedSnap?.let(::persistPinnedAsync)
        if (changed) notifyListeners()
    }

    fun clearPinned() {
        val had = synchronized(lock) {
            val nonEmpty = pinnedList.isNotEmpty()
            pinnedList.clear()
            nonEmpty
        }
        if (had) {
            persistPinnedAsync(emptyList())
            notifyListeners()
        }
    }

    fun clearRecents() {
        val changed = synchronized(lock) {
            val had = recentsList.isNotEmpty()
            recentsList.clear()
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
        val loaded = ArrayList<ClipboardEntry>()
        synchronized(ioLock) {
            if (!pinnedFile.isFile) return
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
                        val otp = parts[2].takeIf { it.isNotEmpty() }
                        val text = unescapeTsv(parts[3])
                        if (id.isEmpty() || text.isBlank()) continue
                        loaded.add(
                            ClipboardEntry(
                                id = id,
                                text = text,
                                timestampMs = ts,
                                pinned = true,
                                otpCode = otp,
                            ),
                        )
                        if (loaded.size >= MAX_PINNED) break
                    }
                }
            } catch (_: Exception) {
                // Corrupt lines are ignored safely.
            }
        }
        synchronized(lock) {
            pinnedList.clear()
            pinnedList.addAll(loaded)
        }
    }

    internal fun flushNow() {
        persistExecutor.submit {}.get()
    }

    private fun persistPinnedAsync(entries: List<ClipboardEntry>) {
        persistExecutor.execute { persistPinned(entries) }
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

        private const val PINNED_FILENAME = "pinned_clips.tsv"
        private const val FILE_HEADER = "HXCLIP"
        private const val FILE_VERSION = 1
        private const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"

        private val CARD_CANDIDATE_REGEX = Regex("""(?<!\d)\d(?:[ -]?\d){12,18}(?!\d)""")
        private val BEARER_TOKEN_REGEX = Regex("""\bBearer\s+[A-Za-z0-9\-._~+/=]{8,}""", RegexOption.IGNORE_CASE)
        private val EMAIL_REGEX = Regex("""^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$""")
        private val TOKEN_DELIMITERS = charArrayOf(' ', '\t', '\n', '\r', '=', ':', '"', '\'', '(', ')', '<', '>', ',')
        private val SECRET_PREFIXES = arrayOf(
            "sk-",
            "sk_live_",
            "sk_test_",
            "ghp_",
            "gho_",
            "github_pat_",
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
        )

        private val sharedLock = Any()
        @Volatile private var sharedStore: ClipboardStore? = null

        fun shared(context: Context): ClipboardStore =
            sharedStore ?: synchronized(sharedLock) {
                sharedStore ?: ClipboardStore(
                    File(context.applicationContext.noBackupFilesDir, PINNED_FILENAME),
                ).also { sharedStore = it }
            }

        fun isSensitiveClip(description: ClipDescription?, text: String): Boolean {
            if (description != null) {
                val extras = description.extras
                if (extras != null) {
                    val sensitiveExtra = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
                    } else {
                        extras.getBoolean(EXTRA_IS_SENSITIVE_COMPAT, false)
                    }
                    if (sensitiveExtra) return true
                }
            }
            if (text.isBlank() || text.length > MAX_CLIP_CHARS) return true
            if ("-----BEGIN" in text) return true
            if (BEARER_TOKEN_REGEX.containsMatchIn(text)) return true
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
            if (trimmed.length !in 10..64) return false
            if (trimmed.any { it.isWhitespace() }) return false
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("www.", ignoreCase = true)
            ) {
                return false
            }
            if (trimmed.count { it == '/' } >= 2) return false
            if (EMAIL_REGEX.matches(trimmed)) return false
            var hasLower = false
            var hasUpper = false
            var hasDigit = false
            var hasSymbol = false
            for (c in trimmed) {
                when {
                    c in 'a'..'z' -> hasLower = true
                    c in 'A'..'Z' -> hasUpper = true
                    c in '0'..'9' -> hasDigit = true
                    c in '!'..'~' -> hasSymbol = true
                    else -> return false
                }
            }
            return hasLower && hasUpper && hasDigit && hasSymbol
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
            return try {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(content, Charsets.UTF_8)
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Exception) {
                    try {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: Exception) {
                        target.writeText(content, Charsets.UTF_8)
                        tmp.delete()
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
