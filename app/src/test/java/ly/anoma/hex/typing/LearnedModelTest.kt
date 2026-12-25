package ly.anoma.hex.typing

import java.io.File
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LearnedModelTest {
    @get:Rule val temp = TemporaryFolder()

    private fun model(code: String) = File("src/main/assets/typing/$code.hextm").let {
        TypingModel.file(if (it.exists()) it else File("src/main/assets/typing/en.hextm"), if (it.exists()) code else "en")
    }

    @Test fun learnsUnigramsBigramsAndPersistsToDisk() {
        val file = File(temp.root, "learned.bin")
        val lm = LearnedModel(file)
        repeat(3) {
            lm.recordWord("es", "GanaderiAPP", previousWord = "abrir")
        }
        lm.recordWord("es", "finca", previousWord = "abrir")
        lm.flush()

        val reloaded = LearnedModel(file)
        reloaded.loadSync()
        assertTrue(reloaded.isLearned("es", "GanaderiAPP"))
        assertEquals("GanaderiAPP", reloaded.nextWords("es", "abrir").first())
        assertTrue(reloaded.completions("es", "gan").contains("GanaderiAPP"))
        assertTrue(reloaded.unigramBonus("es", "GanaderiAPP") > 0.0)
    }

    @Test fun literalAcceptanceLearnsWordImmediately() {
        val lm = LearnedModel(File(temp.root, "learned.bin"))
        lm.recordLiteralAcceptance("en", "Zorbex")
        assertTrue(lm.isLearned("en", "Zorbex"))
        assertTrue(lm.completions("en", "zor").contains("Zorbex"))
    }

    @Test fun neverLearnsLongNumericSequencesOrInvalidTokens() {
        val lm = LearnedModel(File(temp.root, "learned.bin"))
        lm.recordWord("en", "1234")
        lm.recordWord("en", "4111111111111111")
        lm.recordWord("en", "pin9876")
        assertFalse(lm.isLearned("en", "1234"))
        assertFalse(lm.isLearned("en", "4111111111111111"))
        assertFalse(lm.isLearned("en", "pin9876"))
    }

    @Test fun clearRemovesAllLearnedDataAndFile() {
        val file = File(temp.root, "learned.bin")
        val lm = LearnedModel(file)
        lm.recordWord("en", "customword", previousWord = "hello")
        lm.recordEmail("stefano@example.com")
        lm.flush()
        assertTrue(file.exists())

        lm.clear()
        assertFalse(lm.isLearned("en", "customword"))
        assertTrue(lm.nextWords("en", "hello").isEmpty())
        assertTrue(lm.emailSuggestions("").isEmpty())
        assertFalse(file.exists())
    }

    @Test fun learnedWordBoostsFlowDecoder() {
        val m = model("en")
        val lm = LearnedModel(File(temp.root, "learned.bin"))
        val decoder = FlowDecoder(m, learned = lm)

        val rows = KeyboardLetters.rows("en").take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = 100.0
        val pitchY = 150.0
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) put(c, KeyPoint((first + i + 0.5) * pitchX, (r + 0.5) * pitchY))
            }
        }
        val grid = KeyGrid(centres, pitchX, pitchY)
        val path = "zorbex".map { centres.getValue(it) }
        decoder.decode(grid, path)
        repeat(4) { lm.recordWord("en", "Zorbex") }
        val candidates = decoder.decode(grid, path)
        assertTrue("Expected Zorbex in ${candidates.map { it.text }}", candidates.any { it.text == "Zorbex" })
    }
    @Test fun quickDataPersistsAndSurvivesClearingTypingHistory() {
        val file = File(temp.root, "quick.bin")
        val lm = LearnedModel(file)
        lm.putQuickData("Cédula", "V-25678901")
        lm.putQuickData("Correo", "stefano@anoma.ly")
        lm.putQuickData("Cuenta", "01020552210000123456")
        lm.recordWord("es", "finca")
        lm.flush()

        val reloaded = LearnedModel(file)
        reloaded.loadSync()
        assertEquals(3, reloaded.quickData().size)
        assertTrue(reloaded.personalTokenSuggestions("25", null).contains("V-25678901"))
        assertTrue(reloaded.personalTokenSuggestions("cor", null).contains("stefano@anoma.ly"))
        assertTrue(reloaded.personalTokenSuggestions("", "cédula").contains("V-25678901"))
        assertTrue(reloaded.personalTokenSuggestions("", "cuenta:").contains("01020552210000123456"))

        reloaded.clear()
        assertTrue(reloaded.quickData().isNotEmpty())
        assertFalse(reloaded.isLearned("es", "finca"))
        reloaded.removeQuickData("V-25678901")
        assertFalse(reloaded.quickData().any { it.value == "V-25678901" })
    }

    @Test fun personalTokensPersistWithSessionPromotionAndSafety() {
        val file = File(temp.root, "tokens.bin")
        val lm = LearnedModel(file)
        lm.recordPersonalToken("12.345.678", "one")
        lm.recordPersonalToken("12.345.678", "one")
        assertFalse(lm.personalTokenSuggestions("12", null).contains("12.345.678"))
        lm.recordPersonalToken("12.345.678", "two")
        assertTrue(lm.personalTokenSuggestions("12", null).contains("12.345.678"))
        lm.flush()

        val reloaded = LearnedModel(file)
        reloaded.loadSync()
        assertTrue(reloaded.personalTokenSuggestions("123", null).contains("12.345.678"))
        assertTrue(reloaded.personalTokenSuggestions("", "documento").contains("12.345.678"))
    }

    @Test fun spatialDecoderReadsLearnedWordsOutsideTheBundledLexicon() {
        val m = model("en")
        val lm = LearnedModel(File(temp.root, "spatial.bin"))
        repeat(3) { lm.recordWord("en", "Zorbex") }
        val decoder = SpatialDecoder(m).apply { learned = lm }
        val rows = KeyboardLetters.rows("en").take(3)
        val columns = maxOf(rows[0].length, rows[1].length)
        val pitchX = 100.0; val pitchY = 150.0
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (columns - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) put(c, KeyPoint((first + i + 0.5) * pitchX, (r + 0.5) * pitchY))
            }
        }
        val grid = KeyGrid(centres, pitchX, pitchY)
        // The text says zorbec, but the last tap landed squarely on x.
        val taps = ("zorbe" + "x").map { val p = centres.getValue(it); decoder.score(grid, p.x, p.y) }
        val decision = decoder.decide("zorbec", taps, previous = -1, swears = false)
        assertTrue("Expected Zorbex in ${decision.readings.map { it.text }}",
            decision.replace == "Zorbex" || decision.readings.any { it.text == "Zorbex" })
    }

    @Test fun wordsOfLengthUsesTheLengthIndexAndFiltersSingleUses() {
        val lm = LearnedModel(File(temp.root, "lengths.bin"))
        repeat(2) { lm.recordWord("en", "alpha") }
        repeat(2) { lm.recordWord("en", "zebra") }
        lm.recordWord("en", "gamma")

        val five = lm.wordsOfLength("en", 5)
        assertTrue(five.any { it.first == "alpha" })
        assertTrue(five.any { it.first == "zebra" })
        assertFalse(five.any { it.first == "gamma" })
        assertTrue(five.all { it.first.length == 5 && it.second >= 2 })
    }

    @Test fun loadSyncSkipsAnAlreadyLoadedModelUnlessForced() {
        val file = File(temp.root, "reload.bin")
        val lm = LearnedModel(file)
        repeat(2) { lm.recordWord("en", "before") }
        lm.flush()

        val reloaded = LearnedModel(file)
        reloaded.loadSync()
        assertTrue(reloaded.isLearned("en", "before"))
        file.writeText("HXLM\t1\nU\ten\tforced\tForced\t2\t1\n", Charsets.UTF_8)

        reloaded.loadSync()
        assertFalse(reloaded.isLearned("en", "forced"))
        reloaded.loadSync(force = true)
        assertTrue(reloaded.isLearned("en", "forced"))
    }

    @Test fun sentenceStartTitleCaseStoresLowercaseWhileInternalCapsStay() {
        val lm = LearnedModel(File(temp.root, "sentence_case.bin"))
        lm.recordWord("es", "Cuando", sentenceStart = true)
        lm.recordWord("es", "Porque", sentenceStart = true)
        lm.recordWord("es", "GanaderiAPP", sentenceStart = true)
        assertEquals("cuando", lm.display("es", "cuando"))
        assertEquals("porque", lm.display("es", "porque"))
        assertEquals("GanaderiAPP", lm.display("es", "ganaderiapp"))
    }

    @Test fun healsPoisonedDiskTitleCaseEntryOnLowercaseOrSentenceStartRecord() {
        val file = File(temp.root, "poisoned.bin")
        file.writeText(
            "HXLM\t1\nU\tes\tporque\tPorque\t5\t1\nU\tes\tcuando\tCuando\t3\t1\n",
            Charsets.UTF_8,
        )
        val lm = LearnedModel(file)
        lm.loadSync()
        assertEquals("Porque", lm.display("es", "porque"))

        lm.recordWord("es", "porque", sentenceStart = false)
        lm.recordWord("es", "Cuando", sentenceStart = true)
        assertEquals("porque", lm.display("es", "porque"))
        assertEquals("cuando", lm.display("es", "cuando"))
    }

    @Test fun topPersonalTermsCombinesAliasesAndUnigramsDedupedAndBounded() {
        var now = 1_000L
        val lm = LearnedModel(File(temp.root, "top_terms.dat"), clock = { now })
        assertTrue(lm.recordAsrAlias("open code", "OpenCode"))
        assertTrue(lm.recordAsrAlias("open code", "OpenCode")) // count = 2, sorted ahead of Vocalia
        now = 2_000L
        assertTrue(lm.recordAsrAlias("bocalia", "Vocalia"))
        repeat(5) { lm.recordWord("es", "opencode") } // case-insensitive duplicate of alias
        repeat(4) { lm.recordWord("es", "GanaderiAPP") }
        repeat(3) { lm.recordWord("es", "Corralito") }
        lm.recordWord("es", "unavez") // count == 1 excluded
        repeat(3) { lm.recordWord("en", "EnglishOnly") } // other language excluded
        lm.demoteWord("es", "Corralito", penalty = 2) // demoted excluded

        val terms = lm.topPersonalTerms("es", limit = 4)
        assertEquals(listOf("OpenCode", "Vocalia", "GanaderiAPP"), terms)
        assertEquals(2, lm.topPersonalTerms("es", limit = 2).size)
        assertTrue(lm.topPersonalTerms("es", limit = 0).isEmpty())
    }

    @Test fun flushBlockingCompletesSynchronouslyAndReturnsFalseOnTimeout() {
        val file = File(temp.root, "flush_blocking.dat")
        val syncLm = LearnedModel(file)
        repeat(2) { syncLm.recordWord("es", "Zorbex") }
        assertTrue(syncLm.flushBlocking(250L))
        assertTrue(file.isFile)

        val blockedExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-blocked").apply { isDaemon = true }
        }
        try {
            val started = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            blockedExecutor.execute {
                started.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS))
            val asyncLm = LearnedModel(File(temp.root, "flush_timeout.dat"), background = blockedExecutor)
            asyncLm.recordWord("es", "Timed")
            assertFalse(asyncLm.flushBlocking(timeoutMs = 30L))
            release.countDown()
            assertTrue(asyncLm.flushBlocking(timeoutMs = 1_000L))
        } finally {
            blockedExecutor.shutdownNow()
        }
    }

}
