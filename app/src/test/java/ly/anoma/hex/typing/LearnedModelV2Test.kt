package ly.anoma.hex.typing

import android.view.inputmethod.EditorInfo
import java.io.File
import ly.anoma.hex.keyboard.KeyboardLetters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LearnedModelV2Test {
    @get:Rule val temp = TemporaryFolder()

    private fun model(code: String) = File("src/main/assets/typing/$code.hextm").let {
        TypingModel.file(if (it.exists()) it else File("src/main/assets/typing/en.hextm"), if (it.exists()) code else "en")
    }

    @Test fun writesV2AndReadsLegacyV1AndPersistsAllNewRecordsAndBoundedLog() {
        val dir = temp.newFolder("v2")
        val file = File(dir, "hex_learned_v1.dat")
        var now = 1_000L
        val lm = LearnedModel(file, clock = { now })

        lm.recordCorrection("en", "teh", "the", previousWord = "in", source = "edit", sessionId = "s1", isCommonFrom = false)
        assertNull(lm.correctionTarget("en", "teh"))
        assertEquals("the", lm.correctionSuggestion("en", "teh"))

        now = 2_000L
        lm.recordCorrection("en", "teh", "the", previousWord = "in", source = "edit", sessionId = "s2", isCommonFrom = false)
        assertEquals("the", lm.correctionTarget("en", "teh"))

        assertTrue(lm.recordAsrAlias("bocalia", "Vocalia"))
        assertTrue(lm.recordAsrAlias("open code", "OpenCode"))
        lm.setStyleProfile("Prefiere\ttildes <tag>\ny tono directo." + "x".repeat(400))
        lm.flush()

        val raw = file.readText(Charsets.UTF_8)
        assertTrue(raw.startsWith("HXLM\t2\n"))
        assertTrue(raw.contains("\nC\ten\tteh\tthe\t2\t2\ts2\t2000\n"))
        assertTrue(raw.contains("\nD\ten\tteh\t2\t2000\n"))
        assertTrue(raw.contains("\nA\tbocalia\tbocalia\tVocalia\t1\t2000\n"))
        assertTrue(File(dir, "hex_corrections_v1.tsv").isFile)

        val reloaded = LearnedModel(file, clock = { now })
        reloaded.loadSync()
        assertEquals("the", reloaded.correctionTarget("en", "teh"))
        assertTrue(reloaded.isDemoted("en", "teh"))
        assertEquals(4.0, reloaded.demotionPenalty("en", "teh"), 0.001)
        assertEquals("Vocalia", reloaded.asrAliasMap()["bocalia"])
        assertEquals(listOf("Vocalia", "OpenCode"), reloaded.asrCanonicalTerms())
        val profile = reloaded.styleProfile()
        assertFalse('<' in profile || '>' in profile || '\n' in profile || '\t' in profile)
        assertTrue(profile.length <= 320)
        assertEquals(2, reloaded.pendingConsolidationCount(0L))
        assertEquals(1, reloaded.pendingConsolidationEvents(1_500L).size)
        reloaded.removeCorrectionEvent(1_000L)
        assertEquals(1, reloaded.recentCorrections().size)

        // Legacy v1 remains readable
        val v1File = File(temp.root, "v1.dat")
        v1File.writeText("HXLM\t1\nU\tes\tzorbex\tZorbex\t3\t100\n", Charsets.UTF_8)
        val v1 = LearnedModel(v1File)
        v1.loadSync()
        assertTrue(v1.isLearned("es", "Zorbex"))
    }

    @Test fun migratesLegacyDatAndTsvOnceWhenTargetAbsent() {
        val legacyDir = temp.newFolder("legacy")
        val targetDir = temp.newFolder("nobackup")
        File(legacyDir, "hex_learned_v1.dat").writeText("HXLM\t1\nU\ten\tzorbex\tZorbex\t3\t50\n", Charsets.UTF_8)
        File(legacyDir, "hex_corrections_v1.tsv").writeText("500\tedit\ten\tteh\tthe\n", Charsets.UTF_8)

        val targetFile = File(targetDir, "hex_learned_v1.dat")
        val lm = LearnedModel(targetFile, legacyDir = legacyDir)
        lm.loadSync()

        assertTrue(targetFile.isFile)
        assertTrue(File(targetDir, "hex_corrections_v1.tsv").isFile)
        assertFalse(File(legacyDir, "hex_learned_v1.dat").exists())
        assertTrue(lm.isLearned("en", "Zorbex"))
        assertEquals(1, lm.recentCorrections().size)
    }

    @Test fun asrAliasEnforcesDepth1DagCommonWordAndContentGuards() {
        val lm = LearnedModel(File(temp.root, "aliases.dat"))
        assertFalse(lm.recordAsrAlias("a", "Vocalia")) // too short
        assertFalse(lm.recordAsrAlias("uno dos tres cuatro cinco seis siete", "X")) // >6 words
        assertFalse(lm.recordAsrAlias("casa", "Kasa", isCommonFrom = true)) // common single word
        assertTrue(lm.recordAsrAlias("de casa", "DeKasa", isCommonFrom = true)) // multi-word allowed
        assertFalse(lm.recordAsrAlias("1234", "Mil"))
        assertFalse(lm.recordAsrAlias("user@mail.com", "Mail"))
        assertFalse(lm.recordAsrAlias("https://x.com", "Equis"))
        assertFalse(lm.recordAsrAlias("www.x.com", "Equis"))
        assertFalse(lm.recordAsrAlias("Vocalía", "vocalia")) // self-loop after fold

        assertTrue(lm.recordAsrAlias("bocalia", "Vocalia"))
        assertFalse(lm.recordAsrAlias("Vocalia", "Otra")) // depth-1 DAG: B -> C rejected
        assertFalse(lm.recordAsrAlias("vocale", "bocalia")) // depth-1 DAG: X -> A rejected
        assertFalse(lm.recordAsrAlias("Vocalia", "bocalia")) // reverse cycle rejected
    }

    @Test fun lexiconRevisionBumpsOnlyOnThresholdCrossDemotionOrClear() {
        val lm = LearnedModel(File(temp.root, "rev.dat"))
        val r0 = lm.lexiconRevision
        lm.recordWord("en", "alpha") // add (count=1) does not expose word to decoders yet
        assertEquals(r0, lm.lexiconRevision)

        lm.recordWord("en", "alpha") // cross <2 -> >=2
        val r1 = lm.lexiconRevision
        assertTrue(r1 > r0)

        lm.recordWord("en", "alpha") // routine increment of already-learned word
        assertEquals(r1, lm.lexiconRevision)

        lm.recordWord("en", "alpha")
        assertEquals(r1, lm.lexiconRevision)

        lm.demoteWord("en", "alpha", penalty = 2) // demotion
        val r2 = lm.lexiconRevision
        assertTrue(r2 > r1)

        lm.clear()
        assertTrue(lm.lexiconRevision > r2)
    }

    @Test fun demotionSuppressesTypingAndFlowAndClearPreservesQuickData() {
        val dir = temp.newFolder("clear_test")
        val file = File(dir, "hex_learned_v1.dat")
        val lm = LearnedModel(file)
        lm.putQuickData("Cédula", "V-25678901")
        repeat(2) { lm.recordWord("en", "Zorbex") }
        assertTrue(lm.isLearned("en", "Zorbex"))

        lm.demoteWord("en", "Zorbex", penalty = 2)
        assertTrue(lm.isDemoted("en", "Zorbex"))
        assertFalse(lm.isLearned("en", "Zorbex"))
        assertEquals(4.0, lm.demotionPenalty("en", "Zorbex"), 0.001)

        val m = model("en")
        val flow = FlowDecoder(m, learned = lm)
        val rows = KeyboardLetters.rows("en").take(3)
        val cols = maxOf(rows[0].length, rows[1].length)
        val centres = buildMap {
            for ((r, letters) in rows.withIndex()) {
                val first = (cols - letters.length) / 2.0
                for ((i, c) in letters.withIndex()) put(c, KeyPoint((first + i + 0.5) * 100.0, (r + 0.5) * 150.0))
            }
        }
        val grid = KeyGrid(centres, 100.0, 150.0)
        val candidates = flow.decode(grid, "zorbex".map { centres.getValue(it) })
        assertFalse(candidates.any { it.text == "Zorbex" })

        lm.recordCorrection("en", "zorbec", "Zorbex", source = "edit", sessionId = "s1")
        lm.recordCorrection("en", "zorbec", "Zorbex", source = "edit", sessionId = "s2")
        // Zorbex is demoted, so correctionTarget must stay null
        assertNull(lm.correctionTarget("en", "zorbec"))
        lm.flush()
        assertTrue(File(dir, "hex_corrections_v1.tsv").isFile)

        lm.clear()
        assertFalse(File(dir, "hex_corrections_v1.tsv").exists())
        assertEquals(1, lm.quickData().size)
        assertTrue(lm.asrAliases().isEmpty())
        assertTrue(lm.typingCorrections().isEmpty())
    }

    @Test fun securityFiltersRejectSecretsApiKeysUuidsAndSensitiveMetadata() {
        val lm = LearnedModel(File(temp.root, "sec.dat"))
        val rejected = listOf(
            "550e8400-e29b-41d4-a716-446655440000",
            "sk-1234567890abcdef1234",
            "ghp_1234567890abcdef1234",
            "AIzaSyD1234567890abcdef",
            "AKIA1234567890ABCDEF",
            "eyJhbGciOiJIUzI1NiJ91234",
            "AbcDef123456GhIj",
        )
        for (tok in rejected) {
            lm.recordPersonalToken(tok, "s1")
            lm.recordPersonalToken(tok, "s2")
            assertTrue("Should reject $tok", lm.personalTokenSuggestions(tok.take(4), null).isEmpty())
        }

        // Valid cédula still works
        lm.recordPersonalToken("V-25678901", "s1")
        lm.recordPersonalToken("V-25678901", "s2")
        assertTrue(lm.personalTokenSuggestions("25", null).contains("V-25678901"))

        assertTrue(LearnedModel.isSensitiveEditor(EditorInfo().apply { hintText = "Contraseña" }))
        assertTrue(LearnedModel.isSensitiveEditor(EditorInfo().apply { hintText = "Código TOTP" }))
        assertTrue(LearnedModel.isSensitiveEditor(EditorInfo().apply { label = "IBAN" }))
        assertTrue(LearnedModel.isSensitiveEditor(EditorInfo().apply { privateImeOptions = "recovery_phrase" }))
    }

    @Test fun deletionsNeverResurrectOnForcedReload() {
        val file = File(temp.root, "no_resurrect.dat")
        val lm = LearnedModel(file)
        lm.recordAsrAlias("bocalia", "Vocalia")
        lm.recordCorrection("es", "zorbeq", "zorbex", source = "edit", sessionId = "s1")
        lm.setStyleProfile("Tono directo LATAM")
        lm.flush()

        val evTs = lm.recentCorrections(1).first().timestamp
        lm.removeAsrAlias("bocalia")
        lm.removeTypingCorrection("es", "zorbeq")
        lm.removeCorrectionEvent(evTs)
        lm.setStyleProfile("")

        // Forced reload while deletes are dirty in memory must flush instead of resurrecting stale disk rows.
        lm.loadSync(force = true)
        assertTrue(lm.asrAliases().isEmpty())
        assertTrue(lm.typingCorrections().isEmpty())
        assertTrue(lm.recentCorrections().isEmpty())
        assertEquals("", lm.styleProfile())

        // Clearing followed by forced reload must also keep cleared state.
        lm.recordAsrAlias("open code", "OpenCode")
        lm.flush()
        lm.clear()
        lm.loadSync(force = true)
        assertTrue(lm.asrAliases().isEmpty())
    }
}
