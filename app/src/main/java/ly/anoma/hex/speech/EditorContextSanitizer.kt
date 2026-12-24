package ly.anoma.hex.speech

import java.util.Locale

/** Privacy and prompt-injection guardrails for editor context. Pure JVM so every rule is unit-testable. */
internal object EditorContextSanitizer {
    private val tokenPatterns = listOf(
        Regex("sk-[A-Za-z0-9_-]{12,}"),
        Regex("sk_(?:live|test)_[A-Za-z0-9]{12,}"),
        Regex("ghp_[A-Za-z0-9]{20,}"),
        Regex("(?:gho|github_pat)_[A-Za-z0-9_]{20,}"),
        Regex("AIza[0-9A-Za-z_-]{30,}"),
        Regex("AKIA[0-9A-Z]{16}"),
        Regex("xox[baprsedc]-[A-Za-z0-9-]{10,}"),
        Regex("""eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}(?:\.[A-Za-z0-9_-]+)?"""),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Regex("""(?i)Bearer\s+\S{12,}"""),
    )
    private val sensitiveValue = Regex(
        """(?iu)\b(?:otp|pin|nip|totp|2fa|mfa|iban|seed|mnemonic|passphrase|recovery|cvv|cvc|ccv|one[- ]time|bearer|api[- ]key|ssn|routing|swift|clave|c[oó]digo|token|password|contrase[nñ]a|secret|passcode)\b\s*(?::|=|-|\bes\b|\bis\b)?\s*(?:\d(?:[\s-]?\d){5,7}|\S+)"""
    )
    private val sensitiveFieldMeta = Regex(
        """(?iu)(?:\b(?:password|passcode|pin|nip|otp|totp|2fa|mfa|iban|seed|mnemonic|passphrase|recovery|cvv|cvc|ccv|one[- ]time|bearer|api[- ]key|ssn|routing|swift|auth|backup|respaldo|token|clave|c[oó]digo|secret|tarjeta|card)\b|\bverif\w*)"""
    )
    private val styleUrlOrEmail = Regex("""(?i)(?:https?://\S+|www\.\S+|\S+@\S+|@\S*)""")
    private val styleCollapseWhitespace = Regex("""\s+""")
    private val styleInjectionPhrase = Regex(
        """(?i)(?:\bignore\s+(?:all\s+)?previous\b|\bdisregard\b|\bsystem\s*:|\bassistant\s*:|\breveal\b|\bjailbreak\b)"""
    )
    private val echoWord = Regex("""[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)?""")

    internal fun sanitizeStyleProfile(raw: String, maxChars: Int = 320): String {
        if (raw.isBlank() || maxChars <= 0) return ""
        val stripped = raw
            .replace('<', ' ')
            .replace('>', ' ')
            .replace('\r', ' ')
            .replace('\n', ' ')
        val withoutLinks = styleUrlOrEmail.replace(stripped, " ").replace('@', ' ')
        val collapsed = styleCollapseWhitespace.replace(withoutLinks, " ").trim()
        if (collapsed.isEmpty() || styleInjectionPhrase.containsMatchIn(collapsed)) return ""
        return collapsed.take(maxChars).trim()
    }

    fun sanitizeBeforeCursor(raw: String?, maxChars: Int = 360): String? {
        if (raw.isNullOrEmpty()) return null
        var text = redactSensitive(raw)
        if (text.length > maxChars) text = tailAtWordBoundary(text, maxChars)
        return neutralizeTagDelimiters(text).ifEmpty { null }
    }

    fun sanitizeFieldMeta(hint: String?, label: String?): Pair<String?, String?> =
        cleanMeta(hint, 80) to cleanMeta(label, 40)

    fun neutralizeTagDelimiters(text: String): String =
        text.replace('<', '‹').replace('>', '›')

    /** Removes a repeated editor-context suffix from the start of a model answer. Matching is
     * word-based so punctuation and capitalization noise cannot keep an echo, while the word count
     * and length floors keep ordinary short continuations intact. */
    fun stripBeforeCursorEcho(beforeCursor: String?, output: String, originalTranscript: String = ""): String {
        if (beforeCursor.isNullOrBlank() || output.isBlank()) return output
        val beforeWords = words(beforeCursor)
        val outputWords = words(output)
        if (beforeWords.size < 3 || outputWords.size < 3) return output
        val transcriptWords = words(originalTranscript).map { it.text }
        val maxCount = minOf(beforeWords.size, outputWords.size)
        for (count in maxCount downTo 3) {
            val suffix = beforeWords.subList(beforeWords.size - count, beforeWords.size)
            if (suffix.last().end - suffix.first().start < 16) continue
            val keys = suffix.map { it.text }
            if (transcriptWords.size >= count && transcriptWords.subList(0, count) == keys) continue
            if (outputWords.subList(0, count).map { it.text } != keys) continue
            var cut = outputWords[count - 1].end
            while (cut < output.length && (output[cut].isWhitespace() || output[cut] in ",.;:!?…)]}\"”’")) cut++
            return output.substring(cut).trimStart()
        }
        return output
    }

    private data class Word(val start: Int, val end: Int, val text: String)

    private fun words(text: String): List<Word> = echoWord.findAll(text).map {
        Word(it.range.first, it.range.last + 1, it.value.lowercase(Locale.ROOT))
    }.toList()

    private fun cleanMeta(raw: String?, maxChars: Int): String? {
        if (raw.isNullOrBlank()) return null
        val collapsed = raw.replace(Regex("""[\r\n\t]+"""), " ").trim()
        if (collapsed.isEmpty() || sensitiveFieldMeta.containsMatchIn(collapsed)) return null
        return neutralizeTagDelimiters(collapsed.take(maxChars))
    }

    /** Checks directly for Luhn-valid cards, token patterns, and sensitive key/value pairs,
     * independent of whether the text already contains the literal "[REDACTED]" marker. */
    fun containsSensitive(text: String): Boolean {
        if (text.isEmpty()) return false
        if (containsLuhnCard(text)) return true
        if (tokenPatterns.any { it.containsMatchIn(text) }) return true
        return sensitiveValue.containsMatchIn(text)
    }

    private fun redactSensitive(text: String): String {
        var out = redactCards(text)
        for (pattern in tokenPatterns) out = pattern.replace(out, "[REDACTED]")
        return sensitiveValue.replace(out, "[REDACTED]")
    }

    private fun containsLuhnCard(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            if (!text[i].isDigit() || (i > 0 && text[i - 1].isDigit())) {
                i++
                continue
            }
            if (findLuhnCardEnd(text, i) >= 0) return true
            i++
        }
        return false
    }

    /** Redacts the first Luhn-valid 13-19 digit run at each candidate start. A manual scan avoids
     * greedy regexes swallowing unrelated digits after a card and missing the valid card prefix. */
    private fun redactCards(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (!text[i].isDigit() || (i > 0 && text[i - 1].isDigit())) {
                out.append(text[i])
                i++
                continue
            }
            val redactEnd = findLuhnCardEnd(text, i)
            if (redactEnd >= 0) {
                out.append("[REDACTED]")
                i = redactEnd
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun findLuhnCardEnd(text: String, start: Int): Int {
        val digits = StringBuilder()
        var j = start
        var redactEnd = -1
        while (j < text.length) {
            val c = text[j]
            if (c.isDigit()) {
                digits.append(c)
                j++
                val end = j
                if (digits.length in 13..19 && (end == text.length || !text[end].isDigit()) && luhnValid(digits.toString())) {
                    redactEnd = end
                }
                if (digits.length >= 19) break
            } else if ((c == ' ' || c == '-') && j + 1 < text.length && text[j + 1].isDigit() && digits.length < 19) {
                j++
            } else {
                break
            }
        }
        return redactEnd
    }

    private fun luhnValid(digits: String): Boolean {
        var sum = 0
        var doubleDigit = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (doubleDigit) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            doubleDigit = !doubleDigit
        }
        return sum % 10 == 0
    }

    internal fun tailAtWordBoundary(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        var start = text.length - maxChars
        if (start > 0 && !text[start - 1].isWhitespace()) {
            var boundary = start
            while (boundary < text.length && text[boundary] != ' ' && text[boundary] != '\n' && text[boundary] != '\r') boundary++
            start = if (boundary < text.length) boundary + 1 else start
        }
        return text.substring(start)
    }
}
