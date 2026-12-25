package ly.anoma.hex.typing

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EmojiPredictorTest {
    @get:Rule val temp = TemporaryFolder()

    private fun lexicon(tsv: String) = EmojiLexicon.load(ByteArrayInputStream(tsv.toByteArray(Charsets.UTF_8)))

    @Test fun bundledLexiconIsSortedCompactAsciiAndCoversSpanishAndEnglish() {
        val file = File("src/main/assets/emoji/emoji_kw.tsv")
        assertTrue(file.isFile)
        assertTrue(file.length() < 100 * 1024)
        val lines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        assertTrue("expected at least 400 keywords, got ${lines.size}", lines.size >= 400)
        assertEquals(lines.sorted(), lines)
        val keywords = lines.map { it.substringBefore('\t') }
        assertTrue(keywords.all { it.all { c -> c in 'a'..'z' } })
        val required = setOf(
            "cafe", "pizza", "fuego", "risa", "jaja", "amor", "corazon", "gracias", "feliz", "triste",
            "sueno", "dinero", "fiesta", "lluvia", "sol", "perro", "gato", "avion", "casa", "trabajo",
            "codigo", "bug", "ok", "aplausos")
        assertTrue(keywords.toSet().containsAll(required))
    }

    @Test fun asciiFoldingReusesAlreadyNormalizedTokens() {
        val token = "cafe"
        assertSame(token, EmojiLexicon.foldAscii(token))
        assertEquals("cafe", EmojiLexicon.foldAscii(" CAFÉ "))
        assertEquals("cafe", EmojiLexicon.foldAscii("cafe\u0301"))
    }

    @Test fun lexiconLoadsFromInputStreamFoldsAsciiAndFindsUniquePrefixes() {
        val l = lexicon("cafe\t☕\npizza\t🍕,🍾\nprogramacion\t💻\n")
        assertEquals(listOf("☕"), l.lookup("café"))
        assertEquals(listOf("☕"), l.lookup("CAFE"))
        assertEquals(listOf("🍕", "🍾"), l.lookup("pizz"))
        assertEquals(listOf("💻"), l.lookup("prog"))
        assertNull(l.lookup("piz"))
        assertNull(l.lookup("zzzz"))
    }

    @Test fun predictorTriggersOnExactWordsAndAfterSpaceButBlocksUnsafeText() {
        val p = EmojiPredictor(lexicon("cafe\t☕\namor\t❤️\nfuego\t🔥\n"))
        assertEquals("☕", p.predict("cafe", null, afterSpace = false, canLearn = true)?.emoji)
        assertEquals("☕", p.predict("café", null, afterSpace = false, canLearn = true)?.emoji)
        assertEquals("❤️", p.predict("", "amor", afterSpace = true, canLearn = true)?.emoji)
        assertEquals("🔥", p.predict("fuego", null, afterSpace = false, canLearn = true)?.emoji)

        assertNull(p.predict("ca", null, afterSpace = false, canLearn = true))
        assertNull(p.predict("12345", null, afterSpace = false, canLearn = true))
        assertNull(p.predict("https://example.com", null, afterSpace = false, canLearn = true))
        assertNull(p.predict("@cafe", null, afterSpace = false, canLearn = true))
        assertNull(p.predict("#cafe", null, afterSpace = false, canLearn = true))
        assertNull(p.predict("", "amor", afterSpace = false, canLearn = true))
    }

    @Test fun frequencyLearningRanksPickedEmojiOnlyWhenLearningIsAllowed() {
        val p = EmojiPredictor(lexicon("cafe\t☕,👍\n"))
        assertEquals("☕", p.predict("cafe", null, false, canLearn = true)?.emoji)

        p.recordPick("👍", canLearn = false)
        assertEquals("☕", p.predict("cafe", null, false, canLearn = true)?.emoji)

        p.recordPick("👍", canLearn = true)
        val learned = p.predict("cafe", null, false, canLearn = true)
        assertEquals("👍", learned?.emoji)
        assertEquals(listOf("👍", "☕"), learned?.candidates)

        val withoutLearning = p.predict("cafe", null, false, canLearn = false)
        assertEquals("☕", withoutLearning?.emoji)
    }

    @Test fun frequencyStorePersistsCountsInPlainJvmFiles() {
        val file = File(temp.root, "emoji.freq")
        val store = EmojiFrequencyStore(file)
        store.increment("🔥")
        store.increment("🔥")
        store.increment("👍")

        val reloaded = EmojiFrequencyStore(file)
        assertEquals(2, reloaded.count("🔥"))
        assertEquals(1, reloaded.count("👍"))
        assertEquals(2, reloaded.maxCount())
    }

    @Test fun assetLexiconAnswersTheCuratedCommonKeywords() {
        val file = File("src/main/assets/emoji/emoji_kw.tsv")
        val l = file.inputStream().use(EmojiLexicon::load)
        assertNotNull(l.lookup("cafe"))
        assertNotNull(l.lookup("corazón"))
        assertNotNull(l.lookup("sueño"))
        assertNotNull(l.lookup("pizza"))
        assertNotNull(l.lookup("love"))
        assertNotNull(l.lookup("bug"))
    }

    @Test fun frequencyStoreCapsEntriesAtTwoHundred() {
        val file = File(temp.root, "capped_emoji.freq")
        val store = EmojiFrequencyStore(file)
        repeat(5) { store.increment("🔥") }
        for (i in 1..215) store.increment("e$i")

        val lines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        assertTrue(lines.size <= EmojiFrequencyStore.MAX_ENTRIES)
        assertEquals(EmojiFrequencyStore.MAX_ENTRIES, lines.size)

        val reloaded = EmojiFrequencyStore(file)
        assertEquals(5, reloaded.count("🔥"))
    }

    @Test fun spanishStoplistFiltersCommonWordsLocalNormalizationAndPrefixFlag() {
        val file = File("src/main/assets/emoji/emoji_kw.tsv")
        val assetLexicon = file.inputStream().use(EmojiLexicon::load)
        val p = EmojiPredictor(assetLexicon)
        for (stop in listOf("son", "si", "sal", "no", "red", "pan", "fin")) {
            assertNull("Spanish stoplist must skip '$stop'", p.predict(stop, null, afterSpace = false, canLearn = true, language = "es"))
        }
        assertNotNull("English default keeps 'no'", p.predict("no", null, afterSpace = false, canLearn = true, language = "en"))

        // Local normalization: unrelated emoji with count 1000 must NOT suppress 👍 beating ☕
        val localStore = EmojiFrequencyStore()
        repeat(1000) { localStore.increment("🚀") }
        repeat(2) { localStore.increment("👍") }
        val custom = EmojiPredictor(lexicon("cafe\t☕,👍\npizza\t🍕\n"), localStore)
        val exact = custom.predict("cafe", null, afterSpace = false, canLearn = true, language = "es")
        assertNotNull(exact)
        assertEquals("👍", exact!!.emoji)
        assertFalse("Exact keyword match must have matchedByPrefix = false", exact.matchedByPrefix)

        val prefix = custom.predict("pizz", null, afterSpace = false, canLearn = true, language = "es")
        assertNotNull(prefix)
        assertTrue("Prefix match must have matchedByPrefix = true", prefix!!.matchedByPrefix)
    }
}
