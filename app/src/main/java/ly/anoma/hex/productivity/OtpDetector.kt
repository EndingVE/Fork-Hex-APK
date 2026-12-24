package ly.anoma.hex.productivity

import ly.anoma.hex.typing.EmojiLexicon

/**
 * Pure detector for 4-8 digit one-time verification codes (OTPs) in copied text or SMS messages.
 * Rejects obvious years, prices, phone numbers, payment cards, and URLs.
 */
internal object OtpDetector {

    private const val MAX_CUE_SCAN_CHARS = 1000
    private const val MAX_STANDALONE_CHARS = 24

    private val STANDALONE_G_CODE = Regex("""^[Gg]-(\d{4,8})$""")
    private val STANDALONE_DIGITS = Regex("""^\d+(?:[ -]\d+)*$""")

    private val URL_REGEX = Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE)

    private val CUE_REGEX = Regex(
        """\b(?:codigo|verificacion|otp|clave|pin|token|code|security\s+code|verification|confirmacion|autenticacion|2fa|mfa|login|acceso|whatsapp|google|banco)\b""",
    )

    private val CANDIDATE_REGEX = Regex("""(?:[Gg]-)?\d+(?:[ -]\d+)*""")

    private val CURRENCY_PREFIX_REGEX = Regex("""(?:\$|€|£|usd|eur|ves|bs\.?)\s*$""", RegexOption.IGNORE_CASE)
    private val CURRENCY_SUFFIX_REGEX = Regex("""^\s*(?:\$|€|£|usd|eur|ves|bs\b)""", RegexOption.IGNORE_CASE)
    private val COUNTRY_CODE_PREFIX_REGEX = Regex("""\+\d{1,3}\s*$""")
    private val PHONE_PREFIX_REGEX = Regex("""^(?:\+|0(?:412|414|416|424|426|212)[ -])""")
    private val PHONE_WORD_PREFIX_REGEX = Regex("""\b(?:tel|telefono|tlf|phone|cel|celular|ext)\s*[:.]?\s*$""", RegexOption.IGNORE_CASE)

    private data class Candidate(val normalized: String, val priority: Int, val index: Int)

    fun extractOtp(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.length <= MAX_STANDALONE_CHARS) {
            extractStandalone(trimmed)?.let { return it }
        }

        if (trimmed.length > MAX_CUE_SCAN_CHARS) return null
        if (isPureUrl(trimmed)) return null

        val sanitized = URL_REGEX.replace(trimmed, " ")
        val folded = foldLower(sanitized)
        if (!CUE_REGEX.containsMatchIn(folded)) return null

        var best: Candidate? = null
        for (match in CANDIDATE_REGEX.findAll(sanitized)) {
            val raw = match.value
            val start = match.range.first
            val end = match.range.last + 1

            val candidate = validateCandidate(sanitized, raw, start, end) ?: continue
            if (best == null || candidate.priority > best.priority) {
                best = candidate
            }
        }
        return best?.normalized
    }

    private fun extractStandalone(trimmed: String): String? {
        STANDALONE_G_CODE.matchEntire(trimmed)?.let { m ->
            val digits = m.groupValues[1]
            return "G-$digits"
        }
        if (!STANDALONE_DIGITS.matches(trimmed)) return null
        if (PHONE_PREFIX_REGEX.containsMatchIn(trimmed)) return null
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length !in 4..8) return null
        if (isObviousYear(digits)) return null
        return digits
    }

    private fun validateCandidate(text: String, raw: String, start: Int, end: Int): Candidate? {
        val isGoogleCode = raw.length >= 2 && (raw[0] == 'G' || raw[0] == 'g') && raw[1] == '-'
        val digits = if (isGoogleCode) raw.substring(2) else raw.filter { it.isDigit() }
        if (digits.length !in 4..8) return null

        // Boundary checks immediately around the token.
        val prev = if (start > 0) text[start - 1] else ' '
        val prevBefore = if (start > 1) text[start - 2] else ' '
        val next = if (end < text.length) text[end] else ' '

        if (prev.isLetterOrDigit() || next.isLetterOrDigit()) return null
        if (prev == '+' || prev == '/' || (prev == ':' && prevBefore.isDigit()) || prev == '%' || prev == '#' && raw.length == 4) return null
        if (prev == '.' || prev == ',' || prev == '(' && next == ')') return null
        if (next == '/' || next == ':' || next == '%') return null

        // Decimal prices/numbers (e.g., 1234.50 or 1234,50) vs sentence punctuation (482910.)
        if ((next == '.' || next == ',') && end + 1 < text.length && text[end + 1].isDigit()) {
            return null
        }

        // Phone prefixes (e.g., +58 412 1234, 0412-1234, "tel: 123456")
        if (!isGoogleCode) {
            if (PHONE_PREFIX_REGEX.containsMatchIn(raw)) return null
            val before = text.substring(maxOf(0, start - 20), start)
            if (before.trimEnd().endsWith("+")) return null
            if (COUNTRY_CODE_PREFIX_REGEX.containsMatchIn(before)) return null
            if (PHONE_WORD_PREFIX_REGEX.containsMatchIn(before)) return null
            if (CURRENCY_PREFIX_REGEX.containsMatchIn(before)) return null
            val after = text.substring(end, minOf(text.length, end + 10))
            if (CURRENCY_SUFFIX_REGEX.containsMatchIn(after)) return null
        }

        val normalized = if (isGoogleCode) "G-$digits" else digits
        val priority = when {
            isGoogleCode -> 4
            digits.length == 6 -> 3
            digits.length in 5..8 -> 2
            else -> 1
        }
        return Candidate(normalized = normalized, priority = priority, index = start)
    }

    private fun isObviousYear(digits: String): Boolean {
        if (digits.length != 4) return false
        val year = digits.toIntOrNull() ?: return false
        return year in 1900..2099
    }

    private fun isPureUrl(trimmed: String): Boolean {
        if (trimmed.any { it.isWhitespace() }) return false
        val lower = trimmed.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("www.") ||
            "://" in lower
    }

    private fun foldLower(raw: String): String {
        return EmojiLexicon.foldAscii(raw) ?: raw.lowercase()
    }
}
