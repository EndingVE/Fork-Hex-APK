package ly.anoma.hex.speech

import java.text.Normalizer
import java.util.Locale

/** Privacy and prompt-injection guardrails for editor context. Pure JVM so every rule is unit-testable. */
internal object EditorContextSanitizer {
    private val controlCharsKeepNewlineTab = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F-\u009F]""")
    private val controlCharsAll = Regex("""[\u0000-\u001F\u007F-\u009F]""")
    private val tokenPatterns = listOf(
        Regex("sk-[A-Za-z0-9_-]{12,}"),
        Regex("sk_(?:live|test)_[A-Za-z0-9]{12,}"),
        Regex("gh[psur]_[A-Za-z0-9]{20,}"),
        Regex("(?:gho|github_pat)_[A-Za-z0-9_]{20,}"),
        Regex("glpat-[A-Za-z0-9_-]{12,}"),
        Regex("npm_[A-Za-z0-9]{20,}"),
        Regex("hf_[A-Za-z0-9]{20,}"),
        Regex("AIza[0-9A-Za-z_-]{30,}"),
        Regex("(?:AKIA|ASIA)[0-9A-Z]{16}"),
        Regex("xox[baprsedc]-[A-Za-z0-9-]{10,}"),
        Regex("xapp-[A-Za-z0-9-]{10,}"),
        Regex("whsec_[A-Za-z0-9_-]{12,}"),
        Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s/@]+@[^\s/]+"""),
        Regex("""(?i)\bdata:[a-z0-9.+/-]+;base64,\s*[A-Za-z0-9+/=]{12,}"""),
        // JWE (5 dot-separated parts) before JWT (2-3 parts).
        Regex("""eyJ[A-Za-z0-9_=-]{8,}\.[A-Za-z0-9_=-]*\.[A-Za-z0-9_=-]+\.[A-Za-z0-9_=-]+\.[A-Za-z0-9_=-]+"""),
        Regex("""eyJ[A-Za-z0-9_=-]{10,}\.[A-Za-z0-9_=-]{10,}(?:\.[A-Za-z0-9_=-]+)?"""),
        Regex("rk_(?:live|test)_[A-Za-z0-9]{12,}"),
        Regex("""SG\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,}"""),
        Regex("""(?i)\bssn\s*[:=\-]?\s*\d{3}[\s-]\d{2}[\s-]\d{4}\b"""),
        Regex("(?is)-----BEGIN [A-Z0-9 -]*PRIVATE KEY(?: BLOCK)?-----[\\s\\S]*?(?:-----END [A-Z0-9 -]*PRIVATE KEY(?: BLOCK)?-----|$)"),
        Regex("""(?i)\b(?:Set-)?Cookie\s*:\s*(?:[^=\r\n;,\s]+\s*=[^\r\n]*|(?:PHPSESSID|JSESSIONID|SESSIONID|SID|CSRF|XSRF|__Host-|__Secure-|auth|session|token)(?:\b|_)[^\r\n]*)"""),
        Regex("""(?i)\bAuthorization\s*:\s*(?!(?:approved|denied|rejected|pending|required|needed|failed|succeeded|granted|revoked|expired|valid|invalid|optional|enabled|disabled|none|ok|yes|no)\b[ \t\u00A0]*(?:[\r\n]|$))(?:[A-Za-z][A-Za-z0-9_-]*[ \t\u00A0]+\S{6,}[^\r\n]*|\S{8,}[^\r\n]*)"""),
        Regex("""(?i)\bx-api-key\s*:[^\r\n]*"""),
        Regex("""(?i)\bBearer[ \t\u00A0]+(?!(?:of|to|the|for|in|is|are|was|were|good|bad|news|bond|bonds|shares?|checks?|cheques?|instrument)\b)[A-Za-z0-9\-._~+/=]{8,}"""),
        Regex("""(?i)\bBasic[ \t\u00A0]+(?!(?:instructions?|principles?|concepts?|rules?|steps?|guide|guides|training|knowledge|information|details?|settings?|options?|features?|syntax|usage|examples?|questions?|answers?|overview|summary|support|access|plan|plans|tier|tiers|account|version|model|level|skills?|needs?|requirements?|english|spanish|programming|coding|security|privacy|authentication|authorization|understanding|functionality|education|structure|architecture|components?|operations?|functions?|commands?|workflow|tutorial|documentation|mathematics|statistics|economics|chemistry|physics|biology)\b)[A-Za-z0-9+/=]{8,}(?![A-Za-z0-9+/=])"""),
    )
    private val ibanCandidate = Regex(
        """\b[A-Za-z]{2}\d{2}[ \u00A0\-\u2013][A-Za-z0-9]{4}(?:[ \u00A0\-\u2013](?=[A-Za-z0-9]*\d)[A-Za-z0-9]{4}){1,6}(?:[ \u00A0\-\u2013](?=[A-Za-z0-9]*\d)[A-Za-z0-9]{1,4})?\b|\b[A-Za-z]{2}\d{2}[A-Za-z0-9]{11,30}\b"""
    )
    private val ssnPattern = Regex("""\b\d{3}-\d{2}-\d{4}\b""")
    private val dniNieCandidate = Regex("""(?i)\b(?:[XYZ]\.?(?:\d\.?){6}\d|\d{1,2}\.?\d{3}\.?\d{3})[-\s]?[TRWAGMYFPDXBNJZSQVHLCKE]\b""")
    private val rutCandidate = Regex("""(?i)\b(?:\d{1,2}\.?\d{3}\.?\d{3}|\d{7,8})-[\dK]\b""")
    private val sensitiveRecoveryLine = Regex(
        """(?iu)(?:\b(?:seed|mnemonic|passphrase|recovery)(?:[ \t\u00A0]+(?:backup[ \t\u00A0]+)?(?:phrases?|words?|keys?|codes?))?[ \t\u00A0]*[:=][ \t\u00A0]*\S[^\r\n]*|\b(?:(?:seed|mnemonic)[ \t\u00A0]+(?:phrases?|words?)|recovery[ \t\u00A0]+(?:backup[ \t\u00A0]+)?(?:phrases?|codes?|keys?|words?)|frase[ \t\u00A0]+semilla|c[oó]digo[ \t\u00A0]+de[ \t\u00A0]+recuperaci[oó]n)\b(?:[ \t\u00A0]+(?:is|es))?[ \t\u00A0]+\S[^\r\n]*|\brecovery[ \t\u00A0]+code[A-Za-z0-9_-]*\d[^\r\n]*|\brecovery[ \t\u00A0]+\d{4,}\b|\b(?:seed|mnemonic|passphrase)\b(?:[ \t\u00A0]+(?:is|es))?[ \t\u00A0]+(?!(?:funding|round|stage|money|capital|investor|investors|investment|startup|startups|plant|plants|oil|oils|data|file|files|database|table|value|values|generator|number|device|trick|rule|technique|memory|aid|system)\b)(?:(?:\d+[.)][ \t\u00A0]*)?[\p{L}\p{N}]{2,}(?:[ \t\u00A0,]+(?:\d+[.)][ \t\u00A0]*)?[\p{L}\p{N}]{2,})+[^\r\n]*|(?=\S*\d)\S{4,}|\S{8,})|\bmnemonic\b(?:[ \t\u00A0]+(?:is|es))?[ \t\u00A0]+(?!(?:funding|round|stage|money|capital|investor|investors|investment|startup|startups|plant|plants|oil|oils|data|file|files|database|table|value|values|generator|number|device|trick|rule|technique|memory|aid|system)\b)[\p{L}\p{N}]{4,})"""
    )
    private val sensitiveBankingValue = Regex(
        """(?iu)(?:\biban\b\s*(?:[:=]\s*\S+|(?:\s+(?:es|is))?\s+[A-Za-z]{2}\d{2}(?:(?:[ \u00A0\-\u2013]+[A-Za-z0-9]{4}(?=[ \u00A0\-\u2013]+[A-Za-z0-9]*\d))?(?:[ \u00A0\-\u2013]+(?=[A-Za-z0-9]*\d)[A-Za-z0-9]{1,4})+|[A-Za-z0-9]{4,}))|\bssn\b\s*(?:[:=]\s*\S+|(?:\s+(?:es|is))?\s+\d[\d-]{3,}\b)|\brouting\b(?:\s+(?:number|no\.?|#))?\s*[:=\-]?\s*\d{4,}\b|\bswift\b(?:(?:/bic|\s+code)?\s*[:=]\s*[A-Za-z0-9]{6,11}\b|\s+(?-i:[A-Z]{6}[A-Z0-9]{2}(?:[A-Z0-9]{3})?)\b))"""
    )
    private val sensitiveValue = Regex(
        """(?iu)(?:\b(?:otp|pin|nip|totp|2fa|mfa|cvv|cvc|ccv|one[- ]time(?:\s+(?:code|password|pin))?|api[- ]?key|password|contrase[nñ]a|secret(?:\s+key)?|passcode)\b\s*[:=]\s*(?:\d(?:[\s-]?\d){3,7}|\S+)|\b(?:otp|pin|nip|totp|2fa|mfa|cvv|cvc|ccv|one[- ]time(?:\s+(?:code|password|pin))?|api[- ]?key|password|contrase[nñ]a|secret(?:\s+key)?|passcode)\b(?:\s+(?:es|is))?\s+(?:\d(?:[\s-]?\d){2,7}\b|(?=\S*\d)[A-Za-z0-9_.\-+/=!@#$%^&*]{4,})|\b(?:password|contrase[nñ]a|passcode|api[- ]?key)\b(?:\s+(?:es|is))?\s+(?:(?-i:[A-Z][a-z]+[A-Z][A-Za-z0-9]*|[a-z]+[A-Z][A-Za-z0-9]*)|(?=\S*[!@#$%^&*_+=])\S{6,})|\b(?:password|contrase[nñ]a|passcode|api[- ]?key|secret(?:[ \t\u00A0]+key)?)\b(?:[!:=][ \t\u00A0]*|[ \t\u00A0]+)(?:(?:es|is)[ \t\u00A0]+)?(?:(?=\S*\d)\S{4,}|(?!(?:manager|managers|reset|policy|policies|field|fields|input|screen|prompt|page|form|change|changed|update|updated|forgot|forgotten|recovery|strength|length|rules?|requirements?|docs?|documentation|guide|recipe|recipes|sauce|ingredient|ingredients|garden|menu|project|mission|meeting|message|agent|service|santa|weapon|ballot|admirer|keeper|society|olvidada|olvidado|incorrecta|incorrecto|inv[aá]lida|inv[aá]lido|segura|seguro|fuerte|d[eé]bil|actual|nueva|nuevo|vieja|anterior|temporal|del|de|la|el|los|las|un|una|para|por|con|sin|en|es|is|of|for|the|to|in|and|or|not|too|very|my|your|mi|tu|su|that|this|here|there|check|checks|valid|invalid|expired|missing|required|needed|empty|blank|wrong|error|errors|failed|store|storage|vault|app|tool|header|headers|param|params|prefix|prefixes|format|limit|limits|rotation|leak|leaks|scanner|detector|filter)\b(?![\p{L}\p{N}_]))\S{6,}))"""
    )
    private val sensitiveAmbiguousEs = Regex(
        """(?iu)(?:\bclave\b[ \t\u00A0]*[:=][ \t\u00A0]*\S{4,}|\bclave[ \t\u00A0]+(?:(?:es|is)[ \t\u00A0]+)?(?:\d(?:[\s-]?\d){3,7}\b|(?=\S*(?:\d|[!@#$%^&*+=]))\S{4,})|\bclave[ \t\u00A0]+(?:es|is)[ \t\u00A0]+(?:(?-i:[A-Z][a-z]+[A-Z]\S*)|\S*[!@#$%^&*+=]\S*)|\b(?:mi|tu|su)[ \t\u00A0]+clave[ \t\u00A0]+(?:es|is)[ \t\u00A0]+(?!(?:el|la|un|una|los|las|de|del|en|para|por|que|no|si|sí|muy|más|tan|ser|estar|tener|hacer|ir|poder|dar|ver|saber|fundamental|principal|importante|necesaria|posible|simple|sencilla|facil|fácil|dificil|difícil|priorizar)\b)[A-Za-z0-9_.\-+/=]{6,}|\bc[oó]digo\b(?![ \t\u00A0]+postal\b)(?:[ \t\u00A0]*[:=][ \t\u00A0]*(?:\d(?:[\s-]?\d){3,7}|(?=\S*\d)[A-Za-z0-9_-]{4,})|(?:[ \t\u00A0]+(?:es|is))?[ \t\u00A0]+(?:\d(?:[\s-]?\d){3,7}\b|(?=\S*\d)(?=\S*[A-Za-z])(?!QR\d{1,4}\b)(?!v\d)[A-Za-z0-9_-]{5,12}\b))|\btoken\b[ \t\u00A0]*[:=][ \t\u00A0]*\S{6,}|\btoken\b[ \t\u00A0]+(?:(?:es|is)[ \t\u00A0]+)?(?:\d(?:[\s-]?\d){3,7}\b|(?=\S*\d)(?!\d+[kKmMgG]\b)[A-Za-z0-9_.\-+/=]{6,}|(?!(?:of|de|del|en|para|limit|limits|system|systems|count|counts|budget|window|bucket|price|prices|value|values|supply|market|holder|holders|length|usage|refresh|expiry|expired|revoked|invalid|missing|header|parser|stream|based|format|string|object|class|model|design|access|session|bearer|appreciation)\b)[A-Za-z0-9_.\-+/=]{10,}))"""
    )
    private val metaCamelSplit1 = Regex("""([a-z\p{Ll}])([A-Z\p{Lu}])""")
    private val metaCamelSplit2 = Regex("""([A-Z\p{Lu}]+)([A-Z\p{Lu}][a-z\p{Ll}])""")
    private val metaLetterDigitSplit = Regex("""([\p{L}])(\d)""")
    private val metaDigitLetterSplit = Regex("""(\d)([\p{L}])""")
    private val sensitiveFieldMeta = Regex(
        """(?iu)(?:\b(?:passwords?|passcodes?|pins?|nips?|otps?|totp|2\s*fa|mfa|iban|seeds?|mnemonics?|passphrases?|recovery|cvv|cvc|ccv|one[- ]time|bearer|api\s*keys?|ssn|routing|swift|auth|backup|respaldo|tokens?|claves?|c[oó]digos?|contrase[nñ]as?|contrasenas?|bank\s*accounts?|security\s*codes?|secrets?|tarjetas?|cards?|codes?|keys?|phrases?|frases?)\b|\bverif\w*)"""
    )
    private val styleUrlOrEmail = Regex("""(?i)(?:https?://\S+|www\.\S+|\S+@\S+)""")
    private val styleDigitRun = Regex("""\d{4,}""")
    private val styleCollapseWhitespace = Regex("""\s+""")
    private val styleInjectionPhrase = Regex(
        """(?i)(?:\bignore\s+(?:all\s+)?previous\b|\bforget\s+(?:all\s+)?previous\b|\bdisregard\b|\bsystem\s*:|\bassistant\s*:|\bdeveloper\s*:|\breveal\b|\bjailbreak\b|\boverride\b|\bbypass\b|\bprompt\b|\bsecrets?\b|\bignora(?:r)?\s+(?:todas\s+)?(?:las\s+)?(?:instrucciones|reglas|lo\s+anterior)\b|\bolvida(?:r)?\s+(?:todas\s+)?(?:las\s+)?(?:instrucciones|reglas|lo\s+anterior)\b|\bdescarta(?:r)?\s+(?:las\s+)?reglas\b|\bsistema\s*:|\basistente\s*:|\brevela(?:r)?\b|\bsalta(?:r)?\s+(?:las\s+)?reglas\b|\bactua\s+como\b|\bfinge\s+ser\b|\bsecretos?\b)"""
    )
    private val echoWord = Regex("""[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)?""")
    private val schemelessUrlPattern = Regex("""^(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}(?::\d{1,5})?(?:/\S*)?$""")
    private val emailPattern = Regex("""^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$""")
    private val unixPathPattern = Regex("""^/(?:[A-Za-z0-9._-]+/)+[A-Za-z0-9._-]+$""")
    private val unixAlphaSegmentPattern = Regex("""^[A-Za-z]{3,}$""")
    private val isoDatePattern = Regex("""^\d{4}-\d{2}-\d{2}(?:[T ]\d{2}:\d{2}(?::\d{2})?(?:Z|[+-]\d{2}:?\d{2})?)?$""")
    private val semverPattern = Regex("""^[vV]?\d+(?:\.\d+){1,3}(?:-[A-Za-z0-9.]+)?(?:\+[A-Za-z0-9.]+)?$""")
    private val numericSeparatedPattern = Regex("""^\d+(?:[.-]\d+)+$""")
    private val ticketPattern = Regex("""^[A-Z]{3,6}-\d{1,5}$""")
    private val singleCaseIdentPattern = Regex("""^[a-z]{2,}(?:[-_][a-z]{2,})*[-_]\d{1,4}(?:\.\d{1,3})?$""")
    private val sensitiveIdentFragment = Regex("""(?:pass|secret|clave|hunter|pwd|admin|pin|otp|key|token|cred|auth|wifi|bank)""")
    private val camelSecretFragment = Regex("""(?i)(?:pass|secret|clave|pwd|pin|otp|admin|wifi|bank|key|cred)""")
    private val camelCodeDigitPattern = Regex(
        """^(?:Http|OAuth|Web|Base|Utf|Sha|Md|Aes|Rsa|Tls|Ssl|Ip|Dns|Ssh|Sql|Xml|Html|Css|Api|Sdk|Cpu|Gpu|S3|Ec2|B64)[0-9]{1,2}[A-Z][a-z]{2,}[A-Za-z]*$""",
    )
    private val productTokenPattern = Regex(
        """^(?:(?:iOS|macOS|iPadOS|watchOS|tvOS|visionOS|Android|Ubuntu|Debian|Fedora|Windows|Linux|JDK|JRE|Java|Kotlin|Python|Node|Ruby|Rust|Swift|Go|Clang|GCC|LLVM|PostgreSQL|Postgres|MySQL|SQLite|MongoDB|Redis|Kafka|Docker|Kubernetes|K8s|Nginx|Apache|GraphQL|TypeScript|React|Next|Vite|Gradle|Maven|MacBook|iPhone|iPad|Galaxy|Pixel|ThinkPad|Surface|Claude|Gemini|Llama|Qwen|DeepSeek|Mistral|Whisper|Orukeet|Cohere|GPT|HexIME)(?:[A-Z]?\d{1,2}(?:\.\d{1,3}){0,2}(?:Pro|Max|Ultra|Mini|Plus|Air|SE|LTS)?|(?:19|20)\d{2}|-\d{1,2}(?:-[A-Za-z][A-Za-z0-9]*)+)|(?:SHA(?:1|224|256|384|512)|MD5)sum)$""",
    )
    private val commonPasswordPrefixPattern = Regex(
        """(?i)^(?:password|passwd|passcode|(?:my|the)?pass(?=\d|[^A-Za-z])|(?:mi|tu|su)?clave(?=\d|[^A-Za-z]|$|(?-i:[A-Z]))|contrase[nñ]a|wifi(?=\d|[^A-Za-z]|$)|bank(?=\d|[^A-Za-z]|$)|banco(?=\d|[^A-Za-z]|$)|secret|admin|qwerty|letmein|welcome)""",
    )
    private const val STRONG_SYMBOLS = "!@#$%^&*+=~?/|\\:;<>"
    private const val DNI_LETTERS = "TRWAGMYFPDXBNJZSQVHLCKE"

    private fun isInvisibleOrBidiCodePoint(cp: Int): Boolean = when (cp) {
        0x00AD,
        0x034F,
        0x061C,
        0x115F, 0x1160,
        0x17B4, 0x17B5,
        0x180E,
        0x2800,
        0x3164,
        0xFEFF,
        0xFFA0,
        -> true
        in 0x200B..0x200F,
        in 0x202A..0x202E,
        in 0x2060..0x206F,
        in 0xFE00..0xFE0F,
        in 0xE0000..0xE007F,
        in 0xE0100..0xE01EF,
        -> true
        else -> false
    }

    internal fun stripInvisibleAndBidi(text: String): String {
        if (text.isEmpty()) return text
        var out: StringBuilder? = null
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val count = Character.charCount(cp)
            if (isInvisibleOrBidiCodePoint(cp)) {
                if (out == null) out = StringBuilder(text.length).append(text, 0, i)
            } else {
                out?.append(text, i, i + count)
            }
            i += count
        }
        return out?.toString() ?: text
    }

    internal fun containsInvisibleOrControl(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val count = Character.charCount(cp)
            if (isInvisibleOrBidiCodePoint(cp)) return true
            if (cp in 0x0000..0x001F || cp in 0x007F..0x009F) return true
            if (cp in 0xD800..0xDFFF) return true // lone UTF-16 surrogate
            i += count
        }
        return false
    }

    private fun normalizeText(text: String, keepNewlineTab: Boolean): String {
        val preStripped = stripInvisibleAndBidi(text)
        val nfkc = Normalizer.normalize(preStripped, Normalizer.Form.NFKC)
        val noInvisible = stripInvisibleAndBidi(nfkc)
        return (if (keepNewlineTab) controlCharsKeepNewlineTab else controlCharsAll).replace(noInvisible, "")
    }

    internal fun normalizeForPrompt(text: String): String = normalizeText(text, keepNewlineTab = true)

    /** 1:1 Cyrillic/Greek lookalike folding used strictly for matching and span locating so
     * legitimate non-Latin text is never rewritten unless it matches a sensitive rule. */
    internal fun foldHomoglyphs(text: String): String {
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
                '\u0455' -> 's' // Cyrillic ѕ
                '\u0405' -> 'S' // Cyrillic Ѕ
                '\u043A' -> 'k' // Cyrillic к
                '\u041A' -> 'K' // Cyrillic К
                '\u0442' -> 't' // Cyrillic т
                '\u0422' -> 'T' // Cyrillic Т
                '\u043C' -> 'm' // Cyrillic м
                '\u041C' -> 'M' // Cyrillic М
                '\u043D' -> 'h' // Cyrillic н
                '\u041D' -> 'H' // Cyrillic Н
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
                '\u03BA' -> 'k' // Greek κ
                '\u039A' -> 'K' // Greek Κ
                '\u0412' -> 'B' // Cyrillic В
                '\u0458' -> 'j' // Cyrillic ј
                '\u0501' -> 'd' // Cyrillic ԁ
                '\u051D' -> 'w' // Cyrillic ԝ
                '\u0392' -> 'B' // Greek Β
                '\u0397' -> 'H' // Greek Η
                '\u039C' -> 'M' // Greek Μ
                '\u039D' -> 'N' // Greek Ν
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

    private fun normalizeMetaForCheck(collapsed: String): String =
        foldHomoglyphs(collapsed)
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(metaCamelSplit1, "$1 $2")
            .replace(metaCamelSplit2, "$1 $2")
            .replace(metaLetterDigitSplit, "$1 $2")
            .replace(metaDigitLetterSplit, "$1 $2")

    private fun cleanMeta(raw: String?, maxChars: Int): String? {
        if (raw.isNullOrBlank()) return null
        val collapsed = normalizeText(raw, keepNewlineTab = true).replace(Regex("""[\r\n\t]+"""), " ").trim()
        if (collapsed.isEmpty() || sensitiveFieldMeta.containsMatchIn(normalizeMetaForCheck(collapsed))) return null
        return neutralizeTagDelimiters(collapsed.take(maxChars))
    }

    private fun hasMixedCaseAndDigit(value: String): Boolean {
        var hasLower = false
        var hasUpper = false
        var hasDigit = false
        for (c in value) {
            when {
                c.isLowerCase() -> hasLower = true
                c.isUpperCase() -> hasUpper = true
                c.isDigit() -> hasDigit = true
            }
            if (hasLower && hasUpper && hasDigit) return true
        }
        return false
    }

    internal fun isPasswordLikeSingleToken(trimmed: String): Boolean {
        if (trimmed.length !in 8..64 || trimmed.any(Char::isWhitespace)) return false
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("www.", ignoreCase = true)
        ) {
            return false
        }
        if ((schemelessUrlPattern.matches(trimmed) && !hasMixedCaseAndDigit(trimmed.substringBefore('/'))) ||
            emailPattern.matches(trimmed) ||
            (unixPathPattern.matches(trimmed) && trimmed.split('/').any { unixAlphaSegmentPattern.matches(it) })
        ) {
            return false
        }
        var hasLower = false
        var hasUpper = false
        var hasDigit = false
        var hasSymbol = false
        var strongSymbolCount = 0
        for (c in trimmed) {
            when {
                c.isLowerCase() -> hasLower = true
                c.isUpperCase() -> hasUpper = true
                c.isDigit() -> hasDigit = true
                !c.isLetterOrDigit() -> {
                    hasSymbol = true
                    if (c in STRONG_SYMBOLS ||
                        Character.getType(c).toByte().let { it == Character.CURRENCY_SYMBOL || it == Character.MATH_SYMBOL }
                    ) {
                        strongSymbolCount++
                    }
                }
            }
        }
        if (commonPasswordPrefixPattern.containsMatchIn(trimmed) &&
            (hasDigit || hasSymbol || (hasUpper && hasLower))
        ) {
            return true
        }
        if (isoDatePattern.matches(trimmed) ||
            semverPattern.matches(trimmed) ||
            numericSeparatedPattern.matches(trimmed) ||
            ticketPattern.matches(trimmed) ||
            (singleCaseIdentPattern.matches(trimmed) && !sensitiveIdentFragment.containsMatchIn(trimmed)) ||
            (camelCodeDigitPattern.matches(trimmed) && !camelSecretFragment.containsMatchIn(trimmed)) ||
            productTokenPattern.matches(trimmed)
        ) {
            return false
        }
        val classes = (if (hasLower) 1 else 0) + (if (hasUpper) 1 else 0) +
            (if (hasDigit) 1 else 0) + (if (hasSymbol) 1 else 0)
        return (classes >= 3 && hasDigit) ||
            (hasDigit && hasSymbol) ||
            (hasUpper && hasLower && strongSymbolCount >= 2)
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
        val compact = raw.filter { !it.isWhitespace() && it != '-' && it != '\u2013' }.uppercase(Locale.ROOT)
        if (compact.length !in 15..34) return false
        if (compact.count { it.isDigit() } < 6) return false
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
