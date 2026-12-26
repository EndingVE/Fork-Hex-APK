package ly.anoma.hex.speech

import android.content.ClipDescription
import android.os.Bundle
import android.text.InputType
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import java.io.File
import java.lang.reflect.Proxy
import ly.anoma.hex.keyboard.HexKeyboard
import ly.anoma.hex.keyboard.KeyboardEngine
import ly.anoma.hex.keyboard.KeyboardTextTarget
import ly.anoma.hex.productivity.ClipboardStore
import ly.anoma.hex.typing.TypingConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AndroidRuntimeCompatibilityTest {

    @Test
    fun allStaticKotlinRegexesAreAndroidIcuSafe() {
        val sourceRoot = sequenceOf(File("src/main/java"), File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java from ${File(".").absolutePath}")

        val violations = ArrayList<String>()
        var scannedCount = 0

        sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val src = file.readText(Charsets.UTF_8)
                for (literal in extractRegexLiterals(src)) {
                    scannedCount++
                    val issue = findUnboundedLookbehind(literal.pattern)
                    if (issue != null) {
                        violations += "${file.path}:${literal.line}: $issue"
                    }
                }
            }

        for (field in EditorContextSanitizer::class.java.declaredFields) {
            if (Regex::class.java.isAssignableFrom(field.type)) {
                field.isAccessible = true
                val regex = field.get(EditorContextSanitizer) as Regex
                val issue = findUnboundedLookbehind(regex.pattern)
                if (issue != null) {
                    violations += "EditorContextSanitizer.${field.name}: $issue"
                }
            }
        }

        assertTrue("Expected to scan > 50 static regexes, scanned $scannedCount", scannedCount > 50)
        if (violations.isNotEmpty()) {
            fail("Found Android ICU4C-unsafe unbounded lookbehind(s):\n${violations.joinToString("\n")}")
        }
    }

    @Test
    fun sensitiveAmbiguousEsBehaviorParityAfterLookbehindRemoval() {
        val sensitive = listOf(
            "clave es MiClave",
            "clave is SecretKey",
            "clave es abc!",
            "clave es 1234",
            "clave 1234",
            "clave super123",
            "mi clave es secreta123",
        )
        for (sample in sensitive) {
            assertTrue("Expected sensitive: $sample", EditorContextSanitizer.containsSensitive(sample))
        }

        val benign = listOf(
            "la clave del éxito",
            "clave fundamental",
            "es clave para el proyecto",
            "clave es importante",
            "clave MiClave",
        )
        for (sample in benign) {
            assertFalse("Expected benign: $sample", EditorContextSanitizer.containsSensitive(sample))
        }
    }

    @Test
    fun safeAutofillHintsSurvivesBadParcelableExtras() {
        assertEquals(
            KeyboardEngine.Companion.AutofillHintsRead.Absent,
            KeyboardEngine.readAutofillHints(EditorInfo()),
        )
        val editorWithUnmockedExtras = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            extras = Bundle()
        }
        assertEquals(
            KeyboardEngine.Companion.AutofillHintsRead.Unreadable,
            KeyboardEngine.readAutofillHints(editorWithUnmockedExtras),
        )

        val engine = newStubEngine()
        engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        assertFalse(engine.isSensitiveEditor)
        assertTrue(engine.allowCloudRewrite)

        engine.startInput(editorWithUnmockedExtras)
        assertTrue("Unreadable EditorInfo.extras must fail closed", engine.isSensitiveEditor)
        assertFalse("Unreadable EditorInfo.extras must block cloud rewrite", engine.allowCloudRewrite)

        engine.startInput(
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT },
            autofillHints = arrayOf("creditCardNumber"),
        )
        assertTrue(engine.isSensitiveEditor)
        assertFalse(engine.allowCloudRewrite)

        // Direct production path: ClipDescription.getExtras() throws RuntimeException on JVM stub.
        val description = ClipDescription("label", arrayOf("text/plain"))
        assertTrue(
            "Unreadable ClipDescription.extras must fail closed",
            ClipboardStore.readSensitiveExtraSafely(description),
        )
        assertTrue(
            "isSensitiveClip must fail closed when extras cannot be read",
            ClipboardStore.isSensitiveClip(description, "hola mundo normal"),
        )
        assertFalse(ClipboardStore.isSensitiveClip(null, "hola mundo normal"))
        assertTrue(ClipboardStore.isSensitiveClip(null, "sk-live-1234567890abcdef"))
    }

    @Test
    fun applyNavigationBarAppearanceIsNullSafe() {
        assertFalse(HexKeyboard.applyNavigationBarAppearance(controller = null, lightGlyphs = true))
        assertFalse(HexKeyboard.applyNavigationBarAppearance(controller = null, lightGlyphs = false))
        assertEquals(0, HexKeyboard.navBarAppearanceFlags(lightGlyphs = true))
        assertEquals(
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            HexKeyboard.navBarAppearanceFlags(lightGlyphs = false),
        )

        val calls = ArrayList<Pair<Int, Int>>()
        val controller = Proxy.newProxyInstance(
            WindowInsetsController::class.java.classLoader,
            arrayOf(WindowInsetsController::class.java),
        ) { _, method, args ->
            if (method.name == "setSystemBarsAppearance" && args != null && args.size == 2) {
                calls += (args[0] as Int) to (args[1] as Int)
                null
            } else {
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        } as WindowInsetsController

        assertTrue(HexKeyboard.applyNavigationBarAppearance(controller, lightGlyphs = true))
        assertTrue(HexKeyboard.applyNavigationBarAppearance(controller, lightGlyphs = false))
        assertEquals(
            listOf(
                0 to WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS to
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            ),
            calls,
        )
    }

    private fun newStubEngine(): KeyboardEngine = KeyboardEngine(
        target = object : KeyboardTextTarget {
            override val connected = true
            override fun before(length: Int): String? = ""
            override fun after(length: Int): String? = ""
            override fun selected(): String? = ""
            override fun capsMode(mask: Int): Int = 0
            override fun commit(text: String): Boolean = true
            override fun deleteBefore(length: Int): Boolean = true
            override fun deleteCodePointsBefore(count: Int): Boolean = true
            override fun beginBatch() {}
            override fun endBatch() {}
            override fun setSelection(start: Int, end: Int): Boolean = true
            override fun performEditorAction(id: Int): Boolean = true
            override fun defaultEditorAction(): Boolean = true
            override fun sendKey(code: Int) {}
        },
        feedback = object : TypingConfig {
            override val autoCapitalize = false
            override val autocorrect = false
            override val suggestSwearWords = false
            override val spatial = false
            override val glideTyping = false
            override val learnFromTyping = false
            override fun blocked(language: String, original: String, replacement: String) = false
            override fun undo(language: String, original: String, replacement: String) {}
        },
        layoutLanguage = { Spoken.Spanish },
        loadDecoder = { error("Decoder should not be loaded during startInput") },
    )

    private data class RegexLiteral(val line: Int, val pattern: String)

    private fun extractRegexLiterals(src: String): List<RegexLiteral> {
        val callRegex = Regex("""(?:Regex|Pattern\.compile)\s*\(""")
        val results = ArrayList<RegexLiteral>()
        for (m in callRegex.findAll(src)) {
            var pos = m.range.last + 1
            val line = src.substring(0, m.range.first).count { it == '\n' } + 1
            val parts = ArrayList<String>()
            var ok = true
            while (pos < src.length) {
                while (pos < src.length && src[pos] in " \t\r\n") pos++
                if (src.startsWith("\"\"\"", pos)) {
                    val end = src.indexOf("\"\"\"", pos + 3)
                    if (end == -1) {
                        ok = false
                        break
                    }
                    parts += src.substring(pos + 3, end)
                    pos = end + 3
                } else if (pos < src.length && src[pos] == '"') {
                    pos++
                    val sb = StringBuilder()
                    while (pos < src.length && src[pos] != '"') {
                        if (src[pos] == '\\' && pos + 1 < src.length) {
                            when (val nxt = src[pos + 1]) {
                                'n' -> { sb.append('\n'); pos += 2 }
                                'r' -> { sb.append('\r'); pos += 2 }
                                't' -> { sb.append('\t'); pos += 2 }
                                '"' -> { sb.append('"'); pos += 2 }
                                '\\' -> { sb.append('\\'); pos += 2 }
                                '$' -> { sb.append('$'); pos += 2 }
                                'u' -> if (pos + 6 <= src.length) {
                                    sb.append(src.substring(pos + 2, pos + 6).toInt(16).toChar())
                                    pos += 6
                                } else {
                                    sb.append("\\u")
                                    pos += 2
                                }
                                else -> { sb.append('\\').append(nxt); pos += 2 }
                            }
                        } else {
                            sb.append(src[pos++])
                        }
                    }
                    pos++
                    parts += sb.toString()
                } else {
                    ok = false
                    break
                }
                while (pos < src.length && src[pos] in " \t\r\n") pos++
                if (pos < src.length && src[pos] == '+') {
                    pos++
                    continue
                }
                break
            }
            if (!ok || parts.isEmpty()) continue
            val pat = parts.joinToString("")
            if (Regex("""\$[a-zA-Z_{]""").containsMatchIn(pat)) continue
            results += RegexLiteral(line, pat)
        }
        return results
    }

    private fun findUnboundedLookbehind(pattern: String): String? {
        var i = 0
        var inCharClass = false
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (inCharClass) {
                if (ch == ']') inCharClass = false
                i++
                continue
            }
            if (ch == '[') {
                inCharClass = true
                i++
                continue
            }
            if (pattern.startsWith("(?<=", i) || pattern.startsWith("(?<!", i)) {
                val start = i
                var depth = 1
                var j = i + 4
                var lbInClass = false
                while (j < pattern.length && depth > 0) {
                    val c = pattern[j]
                    if (c == '\\') {
                        j += 2
                        continue
                    }
                    if (lbInClass) {
                        if (c == ']') lbInClass = false
                        j++
                        continue
                    }
                    when (c) {
                        '[' -> lbInClass = true
                        '(' -> depth++
                        ')' -> depth--
                        '+', '*' -> {
                            return "Unbounded quantifier '$c' inside lookbehind: ${pattern.substring(start, minOf(pattern.length, j + 16))}"
                        }
                        '{' -> {
                            val close = pattern.indexOf('}', j + 1)
                            if (close > j) {
                                val body = pattern.substring(j + 1, close)
                                if (Regex("""^\d+,\s*$""").matches(body)) {
                                    return "Unbounded quantifier '{$body}' inside lookbehind: ${pattern.substring(start, minOf(pattern.length, close + 16))}"
                                }
                                j = close
                            }
                        }
                    }
                    j++
                }
            }
            i++
        }
        return null
    }
}
