package ly.anoma.hex.speech

/** Minimal RFC 8259 JSON encoder/parser using pure Kotlin so JVM unit tests run without Android org.json mocks. */
internal object JsonLite {
    private const val MAX_DEPTH = 32

    fun quote(value: String): String {
        val out = StringBuilder(value.length + 16)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u00")
                    out.append(HEX[(ch.code ushr 4) and 0x0F])
                    out.append(HEX[ch.code and 0x0F])
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    fun buildChatRequest(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Double,
        reasoningEffort: String?,
        stream: Boolean = false,
    ): String {
        val safeTemp = if (temperature.isFinite()) temperature else 0.15
        return buildString(systemPrompt.length + userPrompt.length + 160) {
            append("{\"model\":")
            append(quote(model))
            append(",\"messages\":[{\"role\":\"system\",\"content\":")
            append(quote(systemPrompt))
            append("},{\"role\":\"user\",\"content\":")
            append(quote(userPrompt))
            append("}],\"temperature\":")
            append(safeTemp)
            append(",\"max_tokens\":")
            append(maxTokens)
            if (!reasoningEffort.isNullOrBlank()) {
                append(",\"reasoning_effort\":")
                append(quote(reasoningEffort))
            }
            if (stream) append(",\"stream\":true")
            append('}')
        }
    }

    fun parse(input: String, maxNodes: Int = Int.MAX_VALUE): Any? {
        val parser = Parser(input, maxNodes)
        val value = parser.readValue(0)
        parser.skipWhitespace()
        if (!parser.eof()) {
            throw IllegalArgumentException("Unexpected trailing JSON content at index ${parser.pos}")
        }
        return value
    }

    /** Parsed result of one SSE JSON payload, extracted in a single pass. */
    internal data class SseDelta(
        val content: String?,
        val hasActivity: Boolean,
        val finishReason: String? = null,
        val errorMessage: String? = null,
    )

    /** Parses one SSE JSON payload (or `data: {...}` line) in a single pass. Returns null for empty
     * payloads, `[DONE]`, or malformed/non-object JSON; JSON error payloads return [SseDelta.errorMessage]. */
    fun extractDelta(event: String): SseDelta? {
        val payload = event.trim().removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        val root = runCatching { parse(payload) as? Map<*, *> }.getOrNull() ?: return null
        val err = root["error"]
        if (err != null) {
            val message = when (err) {
                is Map<*, *> -> (err["message"] as? String)?.takeIf { it.isNotBlank() }
                is String -> err.takeIf { it.isNotBlank() }
                else -> null
            } ?: "SSE error"
            return SseDelta(content = null, hasActivity = false, finishReason = null, errorMessage = message)
        }
        val choices = root["choices"] as? List<*> ?: return SseDelta(content = null, hasActivity = false)
        val first = choices.firstOrNull() as? Map<*, *> ?: return SseDelta(content = null, hasActivity = false)
        val finishReason = (first["finish_reason"] as? String)?.takeIf { it.isNotBlank() }
        val delta = first["delta"] as? Map<*, *> ?: return SseDelta(content = null, hasActivity = false, finishReason = finishReason)
        val content = extractTextContent(delta["content"])
        val hasActivity = !content.isNullOrEmpty() ||
            !extractTextContent(delta["reasoning_content"]).isNullOrEmpty() ||
            !extractTextContent(delta["reasoning"]).isNullOrEmpty()
        return SseDelta(content = content, hasActivity = hasActivity, finishReason = finishReason)
    }

    /** Extracts one incremental chat completion delta. Accepts either a raw SSE JSON payload or a
     * whole `data: {...}` line; `[DONE]`, heartbeats, and non-text deltas return null. */
    fun extractDeltaContent(event: String): String? = extractDelta(event)?.content

    /** True when an SSE delta contains non-empty assistant content or reasoning tokens. */
    fun hasDeltaActivity(event: String): Boolean = extractDelta(event)?.hasActivity == true

    fun extractChatContent(body: String): String? {
        val root = runCatching { parse(body) as? Map<*, *> }.getOrNull() ?: return null
        val choices = root["choices"] as? List<*> ?: return null
        val first = choices.firstOrNull() as? Map<*, *> ?: return null
        val message = first["message"] as? Map<*, *> ?: return null
        return extractTextContent(message["content"])
    }

    private fun extractTextContent(content: Any?): String? = when (content) {
        is String -> content
        is List<*> -> {
            val sb = StringBuilder()
            var sawText = false
            for (part in content) {
                val map = part as? Map<*, *> ?: continue
                val type = map["type"] as? String
                if (type != null && type != "text") continue
                val text = map["text"] as? String ?: continue
                sb.append(text)
                sawText = true
            }
            if (sawText) sb.toString() else null
        }
        else -> null
    }

    fun extractModelIds(body: String): List<String> {
        val root = runCatching { parse(body) as? Map<*, *> }.getOrNull() ?: return emptyList()
        val data = root["data"] as? List<*> ?: return emptyList()
        return data.mapNotNull { item -> (item as? Map<*, *>)?.get("id") as? String }
    }

    fun extractErrorMessage(body: String): String? {
        val root = runCatching { parse(body) as? Map<*, *> }.getOrNull() ?: return null
        val err = root["error"]
        if (err is Map<*, *>) {
            val msg = err["message"] as? String
            if (!msg.isNullOrBlank()) return msg
        } else if (err is String && err.isNotBlank()) {
            return err
        }
        return (root["message"] as? String)?.takeIf { it.isNotBlank() }
    }

    private const val HEX = "0123456789abcdef"

    private class Parser(private val s: String, private val maxNodes: Int) {
        var pos = 0
        private var nodes = 0

        private fun countNode() {
            nodes++
            if (nodes > maxNodes) {
                throw IllegalArgumentException("JSON node count exceeds $maxNodes")
            }
        }

        fun eof(): Boolean = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun readValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON nesting exceeds $MAX_DEPTH")
            skipWhitespace()
            if (eof()) throw IllegalArgumentException("Unexpected end of JSON at index $pos")
            countNode()
            return when (val c = s[pos]) {
                '{' -> readObject(depth)
                '[' -> readArray(depth)
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected character '$c' at index $pos")
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            pos++ // '{'
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (!eof() && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (eof() || s[pos] != '"') {
                    throw IllegalArgumentException("Expected object key at index $pos")
                }
                val key = readString()
                skipWhitespace()
                if (eof() || s[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' after object key at index $pos")
                }
                pos++
                val value = readValue(depth + 1)
                map[key] = value
                skipWhitespace()
                if (eof()) throw IllegalArgumentException("Unterminated JSON object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            pos++ // '['
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (!eof() && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth + 1))
                skipWhitespace()
                if (eof()) throw IllegalArgumentException("Unterminated JSON array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun readString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape sequence")
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val unit = readUnicodeEscape()
                                val ch = unit.toChar()
                                when {
                                    Character.isHighSurrogate(ch) -> {
                                        if (pos + 2 > s.length || s[pos] != '\\' || s[pos + 1] != 'u') {
                                            throw IllegalArgumentException("Unpaired high surrogate at index $pos")
                                        }
                                        pos += 2
                                        val low = readUnicodeEscape().toChar()
                                        if (!Character.isLowSurrogate(low)) {
                                            throw IllegalArgumentException("Invalid low surrogate after high surrogate at index $pos")
                                        }
                                        sb.append(ch)
                                        sb.append(low)
                                    }
                                    Character.isLowSurrogate(ch) -> {
                                        throw IllegalArgumentException("Unpaired low surrogate at index $pos")
                                    }
                                    else -> sb.append(ch)
                                }
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc' at index ${pos - 1}")
                        }
                    }
                    c.code < 0x20 -> throw IllegalArgumentException("Unescaped control char in JSON string at index ${pos - 1}")
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun readUnicodeEscape(): Int {
            if (pos + 4 > s.length) throw IllegalArgumentException("Incomplete \\u escape at index $pos")
            var code = 0
            for (i in 0 until 4) {
                val digit = Character.digit(s[pos + i], 16)
                if (digit < 0) throw IllegalArgumentException("Invalid hex escape at index ${pos + i}")
                code = (code shl 4) or digit
            }
            pos += 4
            return code
        }

        private fun <T> readLiteral(literal: String, value: T): T {
            if (!s.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at index $pos")
            }
            pos += literal.length
            return value
        }

        private fun readNumber(): Double {
            val start = pos
            if (s[pos] == '-') pos++
            if (eof()) throw IllegalArgumentException("Invalid number at index $start")
            if (s[pos] == '0') {
                pos++
            } else if (s[pos] in '1'..'9') {
                while (!eof() && s[pos] in '0'..'9') pos++
            } else {
                throw IllegalArgumentException("Invalid number at index $start")
            }
            if (!eof() && s[pos] == '.') {
                pos++
                if (eof() || s[pos] !in '0'..'9') throw IllegalArgumentException("Invalid fraction at index $pos")
                while (!eof() && s[pos] in '0'..'9') pos++
            }
            if (!eof() && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (!eof() && (s[pos] == '+' || s[pos] == '-')) pos++
                if (eof() || s[pos] !in '0'..'9') throw IllegalArgumentException("Invalid exponent at index $pos")
                while (!eof() && s[pos] in '0'..'9') pos++
            }
            val num = s.substring(start, pos).toDoubleOrNull()
                ?: throw IllegalArgumentException("Out-of-range number at index $start")
            if (!num.isFinite()) throw IllegalArgumentException("Non-finite number at index $start")
            return num
        }
    }
}
