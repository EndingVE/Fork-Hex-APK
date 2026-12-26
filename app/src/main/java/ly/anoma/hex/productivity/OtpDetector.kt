package ly.anoma.hex.productivity

import ly.anoma.hex.typing.EmojiLexicon

/**
 * Pure detector for 4-8 digit one-time verification codes (OTPs) in copied text or SMS messages.
 * Rejects obvious years, prices, phone numbers, payment cards, and URLs.
 */
internal object OtpDetector {

    private const val MAX_CUE_SCAN_CHARS = 1000
    private const val MAX_STANDALONE_CHARS = 24
    private const val CUE_PROXIMITY_CHARS = 25

    private val STANDALONE_G_CODE = Regex("""^[Gg]-(\d{4,8})$""")
    private val STANDALONE_DIGITS = Regex("""^\d+(?:[ -]\d+)*$""")

    private val URL_REGEX = Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE)

    private val CUE_REGEX = Regex(
        """\b(?:codigo|verificacion|otp|clave|pin|token|code|security\s+code|verification|confirmacion|autenticacion|2fa|mfa|login|acceso|whatsapp|google|banco|passcode|one[- ]time|contrasena\s+temporal|sms|seguridad)\b""",
    )
    private val STRONG_CUE_REGEX = Regex(
        """\b(?:codigo|verificacion|otp|clave|pin|token|code|security\s+code|verification|confirmacion|autenticacion|2fa|mfa|login|acceso|passcode|one[- ]time|contrasena\s+temporal|seguridad)\b""",
    )
    private val POSTAL_PREFIX_REGEX = Regex(
        """\b(?:c\.?p\.?|zip(?:\s+code)?|postal(?:\s+code)?|codigo\s+postal)(?:\s+(?:es|is))?\s*[:.]?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_OTP_HASH_PREFIX_REGEX = Regex(
        """\b(?:color|hex|ticket|order|orden|factura|ref|shipping|envio)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val CANDIDATE_REGEX = Regex("""(?:[Gg]-)?\d+(?:[ -]\d+)*""")
    private val ALPHANUM_CANDIDATE_REGEX = Regex("""\b[A-Za-z0-9]{6,8}\b""")

    private val CURRENCY_PREFIX_REGEX = Regex("""(?:\$|€|£|usd|eur|ves|bs\.?)\s*$""", RegexOption.IGNORE_CASE)
    private val CURRENCY_SUFFIX_REGEX = Regex("""^\s*(?:\$|€|£|usd|eur|ves|bs\b)""", RegexOption.IGNORE_CASE)
    private val COUNTRY_CODE_PREFIX_REGEX = Regex("""\+\d{1,3}(?:[ -]\d{1,3})?\s*$""")
    private val AREA_CODE_PREFIX_REGEX = Regex("""\(\d{2,4}\)\s*$""")
    private val PHONE_PREFIX_REGEX = Regex(
        """^(?:\+|0(?:412|414|416|424|426|212|1[5-7]\d|30|40|89)[ -.]|\(\d{2,4}\)[ -.]?)"""
    )
    private val GROUPED_PHONE_REGEX = Regex("""^(?:\d{2,4}[ -.]){2}\d{3,4}$""")
    private val PHONE_WORD_PREFIX_REGEX = Regex(
        """\b(?:tel|telefono|tlf|phone|cel|celular|movil|mobile|call|llama|llamada|ext)\s*[:.]?\s*$""",
        RegexOption.IGNORE_CASE,
    )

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
        val cueMatches = CUE_REGEX.findAll(folded).toList()
        if (cueMatches.isEmpty()) return null
        val strongCueMatches = STRONG_CUE_REGEX.findAll(folded).toList()

        var best: Candidate? = null
        for (match in CANDIDATE_REGEX.findAll(sanitized)) {
            val raw = match.value
            val start = match.range.first
            val end = match.range.last + 1

            val candidate = validateCandidate(sanitized, folded, raw, start, end, cueMatches, strongCueMatches) ?: continue
            if (best == null || candidate.priority > best.priority) {
                best = candidate
            }
        }
        return best?.normalized
    }

    /**
     * Detects 6-8 character mixed alphanumeric one-time codes (must contain both letters and digits)
     * adjacent to a strong OTP cue. Intended for [ClipboardStore] pin-refusal without altering numeric
     * OTP chip behavior in [extractOtp].
     */
    fun detectAlphanumericOtp(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CUE_SCAN_CHARS) return null
        if (isPureUrl(trimmed)) return null

        val sanitized = URL_REGEX.replace(trimmed, " ")
        val folded = foldLower(sanitized)
        val strongCues = STRONG_CUE_REGEX.findAll(folded).toList()
        if (strongCues.isEmpty()) return null

        for (match in ALPHANUM_CANDIDATE_REGEX.findAll(sanitized)) {
            val token = match.value
            if (token.none { it.isLetter() } || token.none { it.isDigit() }) continue
            val start = match.range.first
            val end = match.range.last + 1
            val prev = if (start > 0) sanitized[start - 1] else ' '
            val next = if (end < sanitized.length) sanitized[end] else ' '
            if (prev == '#' || prev == '/' || prev == '@' || next == '@' || next == '/') continue
            if (isNearCue(strongCues, start, end, maxDist = 30)) {
                return token
            }
        }
        return null
    }

    private fun extractStandalone(trimmed: String): String? {
        STANDALONE_G_CODE.matchEntire(trimmed)?.let { m ->
            val digits = m.groupValues[1]
            return "G-$digits"
        }
        if (!STANDALONE_DIGITS.matches(trimmed)) return null
        if (PHONE_PREFIX_REGEX.containsMatchIn(trimmed)) return null
        if (GROUPED_PHONE_REGEX.matches(trimmed)) return null
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length !in 4..8) return null
        if (digits.length == 5) return null
        if (isObviousYear(digits)) return null
        return digits
    }

    private fun validateCandidate(
        text: String,
        folded: String,
        raw: String,
        start: Int,
        end: Int,
        cueMatches: List<MatchResult>,
        strongCueMatches: List<MatchResult>,
    ): Candidate? {
        val isGoogleCode = raw.length >= 2 && (raw[0] == 'G' || raw[0] == 'g') && raw[1] == '-'
        val digits = if (isGoogleCode) raw.substring(2) else raw.filter { it.isDigit() }
        if (digits.length !in 4..8) return null

        // Boundary checks immediately around the token.
        val prev = if (start > 0) text[start - 1] else ' '
        val prevBefore = if (start > 1) text[start - 2] else ' '
        val next = if (end < text.length) text[end] else ' '

        if (prev.isLetterOrDigit() || next.isLetterOrDigit()) return null
        if (prev == '+' || prev == '/' || (prev == ':' && prevBefore.isDigit()) || prev == '%') return null
        if (prev == '.' || prev == ',' || prev == '(' && next == ')') return null
        if (next == '/' || next == ':' || next == '%') return null

        // Allow #<4-8 digits> only when pure digits and adjacent to a strong OTP cue.
        if (prev == '#') {
            if (!raw.all { it.isDigit() }) return null
            val beforeHash = folded.substring(maxOf(0, start - 16), maxOf(0, start - 1))
            if (NON_OTP_HASH_PREFIX_REGEX.containsMatchIn(beforeHash)) return null
            if (!isNearCue(strongCueMatches, start, end, CUE_PROXIMITY_CHARS)) return null
        }

        // Decimal prices/numbers (e.g., 1234.50 or 1234,50) vs sentence punctuation (482910.)
        if ((next == '.' || next == ',') && end + 1 < text.length && text[end + 1].isDigit()) {
            return null
        }

        // Phone prefixes & postal codes
        if (!isGoogleCode) {
            if (PHONE_PREFIX_REGEX.containsMatchIn(raw)) return null
            if (GROUPED_PHONE_REGEX.matches(raw)) return null
            val before = text.substring(maxOf(0, start - 20), start)
            val foldedBefore = folded.substring(maxOf(0, start - 24), start)
            if (before.trimEnd().endsWith("+")) return null
            if (COUNTRY_CODE_PREFIX_REGEX.containsMatchIn(before)) return null
            if (AREA_CODE_PREFIX_REGEX.containsMatchIn(before)) return null
            if (PHONE_WORD_PREFIX_REGEX.containsMatchIn(before)) return null
            if (CURRENCY_PREFIX_REGEX.containsMatchIn(before)) return null
            val after = text.substring(end, minOf(text.length, end + 10))
            if (CURRENCY_SUFFIX_REGEX.containsMatchIn(after)) return null
            if (digits.length == 5) {
                if (strongCueMatches.isEmpty() || POSTAL_PREFIX_REGEX.containsMatchIn(foldedBefore)) return null
            }
        }

        val normalized = if (isGoogleCode) "G-$digits" else digits
        val nearAfterCue = cueMatches.any { cue ->
            val cueEnd = cue.range.last + 1
            start >= cueEnd && (start - cueEnd) <= CUE_PROXIMITY_CHARS
        }
        val proximityBonus = if (nearAfterCue) 10 else 0
        val lengthPriority = when {
            isGoogleCode -> 4
            digits.length == 6 -> 3
            digits.length in 5..8 -> 2
            else -> 1
        }
        return Candidate(normalized = normalized, priority = proximityBonus + lengthPriority, index = start)
    }

    private fun isNearCue(cues: List<MatchResult>, start: Int, end: Int, maxDist: Int): Boolean =
        cues.any { cue ->
            val cueStart = cue.range.first
            val cueEnd = cue.range.last + 1
            (start >= cueEnd && (start - cueEnd) <= maxDist) ||
                (cueStart >= end && (cueStart - end) <= maxDist)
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
