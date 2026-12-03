package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OpenCodeGoRewriterTest {
    private data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class StubReply(
        val status: Int,
        val body: String,
        val delayMs: Long = 0L,
    )

    private class LoopbackServer(
        private val handler: (RecordedRequest, Int) -> StubReply,
    ) : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val counter = AtomicInteger(0)
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val firstRequestStarted = CountDownLatch(1)
        val baseUrl: String get() = "http://127.0.0.1:${server.localPort}"

        private val acceptThread = Thread({
            while (!closed.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                Thread({ handleClient(socket) }, "test-http-client").apply { isDaemon = true }.start()
            }
        }, "test-http-accept").apply {
            isDaemon = true
            start()
        }

        private fun handleClient(socket: Socket) {
            socket.use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val headerBytes = readUntilHeadersEnd(input) ?: return
                val headerText = headerBytes.toString(Charsets.US_ASCII)
                val lines = headerText.split("\r\n")
                val reqLine = lines.firstOrNull()?.split(' ') ?: return
                if (reqLine.size < 2) return
                val method = reqLine[0]
                val path = reqLine[1]
                val headers = LinkedHashMap<String, String>()
                for (line in lines.drop(1)) {
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                }
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyBytes = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bodyBytes, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                val req = RecordedRequest(method, path, headers, bodyBytes.copyOf(read).toString(Charsets.UTF_8))
                val idx = counter.incrementAndGet()
                requests.add(req)
                firstRequestStarted.countDown()

                val reply = handler(req, idx)
                if (reply.delayMs > 0L) {
                    var slept = 0L
                    while (slept < reply.delayMs && !closed.get() && !sock.isClosed) {
                        val step = minOf(25L, reply.delayMs - slept)
                        try {
                            Thread.sleep(step)
                        } catch (_: InterruptedException) {
                            break
                        }
                        slept += step
                    }
                }
                if (closed.get() || sock.isClosed) return

                val payload = reply.body.toByteArray(Charsets.UTF_8)
                val statusText = when (reply.status) {
                    200 -> "OK"
                    400 -> "Bad Request"
                    401 -> "Unauthorized"
                    429 -> "Too Many Requests"
                    else -> "Error"
                }
                val responseHeaders = "HTTP/1.1 ${reply.status} $statusText\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${payload.size}\r\n" +
                    "Connection: close\r\n\r\n"
                runCatching {
                    sock.getOutputStream().apply {
                        write(responseHeaders.toByteArray(Charsets.US_ASCII))
                        write(payload)
                        flush()
                    }
                }
            }
        }

        private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b == -1) return null
                out.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> return out.toByteArray()
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (out.size() > 32 * 1024) return null
            }
        }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
            acceptThread.interrupt()
        }
    }

    private fun options(
        style: Style = Style.Polished,
        aiRewrite: Boolean = true,
        allowCloudRewrite: Boolean = true,
        model: String = "deepseek-v4.1-flash",
        aiPreset: AiPreset = AiPreset.Auto,
        editorContext: AiEditorContext = AiEditorContext.General,
    ) = SpeechOptions(
        style = style,
        spoken = DictationLanguage.Spanish,
        clean = false,
        translate = false,
        aiRewrite = aiRewrite,
        aiModel = model,
        allowCloudRewrite = allowCloudRewrite,
        aiPreset = aiPreset,
        editorContext = editorContext,
    )

    @Test fun happyPathSendsExpectedHeadersPayloadAndReturnsStructuredText() {
        LoopbackServer { req, _ ->
            if (req.path == "/chat/completions") {
                StubReply(200, """{"choices":[{"message":{"content":"Hola Carlos, ¿podemos reunirnos mañana a las 3?"}}]}""")
            } else {
                StubReply(404, "{}")
            }
        }.use { server ->
            val rewriter = OpenCodeGoRewriter(
                keyProvider = { "sk-test-1234" },
                baseUrl = server.baseUrl,
                allowLoopbackHttp = true,
                sessionId = "sess-42",
            )
            val result = rewriter.rewrite(
                "hola carlos eh podemos reunirnos mañana a las 3",
                options(),
                RewriteCancel(),
            )
            assertEquals("Hola Carlos, ¿podemos reunirnos mañana a las 3?", result)
            assertEquals(1, server.requests.size)
            val req = server.requests[0]
            assertEquals("POST", req.method)
            assertEquals("/chat/completions", req.path)
            assertEquals("Bearer sk-test-1234", req.headers["authorization"])
            assertEquals("sess-42-auto", req.headers["x-opencode-session"])
            val json = JsonLite.parse(req.body) as Map<*, *>
            assertEquals("deepseek-v4.1-flash", json["model"])
            assertEquals("low", json["reasoning_effort"])
            assertEquals(0.2, json["temperature"] as Double, 1e-9)

            val checklist = rewriter.rewrite(
                "hola carlos eh podemos reunirnos mañana a las 3",
                options(aiPreset = AiPreset.Checklist),
                RewriteCancel(),
            )
            assertEquals("Hola Carlos, ¿podemos reunirnos mañana a las 3?", checklist)
            assertEquals(2, server.requests.size)
            assertEquals("sess-42-checklist", server.requests[1].headers["x-opencode-session"])
        }
    }

    @Test fun stripsThinkBlocksMarkdownFencesAndTranscriptTags() {
        val rawReply = "<think>Analizando el texto...</think>\n```markdown\n<transcript>\nNecesito revisar el contrato hoy.\n</transcript>\n```"
        LoopbackServer { _, _ ->
            StubReply(200, """{"choices":[{"message":{"content":${JsonLite.quote(rawReply)}}}]}""")
        }.use { server ->
            val rewriter = OpenCodeGoRewriter({ "sk-test" }, server.baseUrl, allowLoopbackHttp = true)
            val result = rewriter.rewrite("necesito revisar el contrato hoy por favor", options(), RewriteCancel())
            assertEquals("Necesito revisar el contrato hoy.", result)
        }
    }

    @Test fun retriesWithoutReasoningOnHttp400AndRemembersModel() {
        LoopbackServer { req, idx ->
            val parsed = JsonLite.parse(req.body) as Map<*, *>
            if (idx == 1) {
                assertTrue(parsed.containsKey("reasoning_effort"))
                StubReply(400, """{"error":{"message":"Unsupported parameter: reasoning_effort"}}""")
            } else {
                assertFalse(parsed.containsKey("reasoning_effort"))
                StubReply(200, """{"choices":[{"message":{"content":"Texto ya estructurado."}}]}""")
            }
        }.use { server ->
            val rewriter = OpenCodeGoRewriter({ "sk-test" }, server.baseUrl, allowLoopbackHttp = true)
            val first = rewriter.rewrite("texto para probar el reintento sin reasoning", options(model = "custom-model"), RewriteCancel())
            assertEquals("Texto ya estructurado.", first)
            assertEquals(2, server.requests.size)

            val second = rewriter.rewrite("segunda frase para verificar memoria en modelo", options(model = "custom-model"), RewriteCancel())
            assertEquals("Texto ya estructurado.", second)
            assertEquals(3, server.requests.size)
            val thirdJson = JsonLite.parse(server.requests[2].body) as Map<*, *>
            assertFalse(thirdJson.containsKey("reasoning_effort"))
        }
    }

    @Test fun tripsCooldownCircuitBreakerOn429AndRecoversAfter60Seconds() {
        var now = 10_000L
        LoopbackServer { _, idx ->
            if (idx == 1) StubReply(429, """{"error":{"message":"rate limit"}}""")
            else StubReply(200, """{"choices":[{"message":{"content":"Listo después del cooldown."}}]}""")
        }.use { server ->
            val rewriter = OpenCodeGoRewriter(
                keyProvider = { "sk-test" },
                baseUrl = server.baseUrl,
                allowLoopbackHttp = true,
                clock = { now },
            )
            assertNull(rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
            assertEquals(1, server.requests.size)

            now += 30_000L
            assertNull(rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
            assertEquals("Expected zero network calls during 429 cooldown", 1, server.requests.size)

            now += 30_000L
            assertEquals("Listo después del cooldown.", rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
            assertEquals(2, server.requests.size)
        }
    }

    @Test fun tripsAuthCircuitBreakerOn401UntilKeyChangesOrCircuitResets() {
        var key = "sk-bad-1111"
        LoopbackServer { req, _ ->
            if (req.headers["authorization"] == "Bearer sk-bad-1111") {
                StubReply(401, """{"error":{"message":"Unauthorized"}}""")
            } else {
                StubReply(200, """{"choices":[{"message":{"content":"Autorizado correctamente."}}]}""")
            }
        }.use { server ->
            val rewriter = OpenCodeGoRewriter({ key }, server.baseUrl, allowLoopbackHttp = true)
            assertNull(rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
            assertEquals(1, server.requests.size)

            assertNull(rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
            assertEquals("Same invalid key must not hit server again", 1, server.requests.size)

            key = "sk-good-9999"
            assertEquals("Autorizado correctamente.", rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
            assertEquals(2, server.requests.size)
        }
    }

    @Test fun timeoutFallsBackPromptlyWithinBudget() {
        LoopbackServer { _, _ ->
            StubReply(200, """{"choices":[{"message":{"content":"Tarde"}}]}""", delayMs = 900L)
        }.use { server ->
            val rewriter = OpenCodeGoRewriter(
                keyProvider = { "sk-test" },
                baseUrl = server.baseUrl,
                allowLoopbackHttp = true,
                connectTimeoutMs = 500,
                readTimeoutMs = 150,
                totalBudgetMs = 250L,
            )
            val start = System.currentTimeMillis()
            val result = rewriter.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel())
            val elapsed = System.currentTimeMillis() - start
            assertNull(result)
            assertTrue("Expected fast timeout, took ${elapsed}ms", elapsed < 800L)
        }
    }

    @Test fun cancelAbortsInFlightSlowRequestImmediately() {
        LoopbackServer { _, _ ->
            StubReply(200, """{"choices":[{"message":{"content":"Tarde"}}]}""", delayMs = 2_000L)
        }.use { server ->
            val rewriter = OpenCodeGoRewriter(
                keyProvider = { "sk-test" },
                baseUrl = server.baseUrl,
                allowLoopbackHttp = true,
                connectTimeoutMs = 1_000,
                readTimeoutMs = 3_000,
                totalBudgetMs = 3_500L,
            )
            val cancel = RewriteCancel()
            var result: String? = "sentinel"
            val done = CountDownLatch(1)
            val start = System.currentTimeMillis()
            Thread {
                result = rewriter.rewrite("uno dos tres cuatro cinco", options(), cancel)
                done.countDown()
            }.start()

            assertTrue(server.firstRequestStarted.await(1, TimeUnit.SECONDS))
            cancel.cancel()
            assertTrue("Rewrite worker did not unwind promptly", done.await(1, TimeUnit.SECONDS))
            val elapsed = System.currentTimeMillis() - start
            assertNull(result)
            assertTrue("Expected prompt cancel, took ${elapsed}ms", elapsed < 1_000L)
        }
    }

    @Test fun productionUrlGuardBlocksForeignHostsAndPlainHttp() {
        val foreign = OpenCodeGoRewriter({ "sk-test" }, "https://evil.example.com/v1", allowLoopbackHttp = false)
        assertNull(foreign.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
        assertTrue(foreign.testConnection("sk-test", "deepseek-v4.1-flash") is OpenCodeGoRewriter.ConnectionTestResult.Failure)

        val plainHttp = OpenCodeGoRewriter({ "sk-test" }, "http://opencode.ai/zen/go/v1", allowLoopbackHttp = false)
        assertNull(plainHttp.rewrite("uno dos tres cuatro cinco", options(), RewriteCancel()))
    }

    @Test fun testConnectionReturnsLatencyAndFilteredModelsAndHidesKeyOnFailure() {
        LoopbackServer { req, _ ->
            when (req.path) {
                "/chat/completions" -> StubReply(200, """{"choices":[{"message":{"content":"Hola, probando conexión 1, 2, 3."}}]}""")
                "/models" -> StubReply(
                    200,
                    """{"data":[{"id":"deepseek-v4.1-flash"},{"id":"kimi-k2.7-code"},{"id":"minimax-m3"},{"id":"qwen3.7-max"},{"id":"glm-5.2"}]}""",
                )
                else -> StubReply(404, "{}")
            }
        }.use { server ->
            val rewriter = OpenCodeGoRewriter({ "sk-secret-9999" }, server.baseUrl, allowLoopbackHttp = true)
            val ok = rewriter.testConnection("sk-secret-9999", "deepseek-v4.1-flash")
            assertTrue(ok is OpenCodeGoRewriter.ConnectionTestResult.Ok)
            val success = ok as OpenCodeGoRewriter.ConnectionTestResult.Ok
            assertTrue(success.models.contains("kimi-k2.7-code"))
            assertFalse(success.models.contains("minimax-m3"))
            assertFalse(success.models.contains("qwen3.7-max"))
        }

        LoopbackServer { _, _ ->
            StubReply(401, """{"error":{"message":"Bad key sk-secret-9999"}}""")
        }.use { server ->
            val rewriter = OpenCodeGoRewriter({ "sk-secret-9999" }, server.baseUrl, allowLoopbackHttp = true)
            val fail = rewriter.testConnection("sk-secret-9999", "deepseek-v4.1-flash")
            assertTrue(fail is OpenCodeGoRewriter.ConnectionTestResult.Failure)
            assertFalse((fail as OpenCodeGoRewriter.ConnectionTestResult.Failure).message.contains("sk-secret-9999"))
        }
    }

    @Test fun systemPromptCoversEveryPresetAndStaysCompact() {
        val expected = mapOf(
            AiPreset.Auto to "Style: Context-adaptive. Match the target field's tone and formatting.",
            AiPreset.Structured to "Style: Clean prose with paragraphs. Turn rambling or fragmented speech into clear, well-paced sentences",
            AiPreset.Checklist to "Style: Notes & checklist. Format actionable tasks, to-dos, or steps as \"- [ ] \" items",
            AiPreset.Message to "Style: Quick message. Make it crisp, direct, and natural for chat.",
            AiPreset.Email to "Style: Formal email. Rewrite into clear, polite, well-structured professional prose",
            AiPreset.Prompt to "Style: AI prompt. Restructure spoken instructions for an LLM or coding agent",
        )
        for ((preset, rule) in expected) {
            val prompt = RewritePolicy.systemPrompt(options(aiPreset = preset))
            assertTrue("$preset missing its rule", prompt.contains(rule))
            if (preset in setOf(AiPreset.Auto, AiPreset.Structured, AiPreset.Email)) {
                assertTrue("$preset missing literal paragraph-break notation", prompt.contains("(\\n\\n)"))
            }
            assertTrue("$preset missing base instructions", prompt.startsWith("Clean dictated speech inside <transcript>...</transcript> into paste-ready text."))
            val words = prompt.trim().split(Regex("\\s+")).size
            assertTrue("$preset prompt has $words words, expected at most 140", words <= 140)
            assertFalse(prompt.contains("Preserve these spellings exactly"))
            assertFalse(prompt.contains("Additional user formatting instructions"))
        }
    }

    @Test fun systemPromptAutoUsesEditorContextAndGeneralStyleTieBreakers() {
        assertTrue(RewritePolicy.systemPrompt(options(editorContext = AiEditorContext.Chat))
            .contains(" Target field: chat message. Keep it concise, natural, and conversational"))
        assertTrue(RewritePolicy.systemPrompt(options(editorContext = AiEditorContext.Email))
            .contains(" Target field: email. Use clear, polite, well-structured paragraphs"))
        assertTrue(RewritePolicy.systemPrompt(options(editorContext = AiEditorContext.Notes))
            .contains(" Target field: notes app. Use short paragraphs"))
        assertTrue(RewritePolicy.systemPrompt(options(editorContext = AiEditorContext.Prompt))
            .contains(" Target field: AI prompt. Put the goal first"))
        assertTrue(RewritePolicy.systemPrompt(options(editorContext = AiEditorContext.SingleLine))
            .contains(" Target field: single-line input. Output one clean line with no line breaks."))
        assertTrue(RewritePolicy.systemPrompt(options(style = Style.Casual))
            .contains(" Target field: general text. Keep it concise and conversational."))
        assertTrue(RewritePolicy.systemPrompt(options(style = Style.Notes))
            .contains(" Target field: general text. Organize points cleanly into short lines or \"- \" bullets."))
        assertTrue(RewritePolicy.systemPrompt(options(style = Style.Polished))
            .contains(" Target field: general text. Use clean prose with paragraph breaks"))
    }

    @Test fun systemPromptSingleLineOverridesExplicitPresetButNotOtherContexts() {
        val single = RewritePolicy.systemPrompt(options(aiPreset = AiPreset.Email, editorContext = AiEditorContext.SingleLine))
        assertTrue(single.contains("Style: Formal email."))
        assertTrue(single.contains(" Target field: single-line input. Output one clean line with no line breaks."))

        val chat = RewritePolicy.systemPrompt(options(aiPreset = AiPreset.Email, editorContext = AiEditorContext.Chat))
        assertTrue(chat.contains("Style: Formal email."))
        assertFalse(chat.contains("Target field: chat message"))
    }

    @Test fun rewriteValidationAllowsHeavyCleanupCorrectedNumbersAndChecklistOrdinals() {
        val fillerInput = "eh este o sea pues digamos tipo um uh like eh este o sea pues digamos tipo comprar pan leche huevos y cafe para la cena"
        assertTrue(RewritePolicy.isValidRewrite(fillerInput, "Comprar pan, leche, huevos y café para la cena."))

        assertTrue(RewritePolicy.isValidRewrite(
            "nos vemos el 14, perdón, el 15",
            "Nos vemos el 15.",
        ))
        assertFalse(RewritePolicy.isValidRewrite(
            "nos vemos el 14, perdón, el 15",
            "Nos vemos.",
        ))
        assertFalse(RewritePolicy.isValidRewrite(
            "la cita es el 14 o el 15",
            "La cita es el 15.",
        ))

        assertTrue(RewritePolicy.isValidRewrite(
            "1. Pan, 2. Leche",
            "- [ ] Pan\n- [ ] Leche",
            AiPreset.Checklist,
        ))
        assertFalse(RewritePolicy.isValidRewrite(
            "1. Comprar 5 manzanas",
            "- [ ] Comprar manzanas",
            AiPreset.Checklist,
        ))
    }

    @Test fun rewritePolicyAndSanityGuardsEnforceSafetyRules() {
        assertFalse(RewritePolicy.shouldRewrite("hola mundo", options()))
        assertFalse(RewritePolicy.shouldRewrite("uno dos tres", options()))
        assertTrue(RewritePolicy.shouldRewrite("uno dos tres cuatro", options()))
        assertFalse(RewritePolicy.shouldRewrite("123 456 789 012", options()))
        assertFalse(RewritePolicy.shouldRewrite("uno dos tres cuatro", options(style = Style.Verbatim)))
        assertFalse(RewritePolicy.shouldRewrite("uno dos tres cuatro", options(allowCloudRewrite = false)))

        assertFalse(RewritePolicy.isValidRewrite("tengo 2500 pesos disponibles", "Tengo pesos disponibles."))
        assertTrue(RewritePolicy.isValidRewrite("tengo 2500 pesos disponibles", "Tengo 2.500 pesos disponibles."))
        assertTrue(RewritePolicy.isValidRewrite("punto uno pan punto dos leche", "1. Pan.\n2. Leche."))

        val longInput = "Necesito organizar esta lista de pendientes para el lunes por la mañana sin falta."
        assertFalse(RewritePolicy.isValidRewrite(longInput, longInput.repeat(3)))
        assertFalse(RewritePolicy.isValidRewrite(longInput, "Ok."))
        assertEquals("••••6789", ApiKeyMask.mask("sk-123456789"))
        assertEquals("••••", ApiKeyMask.mask("short"))
    }
}
