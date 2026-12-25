package ly.anoma.hex.speech

import java.text.Normalizer
import java.util.Locale

/** Privacy and prompt-injection guardrails for editor context. Pure JVM so every rule is unit-testable. */
internal object EditorContextSanitizer {
    private val invisibleAndBidi = Regex("""[\u00AD\u034F\u061C\u180E\u200B-\u200F\u202A-\u202E\u2060-\u2064\u2066-\u2069\u2800\u3164\uFE00-\uFE0F\uFEFF]""")
    private val controlCharsKeepNewlineTab = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F-\u009F]""")
    private val controlCharsAll = Regex("""[\u0000-\u001F\u007F-\u009F]""")
    private val tokenPatterns = listOf(
        Regex("sk-[A-Za-z0-9_-]{12,}"),
        Regex("sk_(?:live|test)_[A-Za-z0-9]{12,}"),
        Regex("ghp_[A-Za-z0-9]{20,}"),
        Regex("(?:gho|github_pat)_[A-Za-z0-9_]{20,}"),
        Regex("glpat-[A-Za-z0-9_-]{12,}"),
        Regex("npm_[A-Za-z0-9]{20,}"),
        Regex("hf_[A-Za-z0-9]{20,}"),
        Regex("AIza[0-9A-Za-z_-]{30,}"),
        Regex("AKIA[0-9A-Z]{16}"),
        Regex("xox[baprsedc]-[A-Za-z0-9-]{10,}"),
        // JWE (5 dot-separated parts) before JWT (2-3 parts).
        Regex("""eyJ[A-Za-z0-9_=-]{8,}\.[A-Za-z0-9_=-]*\.[A-Za-z0-9_=-]+\.[A-Za-z0-9_=-]+\.[A-Za-z0-9_=-]+"""),
        Regex("""eyJ[A-Za-z0-9_=-]{10,}\.[A-Za-z0-9_=-]{10,}(?:\.[A-Za-z0-9_=-]+)?"""),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|$)"),
        Regex("""(?i)Bearer\s+\S{8,}"""),
        Regex("""(?i)Basic\s+[A-Za-z0-9+/=]{8,}"""),
        Regex("""(?i)(?:Set-)?Cookie:[^\r\n]*"""),
        Regex("""(?i)Authorization:[^\r\n]*"""),
        Regex("""(?i)x-api-key:[^\r\n]*"""),
    )
    private val ibanCandidate = Regex(
        """\b[A-Za-z]{2}\d{2}(?:[ \u00A0-](?=[A-Za-z0-9]*\d)[A-Za-z0-9]{4}){2,7}(?:[ \u00A0-](?=[A-Za-z0-9]*\d)[A-Za-z0-9]{1,4})?\b|\b[A-Za-z]{2}\d{2}[A-Za-z0-9]{11,30}\b"""
    )
    private val ssnPattern = Regex("""\b\d{3}-\d{2}-\d{4}\b""")
    private val dniNieCandidate = Regex("""(?i)\b(?:[XYZ]\.?(?:\d\.?){6}\d|\d{1,2}\.?\d{3}\.?\d{3})[-\s]?[TRWAGMYFPDXBNJZSQVHLCKE]\b""")
    private val rutCandidate = Regex("""(?i)\b(?:\d{1,2}\.?\d{3}\.?\d{3}|\d{7,8})-[\dK]\b""")
    private val sensitiveRecoveryLine = Regex(
        """(?iu)\b(?:seed|mnemonic|passphrase|recovery)\b[^\r\n]*"""
    )
    private val sensitiveBankingValue = Regex(
        """(?iu)\b(?:iban|ssn|routing|swift)\b\s*(?::|=|-|\bes\b|\bis\b)?\s*(?:[A-Z0-9]{2,}(?:[ \u00A0-]+[0-9][A-Z0-9]*)+|\S+)"""
    )
    private val sensitiveValue = Regex(
        """(?iu)\b(?:otp|pin|nip|totp|2fa|mfa|seed|mnemonic|passphrase|recovery|cvv|cvc|ccv|one[- ]time|bearer|api[- ]key|password|contrase[nñ]a|secret|passcode)\b\s*(?::|=|-|\bes\b|\bis\b)?\s*(?:\d(?:[\s-]?\d){5,7}|\S+)"""
    )
    private val sensitiveAmbiguousEs = Regex(
        """(?iu)(?:\b(?:clave|c[oó]digo|token)\b(?!\s+postal\b)\s*[:=]\s*(?:\d(?:[\s-]?\d){3,7}|\S+)|(?<!\b(?:punto|tema|factor|paso|parte|dato|pregunta|aspecto|elemento|rol|papel)\s)\bclave\s+(?:(?:es|is)\s+)?(?!(?:de|del|en|para|por|y|o|que|al|la|el|un|una|no|sin|con)\b)(?:\d(?:[\s-]?\d){3,7}|[A-Za-z0-9_.\-+/=]+)|\bc[oó]digo\b(?!\s+postal\b)\s+(?:(?:es|is)\s+)?(?:\d(?:[\s-]?\d){3,7}|\S*\d\S*)|\btoken\b\s*(?:-|\s+(?:(?:es|is)\s+)?)(?:\d(?:[\s-]?\d){3,7}|\S+))"""
    )
    private val sensitiveFieldMeta = Regex(
        """(?iu)(?:\b(?:password|passcode|pin|nip|otp|totp|2fa|mfa|iban|seed|mnemonic|passphrase|recovery|cvv|cvc|ccv|one[- ]time|bearer|api[- ]key|ssn|routing|swift|auth|backup|respaldo|token|clave|c[oó]digo|secret|tarjeta|card)\b|\bverif\w*)"""
    )
    private val styleUrlOrEmail = Regex("""(?i)(?:https?://\S+|www\.\S+|\S+@\S+)""")
    private val styleDigitRun = Regex("""\d{4,}""")
    private val styleCollapseWhitespace = Regex("""\s+""")
    private val styleInjectionPhrase = Regex(
        """(?i)(?:\bignore\s+(?:all\s+)?previous\b|\bforget\s+(?:all\s+)?previous\b|\bdisregard\b|\bsystem\s*:|\bassistant\s*:|\bdeveloper\s*:|\breveal\b|\bjailbreak\b|\boverride\b|\bbypass\b|\bprompt\b|\bsecrets?\b|\bignora(?:r)?\s+(?:todas\s+)?(?:las\s+)?(?:instrucciones|reglas|lo\s+anterior)\b|\bolvida(?:r)?\s+(?:todas\s+)?(?:las\s+)?(?:instrucciones|reglas|lo\s+anterior)\b|\bdescarta(?:r)?\s+(?:las\s+)?reglas\b|\bsistema\s*:|\basistente\s*:|\brevela(?:r)?\b|\bsalta(?:r)?\s+(?:las\s+)?reglas\b|\bactua\s+como\b|\bfinge\s+ser\b|\bsecretos?\b)"""
    )
    private val echoWord = Regex("""[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)?""")
    private const val DNI_LETTERS = "TRWAGMYFPDXBNJZSQVHLCKE"

    private fun normalizeText(text: String, keepNewlineTab: Boolean): String {
        val preStripped = invisibleAndBidi.replace(text, "")
        val nfkc = Normalizer.normalize(preStripped, Normalizer.Form.NFKC)
        val noInvisible = invisibleAndBidi.replace(nfkc, "")
        return (if (keepNewlineTab) controlCharsKeepNewlineTab else controlCharsAll).replace(noInvisible, "")
    }

    internal fun normalizeForPrompt(text: String): String = normalizeText(text, keepNewlineTab = true)

    /** 1:1 Cyrillic/Greek lookalike folding used strictly for matching and span locating so
     * legitimate non-Latin text is never rewritten unless it matches a sensitive rule. */
    private fun foldHomoglyphs(text: String): String {
        var out: StringBuilder? = null
        for (i in text.indices) {
            val c = text[i]
            val mapped = when (c) {
                '\u0430' -> 'a' // Cyrillic а
                '\u0410' -> 'A' // Cyrillic А
                '\u0435' -> 'e' // Cyrillic е
                '\u0415' -> 'E' // Cyrillic Е
                '\u043E' -> 'o' // Cyrillic о
                '\u041E' -> 'O' // Cyrillic О
                '\u0440' -> 'p' // Cyrillic р
                '\u0420' -> 'P' // Cyrillic Р
                '\u0441' -> 'c' // Cyrillic с
                '\u0421' -> 'C' // Cyrillic С
                '\u0445' -> 'x' // Cyrillic х
                '\u0425' -> 'X' // Cyrillic Х
                '\u0456' -> 'i' // Cyrillic і
                '\u0406' -> 'I' // Cyrillic І
                '\u0443' -> 'y' // Cyrillic у
                '\u0423' -> 'Y' // Cyrillic У
                '\u03B1' -> 'a' // Greek α
                '\u0391' -> 'A' // Greek Α
                '\u03BF' -> 'o' // Greek ο
                '\u039F' -> 'O' // Greek Ο
                '\u03B5' -> 'e' // Greek ε
                '\u0395' -> 'E' // Greek Ε
                '\u03B9' -> 'i' // Greek ι
                '\u0399' -> 'I' // Greek Ι
                '\u03C1' -> 'p' // Greek ρ
                '\u03A1' -> 'P' // Greek Ρ
                '\u03C4' -> 't' // Greek τ
                '\u03A4' -> 'T' // Greek Τ
                else -> c
            }
            if (mapped != c) {
                if (out == null) out = StringBuilder(text.length).append(text, 0, i)
                out.append(mapped)
            } else {
                out?.append(c)
            }
        }
        return out?.toString() ?: text
    }

    /** Linear-time removal of `<openTag>...<closeTag>` blocks (case-insensitive) with no regex
     * backtracking. When [dropUnclosed] is true, an unmatched [openTag] drops through EOF. */
    internal fun stripTagBlocks(
        text: String,
        openTag: String,
        closeTag: String,
        dropUnclosed: Boolean = true,
    ): String {
        if (text.isEmpty() || openTag.isEmpty()) return text
        var pos = 0
        var out: StringBuilder? = null
        while (pos < text.length) {
            val start = text.indexOf(openTag, startIndex = pos, ignoreCase = true)
            if (start < 0) {
                out?.append(text, pos, text.length)
                break
            }
            val end = if (closeTag.isEmpty()) {
                -1
            } else {
                text.indexOf(closeTag, startIndex = start + openTag.length, ignoreCase = true)
            }
            if (end < 0) {
                if (dropUnclosed) {
                    if (out == null) out = StringBuilder(start)
                    out.append(text, pos, start)
                } else {
                    out?.append(text, pos, text.length)
                }
                break
            }
            if (out == null) out = StringBuilder(text.length)
            out.append(text, pos, start)
            pos = end + closeTag.length
        }
        return out?.toString() ?: text
    }

    private fun replaceFolded(text: String, regex: Regex, shouldRedact: (String) -> Boolean = { true }): String {
        val folded = foldHomoglyphs(text)
        var out: StringBuilder? = null
        var cursor = 0
        for (match in regex.findAll(folded)) {
            if (!shouldRedact(match.value)) continue
            if (out == null) out = StringBuilder(text.length)
            out.append(text, cursor, match.range.first)
            out.append("[REDACTED]")
            cursor = match.range.last + 1
        }
        if (out == null) return text
        out.append(text, cursor, text.length)
        return out.toString()
    }

    internal fun sanitizeStyleProfile(raw: String, maxChars: Int = 320): String {
        if (raw.isBlank() || maxChars <= 0) return ""
        val normalized = normalizeText(raw, keepNewlineTab = true)
            .replace('<', ' ')
            .replace('>', ' ')
            .replace('\uFF1C', ' ')
            .replace('\uFF1E', ' ')
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('\t', ' ')
        val collapsed = styleCollapseWhitespace.replace(normalized, " ").trim()
        if (collapsed.isEmpty()) return ""
        if (styleUrlOrEmail.containsMatchIn(collapsed)) return ""
        if (styleDigitRun.containsMatchIn(collapsed)) return ""
        if (containsSensitive(collapsed)) return ""
        val folded = foldHomoglyphs(VocabularySpelling.foldDiacritics(collapsed))
        if (styleInjectionPhrase.containsMatchIn(folded)) return ""
        return collapsed.take(maxChars).trim()
    }

    fun sanitizeBeforeCursor(raw: String?, maxChars: Int = 360): String? {
        if (raw.isNullOrEmpty()) return null
        val normalized = normalizeText(raw, keepNewlineTab = true)
        if (normalized.isEmpty()) return null
        var text = redactSensitive(normalized)
        if (text.length > maxChars) text = tailAtWordBoundary(text, maxChars)
        return neutralizeTagDelimiters(text).ifEmpty { null }
    }

    fun sanitizeFieldMeta(hint: String?, label: String?): Pair<String?, String?> =
        cleanMeta(hint, 80) to cleanMeta(label, 40)

    fun neutralizeTagDelimiters(text: String): String =
        text.replace('<', '‹')
            .replace('>', '›')
            .replace('\uFF1C', '‹')
            .replace('\uFF1E', '›')

    /** Removes a repeated editor-context suffix from the start of a model answer. Matching is
     * word-based so punctuation and capitalization noise cannot keep an echo, while the word count
     * and length floors keep ordinary short continuations intact. */
    fun stripBeforeCursorEcho(beforeCursor: String?, output: String, originalTranscript: String = ""): String {
        if (beforeCursor.isNullOrBlank() || output.isBlank()) return output
        val normBefore = Normalizer.normalize(beforeCursor, Normalizer.Form.NFC)
        val normOutput = Normalizer.normalize(output, Normalizer.Form.NFC)
        val normTranscript = Normalizer.normalize(originalTranscript, Normalizer.Form.NFC)
        val beforeWords = words(normBefore)
        val outputWords = words(normOutput)
        if (beforeWords.size < 3 || outputWords.size < 3) return output
        val transcriptWords = words(normTranscript).map { it.text }
        val maxCount = minOf(beforeWords.size, outputWords.size)
        for (count in maxCount downTo 3) {
            val suffix = beforeWords.subList(beforeWords.size - count, beforeWords.size)
            if (suffix.last().end - suffix.first().start < 10) continue
            val keys = suffix.map { it.text }
            if (transcriptWords.size >= count && transcriptWords.subList(0, count) == keys) continue
            if (outputWords.subList(0, count).map { it.text } != keys) continue
            var cut = outputWords[count - 1].end
            while (cut < normOutput.length && (normOutput[cut].isWhitespace() || normOutput[cut] in ",.;:!?…)]}\"”’")) cut++
            return normOutput.substring(cut).trimStart()
        }
        return output
    }

    private data class Word(val start: Int, val end: Int, val text: String)

    private fun words(text: String): List<Word> = echoWord.findAll(text).map {
        Word(it.range.first, it.range.last + 1, it.value.lowercase(Locale.ROOT))
    }.toList()

    private fun cleanMeta(raw: String?, maxChars: Int): String? {
        if (raw.isNullOrBlank()) return null
        val collapsed = normalizeText(raw, keepNewlineTab = true).replace(Regex("""[\r\n\t]+"""), " ").trim()
        if (collapsed.isEmpty() || sensitiveFieldMeta.containsMatchIn(collapsed)) return null
        return neutralizeTagDelimiters(collapsed.take(maxChars))
    }

    /** Checks directly for Luhn-valid cards, IBAN, SSN, DNI/NIE, RUT, token patterns, and sensitive
     * key/value pairs, independent of whether the text already contains the literal "[REDACTED]" marker. */
    fun containsSensitive(text: String): Boolean {
        if (text.isEmpty()) return false
        val normalized = foldHomoglyphs(normalizeText(text, keepNewlineTab = true))
        if (containsLuhnCard(normalized)) return true
        if (ibanCandidate.findAll(normalized).any { isValidIban(it.value) }) return true
        if (ssnPattern.containsMatchIn(normalized)) return true
        if (dniNieCandidate.findAll(normalized).any { isValidDniNie(it.value) }) return true
        if (rutCandidate.findAll(normalized).any { isValidChileanRut(it.value) }) return true
        if (tokenPatterns.any { it.containsMatchIn(normalized) }) return true
        if (sensitiveRecoveryLine.containsMatchIn(normalized)) return true
        if (sensitiveBankingValue.containsMatchIn(normalized)) return true
        if (sensitiveValue.containsMatchIn(normalized)) return true
        return sensitiveAmbiguousEs.containsMatchIn(normalized)
    }

    internal fun redactSensitive(text: String): String {
        var out = redactCards(text)
        out = replaceFolded(out, ibanCandidate, ::isValidIban)
        out = replaceFolded(out, ssnPattern)
        out = replaceFolded(out, dniNieCandidate, ::isValidDniNie)
        out = replaceFolded(out, rutCandidate, ::isValidChileanRut)
        for (pattern in tokenPatterns) out = replaceFolded(out, pattern)
        out = replaceFolded(out, sensitiveRecoveryLine)
        out = replaceFolded(out, sensitiveBankingValue)
        out = replaceFolded(out, sensitiveValue)
        return replaceFolded(out, sensitiveAmbiguousEs)
    }

    internal fun isValidIban(raw: String): Boolean {
        val compact = raw.filter { !it.isWhitespace() && it != '-' }.uppercase(Locale.ROOT)
        if (compact.length !in 15..34) return false
        if (!compact[0].isLetter() || !compact[1].isLetter() || !compact[2].isDigit() || !compact[3].isDigit()) return false
        val rearranged = compact.substring(4) + compact.substring(0, 4)
        var mod = 0
        for (c in rearranged) {
            if (c in '0'..'9') {
                mod = (mod * 10 + (c - '0')) % 97
            } else if (c in 'A'..'Z') {
                val value = c - 'A' + 10
                mod = (mod * 100 + value) % 97
            } else {
                return false
            }
        }
        return mod == 1
    }

    internal fun isValidDniNie(raw: String): Boolean {
        val compact = raw.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
        if (compact.length != 9) return false
        val prefix = when (compact[0]) {
            'X' -> '0'
            'Y' -> '1'
            'Z' -> '2'
            in '0'..'9' -> compact[0]
            else -> return false
        }
        val numPart = prefix + compact.substring(1, 8)
        val number = numPart.toIntOrNull() ?: return false
        return compact[8] == DNI_LETTERS[number % 23]
    }

    internal fun isValidChileanRut(raw: String): Boolean {
        val compact = raw.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
        if (compact.length !in 8..9) return false
        val body = compact.dropLast(1)
        val check = compact.last()
        if (!body.all { it in '0'..'9' }) return false
        var sum = 0
        var multiplier = 2
        for (i in body.length - 1 downTo 0) {
            sum += (body[i] - '0') * multiplier
            multiplier = if (multiplier == 7) 2 else multiplier + 1
        }
        val expected = when (val rem = 11 - (sum % 11)) {
            11 -> '0'
            10 -> 'K'
            else -> ('0' + rem)
        }
        return check == expected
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

    private fun isCardSeparator(c: Char): Boolean =
        c.isWhitespace() || c == '\u00A0' || c == '.' || c == '-' || c == '\u2013'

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
            } else if (isCardSeparator(c) && digits.length < 19) {
                var k = j
                while (k < text.length && isCardSeparator(text[k])) k++
                if (k < text.length && text[k].isDigit()) {
                    j = k
                } else {
                    break
                }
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
