package ly.anoma.hex.typing

import android.view.inputmethod.EditorInfo
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import ly.anoma.hex.keyboard.EditObserver
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TypingFixesRegressionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun model(code: String) =
        TypingModel.file(File("src/main/assets/typing/$code.hextm"), code)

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
        return KeyGrid(centres, pitchX, pitchY)
    }

    private fun TypingWord.tapWord(g: KeyGrid, text: String) {
        for (c in text) {
            val pt = g.centres.getValue(c.lowercaseChar())
            letter(c.toString(), pt.x, pt.y, g)
        }
    }

    private fun TypingWord.typeSentence(g: KeyGrid, sentence: String): String {
        val out = StringBuilder()
        var current = StringBuilder()
        reset("")
        for (ch in sentence) {
            if (ch == ' ') {
                if (current.isNotEmpty()) {
                    val fix = finish(' ')
                    if (fix != null) {
                        val base = out.toString().dropLast(fix.original.length)
                        out.setLength(0)
                        out.append(base).append(fix.replacement)
                    }
                    current.setLength(0)
                }
                out.append(' ')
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

    @Test fun isLearnedNeverSuppressesEnglishFixesOrCapitalization() {
        val lm = LearnedModel(File(temp.root, "learned_caps.dat"))
        repeat(4) {
            lm.recordWord("en", "i")
            lm.recordWord("en", "monday")
            lm.recordWord("en", "zorbex")
            lm.recordWord("de", "haus")
        }

        val enGrid = grid("en")
        val enWord = TypingWord(SpatialDecoder(model("en")), spatial = true, learned = lm)
        enWord.reset("hello ")
        enWord.tapWord(enGrid, "i")
        assertEquals("I", enWord.replacement())

        enWord.reset("see you ")
        enWord.tapWord(enGrid, "monday")
        assertEquals("Monday", enWord.replacement())

        enWord.reset("hello ")
        enWord.tapWord(enGrid, "zorbex")
        assertNull(enWord.replacement())

        val deGrid = grid("de")
        val deWord = TypingWord(SpatialDecoder(model("de")), spatial = true, learned = lm)
        deWord.reset("das ")
        deWord.tapWord(deGrid, "haus")
        assertEquals("Haus", deWord.replacement())
    }

    @Test fun isBlockedTokenRejectsWhitespaceUrlsAndDomains() {
        val blocked = listOf(
            "foo bar",
            "hello\tworld",
            "http://example.com",
            "https://anoma.ly/path",
            "www.example.com",
            "ftp://host",
            "example.com",
            "example.com/login",
            "a/b",
        )
        for (tok in blocked) {
            assertTrue("Expected blocked: $tok", LearnedModel.isBlockedToken(tok))
        }
        assertFalse(LearnedModel.isBlockedToken("GanaderiAPP"))
        assertFalse(LearnedModel.isBlockedToken("don't"))
    }

    @Test fun flushBeforeLoadSyncPreservesExistingFileAndNonExistentTempStillFlushes() {
        val existing = File(temp.root, "existing.dat")
        existing.writeText("HXLM\t2\nU\ten\tsaved\tsaved\t5\t100\n", Charsets.UTF_8)

        val unLoaded = LearnedModel(existing)
        unLoaded.recordWord("en", "overwrite")
        unLoaded.flush()

        val disk = existing.readText(Charsets.UTF_8)
        assertTrue("Existing file must not be overwritten before loadSync", disk.contains("\tsaved\t"))
        assertFalse(disk.contains("\toverwrite\t"))

        // Fresh temp file that does not exist yet must still flush without requiring loadSync()
        val fresh = File(temp.root, "fresh.dat")
        val freshLm = LearnedModel(fresh)
        repeat(2) { freshLm.recordWord("en", "firstword") }
        freshLm.flush()
        repeat(2) { freshLm.recordWord("en", "secondword") }
        freshLm.flush()

        val reloaded = LearnedModel(fresh)
        reloaded.loadSync()
        assertTrue(reloaded.isLearned("en", "firstword"))
        assertTrue(reloaded.isLearned("en", "secondword"))
    }

    @Test fun flushDoesNotOverwriteDiskAfterLoadFailure() {
        val file = File(temp.root, "unreadable.dat")
        file.writeText("HXLM\t2\nU\ten\tkeepme\tkeepme\t4\t10\n", Charsets.UTF_8)
        if (!file.setReadable(false)) return // skip on filesystems ignoring chmod
        try {
            val lm = LearnedModel(file)
            lm.loadSync()
            lm.recordWord("en", "wipe")
            lm.flush()
        } finally {
            file.setReadable(true)
        }
        val text = file.readText(Charsets.UTF_8)
        assertTrue("Disk file must remain intact after failed load", text.contains("\tkeepme\t"))
        assertFalse(text.contains("\twipe\t"))
    }

    @Test fun acceptablePersonalTokenRejectsOtpsHexAndHighEntropyStringsAndExpandedSensitiveHints() {
        val lm = LearnedModel(File(temp.root, "secrets.dat"))
        val rejected = listOf(
            "1234567",
            "12345678",
            "987654321012",
            "3f8a92c1d4e70b5e9a12",
            "3F8A92C1D4E70B5E9A12",
            "ABCD12345678",
            "ABCD-1234-5678",
            "aB3dE5fG7h",
        )
        for (tok in rejected) {
            lm.recordPersonalToken(tok, "s1")
            lm.recordPersonalToken(tok, "s2")
            assertTrue("Expected rejected personal token: $tok", lm.personalTokenSuggestions(tok.take(4), null).isEmpty())
        }

        // Explicitly pinned quick data bypasses auto-learning restrictions
        lm.putQuickData("Backup", "12345678")
        assertTrue(lm.personalTokenSuggestions("1234", null).contains("12345678"))

        val sensitiveHints = listOf(
            "one-time code",
            "one time password",
            "Auth code",
            "Backup code",
            "Código de respaldo",
            "SSN",
            "Routing number",
            "SWIFT code",
            "Bearer token",
            "api-key",
            "api key",
        )
        for (hint in sensitiveHints) {
            assertTrue("Expected sensitive hint: $hint", LearnedModel.isSensitiveEditor(EditorInfo().apply { hintText = hint }))
        }
    }

    @Test fun spanishContextWordsAvoidFalseAccents() {
        val es = grid("es")
        val w = TypingWord(SpatialDecoder(model("es")), spatial = true)
        assertEquals("para mi casa ", w.typeSentence(es, "para mi casa "))
        assertEquals("con mi familia ", w.typeSentence(es, "con mi familia "))
        assertEquals("para mi mamá ", w.typeSentence(es, "para mi mamá "))
        assertEquals("como te dije ", w.typeSentence(es, "como te dije "))
        assertEquals("como esta casa ", w.typeSentence(es, "como esta casa "))
        assertEquals("para mí es ", w.typeSentence(es, "para mi es "))
        assertEquals("¿cómo está ", w.typeSentence(es, "¿como esta "))
        assertEquals("preguntó cómo está ", w.typeSentence(es, "preguntó como esta "))
    }

    @Test fun editObserverUsesEpochClockOnUndoRedactsSecretsGuardsCommonPhrasesAndResolvesFastSend() {
        var epoch = 1_700_000_000_000L
        var monotonic = 5_000L
        val lm = LearnedModel(File(temp.root, "obs.dat"), clock = { epoch })
        val common = setOf("de", "casa", "la", "con", "es", "hoy")
        val obs = EditObserver(lm, clock = { monotonic }) { _, w -> w in common }

        obs.onUndoRecorded("en", "zorbex", "zorbec")
        assertEquals(epoch, lm.recentCorrections(1).first().timestamp)

        // sentenceStart forwarded through recordCorrection
        lm.recordCorrection("es", "porqur", "Porque", source = "edit", sessionId = "s1", sentenceStart = true)
        assertEquals("porque", lm.display("es", "porque"))

        // Common 2-word phrase alias must NOT become globally active on a single session
        obs.onDictationInserted("Inicio ", "la de casa hoy", "la de casa hoy", "m", "es", "s1")
        obs.resolveDictation("Inicio la DeKasa hoy") { it in common }
        assertNull("Single-session common 2-word alias must stay pending", lm.asrAliasMap()["de casa"])

        // Second distinct session promotes it
        obs.onDictationInserted("Inicio ", "la de casa hoy", "la de casa hoy", "m", "es", "s2")
        obs.resolveDictation("Inicio la DeKasa hoy") { it in common }
        assertEquals("DeKasa", lm.asrAliasMap()["de casa"])

        // Secret redaction in CorrectionEvent, lastIndexOf(anchorBefore), trailing text trimming, and fast editor action
        val secret = "sk-1234567890abcdef1234"
        obs.onDictationInserted("Ok ", "usa bocalia $secret hoy", "usa bocalia $secret hoy", "whisper", "es", "s3")
        obs.onEditorAction("Ok viejo Ok usa Vocalia $secret hoy gracias luego")
        val ev = lm.recentCorrections(1).first()
        assertFalse("rawAsr must be redacted: ${ev.rawAsr}", ev.rawAsr.contains(secret))
        assertFalse("hexOutput must be redacted: ${ev.hexOutput}", ev.hexOutput.contains(secret))
        assertFalse("userFinal must be redacted: ${ev.userFinal}", ev.userFinal.contains(secret))
        assertFalse("Trailing follow-up text must not bleed into userFinal: ${ev.userFinal}", ev.userFinal.contains("gracias"))
        assertEquals("Vocalia", lm.asrAliasMap()["bocalia"])
    }

    @Test fun spatialDecoderScoresAllMatchingLengthLearnedWordsBeforeTakingTop12() {
        val m = model("en")
        val g = grid("en")
        val lm = LearnedModel(File(temp.root, "spatial_top12.dat"))
        val decoys = listOf(
            "qzxvbn", "wjklmn", "pytrwq", "asdfgh", "mnbvcx", "plokij",
            "uhbygv", "tfcrdx", "eszwqa", "zxcvbn", "ghjklp", "poiuyt",
            "lkjhgf", "qazwsx",
        )
        for (d in decoys) repeat(5) { lm.recordWord("en", d) }
        // Target word has lower count (would be past index 12 in frequency order) but exact taps!
        repeat(2) { lm.recordWord("en", "zorbex") }
        repeat(3) { lm.recordWord("en", "zorbeo") }
        lm.demoteWord("en", "zorbeo", penalty = 2)

        val decoder = SpatialDecoder(m).apply { learned = lm }
        val taps = "zorbex".map { c -> g.centres.getValue(c).let { decoder.score(g, it.x, it.y) } }
        val decision = decoder.decide("zorbec", taps, previous = -1, swears = false)
        assertTrue("Expected zorbex in ${decision.readings.map { it.text }}",
            decision.replace.equals("zorbex", ignoreCase = true) || decision.readings.any { it.text.equals("zorbex", ignoreCase = true) })
        assertFalse("Demoted zorbeo must be skipped", decision.readings.any { it.text.equals("zorbeo", ignoreCase = true) })
    }

    @Test fun flowDecoderHandlesContractions() {
        val en = model("en")
        val enGrid = grid("en")
        val enFlow = FlowDecoder(en)
        for (word in listOf("don't", "can't", "didn't")) {
            val path = word.filter { it != '\'' }.map { enGrid.centres.getValue(it) }
            val cands = enFlow.decode(enGrid, path).map { it.text.lowercase() }
            assertTrue("Expected contraction '$word' in $cands", word in cands)
        }

        val fr = model("fr")
        val frGrid = grid("fr")
        val frFlow = FlowDecoder(fr)
        val path = "cest".map { frGrid.centres.getValue(it) }
        val frCands = frFlow.decode(frGrid, path).map { it.text.lowercase() }
        assertTrue("Expected contraction \"c'est\" in $frCands", "c'est" in frCands)
    }

    @Test fun emojiPredictorSupportsTwoCharExactKeywordsAndSharedPrimaryPrefixes() {
        val file = File("src/main/assets/emoji/emoji_kw.tsv")
        val assetLexicon = file.inputStream().use(EmojiLexicon::load)
        val predictor = EmojiPredictor(assetLexicon)

        for (kw in listOf("ok", "no", "si", "ai", "te", "tv")) {
            assertNotNull("Expected emoji for 2-char keyword '$kw'", predictor.predict(kw, null, afterSpace = false, canLearn = true))
        }
        assertNull("Non-exact 2-char prefix must remain null", predictor.predict("ca", null, afterSpace = false, canLearn = true))

        val sharedLexicon = EmojiLexicon.load(
            ByteArrayInputStream("fuego\t🔥,💥\nfuegos\t🔥,🎆\nparar\t🛑\nparada\t🚌\n".toByteArray(Charsets.UTF_8))
        )
        assertEquals(listOf("🔥", "💥"), sharedLexicon.lookupFolded("fueg"))
        assertNull("Disagreeing primary emojis must return null", sharedLexicon.lookupFolded("para"))

        val mixedLexicon = EmojiLexicon.load(
            ByteArrayInputStream("correr\t🏃\ncorriendo\t🏃,💨\n".toByteArray(Charsets.UTF_8))
        )
        assertEquals(listOf("🏃"), mixedLexicon.lookupFolded("corr"))

        // Concurrent EmojiFrequencyStore writes must never lose updates or corrupt the file
        val freqFile = File(temp.root, "concurrent_emoji.freq")
        val store = EmojiFrequencyStore(freqFile)
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        repeat(4) {
            pool.execute {
                try {
                    repeat(25) { store.increment("🔥") }
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(100, EmojiFrequencyStore(freqFile).count("🔥"))
    }

    @Test fun typingModelCachesRemainThreadSafeUnderConcurrency() {
        val m = model("en")
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(4) { t ->
            pool.execute {
                try {
                    for (prefix in listOf("a", "t", "th", "s", "c", "w", "")) {
                        m.completions(prefix, swears = t % 2 == 0, previous = -1)
                        if (prefix.length == 1) m.completionsAfter(prefix, -1, swears = false)
                        m.continuations(prefix)
                    }
                    m.child(0, m.size, 0, m.code('t'))
                } catch (e: Throwable) {
                    errors.add(e)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
    }

    @Test fun clearAllowsSubsequentFlushToPersistAfterLoadAsync() {
        val file = File(temp.root, "learned_clear_flush.dat")
        val seed = LearnedModel(file, Executors.newSingleThreadExecutor())
        seed.recordWord("en", "initialword", weight = 3)
        seed.flush()
        assertTrue(file.isFile)

        val exec = Executors.newSingleThreadExecutor()
        val lm = LearnedModel(file, exec)
        lm.loadAsync()
        lm.clear()
        // Wait for queued loadAsync task to finish without stalling loadPending.
        val done = CountDownLatch(1)
        exec.execute { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))

        lm.recordWord("en", "afterclear", weight = 3)
        lm.flush()
        exec.shutdown()

        val reloaded = LearnedModel(file, Executors.newSingleThreadExecutor())
        reloaded.loadSync(force = true)
        assertTrue("Expected afterclear to persist after clear()+loadAsync()", reloaded.isLearned("en", "afterclear"))
        assertFalse("Expected initialword to stay cleared", reloaded.isLearned("en", "initialword"))
    }

    @Test fun dictationResolverDropsSensitiveSecretsAndDoesNotLeakFromOrTo() {
        val file = File(temp.root, "dictation_secret_guard.dat")
        val lm = LearnedModel(file, Executors.newSingleThreadExecutor())
        var now = 1_700_000_000_000L
        val obs = EditObserver(lm, clock = { now })

        obs.onDictationInserted(
            anchorBefore = "",
            hexOutput = "mi clave es supersecretpass",
            rawAsr = "mi clave es supersecretpass",
            asrModelId = "whisper-small",
            language = "es",
            sessionId = "s1",
        )
        now += 100L
        obs.resolveDictation("mi clave es myrealpassword") { false }

        assertTrue("Sensitive dictation must not persist CorrectionEvent", lm.recentCorrections().isEmpty())
        assertTrue("Sensitive dictation must not persist ASR aliases", lm.asrAliases().isEmpty())

        // Adjacent redacted secret must not leak as prevTok into bigrams when fixing a following word.
        obs.onDictationInserted(
            anchorBefore = "",
            hexOutput = "mi clave es supersecretpass munto",
            rawAsr = "mi clave es supersecretpass munto",
            asrModelId = "whisper-small",
            language = "es",
            sessionId = "s2",
        )
        now += 100L
        obs.resolveDictation("mi clave es supersecretpass mundo") { false }
        lm.flush()
        val persisted = if (file.isFile) file.readText(Charsets.UTF_8) else ""
        assertFalse("Redacted adjacent secret must not enter bigrams: $persisted", persisted.contains("supersecretpass"))
        assertEquals("mundo", lm.asrAliasMap()["munto"])
    }

    @Test fun acceptablePersonalTokenBlocksStripeAndSlackPrefixes() {
        val file = File(temp.root, "token_prefixes.dat")
        val lm = LearnedModel(file, Executors.newSingleThreadExecutor())
        for (tok in listOf(
            "sk_live_1234567890abcdef",
            "sk_test_1234567890abcdef",
            "xoxc-1234567890-abcdef",
            "xoxd-1234567890-abcdef",
        )) {
            lm.recordPersonalToken(tok, "s1")
            lm.recordPersonalToken(tok, "s2")
            assertTrue("Expected blocked personal token: $tok", lm.personalTokenSuggestions(tok.take(3), null).isEmpty())
        }
    }

    @Test fun spatialDecoderAllowsOneEditDamerauLevenshteinAgainstLearnedWords() {
        val m = model("en")
        val g = grid("en")
        val lm = LearnedModel(File(temp.root, "spatial_dl1.dat"))
        repeat(4) { lm.recordWord("en", "Zorbex") }
        val decoder = SpatialDecoder(m).apply { learned = lm }

        val omitted = "zorbx".map { c -> g.centres.getValue(c).let { decoder.score(g, it.x, it.y) } }
        val dec = decoder.decide("zorbx", omitted, previous = -1, swears = false)
        assertTrue("Expected Zorbex for 1-edit 'zorbx' in ${dec.readings.map { it.text }} / ${dec.replace}",
            dec.replace.equals("Zorbex", ignoreCase = true) || dec.readings.any { it.text.equals("Zorbex", ignoreCase = true) })
    }

    @Test fun mergeBranchInFinishSetsPrimaryWinningLanguageAndUpdatesLangPrior() {
        val en = model("en")
        val es = model("es")
        val base = grid("en")
        val g = KeyGrid(
            centres = base.centres,
            pitchX = base.pitchX,
            pitchY = base.pitchY,
            space = KeyRect(2.0 * base.pitchX, 3.0 * base.pitchY, 8.0 * base.pitchX, 4.0 * base.pitchY),
        )
        val w = TypingWord(SpatialDecoder(en), spatial = true, secondaryDecoder = SpatialDecoder(es))
        w.langPrior = 0.0

        // Space tapped on 'c' (just above the spacebar) merges "deli" + "ate" -> "delicate".
        w.reset("")
        w.tapWord(g, "deli")
        val cPt = g.centres.getValue('c')
        val spaceTap = KeyPoint(cPt.x, cPt.y)
        val firstFix = w.finish(' ', space = spaceTap, grid = g)
        val afterFirst = if (firstFix != null) firstFix.replacement + " " else "deli "
        w.reset(afterFirst)
        w.langPrior = -1.0
        w.tapWord(g, "ate")
        val mergedFix = w.finish(' ')
        assertNotNull("Expected merge correction for 'deli ate' -> 'delicate'", mergedFix)
        assertEquals("delicate", mergedFix!!.replacement.lowercase())
        assertEquals("en", mergedFix.language)
        assertEquals("en", w.lastWinningLanguage)
        assertTrue("Expected langPrior > -1.0 after English merge, was ${w.langPrior}", w.langPrior > -1.0)
    }

    @Test fun boundaryAndStartsSentenceSupportSpanishOpeningsAndAbbreviations() {
        for (c in listOf('¿', '¡', '«', '—', '–')) {
            assertTrue("Expected boundary('$c')", TypingWord.boundary(c))
        }
        val es = TypingWord(SpatialDecoder(model("es")), spatial = true)
        for (before in listOf("¿", "¡", "«", "—", "–")) {
            assertTrue("Expected startsWord('$before')", es.startsWord(before))
        }

        // Opening marks at start or after sentence-ending punctuation start a sentence.
        for (before in listOf("", "¿", "¡", "«", "— ", "Hola. ¿", "Hola. ¡", "Hola. «", "Hola. — ", "Hola. \"¿", "Hola. (“")) {
            assertTrue("Expected startsSentence(\"$before\") == true", TypingWord.startsSentence(before))
        }
        // Opening marks mid-sentence stay false.
        for (before in listOf("Hola ¿", "Hola «", "Hola — ", "Hola. ¿como")) {
            assertFalse("Expected startsSentence(\"$before\") == false", TypingWord.startsSentence(before))
        }
        // Spanish and English abbreviations + initial chains stay false.
        for (before in listOf(
            "Sr. ", "Sra. ", "Srta. ", "Dr. ", "Dra. ", "Ud. ", "Uds. ", "pág. ", "pag. ",
            "ej. ", "núm. ", "num. ", "tel. ", "Av. ", "etc. ", "vs. ", "Mr. ", "Mrs. ", "Ms. ",
            "Prof. ", "St. ", "No. ", "fig. ", "p. ej. ", "e.g. ", "i.e. ", "U.S. ",
        )) {
            assertFalse("Expected startsSentence(\"$before\") == false", TypingWord.startsSentence(before))
        }
    }

    @Test fun explicitAndRestoredAllowFixesWhileUndoneLiteralBlocksUntilCleared() {
        val es = model("es")
        val en = model("en")
        val gEs = grid("es")
        val wEs = TypingWord(SpatialDecoder(es), spatial = true)

        // explicit() does not block staticFix, Capitals, or ContextWords.
        wEs.reset("hola ")
        wEs.explicit("tambien")
        assertEquals("también", wEs.replacement())

        wEs.reset("¿")
        wEs.explicit("como")
        assertEquals("cómo", wEs.replacement())

        val wEn = TypingWord(SpatialDecoder(en), spatial = true)
        wEn.reset("see you ")
        wEn.explicit("monday")
        assertEquals("Monday", wEn.replacement())

        // restored() allows staticFix / ContextWords / Capitals by default.
        wEs.restored("tambien", "hola ")
        assertEquals("también", wEs.replacement())
        wEn.restored("monday", "see you ")
        assertEquals("Monday", wEn.replacement())

        // restored(..., undone = true) blocks autocorrect until pop() empties the word or reset().
        wEs.restored("tambien", "hola ", undone = true)
        assertNull(wEs.replacement())
        repeat("tambien".length) { wEs.pop() }
        assertEquals("", wEs.token)
        wEs.tapWord(gEs, "tambien")
        assertEquals("también", wEs.replacement())
    }
}
