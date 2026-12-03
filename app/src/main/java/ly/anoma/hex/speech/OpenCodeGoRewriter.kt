package ly.anoma.hex.speech

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal object AiConfig {
    const val BASE_URL = "https://opencode.ai/zen/go/v1"
    const val DEFAULT_MODEL = "deepseek-v4.1-flash"
    val CURATED_MODELS = listOf(
        "deepseek-v4.1-flash",
        "deepseek-v4-pro",
        "glm-5.2",
        "kimi-k2.6",
        "mimo-v2.5-pro",
    )
    const val CONNECT_TIMEOUT_MS = 2_000
    const val READ_TIMEOUT_MS = 4_500
    const val TOTAL_BUDGET_MS = 5_500L
    const val TEST_READ_TIMEOUT_MS = 8_000
    const val MAX_RESPONSE_BYTES = 64 * 1024
    const val MAX_MODELS_RESPONSE_BYTES = 256 * 1024
    const val MIN_WORDS_FOR_AI = 4
    const val RATE_LIMIT_COOLDOWN_MS = 60_000L
    const val MAX_CUSTOM_INSTRUCTIONS = 240
}

/** Coordinates in-flight request cancellation and off-main-thread socket teardown. */
internal class RewriteCancel {
    @Volatile var cancelled = false
        private set
    @Volatile private var conn: HttpURLConnection? = null

    fun attach(c: HttpURLConnection) {
        conn = c
        if (cancelled) {
            conn = null
            disconnectAsync(c)
            throw IOException("Rewrite cancelled")
        }
    }

    fun detach(c: HttpURLConnection) {
        if (conn === c) conn = null
    }

    fun cancel() {
        cancelled = true
        val target = conn
        conn = null
        if (target != null) disconnectAsync(target)
    }

    private fun disconnectAsync(target: HttpURLConnection) {
        disconnectExecutor.execute { runCatching { target.disconnect() } }
    }

    private companion object {
        val disconnectExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Hex rewrite cancel").apply { isDaemon = true }
        }
    }
}

internal interface TranscriptRewriter {
    fun rewrite(transcript: String, options: SpeechOptions, cancel: RewriteCancel): String?
}

internal object RewritePolicy {
    private val whitespace = Regex("\\s+")
    private val thinkBlock = Regex("(?is)<think>.*?</think>")
    private val unclosedThink = Regex("(?is)<think>.*$")
    private val codeFence = Regex("^```[^\\n]*\\n([\\s\\S]*?)\\n?```$")
    private val transcriptTag = Regex("(?is)^<transcript>\\s*([\\s\\S]*?)\\s*</transcript>$")
    private val thousandSep = Regex("(?<=\\d)[.,](?=\\d{3}(?!\\d))")
    private val digitsRegex = Regex("\\d+")

    fun shouldRewrite(raw: String, options: SpeechOptions): Boolean {
        if (!options.aiRewrite || !options.allowCloudRewrite || options.style == Style.Verbatim) return false
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.none(Char::isLetter)) return false
        val words = trimmed.split(whitespace)
        return words.size >= AiConfig.MIN_WORDS_FOR_AI
    }

    fun dynamicMaxTokens(transcript: String): Int {
        val words = transcript.trim().split(whitespace).count { it.isNotEmpty() }
        return (words * 4 + 192).coerceIn(256, 1536)
    }

    fun systemPrompt(options: SpeechOptions): String {
        val languageName = if (options.translate) "English" else options.spoken.label
        val presetRule = when (options.aiPreset) {
            AiPreset.Auto -> "Style: Context-adaptive. Match the target field's tone and formatting. Restructure rambling speech cleanly, use paragraph breaks (\\n\\n) on topic shifts in multiline fields, and avoid unsolicited greetings or sign-offs."
            AiPreset.Structured -> "Style: Clean prose with paragraphs. Turn rambling or fragmented speech into clear, well-paced sentences with a natural tone. Insert blank-line paragraph breaks (\\n\\n) between distinct ideas or topic shifts."
            AiPreset.Checklist -> "Style: Notes & checklist. Format actionable tasks, to-dos, or steps as \"- [ ] \" items, and non-task notes or lists as concise \"- \" bullets. Strip filler cues. Add a short \"Title:\" line only if a title is spoken."
            AiPreset.Message -> "Style: Quick message. Make it crisp, direct, and natural for chat. Remove all filler and fluff. Keep it compact; never add formal greetings or sign-offs unless spoken."
            AiPreset.Email -> "Style: Formal email. Rewrite into clear, polite, well-structured professional prose with logical paragraph breaks (\\n\\n). Do not invent subject lines, greetings, or sign-offs unless the speaker dictates them."
            AiPreset.Prompt -> "Style: AI prompt. Restructure spoken instructions for an LLM or coding agent: state the goal first, then organize requirements, constraints, and steps into concise bullets or short paragraphs. Preserve technical identifiers verbatim."
        }
        val contextHint = when {
            options.aiPreset == AiPreset.Auto -> when (options.editorContext) {
                AiEditorContext.Chat -> " Target field: chat message. Keep it concise, natural, and conversational; single line unless multiple topics need a break."
                AiEditorContext.Email -> " Target field: email. Use clear, polite, well-structured paragraphs (\\n\\n). Only include greeting/sign-off if dictated."
                AiEditorContext.Notes -> " Target field: notes app. Use short paragraphs (\\n\\n), or \"- \" / \"- [ ] \" items only when listing points or tasks."
                AiEditorContext.Prompt -> " Target field: AI prompt. Put the goal first, organize requirements with concise bullets or paragraphs, and keep technical identifiers verbatim."
                AiEditorContext.SingleLine -> " Target field: single-line input. Output one clean line with no line breaks."
                AiEditorContext.General -> when (options.style) {
                    Style.Casual -> " Target field: general text. Keep it concise and conversational."
                    Style.Notes -> " Target field: general text. Organize points cleanly into short lines or \"- \" bullets."
                    else -> " Target field: general text. Use clean prose with paragraph breaks (\\n\\n) on topic shifts."
                }
            }
            options.editorContext == AiEditorContext.SingleLine ->
                " Target field: single-line input. Output one clean line with no line breaks."
            else -> ""
        }
        return buildString {
            append("Clean dictated speech inside <transcript>...</transcript> into paste-ready text. ")
            append("Return ONLY the rewritten text; never answer questions, add labels, quotes, or code fences. ")
            append("Keep the transcript language (").append(languageName).append(") and preserve meaning, negations, names, and numbers verbatim. ")
            append("Strip Spanish/English fillers (eh, este, o sea, pues, digamos, tipo, um, uh, like), false starts, stumbles, and repetitions; on self-corrections, keep only the final intent. ")
            append("Merge choppy fragments into natural sentences and honor spoken layout cues (punto y aparte, new paragraph, bullet). ")
            append(presetRule)
            append(contextHint)
            val vocab = options.vocabulary.map(String::trim).filter(String::isNotEmpty).take(30)
            if (vocab.isNotEmpty()) {
                append(" Preserve these spellings exactly: ").append(vocab.joinToString(", ")).append('.')
            }
            val custom = options.aiInstructions.trim().take(AiConfig.MAX_CUSTOM_INSTRUCTIONS)
            if (custom.isNotEmpty()) {
                append(" Additional user formatting instructions (still return only paste-ready text and preserve every number): ").append(custom)
            }
        }
    }

    fun userPrompt(transcript: String): String = "<transcript>\n$transcript\n</transcript>"

    fun sanitizeOutput(rawOutput: String): String {
        var text = thinkBlock.replace(rawOutput, "")
        text = unclosedThink.replace(text, "").trim()
        codeFence.matchEntire(text)?.let { text = it.groupValues[1].trim() }
        transcriptTag.matchEntire(text)?.let { text = it.groupValues[1].trim() }
        return text.trim()
    }

    fun isValidRewrite(input: String, output: String, preset: AiPreset = AiPreset.Auto): Boolean {
        val trimmed = output.trim()
        if (trimmed.isEmpty()) return false
        val maxAllowed = maxOf(160, (input.length * 2.6).toInt())
        if (trimmed.length > maxAllowed) return false
        if (input.length >= 60 && trimmed.length < maxOf(8, (input.length * 0.15).toInt())) return false
        val listOrdinals = Regex("(?m)(?:^|(?<=\\s|[,;]))[1-9]\\d?[.)](?=\\s)")
        val numberInput = if (preset == AiPreset.Checklist) listOrdinals.replace(input, " ") else input
        val inNums = extractDigitCounts(numberInput)
        val outNums = extractDigitCounts(trimmed)
        if (inNums.isNotEmpty()) {
            val correctionCue = Regex("(?iu)\\b(?:perd[o\\u00f3]n|no\\s+mejor|mejor\\s+dicho|digo|espera|corrijo|sorry|wait|actually|rather|scratch\\s+that|make\\s+that|i\\s+mean)\\b")
            if (correctionCue.containsMatchIn(input)) {
                if (inNums.keys.none { (outNums[it] ?: 0) > 0 }) return false
            } else {
                for ((digits, count) in inNums) {
                    if ((outNums[digits] ?: 0) < count) return false
                }
            }
        }
        return true
    }

    fun filterChatCompatibleModels(ids: List<String>): List<String> =
        ids.map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .filter { id ->
                val lower = id.lowercase(Locale.ROOT)
                !lower.startsWith("minimax") &&
                    !lower.startsWith("claude-") &&
                    !(lower.startsWith("qwen") && lower.endsWith("-max"))
            }

    private fun extractDigitCounts(text: String): Map<String, Int> {
        val normalized = thousandSep.replace(text, "")
        val counts = HashMap<String, Int>()
        for (m in digitsRegex.findAll(normalized)) {
            val v = m.value
            counts[v] = (counts[v] ?: 0) + 1
        }
        return counts
    }
}

internal class OpenCodeGoRewriter(
    private val keyProvider: () -> String?,
    private val baseUrl: String = AiConfig.BASE_URL,
    private val allowLoopbackHttp: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val connectTimeoutMs: Int = AiConfig.CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = AiConfig.READ_TIMEOUT_MS,
    private val totalBudgetMs: Long = AiConfig.TOTAL_BUDGET_MS,
    private val sessionId: String = UUID.randomUUID().toString(),
) : TranscriptRewriter {

    sealed interface ConnectionTestResult {
        data class Ok(val latencyMs: Long, val model: String, val models: List<String>) : ConnectionTestResult
        data class Failure(val message: String) : ConnectionTestResult
    }

    private sealed interface CompletionOutcome {
        data class Ok(val text: String) : CompletionOutcome
        data class Failed(val status: Int, val message: String) : CompletionOutcome
    }

    @Volatile private var rateLimitedUntilMs = 0L
    @Volatile private var authFailedKeyHash: Int? = null
    private val omitReasoningModels = ConcurrentHashMap.newKeySet<String>()

    fun resetCircuit() {
        rateLimitedUntilMs = 0L
        authFailedKeyHash = null
    }

    override fun rewrite(transcript: String, options: SpeechOptions, cancel: RewriteCancel): String? {
        if (cancel.cancelled || !RewritePolicy.shouldRewrite(transcript, options)) return null
        val apiKey = keyProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (authFailedKeyHash == apiKey.hashCode()) return null
        if (clock() < rateLimitedUntilMs) return null

        return when (val result = executeCompletion(
            apiKey = apiKey,
            transcript = transcript,
            options = options,
            cancel = cancel,
            connectMs = connectTimeoutMs,
            readMs = readTimeoutMs,
            budgetMs = totalBudgetMs,
        )) {
            is CompletionOutcome.Ok -> result.text
            is CompletionOutcome.Failed -> null
        }
    }

    fun testConnection(apiKey: String, model: String): ConnectionTestResult {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return ConnectionTestResult.Failure("Enter an API key first.")
        resetCircuit()
        val cleanModel = model.trim().ifEmpty { AiConfig.DEFAULT_MODEL }
        val testOptions = SpeechOptions(
            style = Style.Polished,
            spoken = DictationLanguage.Spanish,
            clean = false,
            translate = false,
            aiRewrite = true,
            aiModel = cleanModel,
        )
        val started = clock()
        val outcome = executeCompletion(
            apiKey = cleanKey,
            transcript = "hola probando conexion uno dos tres",
            options = testOptions,
            cancel = RewriteCancel(),
            connectMs = connectTimeoutMs,
            readMs = maxOf(readTimeoutMs, AiConfig.TEST_READ_TIMEOUT_MS),
            budgetMs = maxOf(totalBudgetMs, AiConfig.TEST_READ_TIMEOUT_MS.toLong() + 2_000L),
        )
        val latency = (clock() - started).coerceAtLeast(1L)
        return when (outcome) {
            is CompletionOutcome.Ok -> {
                val fetched = runCatching { fetchModels(cleanKey) }.getOrDefault(emptyList())
                val merged = (AiConfig.CURATED_MODELS + fetched + listOf(cleanModel)).distinct()
                ConnectionTestResult.Ok(latency, cleanModel, merged)
            }
            is CompletionOutcome.Failed -> {
                ConnectionTestResult.Failure(outcome.message.replace(cleanKey, "***"))
            }
        }
    }

    fun fetchModels(apiKey: String): List<String> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return emptyList()
        val conn = openConnection("/models", minOf(connectTimeoutMs, 3_000), 3_000)
        return try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $cleanKey")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (conn.responseCode != 200) return emptyList()
            val body = readBounded(conn.inputStream, AiConfig.MAX_MODELS_RESPONSE_BYTES).text
            RewritePolicy.filterChatCompatibleModels(JsonLite.extractModelIds(body))
        } finally {
            conn.disconnect()
        }
    }

    private fun executeCompletion(
        apiKey: String,
        transcript: String,
        options: SpeechOptions,
        cancel: RewriteCancel,
        connectMs: Int,
        readMs: Int,
        budgetMs: Long,
    ): CompletionOutcome {
        val model = options.aiModel.trim().ifEmpty { AiConfig.DEFAULT_MODEL }
        val systemPrompt = RewritePolicy.systemPrompt(options)
        val userPrompt = RewritePolicy.userPrompt(transcript)
        val maxTokens = RewritePolicy.dynamicMaxTokens(transcript)
        val deadlineMs = clock() + budgetMs
        var useReasoning = model !in omitReasoningModels

        for (attempt in 0 until 2) {
            if (cancel.cancelled) return CompletionOutcome.Failed(0, "Cancelled")
            val remainingMs = (deadlineMs - clock()).toInt()
            if (remainingMs <= 0) return CompletionOutcome.Failed(0, "Request timed out")

            val payload = JsonLite.buildChatRequest(
                model = model,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = maxTokens,
                temperature = 0.2,
                reasoningEffort = if (useReasoning) "low" else null,
            )

            var conn: HttpURLConnection? = null
            var bodyDrained = false
            try {
                conn = openConnection(
                    "/chat/completions",
                    minOf(connectMs, remainingMs),
                    minOf(readMs, remainingMs),
                )
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty(
                    "x-opencode-session",
                    "$sessionId-${options.aiPreset.name.lowercase(Locale.ROOT)}",
                )
                cancel.attach(conn)

                val requestBytes = payload.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(requestBytes.size)
                conn.outputStream.use { out ->
                    out.write(requestBytes)
                    out.flush()
                }

                if (cancel.cancelled) return CompletionOutcome.Failed(0, "Cancelled")
                val status = conn.responseCode
                val bodyResult = readResponseBody(conn, status)
                bodyDrained = bodyResult.drained
                val body = bodyResult.text

                when (status) {
                    200 -> {
                        val content = JsonLite.extractChatContent(body)
                            ?: return CompletionOutcome.Failed(200, "Empty model response")
                        val cleaned = RewritePolicy.sanitizeOutput(content)
                        if (!RewritePolicy.isValidRewrite(transcript, cleaned, options.aiPreset)) {
                            return CompletionOutcome.Failed(200, "Response failed validation")
                        }
                        return CompletionOutcome.Ok(cleaned)
                    }
                    401, 403 -> {
                        authFailedKeyHash = apiKey.hashCode()
                        return CompletionOutcome.Failed(status, "Invalid API key ($status)")
                    }
                    429 -> {
                        rateLimitedUntilMs = clock() + AiConfig.RATE_LIMIT_COOLDOWN_MS
                        return CompletionOutcome.Failed(429, "Rate limited (429). Try again shortly.")
                    }
                    400 -> {
                        val msg = JsonLite.extractErrorMessage(body).orEmpty()
                        if (attempt == 0 && useReasoning &&
                            msg.contains("reasoning", ignoreCase = true) &&
                            (deadlineMs - clock()) >= 1_500L
                        ) {
                            omitReasoningModels.add(model)
                            useReasoning = false
                            continue
                        }
                        return CompletionOutcome.Failed(400, msg.ifEmpty { "Bad request (400)" })
                    }
                    else -> {
                        val msg = JsonLite.extractErrorMessage(body)
                        return CompletionOutcome.Failed(
                            status,
                            if (msg.isNullOrBlank()) "Server returned HTTP $status" else "HTTP $status: $msg",
                        )
                    }
                }
            } catch (_: Exception) {
                return CompletionOutcome.Failed(0, if (cancel.cancelled) "Cancelled" else "Connection failed or timed out")
            } finally {
                if (conn != null) {
                    cancel.detach(conn)
                    if (!bodyDrained || cancel.cancelled) runCatching { conn.disconnect() }
                }
            }
        }
        return CompletionOutcome.Failed(0, "Request failed")
    }

    private fun openConnection(endpointPath: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val normalizedBase = baseUrl.trimEnd('/')
        val target = URL("$normalizedBase$endpointPath")
        val host = target.host.lowercase(Locale.ROOT)
        val loopback = allowLoopbackHttp && target.protocol == "http" && (host == "127.0.0.1" || host == "localhost")
        val prod = target.protocol == "https" && target.userInfo == null &&
            target.port in listOf(-1, 443) && host == "opencode.ai"
        check(prod || loopback) { "Blocked disallowed OpenCode endpoint" }
        return (target.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = connectMs.coerceAtLeast(100)
            readTimeout = readMs.coerceAtLeast(100)
        }
    }

    private fun readResponseBody(conn: HttpURLConnection, status: Int): ReadResult {
        val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: return ReadResult("", drained = true))
        return readBounded(stream, AiConfig.MAX_RESPONSE_BYTES)
    }

    private data class ReadResult(val text: String, val drained: Boolean)

    private fun readBounded(stream: InputStream, maxBytes: Int): ReadResult {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var remaining = maxBytes
            var drained = false
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) {
                    drained = true
                    break
                }
                out.write(buf, 0, n)
                remaining -= n
            }
            return ReadResult(out.toByteArray().toString(Charsets.UTF_8), drained)
        }
    }

    companion object {
        private const val USER_AGENT = "HexAndroid/1"

        @Volatile private var instance: OpenCodeGoRewriter? = null

        fun shared(context: Context): OpenCodeGoRewriter =
            instance ?: synchronized(this) {
                instance ?: OpenCodeGoRewriter(
                    keyProvider = AndroidApiKeyStore(context.applicationContext)::read
                ).also { instance = it }
            }
    }
}
