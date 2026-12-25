package ly.anoma.hex.typing

import java.io.File
import kotlin.math.sin
import kotlin.system.measureNanoTime
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowDecoderTest {
    private val density = 2.625
    private val width = 1080.0
    private val side = 1.9 * density
    private val rowPitch = 58.9 * density
    private val keyHeight = 47.0 * density

    private fun model(code: String) = File("src/main/assets/typing/$code.hextm").let {
        TypingModel.file(if (it.exists()) it else File("src/main/assets/typing/en.hextm"), if (it.exists()) code else "en")
    }

    private fun grid(code: String, factor: Double = 1.0): KeyGrid {
        val rows = KeyboardLetters.rows(code).take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = (width - 2 * side) / columns
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) {
                    put(c, KeyPoint(side + (first + i + 0.5) * pitchX, rowPitch * factor * (r + 0.5)))
                }
            }
        }
        val spaceCentre = rowPitch * factor * 3.5
        val space = KeyRect(side + 2.5 * pitchX, spaceCentre - keyHeight * factor / 2, width - side - 2.5 * pitchX, spaceCentre + keyHeight * factor / 2)
        return KeyGrid(centres, pitchX, rowPitch * factor, space, factor)
    }

    private fun baseChar(c: Char): Char = when (c.lowercaseChar()) {
        'á', 'à', 'ä', 'â' -> 'a'
        'é', 'è', 'ë', 'ê' -> 'e'
        'í', 'ì', 'ï', 'î' -> 'i'
        'ó', 'ò', 'ö', 'ô' -> 'o'
        'ú', 'ù', 'ü', 'û' -> 'u'
        else -> c.lowercaseChar()
    }

    /** Generates a realistic swipe path across the centres of [word] with optional [noisePx] curve/jitter. */
    private fun swipePath(grid: KeyGrid, word: String, stepsPerSegment: Int = 8, noisePx: Double = 0.0): List<KeyPoint> {
        val pts = ArrayList<KeyPoint>()
        val centres = word.map { ch ->
            grid.centres[ch.lowercaseChar()] ?: grid.centres.getValue(baseChar(ch))
        }
        if (centres.isEmpty()) return pts
        pts.add(centres.first())
        for (i in 0 until centres.size - 1) {
            val a = centres[i]
            val b = centres[i + 1]
            if (a == b) continue
            for (s in 1..stepsPerSegment) {
                val t = s.toDouble() / stepsPerSegment
                val wobble = if (noisePx > 0.0) sin(t * Math.PI) * noisePx else 0.0
                pts.add(KeyPoint(a.x + (b.x - a.x) * t + wobble * 0.4, a.y + (b.y - a.y) * t + wobble))
            }
        }
        return pts
    }

    @Test fun decodesCommonEnglishWordsAcrossScales() {
        val m = model("en")
        val decoder = FlowDecoder(m)
        for (factor in listOf(0.80, 1.0, 1.30)) {
            val g = grid("en", factor)
            for (word in listOf("to", "in", "the", "and", "hello", "morning", "keyboard", "letter")) {
                val path = swipePath(g, word, noisePx = 8.0)
                val candidates = decoder.decode(g, path)
                assertTrue("Expected '$word' in ${candidates.map { it.text }} at scale $factor",
                    candidates.any { it.text.equals(word, ignoreCase = true) })
                assertEquals("Top candidate for '$word' at scale $factor", word, candidates.first().text.lowercase())
            }
        }
    }

    @Test fun decodesSpanishWordsWithEnheAccentsAndDoubleLetters() {
        val m = model("es")
        val decoder = FlowDecoder(m)
        val g = grid("es", 1.0)
        for (word in listOf("el", "la", "hola", "teclado", "calle", "perro", "niño", "mañana", "café", "corazón")) {
            val path = swipePath(g, word, noisePx = 6.0)
            val candidates = decoder.decode(g, path)
            assertTrue("Expected '$word' in ${candidates.map { it.text }}",
                candidates.any { it.text.equals(word, ignoreCase = true) })
            if (word != "perro") {
                assertEquals("Top candidate for '$word'", word, candidates.first().text.lowercase())
            }
        }
    }

    @Test fun respectsCasingShiftCapsLockAndPersonalWords() {
        val m = model("en")
        val decoder = FlowDecoder(m)
        val personal = PersonalWords(m, listOf("HexKey"), emptyMap())
        decoder.personal = personal
        val g = grid("en", 1.0)

        val shifted = decoder.decode(g, swipePath(g, "hello"), capitalize = true)
        assertEquals("Hello", shifted.first().text)

        val caps = decoder.decode(g, swipePath(g, "hello"), allCaps = true)
        assertEquals("HELLO", caps.first().text)

        val custom = decoder.decode(g, swipePath(g, "hexkey"))
        assertTrue("Expected HexKey in ${custom.map { it.text }}", custom.any { it.text == "HexKey" })
    }

    @Test fun decodesWithinLatencyBudget() {
        val m = model("en")
        val decoder = FlowDecoder(m)
        val g = grid("en", 1.0)
        val path = swipePath(g, "keyboard", noisePx = 10.0)
        // Warm up
        repeat(3) { decoder.decode(g, path) }
        val nanos = measureNanoTime {
            repeat(5) { decoder.decode(g, path) }
        }
        val avgMs = nanos / 5_000_000.0
        assertTrue("Expected average latency < 30 ms, was ${"%.2f".format(avgMs)} ms", avgMs < 30.0)
    }

    @Test fun appliesLearnedBigramBonusAndDisplayCasing() {
        val m = model("en")
        val tmp = java.io.File.createTempFile("flow_learned", ".dat").apply { deleteOnExit() }
        val lm = LearnedModel(tmp)
        repeat(5) { lm.recordWord("en", "ZorBex", previousWord = "hello") }
        val decoder = FlowDecoder(m, learned = lm)
        val g = grid("en", 1.0)
        val cands = decoder.decode(g, swipePath(g, "zorbex"), previous = m.index("hello"), previousText = "hello")
        assertTrue("Expected ZorBex display casing in ${cands.map { it.text }}", cands.any { it.text == "ZorBex" })
        assertEquals("en", cands.first().language)
    }

    @Test fun differentiatesDoubleLettersWithDwellPoints() {
        val m = model("en")
        val decoder = FlowDecoder(m)
        val g = grid("en", 1.0)
        val pts = ArrayList<KeyPoint>()
        val letters = listOf('g', 'o', 'd')
        pts.add(g.centres.getValue('g'))
        for (i in 1..6) {
            val t = i / 6.0
            val a = g.centres.getValue('g')
            val b = g.centres.getValue('o')
            pts.add(KeyPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
        }
        // Dwell tightly on 'o' to signal double 'oo' ("good")
        val oPt = g.centres.getValue('o')
        repeat(16) { idx ->
            val dx = if (idx % 2 == 0) 2.0 else -2.0
            pts.add(KeyPoint(oPt.x + dx, oPt.y))
        }
        for (i in 1..6) {
            val t = i / 6.0
            val a = g.centres.getValue('o')
            val b = g.centres.getValue('d')
            pts.add(KeyPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
        }
        val cands = decoder.decode(g, pts)
        assertTrue("Expected 'good' in ${cands.map { it.text }}", cands.any { it.text.equals("good", ignoreCase = true) })
    }

    @Test fun bilingualDecodeUpdatesLangPriorAndConfirmLanguageRespectsBounds() {
        val es = model("es")
        val en = model("en")
        val g = grid("es", 1.0)
        val flow = FlowDecoder(es, secondaryModel = en)
        assertEquals(0.0, flow.langPrior, 1e-9)

        val esCands = flow.decode(g, swipePath(g, "hola"))
        assertEquals("es", esCands.first().language)
        assertEquals("es", flow.lastWinningLanguage)
        assertTrue("Expected langPrior > 0 after Spanish win, was ${flow.langPrior}", flow.langPrior > 0.0)

        flow.langPrior = 0.0
        val enCands = flow.decode(g, swipePath(g, "meeting"))
        assertEquals("en", enCands.first().language)
        assertEquals("en", flow.lastWinningLanguage)
        assertTrue("Expected langPrior < 0 after English win, was ${flow.langPrior}", flow.langPrior < 0.0)

        flow.langPrior = 2.4
        flow.confirmLanguage("es")
        assertEquals(2.5, flow.langPrior, 1e-9)
        flow.langPrior = -2.4
        flow.confirmLanguage("en")
        assertEquals(-2.5, flow.langPrior, 1e-9)

        flow.resetSentence()
        assertEquals(-1.25, flow.langPrior, 1e-9)

        // Same-language secondary must not shift langPrior.
        val single = FlowDecoder(es, secondaryModel = es)
        single.confirmLanguage("es")
        assertEquals(0.0, single.langPrior, 1e-9)

        // Near-tie (< 1.0 nat margin between best primary and best secondary) must not shift langPrior.
        val cognate = listOf("hotel", "color", "local", "total", "final", "normal", "video", "radio", "ideal", "no", "me")
            .firstNotNullOf { word ->
                val p = swipePath(g, word)
                val esC = FlowDecoder(es).decode(g, p).firstOrNull()?.cost ?: return@firstNotNullOf null
                val enC = FlowDecoder(en).decode(g, p).firstOrNull()?.cost ?: return@firstNotNullOf null
                if (kotlin.math.abs(esC - enC) < 2.0) Triple(word, esC, enC) else null
            }
        val (tieWord, esBest, enBest) = cognate
        val targetPrior = ((esBest - enBest) + 0.25).coerceIn(-2.5, 2.5)
        flow.langPrior = targetPrior
        val nearTie = flow.decode(g, swipePath(g, tieWord))
        assertTrue(nearTie.isNotEmpty())
        assertTrue(
            "Expected margin < 1.0 for '$tieWord' (esBest=$esBest, enBest=$enBest, targetPrior=$targetPrior)",
            kotlin.math.abs((esBest - targetPrior * 0.5) - (enBest + targetPrior * 0.5)) < 1.0,
        )
        assertEquals(
            "Near-tie decode for '$tieWord' must not shift langPrior (esBest=$esBest, enBest=$enBest, targetPrior=$targetPrior)",
            targetPrior,
            flow.langPrior,
            1e-9,
        )
        assertTrue("Expected winner languageMargin < 1.0 on near-tie, was ${nearTie.first().languageMargin}",
            nearTie.first().languageMargin < 1.0)

        // updateLangPrior = false preserves langPrior even on a clear bilingual win.
        flow.langPrior = 0.0
        val noPrior = flow.decode(g, swipePath(g, "meeting"), updateLangPrior = false)
        assertEquals("en", noPrior.first().language)
        assertTrue("Expected languageMargin >= 1.0 on clear win, was ${noPrior.first().languageMargin}",
            noPrior.first().languageMargin >= 1.0)
        assertEquals(0.0, flow.langPrior, 1e-9)
    }
}
