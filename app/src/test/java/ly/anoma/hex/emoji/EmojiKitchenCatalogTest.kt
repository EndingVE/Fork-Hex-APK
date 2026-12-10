package ly.anoma.hex.emoji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets

class EmojiKitchenCatalogTest {

    @Test fun formatsCodepointSlugsCorrectly() {
        assertEquals("u1f600", EmojiKitchenCatalog.toCodepointSlug("😀"))
        assertEquals("u2764-ufe0f", EmojiKitchenCatalog.toCodepointSlug("❤️"))
        assertEquals("u2764", EmojiKitchenCatalog.toCodepointSlug("❤️", stripFe0f = true))
        assertEquals("u1f468-u200d-u1f680", EmojiKitchenCatalog.toCodepointSlug("👨‍🚀"))
        assertEquals("u2600", EmojiKitchenCatalog.toCodepointSlug("☀️", stripFe0f = true))
    }

    @Test fun buildsCanonicalGstaticUrl() {
        assertEquals(
            "https://www.gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png",
            EmojiKitchenCatalog.buildUrl("20201001", "😀", "😂"),
        )
        assertEquals(
            "https://www.gstatic.com/android/keyboard/emojikitchen/20201001/u2764-ufe0f/u2764-ufe0f_u1f525.png",
            EmojiKitchenCatalog.buildUrl("20201001", "❤️", "🔥"),
        )
        assertNull(EmojiKitchenCatalog.buildUrl("bad-date", "😀", "😂"))
        assertNull(EmojiKitchenCatalog.buildUrl("20201001", "", "😂"))
    }

    @Test fun parsesTsvIgnoresInvalidRowsAndPrioritizesPairs() {
        val tsv = """
            # Comment line
            😀	😂	20201001	Risa contagiosa
            😀	🔥	20201001	Sonrisa en llamas
            😎	😀	20201001	Genial y feliz
            ❤️	🔥	20201001	Corazón en llamas
            😀	💀	https://evil.example.com/bad.png	Blocked URL
            badrow
        """.trimIndent()

        val catalog = EmojiKitchenCatalog.load(ByteArrayInputStream(tsv.toByteArray(StandardCharsets.UTF_8)))
        assertEquals(4, catalog.entries.size)

        // Single primary prioritizes left-side matches first, then right-side matches.
        val forSmile = catalog.mashupsFor("😀", limit = 10)
        assertEquals(3, forSmile.size)
        assertEquals("😂", forSmile[0].right)
        assertEquals("🔥", forSmile[1].right)
        assertEquals("😎", forSmile[2].left)

        // With secondary, prioritizes primary+secondary (or secondary+primary) first.
        val prioritized = catalog.mashupsFor("😀", secondary = "😎", limit = 2)
        assertEquals(2, prioritized.size)
        assertEquals("😎", prioritized[0].left)
        assertEquals("😀", prioritized[0].right)

        // Variation selector stripped on lookup ("❤" matches "❤️").
        val heartMatches = catalog.mashupsFor("❤", secondary = "🔥", limit = 5)
        assertEquals(1, heartMatches.size)
        assertTrue(heartMatches[0].url.contains("u2764-ufe0f_u1f525.png"))
    }

    @Test fun enforcesStrictGstaticUrlAllowlist() {
        assertTrue(
            EmojiKitchenClient.isAllowedUrl(
                "https://www.gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "http://www.gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "https://gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "https://evil.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "https://user@www.gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "https://www.gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.jpg",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "https://www.gstatic.com/android/keyboard/emojikitchen/20201001/u1f600/u1f600_u1f602.png?x=1",
            ),
        )
        assertFalse(
            EmojiKitchenClient.isAllowedUrl(
                "https://www.gstatic.com/android/keyboard/emojikitchen/../secret.png",
            ),
        )
    }

    @Test fun validatesPngMagicBytes() {
        val validPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        assertTrue(EmojiKitchenClient.isPng(validPng))
        assertFalse(EmojiKitchenClient.isPng("<html>".toByteArray(StandardCharsets.US_ASCII)))
        assertFalse(EmojiKitchenClient.isPng("GIF89a".toByteArray(StandardCharsets.US_ASCII)))
        assertFalse(EmojiKitchenClient.isPng(ByteArray(4)))
    }

    @Test fun bundledKitchenIndexAssetIsValidAndCoversCoreEmojis() {
        val candidates = listOf(
            File("src/main/assets/emoji/kitchen_index.tsv"),
            File("app/src/main/assets/emoji/kitchen_index.tsv"),
        )
        val asset = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected bundled kitchen_index.tsv asset", asset)

        val catalog = asset!!.inputStream().use { EmojiKitchenCatalog.load(it) }
        assertTrue("Expected at least 100 curated mashups", catalog.entries.size >= 100)
        for (entry in catalog.entries) {
            assertTrue("Invalid URL in index: ${entry.url}", EmojiKitchenClient.isAllowedUrl(entry.url))
        }
        val expectedEmojis = listOf("😀", "😂", "😍", "😎", "😭", "💀", "👻", "🤖", "❤️", "🔥", "🐱", "🐸", "🦄", "☕", "🍕", "🚀")
        for (emoji in expectedEmojis) {
            assertTrue("Missing mashups for $emoji", catalog.hasMashupsFor(emoji))
        }
    }
}
