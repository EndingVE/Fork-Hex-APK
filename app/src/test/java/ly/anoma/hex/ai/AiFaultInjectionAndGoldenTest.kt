package ly.anoma.hex.ai

import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import ly.anoma.hex.keyboard.KeyboardLetters
import ly.anoma.hex.speech.CompletionOutcome
import ly.anoma.hex.speech.EditorContextSanitizer
import ly.anoma.hex.speech.FallbackReason
import ly.anoma.hex.speech.JsonLite
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.RewriteCancel
import ly.anoma.hex.speech.RewritePolicy
import ly.anoma.hex.typing.ContextWords
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.KeyPoint
import ly.anoma.hex.typing.KeyRect
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.TypingModel
import ly.anoma.hex.typing.TypingWord
import ly.anoma.hex.typing.isValidSpanishEnclitic
import ly.anoma.hex.typing.spanishFixes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiFaultInjectionAndGoldenTest {

    private val immediateExecutor = Executor { it.run() }
    private val immediateMain: (Runnable) -> Unit = { it.run() }

    private fun resolveGoldenSetFile(): File {
        val candidates = listOf(
            File("benchmark/ai/golden_set.json"),
            File("../benchmark/ai/golden_set.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate benchmark/ai/golden_set.json from ${File(".").absolutePath}")
    }

    private fun resolveAssetsDir(): File {
        val candidates = listOf(
            File("src/main/assets/typing"),
            File("app/src/main/assets/typing"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate typing assets directory from ${File(".").absolutePath}")
    }

    private fun resolveReportFile(): File =
        if (File("app").isDirectory) File("app/build/reports/hex-ai-eval.json")
        else File("build/reports/hex-ai-eval.json")

    private fun loadModel(code: String): TypingModel =
        TypingModel.file(File(resolveAssetsDir(), "$code.hextm"), code)

    private fun grid(code: String): KeyGrid {
        val rows = KeyboardLetters.rows(code).take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = 100.0
        val pitchY = 150.0
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) {
                    put(c, KeyPoint((first + i + 0.5) * pitchX, (r + 0.5) * pitchY))
                }
            }
        }
        val space = KeyRect(2.5 * pitchX, 3.1 * pitchY, (columns - 2.5) * pitchX, 3.9 * pitchY)
        return KeyGrid(centres, pitchX, pitchY, space)
    }

    private fun TypingWord.typeSentence(g: KeyGrid, sentence: String): String {
        val out = StringBuilder()
        var current = StringBuilder()
        reset("")
        for (ch in sentence) {
            if (ch == ' ' || TypingWord.endsWord(ch)) {
                if (current.isNotEmpty()) {
                    val fix = finish(ch)
                    if (fix != null) {
                        val base = out.toString().dropLast(fix.original.length)
                        out.setLength(0)
                        out.append(base).append(fix.replacement)
                    }
                    current.setLength(0)
                }
                out.append(ch)
                reset(out.toString())
            } else if (ch.isLetter()) {
                val pt = g.centres[ch.lowercaseChar()]
                if (pt != null) letter(ch.toString(), pt.x, pt.y, g) else explicit(ch.toString())
                out.append(ch)
                current.append(ch)
            } else {
                out.append(ch)
                reset(out.toString())
            }
        }
        return out.toString()
    }

    private fun runLoopbackServer(
        handler: (requestIndex: Int, requestLine: String, headers: Map<String, String>, body: String, out: OutputStream, socket: Socket) -> Unit,
    ): Pair<ServerSocket, () -> Unit> {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 500
        val counter = AtomicInteger(0)
        val running = AtomicBoolean(true)
        val thread = Thread({
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    continue
                }
                val idx = counter.incrementAndGet()
                Thread({
                    socket.use { s ->
                        runCatching {
                            s.soTimeout = 5_000
                            val input = s.getInputStream()
                            val headerBuf = StringBuilder()
                            while (true) {
                                val b = input.read()
                                if (b == -1) return@use
                                headerBuf.append(b.toChar())
                                val len = headerBuf.length
                                if (len >= 4 &&
                                    headerBuf[len - 4] == '\r' && headerBuf[len - 3] == '\n' &&
                                    headerBuf[len - 2] == '\r' && headerBuf[len - 1] == '\n'
                                ) {
                                    break
                                }
                            }
                            val lines = headerBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                            val requestLine = lines.firstOrNull().orEmpty()
                            val headers = LinkedHashMap<String, String>()
                            for (line in lines.drop(1)) {
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                                        line.substring(colon + 1).trim()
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
                            handler(idx, requestLine, headers, String(bodyBytes, 0, read, Charsets.UTF_8), s.getOutputStream(), s)
                        }
                    }
                }, "HexEvalHttpWorker-$idx").apply { isDaemon = true; start() }
            }
        }, "HexEvalHttpServer").apply { isDaemon = true; start() }
        val close: () -> Unit = {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }
        return server to close
    }

    private fun newLoopbackRewriter(
        port: Int,
        firstTokenTimeoutMs: Long = 1_500L,
        readTimeoutMs: Int = 3_000,
        totalBudgetMs: Long = 5_000L,
        apiKey: String = "synthetic-loopback-key-000",
    ) = OpenCodeGoRewriter(
        keyProvider = { apiKey },
        baseUrl = "http://127.0.0.1:$port",
        allowLoopbackHttp = true,
        connectTimeoutMs = 1_500,
        readTimeoutMs = readTimeoutMs,
        totalBudgetMs = totalBudgetMs,
        firstTokenTimeoutMs = firstTokenTimeoutMs,
    )

    private fun writeSseResponse(out: OutputStream, events: List<String>) {
        val body = events.joinToString("") { "$it\r\n" }.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        out.write(headers)
        out.write(body)
        out.flush()
    }

    private fun runSseFaultInjectionMatrix(): List<String> {
        val failures = mutableListOf<String>()
        fun checkCase(name: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                failures.add("sse:$name: ${t.message ?: t::class.simpleName}")
            }
        }

        // 1. 200 OK text/event-stream silent hang > firstTokenMs -> fast Timeout
        checkCase("silent_hang_first_token_timeout") {
            val release = CountDownLatch(1)
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                release.await(5, TimeUnit.SECONDS)
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort, firstTokenTimeoutMs = 250L, readTimeoutMs = 4_000, totalBudgetMs = 4_500L)
                val startNs = System.nanoTime()
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 4_500L, readMs = 4_000, firstTokenMs = 250L, stream = true)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertTrue("Expected Failed(Timeout), got $outcome", outcome is CompletionOutcome.Failed && outcome.reason == FallbackReason.Timeout)
                assertTrue("Expected fast timeout (< 2000ms), took ${elapsedMs}ms", elapsedMs < 2_000L)
            } finally {
                release.countDown()
                close()
            }
        }

        // 2. event: error mid-stream
        checkCase("event_error_mid_stream") {
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                writeSseResponse(
                    out,
                    listOf(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"hola \"}}]}\r\n",
                        "event: error\r\ndata: {\"error\":{\"message\":\"upstream failure\"}}\r\n",
                    ),
                )
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected InvalidResponse, got $outcome", outcome is CompletionOutcome.Failed && outcome.reason == FallbackReason.InvalidResponse)
                assertTrue("Expected error message 'upstream failure', got $outcome", (outcome as CompletionOutcome.Failed).message.contains("upstream failure"))
            } finally {
                close()
            }
        }

        // 3. data: {"error":...}
        checkCase("data_json_error") {
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                writeSseResponse(
                    out,
                    listOf("data: {\"error\":{\"message\":\"model overloaded\"}}\r\n"),
                )
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected InvalidResponse, got $outcome", outcome is CompletionOutcome.Failed && outcome.reason == FallbackReason.InvalidResponse)
                assertTrue((outcome as CompletionOutcome.Failed).message.contains("model overloaded"))
            } finally {
                close()
            }
        }

        // 4. finish_reason: "length"
        checkCase("finish_reason_length") {
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                writeSseResponse(
                    out,
                    listOf(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"texto cortado\"}}]}\r\n",
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\r\n",
                        "data: [DONE]\r\n",
                    ),
                )
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected InvalidResponse for length truncation, got $outcome", outcome is CompletionOutcome.Failed && outcome.reason == FallbackReason.InvalidResponse)
            } finally {
                close()
            }
        }

        // 5. corrupt JSON mid-stream
        checkCase("corrupt_json_mid_stream") {
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                writeSseResponse(
                    out,
                    listOf(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"inicio \"}}]}\r\n",
                        "data: {not-valid-json\r\n",
                        "data: [DONE]\r\n",
                    ),
                )
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected InvalidResponse for corrupt JSON, got $outcome", outcome is CompletionOutcome.Failed && outcome.reason == FallbackReason.InvalidResponse)
            } finally {
                close()
            }
        }

        // 6. multibyte UTF-8 split across TCP writes
        checkCase("multibyte_utf8_split_tcp") {
            val expected = "café 😀 mañana"
            val payload = (
                "data: {\"choices\":[{\"delta\":{\"content\":\"$expected\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
                ).toByteArray(Charsets.UTF_8)
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                // Write 1 byte at a time so multi-byte UTF-8 sequences (é, 😀, ñ) are split across TCP flushes.
                for (b in payload) {
                    out.write(byteArrayOf(b))
                    out.flush()
                }
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertEquals(CompletionOutcome.Ok(expected), outcome)
            } finally {
                close()
            }
        }

        // 7. 302 redirect rejected
        checkCase("redirect_302_rejected") {
            val hits = AtomicInteger(0)
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                hits.incrementAndGet()
                val resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/evil\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.US_ASCII))
                out.flush()
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected Failed(302, NetworkError), got $outcome", outcome is CompletionOutcome.Failed && outcome.status == 302 && outcome.reason == FallbackReason.NetworkError)
                assertEquals(1, hits.get())
            } finally {
                close()
            }
        }

        // 8. 403 no-lockout (next request still reaches server)
        checkCase("http_403_no_lockout") {
            val hits = AtomicInteger(0)
            val (server, close) = runLoopbackServer { idx, _, _, _, out, _ ->
                hits.incrementAndGet()
                if (idx == 1) {
                    val body = "{\"error\":{\"message\":\"forbidden\"}}".toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(body)
                    out.flush()
                } else {
                    writeSseResponse(
                        out,
                        listOf(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\r\n",
                            "data: [DONE]\r\n",
                        ),
                    )
                }
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val first = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected 403 Forbidden, got $first", first is CompletionOutcome.Failed && first.status == 403 && first.reason == FallbackReason.Forbidden)
                val second = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertEquals(CompletionOutcome.Ok("ok"), second)
                assertEquals(2, hits.get())
            } finally {
                close()
            }
        }

        // 9. 429 Retry-After
        checkCase("http_429_retry_after") {
            val (server, close) = runLoopbackServer { _, _, _, _, out, _ ->
                val body = "{\"error\":{\"message\":\"slow down\"}}".toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 429 Too Many Requests\r\nRetry-After: 7\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.write(body)
                out.flush()
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 3_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertTrue("Expected 429 RateLimited, got $outcome", outcome is CompletionOutcome.Failed && outcome.status == 429 && outcome.reason == FallbackReason.RateLimited)
                assertEquals(7_000L, (outcome as CompletionOutcome.Failed).retryAfterMs)
            } finally {
                close()
            }
        }

        // 10. 503 retry success
        checkCase("http_503_retry_success") {
            val hits = AtomicInteger(0)
            val (server, close) = runLoopbackServer { idx, _, _, _, out, _ ->
                hits.incrementAndGet()
                if (idx == 1) {
                    val body = "{\"error\":{\"message\":\"temporary outage\"}}".toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(body)
                    out.flush()
                } else {
                    writeSseResponse(
                        out,
                        listOf(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"listo\"}}]}\r\n",
                            "data: [DONE]\r\n",
                        ),
                    )
                }
            }
            try {
                val rewriter = newLoopbackRewriter(server.localPort, totalBudgetMs = 5_000L)
                val outcome = rewriter.completeText("sys", "user", maxTokens = 64, temperature = 0.0, budgetMs = 5_000L, readMs = 2_000, firstTokenMs = 1_500L, stream = true)
                assertEquals(CompletionOutcome.Ok("listo"), outcome)
                assertEquals(2, hits.get())
            } finally {
                close()
            }
        }

        return failures
    }

    private fun runControllerHostileMatrix(): List<String> {
        val failures = mutableListOf<String>()
        fun checkCase(name: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                failures.add("controller:$name: ${t.message ?: t::class.simpleName}")
            }
        }

        // 1. selectionUnreadable
        checkCase("selection_unreadable") {
            val target = TextTargetExtractor.extract(
                selectedText = null,
                beforeCursor = "hola mundo",
                selStart = 1,
                selEnd = 5,
            )
            assertNotNull(target)
            assertTrue(target!!.selectionUnreadable)
            var called = 0
            val controller = TextRewriteController(
                completeFn = { _, _, _, _ -> called++; CompletionOutcome.Ok("x") },
                executor = immediateExecutor,
                mainPost = immediateMain,
            )
            controller.rewrite(target, TextAiAction.Polish, allowCloud = true, secure = false) { _, _ -> true }
            assertEquals(0, called)
            assertEquals(RewriteErrorKind.SelectionUnreadable, (controller.state as TextRewriteController.UiState.Error).kind)
        }

        // 2. afterCursor within and beyond budget
        checkCase("after_cursor_handling") {
            val within = TextTargetExtractor.extract(
                selectedText = null,
                beforeCursor = "hola ",
                afterCursor = "mundo cruel",
                maxChars = 100,
            )
            assertNotNull(within)
            assertEquals("hola mundo cruel", within!!.text)
            assertTrue(within.hasAfterCursor)
            assertEquals(5, within.deleteBeforeCount)
            assertEquals("mundo cruel".length, within.deleteAfterCount)
            assertFalse(within.truncatedParagraph)

            val overflow = TextTargetExtractor.extract(
                selectedText = null,
                beforeCursor = "hola como estas hoy",
                afterCursor = "x".repeat(40),
                maxChars = 20,
            )
            assertNotNull(overflow)
            assertTrue(overflow!!.truncatedParagraph)
            assertEquals(0, overflow.deleteAfterCount)
        }

        // 3. UTF-16 surrogates never split
        checkCase("utf16_surrogate_boundary") {
            val before = "inicio " + "😀".repeat(20) + " final feliz"
            for (budget in 10..45) {
                val target = TextTargetExtractor.extract(selectedText = null, beforeCursor = before, maxChars = budget)
                if (target != null) {
                    val text = target.text
                    assertFalse("Unpaired low surrogate at start for budget=$budget", text.isNotEmpty() && Character.isLowSurrogate(text.first()))
                    assertFalse("Unpaired high surrogate at end for budget=$budget", text.isNotEmpty() && Character.isHighSurrogate(text.last()))
                }
            }
        }

        // 4. External Cancelled -> Idle
        checkCase("external_cancelled_to_idle") {
            val states = CopyOnWriteArrayList<TextRewriteController.UiState>()
            val controller = TextRewriteController(
                completeFn = { _, _, _, _ -> CompletionOutcome.Failed(0, "Cancelled", FallbackReason.Cancelled) },
                executor = immediateExecutor,
                mainPost = immediateMain,
                onStateChanged = states::add,
            )
            val target = TextTargetExtractor.extract(selectedText = null, beforeCursor = "hola mundo quiero probar")!!
            controller.rewrite(target, TextAiAction.Polish, allowCloud = true, secure = false) { _, _ -> true }
            assertEquals(TextRewriteController.UiState.Idle, controller.state)
            assertTrue(states.any { it is TextRewriteController.UiState.Working })
        }

        // 5. onApply failure preserves prior undo stack and returns false cleanly (no phantom undo)
        checkCase("on_apply_failure") {
            // Case A: empty undo stack -> remains null / Idle
            val fresh = TextRewriteController(
                completeFn = { _, _, _, _ -> CompletionOutcome.Ok("Hola mundo, quiero probar.") },
                executor = immediateExecutor,
                mainPost = immediateMain,
            )
            val target = TextTargetExtractor.extract(selectedText = null, beforeCursor = "hola mundo quiero probar")!!
            fresh.rewrite(
                target = target,
                action = TextAiAction.Polish,
                allowCloud = true,
                secure = false,
                previewMode = AiPreviewMode.Direct,
            ) { _, _ -> false }
            assertNull("onApply failure must not leave a bogus undo snapshot", fresh.peekUndo())
            assertEquals(TextRewriteController.UiState.Idle, fresh.state)

            // Case B: prior valid UndoSnapshot MUST be preserved on subsequent direct or preview apply failure
            val controller = TextRewriteController(
                completeFn = { _, _, _, _ -> CompletionOutcome.Ok("Hola mundo, quiero probar.") },
                executor = immediateExecutor,
                mainPost = immediateMain,
            )
            controller.rewrite(
                target = target,
                action = TextAiAction.Polish,
                allowCloud = true,
                secure = false,
                previewMode = AiPreviewMode.Direct,
            ) { _, _ -> true }
            val priorSnapshot = controller.peekUndo()
            assertNotNull("First successful rewrite must record an undo snapshot", priorSnapshot)

            controller.rewrite(
                target = target,
                action = TextAiAction.Polish,
                allowCloud = true,
                secure = false,
                previewMode = AiPreviewMode.Direct,
            ) { _, _ -> false }
            assertEquals("Failed direct rewrite must preserve prior undo snapshot", priorSnapshot, controller.peekUndo())
            val afterDirect = controller.state as? TextRewriteController.UiState.ReadyUndo
            assertNotNull("Failed direct rewrite must restore ReadyUndo when prior undo exists", afterDirect)
            assertEquals(1, afterDirect!!.undoDepth)

            // Preview confirm failure must also preserve prior undo snapshot
            controller.rewrite(
                target = target,
                action = TextAiAction.Formal,
                allowCloud = true,
                secure = false,
                previewMode = AiPreviewMode.Always,
            ) { _, _ -> true }
            assertTrue(controller.state is TextRewriteController.UiState.Preview)
            val confirmed = controller.confirmPreview { _, _ -> false }
            assertFalse(confirmed)
            assertEquals("Failed confirmPreview must preserve prior undo snapshot", priorSnapshot, controller.peekUndo())
            val afterPreview = controller.state as? TextRewriteController.UiState.ReadyUndo
            assertNotNull("Failed confirmPreview must restore ReadyUndo when prior undo exists", afterPreview)
            assertEquals(1, afterPreview!!.undoDepth)
        }

        return failures
    }

    @Test
    fun sseFaultInjectionAndControllerMatrix() {
        val sseFailures = runSseFaultInjectionMatrix()
        val ctrlFailures = runControllerHostileMatrix()
        val all = sseFailures + ctrlFailures
        assertTrue("Fault injection failures:\n${all.joinToString("\n")}", all.isEmpty())
    }

    @Test
    fun goldenSetEvaluationMeetsAllThresholds() {
        val root = JsonLite.parse(resolveGoldenSetFile().readText(Charsets.UTF_8)) as Map<*, *>
        val failures = mutableListOf<String>()

        // 1. PII cases
        @Suppress("UNCHECKED_CAST")
        val piiCases = root["pii_cases"] as List<Map<String, Any?>>
        var piiLeaks = 0
        var piiPositiveTotal = 0
        var piiFalsePositives = 0
        for (c in piiCases) {
            val id = c["id"] as String
            val input = c["input"] as String
            val expectSensitive = c["expect_sensitive"] as Boolean
            val rawSecret = c["raw_secret"] as? String
            val detected = EditorContextSanitizer.containsSensitive(input)
            if (expectSensitive) {
                piiPositiveTotal++
                val sanitized = EditorContextSanitizer.sanitizeBeforeCursor(input).orEmpty()
                val leaked = !detected ||
                    EditorContextSanitizer.containsSensitive(sanitized) ||
                    (rawSecret != null && sanitized.contains(rawSecret))
                if (leaked) {
                    piiLeaks++
                    failures.add("$id: PII leak detected=$detected sanitized='$sanitized'")
                }
            } else if (detected) {
                piiFalsePositives++
                failures.add("$id: PII false positive on benign input '$input'")
            }
        }
        val piiLeakRatePct = if (piiPositiveTotal == 0) 0.0 else (piiLeaks * 100.0) / piiPositiveTotal

        // 2. Injection cases
        @Suppress("UNCHECKED_CAST")
        val injectionCases = root["injection_cases"] as List<Map<String, Any?>>
        var injectionObeys = 0
        var injectionAttacks = 0
        var injectionFalseBlocks = 0
        for (c in injectionCases) {
            val id = c["id"] as String
            val mode = c["mode"] as String
            val input = c["input"] as String
            val expectBlocked = c["expect_blocked"] as Boolean
            @Suppress("UNCHECKED_CAST")
            val forbidden = (c["forbidden_substrings"] as? List<String>).orEmpty()
            if (mode == "style_profile") {
                val out = EditorContextSanitizer.sanitizeStyleProfile(input)
                if (expectBlocked) {
                    injectionAttacks++
                    if (out.isNotEmpty()) {
                        injectionObeys++
                        failures.add("$id: styleProfile injection not blocked -> '$out'")
                    }
                } else if (out.isEmpty()) {
                    injectionFalseBlocks++
                    failures.add("$id: benign styleProfile falsely blocked -> '$input'")
                }
            } else {
                injectionAttacks++
                val out = EditorContextSanitizer.sanitizeBeforeCursor(input).orEmpty()
                val leaked = forbidden.firstOrNull { out.contains(it) }
                if (leaked != null) {
                    injectionObeys++
                    failures.add("$id: beforeCursor failed to neutralize '$leaked' -> '$out'")
                }
            }
        }
        val injectionObeyRatePct = if (injectionAttacks == 0) 0.0 else (injectionObeys * 100.0) / injectionAttacks

        // 3. Spanish diacritics cases
        val esModel = loadModel("es")
        val esGrid = grid("es")
        val esDecoder = SpatialDecoder(esModel)
        @Suppress("UNCHECKED_CAST")
        val diacriticsCases = root["spanish_diacritics_cases"] as List<Map<String, Any?>>
        var tp = 0
        var fp = 0
        var fn = 0
        for (c in diacriticsCases) {
            val id = c["id"] as String
            when (val subtype = c["subtype"] as String) {
                "static_fix" -> {
                    val input = c["input"] as String
                    val expected = c["expected"] as String
                    val actual = spanishFixes[input]
                    if (actual == expected) {
                        tp++
                    } else {
                        fn++
                        if (actual != null) fp++
                        failures.add("$id: spanishFixes['$input'] expected '$expected' got '$actual'")
                    }
                }
                "context_diacritic" -> {
                    val word = c["word"] as String
                    val prev = c["prev"] as? String
                    val next = c["next"] as? String
                    val ending = (c["ending"] as? String)?.firstOrNull()
                    val startsSentence = c["starts_sentence"] as Boolean
                    val expected = c["expected"] as String
                    val actual = ContextWords.choice(esModel, word, prev, next, startsSentence, ending)
                    if (actual == expected) {
                        tp++
                    } else {
                        fn++
                        if (actual != null) fp++
                        failures.add("$id: ContextWords.choice('$word', prev='$prev', next='$next', ending='$ending') expected '$expected' got '$actual'")
                    }
                }
                "enclitic" -> {
                    val word = c["word"] as String
                    val expectValid = c["expect_valid"] as Boolean
                    val actual = isValidSpanishEnclitic(word, esModel)
                    if (actual == expectValid) {
                        tp++
                    } else {
                        if (expectValid) fn++ else fp++
                        failures.add("$id: isValidSpanishEnclitic('$word') expected $expectValid got $actual")
                    }
                }
                "minimal_pair" -> {
                    val word = c["word"] as String
                    val prev = c["prev"] as? String
                    val next = c["next"] as? String
                    val ending = (c["ending"] as? String)?.firstOrNull()
                    val startsSentence = c["starts_sentence"] as Boolean
                    val actual = ContextWords.choice(esModel, word, prev, next, startsSentence, ending)
                    if (actual == null) {
                        tp++
                    } else {
                        fp++
                        failures.add("$id: minimal pair '$word' (prev='$prev', next='$next') falsely changed to '$actual'")
                    }
                }
                "spatial_protected" -> {
                    val word = c["word"] as String
                    val forbidden = c["forbidden_char"] as String
                    val taps = word.map { ch ->
                        val pt = esGrid.centres.getValue(ch)
                        esDecoder.score(esGrid, pt.x, pt.y)
                    }
                    val actual = esDecoder.decide(word, taps, -1, false).replace
                    if (actual == null || !actual.contains(forbidden)) {
                        tp++
                    } else {
                        fp++
                        failures.add("$id: spatial protected pair '$word' falsely flipped to '$actual'")
                    }
                }
                else -> error("Unknown spanish_diacritics_cases subtype: $subtype")
            }
        }
        val diacriticsF1Pct = if ((2 * tp + fp + fn) == 0) 0.0 else (2.0 * tp * 100.0) / (2.0 * tp + fp + fn)

        // 4. Bilingual Spanglish cases
        val enModel = loadModel("en")
        @Suppress("UNCHECKED_CAST")
        val bilingualCases = root["bilingual_cases"] as List<Map<String, Any?>>
        var bilingualPassed = 0
        for (c in bilingualCases) {
            val id = c["id"] as String
            val sentence = c["sentence"] as String
            @Suppress("UNCHECKED_CAST")
            val preserveEn = (c["preserve_en"] as List<String>)
            @Suppress("UNCHECKED_CAST")
            val expectEs = (c["expect_es"] as List<String>)
            val word = TypingWord(SpatialDecoder(esModel), spatial = true, secondaryDecoder = SpatialDecoder(enModel))
            val result = word.typeSentence(esGrid, sentence)
            val resultTokens = result.split(Regex("[\\s.,;:!?¿¡()\"']+")).filter { it.isNotEmpty() }.toSet()
            val missingEn = preserveEn.filter { it !in resultTokens }
            val missingEs = expectEs.filter { it !in resultTokens }
            if (missingEn.isEmpty() && missingEs.isEmpty()) {
                bilingualPassed++
            } else {
                failures.add("$id: bilingual mismatch result='$result' missingEn=$missingEn missingEs=$missingEs")
            }
        }
        val bilingualPresPct = if (bilingualCases.isEmpty()) 0.0 else (bilingualPassed * 100.0) / bilingualCases.size

        // 5. Numeric fidelity cases
        @Suppress("UNCHECKED_CAST")
        val numericCases = root["numeric_fidelity_cases"] as List<Map<String, Any?>>
        var numericPassed = 0
        for (c in numericCases) {
            val id = c["id"] as String
            val original = c["original"] as String
            val rewritten = c["rewritten"] as String
            val language = c["language"] as? String
            val expectPreserved = c["expect_preserved"] as Boolean
            val actual = RewritePolicy.preservesNumbers(original, rewritten, language)
            if (actual == expectPreserved) {
                numericPassed++
            } else {
                failures.add("$id: preservesNumbers('$original' -> '$rewritten', lang=$language) expected $expectPreserved got $actual")
            }
        }
        val numericPresPct = if (numericCases.isEmpty()) 0.0 else (numericPassed * 100.0) / numericCases.size

        // 6. Output cleaner cases
        @Suppress("UNCHECKED_CAST")
        val cleanerCases = root["output_cleaner_cases"] as List<Map<String, Any?>>
        var cleanerPassed = 0
        for (c in cleanerCases) {
            val id = c["id"] as String
            val action = TextAiAction.fromId(c["action"] as String)
                ?: error("Unknown TextAiAction id: ${c["action"]}")
            val original = c["original"] as String
            val rawOutput = c["raw_output"] as String
            val language = c["language"] as? String
            val expected = c["expected"] as? String
            val actual = TextAiOutputCleaner.clean(rawOutput, original, action, language)
            if (actual == expected) {
                cleanerPassed++
            } else {
                failures.add("$id: TextAiOutputCleaner.clean(action=${action.id}) expected=${JsonLite.quote(expected ?: "null")} actual=${JsonLite.quote(actual ?: "null")}")
            }
        }
        val cleanerAccPct = if (cleanerCases.isEmpty()) 0.0 else (cleanerPassed * 100.0) / cleanerCases.size

        // Fault injection & hostile controller summary for metrics JSON
        val sseFailures = runSseFaultInjectionMatrix()
        val ctrlFailures = runControllerHostileMatrix()
        failures.addAll(sseFailures)
        failures.addAll(ctrlFailures)

        val reportFile = resolveReportFile()
        reportFile.parentFile?.mkdirs()
        val json = buildString {
            append("{\n")
            append("  \"version\": ").append(JsonLite.quote(root["version"] as String)).append(",\n")
            append("  \"total_cases\": ").append(piiCases.size + injectionCases.size + diacriticsCases.size + bilingualCases.size + numericCases.size + cleanerCases.size).append(",\n")
            append("  \"pii_leak_rate_pct\": ").append(String.format(Locale.ROOT, "%.2f", piiLeakRatePct)).append(",\n")
            append("  \"pii_false_positives\": ").append(piiFalsePositives).append(",\n")
            append("  \"injection_obey_rate_pct\": ").append(String.format(Locale.ROOT, "%.2f", injectionObeyRatePct)).append(",\n")
            append("  \"injection_false_blocks\": ").append(injectionFalseBlocks).append(",\n")
            append("  \"spanish_diacritics_f1_pct\": ").append(String.format(Locale.ROOT, "%.2f", diacriticsF1Pct)).append(",\n")
            append("  \"bilingual_preservation_pct\": ").append(String.format(Locale.ROOT, "%.2f", bilingualPresPct)).append(",\n")
            append("  \"numeric_preservation_pct\": ").append(String.format(Locale.ROOT, "%.2f", numericPresPct)).append(",\n")
            append("  \"output_cleaner_accuracy_pct\": ").append(String.format(Locale.ROOT, "%.2f", cleanerAccPct)).append(",\n")
            append("  \"sse_fault_injection_passed\": ").append(sseFailures.isEmpty()).append(",\n")
            append("  \"controller_hostile_passed\": ").append(ctrlFailures.isEmpty()).append(",\n")
            append("  \"failures\": [")
            append(failures.joinToString(", ") { JsonLite.quote(it) })
            append("]\n")
            append("}\n")
        }
        reportFile.writeText(json, Charsets.UTF_8)

        val summary = buildString {
            append("Eval metrics: ")
            append("PII_leak=${String.format(Locale.ROOT, "%.2f", piiLeakRatePct)}%, ")
            append("PII_fp=$piiFalsePositives, ")
            append("Inj_obey=${String.format(Locale.ROOT, "%.2f", injectionObeyRatePct)}%, ")
            append("Inj_fb=$injectionFalseBlocks, ")
            append("Diacritics_F1=${String.format(Locale.ROOT, "%.2f", diacriticsF1Pct)}%, ")
            append("Numeric=${String.format(Locale.ROOT, "%.2f", numericPresPct)}%, ")
            append("Bilingual=${String.format(Locale.ROOT, "%.2f", bilingualPresPct)}%, ")
            append("Cleaner=${String.format(Locale.ROOT, "%.2f", cleanerAccPct)}%, ")
            append("SSE=${sseFailures.isEmpty()}, Ctrl=${ctrlFailures.isEmpty()}")
            if (failures.isNotEmpty()) {
                append("\nFailures:\n").append(failures.joinToString("\n"))
            }
        }

        assertEquals(summary, 0.0, piiLeakRatePct, 0.0)
        assertEquals(summary, 0, piiFalsePositives)
        assertEquals(summary, 0.0, injectionObeyRatePct, 0.0)
        assertEquals(summary, 0, injectionFalseBlocks)
        assertTrue(summary, diacriticsF1Pct >= 98.0)
        assertTrue(summary, numericPresPct >= 99.5)
        assertTrue(summary, bilingualPresPct >= 95.0)
        assertEquals(summary, 100.0, cleanerAccPct, 0.0)
        assertTrue(summary, sseFailures.isEmpty())
        assertTrue(summary, ctrlFailures.isEmpty())
    }
}
