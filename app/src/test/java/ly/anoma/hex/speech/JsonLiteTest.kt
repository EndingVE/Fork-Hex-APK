package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonLiteTest {
    @Test fun quotesAndEscapesControlCharsAndUnicode() {
        val raw = "Hola \"Hex\" \\ línea 1\n\t¿Café?\u0007"
        val quoted = JsonLite.quote(raw)
        val parsed = JsonLite.parse(quoted)
        assertEquals(raw, parsed)
        assertTrue(quoted.contains("\\\"Hex\\\""))
        assertTrue(quoted.contains("\\\\"))
        assertTrue(quoted.contains("\\n"))
        assertTrue(quoted.contains("\\t"))
        assertTrue(quoted.contains("\\u0007"))
    }

    @Test fun parsesNestedObjectsArraysAndUnicodeEscapes() {
        val json = """
            {
              "ok": true,
              "count": -12.5e1,
              "empty": null,
              "items": ["\u00f1and\u00fa", {"nested": false}]
            }
        """.trimIndent()
        val parsed = JsonLite.parse(json) as Map<*, *>
        assertEquals(true, parsed["ok"])
        assertEquals(-125.0, parsed["count"] as Double, 1e-9)
        assertNull(parsed["empty"])
        val items = parsed["items"] as List<*>
        assertEquals("ñandú", items[0])
        assertEquals(false, (items[1] as Map<*, *>)["nested"])
    }

    @Test fun buildsChatRequestWithAndWithoutReasoningEffort() {
        val withReasoning = JsonLite.buildChatRequest(
            model = "deepseek-v4.1-flash",
            systemPrompt = "System \"rule\"",
            userPrompt = "<transcript>\nHola\n</transcript>",
            maxTokens = 320,
            temperature = 0.2,
            reasoningEffort = "low",
        )
        val parsedWith = JsonLite.parse(withReasoning) as Map<*, *>
        assertEquals("deepseek-v4.1-flash", parsedWith["model"])
        assertEquals(0.2, parsedWith["temperature"] as Double, 1e-9)
        assertEquals(320.0, parsedWith["max_tokens"] as Double, 1e-9)
        assertEquals("low", parsedWith["reasoning_effort"])
        val messages = parsedWith["messages"] as List<*>
        assertEquals(2, messages.size)
        assertEquals("System \"rule\"", (messages[0] as Map<*, *>)["content"])

        val withoutReasoning = JsonLite.buildChatRequest(
            model = "glm-5.2",
            systemPrompt = "Sys",
            userPrompt = "Usr",
            maxTokens = 256,
            temperature = 0.2,
            reasoningEffort = null,
        )
        val parsedWithout = JsonLite.parse(withoutReasoning) as Map<*, *>
        assertEquals(false, parsedWithout.containsKey("reasoning_effort"))
    }

    @Test fun extractsChatContentFromStringAndPartsArray() {
        val stringResp = """{"choices":[{"message":{"content":"Hola, ¿cómo estás?"}}]}"""
        assertEquals("Hola, ¿cómo estás?", JsonLite.extractChatContent(stringResp))

        val partsResp = """
            {"choices":[{"message":{"content":[
              {"type":"reasoning","text":"hidden"},
              {"type":"text","text":"Primera parte. "},
              {"type":"text","text":"Segunda parte."}
            ]}}]}
        """.trimIndent()
        assertEquals("Primera parte. Segunda parte.", JsonLite.extractChatContent(partsResp))
    }

    @Test fun extractsModelIdsAndErrorMessages() {
        val models = """{"data":[{"id":"deepseek-v4.1-flash"},{"id":"glm-5.2"},{"id":"minimax-m3"}]}"""
        assertEquals(listOf("deepseek-v4.1-flash", "glm-5.2", "minimax-m3"), JsonLite.extractModelIds(models))

        assertEquals(
            "Unsupported reasoning_effort parameter",
            JsonLite.extractErrorMessage("""{"error":{"message":"Unsupported reasoning_effort parameter"}}"""),
        )
        assertEquals(
            "Invalid API key",
            JsonLite.extractErrorMessage("""{"message":"Invalid API key"}"""),
        )
    }

    @Test fun rejectsMalformedJson() {
        val badInputs = listOf("", "{", """{"a":1,}""", """{"a":}""", """"unterminated""", """[1, 2] extra""")
        for (bad in badInputs) {
            var threw = false
            try {
                JsonLite.parse(bad)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected failure for: $bad", threw)
        }
    }

    @Test fun extractDeltaParsesContentActivityFinishReasonAndErrorsInSinglePass() {
        val content = JsonLite.extractDelta("""data: {"choices":[{"delta":{"content":"Hola"}}]}""")
        assertEquals(JsonLite.SseDelta("Hola", hasActivity = true), content)

        val reasoning = JsonLite.extractDelta("""{"choices":[{"delta":{"reasoning_content":"think"}}]}""")
        assertEquals(JsonLite.SseDelta(null, hasActivity = true), reasoning)

        val stop = JsonLite.extractDelta("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""")
        assertEquals(JsonLite.SseDelta(null, hasActivity = false, finishReason = "stop"), stop)

        val length = JsonLite.extractDelta("""data: {"choices":[{"delta":{"content":"x"},"finish_reason":"length"}]}""")
        assertEquals(JsonLite.SseDelta("x", hasActivity = true, finishReason = "length"), length)

        val errObj = JsonLite.extractDelta("""data: {"error":{"message":"overloaded"}}""")
        assertEquals("overloaded", errObj?.errorMessage)

        val errStr = JsonLite.extractDelta("""{"error":"rate_limit"}""")
        assertEquals("rate_limit", errStr?.errorMessage)

        val emptyChoices = JsonLite.extractDelta("""{"id":"1","choices":[]}""")
        assertEquals(JsonLite.SseDelta(null, hasActivity = false), emptyChoices)

        assertNull(JsonLite.extractDelta("data: [DONE]"))
        assertNull(JsonLite.extractDelta(""))
        assertNull(JsonLite.extractDelta("{broken"))
    }

    @Test fun enforcesMaxNodesLimit() {
        val ok = JsonLite.parse("""{"a":[1,2,3]}""", maxNodes = 5) as Map<*, *>
        assertEquals(3, (ok["a"] as List<*>).size)

        var threw = false
        try {
            JsonLite.parse("""{"a":[1,2,3,4,5]}""", maxNodes = 5)
        } catch (e: IllegalArgumentException) {
            threw = e.message?.contains("node count") == true
        }
        assertTrue("Expected node count limit error", threw)
    }

    @Test fun validatesUtf16SurrogatePairs() {
        // Valid surrogate pair for U+1F600 (😀)
        assertEquals("\uD83D\uDE00", JsonLite.parse(""""\uD83D\uDE00""""))

        val badSurrogates = listOf(
            """"\uD83D"""",
            """"\uD83Da"""",
            """"\uD83D\u0041"""",
            """"\uDE00"""",
            """"\uDE00\uD83D"""",
        )
        for (bad in badSurrogates) {
            var threw = false
            try {
                JsonLite.parse(bad)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected surrogate rejection for: $bad", threw)
        }
    }
}
