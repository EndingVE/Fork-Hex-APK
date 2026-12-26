package ly.anoma.hex.emoji

import java.net.MalformedURLException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiFontStoreTest {

    private val hexSha256Regex = Regex("^[0-9a-f]{64}$")

    @Test
    fun allDownloadablePacksUsePinnedImmutableUrlsAndValidSha256() {
        val downloadable = EmojiPack.entries.filter { it.downloadable }
        assertEquals(4, downloadable.size)

        for (pack in downloadable) {
            val url = pack.url!!
            assertTrue("Expected HTTPS URL for ${pack.id}", url.startsWith("https://"))
            assertFalse("Mutable /main/ branch URL forbidden for ${pack.id}: $url", "/main/" in url)
            assertFalse("Mutable /master/ branch URL forbidden for ${pack.id}: $url", "/master/" in url)
            assertTrue("Expected positive exactSizeBytes for ${pack.id}", pack.exactSizeBytes > 0L)
            assertEquals(pack.exactSizeBytes, pack.approxSizeBytes)
            assertNotNull("Expected pinned SHA-256 for ${pack.id}", pack.sha256)
            assertTrue("Expected 64-char lowercase hex SHA-256 for ${pack.id}", hexSha256Regex.matches(pack.sha256!!))
        }

        assertEquals(
            "https://raw.githubusercontent.com/google/fonts/142c8963e7606b510c93a644c82a4c4cdeae6ef9/ofl/notocoloremoji/NotoColorEmoji-Regular.ttf",
            EmojiPack.NotoColor.url,
        )
        assertEquals(6_042_748L, EmojiPack.Tossface.exactSizeBytes)
        assertEquals(87_758_820L, EmojiPack.FluentColor.exactSizeBytes)
        assertEquals(25_332_736L, EmojiPack.NotoColor.exactSizeBytes)
        assertEquals(1_474_284L, EmojiPack.Twemoji.exactSizeBytes)

        assertEquals(0L, EmojiPack.System.exactSizeBytes)
        assertNull(EmojiPack.System.sha256)
        assertEquals(0L, EmojiPack.Custom.exactSizeBytes)
        assertNull(EmojiPack.Custom.sha256)
    }

    @Test
    fun verifyDownloadedPackEnforcesExactSizeAndLowercaseSha256() {
        val sample = "emoji-font-payload".toByteArray(StandardCharsets.UTF_8)
        val digest = EmojiFontStore.toHexLower(MessageDigest.getInstance("SHA-256").digest(sample))

        assertNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = sample.size.toLong(),
                expectedSha256 = digest,
                actualSizeBytes = sample.size.toLong(),
                actualSha256Hex = digest,
            ),
        )

        assertNotNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = sample.size.toLong(),
                expectedSha256 = digest,
                actualSizeBytes = 0L,
                actualSha256Hex = digest,
            ),
        )
        assertNotNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = sample.size.toLong(),
                expectedSha256 = digest,
                actualSizeBytes = sample.size.toLong() + 1L,
                actualSha256Hex = digest,
            ),
        )
        assertNotNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = sample.size.toLong(),
                expectedSha256 = digest,
                actualSizeBytes = sample.size.toLong(),
                actualSha256Hex = "0".repeat(64),
            ),
        )
        assertNotNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = sample.size.toLong(),
                expectedSha256 = digest,
                actualSizeBytes = sample.size.toLong(),
                actualSha256Hex = digest.uppercase(),
            ),
        )
        assertNotNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = sample.size.toLong(),
                expectedSha256 = null,
                actualSizeBytes = sample.size.toLong(),
                actualSha256Hex = digest,
            ),
        )
        assertNotNull(
            EmojiFontStore.verifyDownloadedPack(
                expectedSizeBytes = 0L,
                expectedSha256 = digest,
                actualSizeBytes = sample.size.toLong(),
                actualSha256Hex = digest,
            ),
        )
    }

    @Test
    fun colorTableHeaderCheckAcceptsColorFontsAndRejectsInvalidOnes() {
        val colrCpal = buildSfntHeader(0x00010000, listOf("COLR", "CPAL"))
        assertTrue(OpenTypeColorInspector.isAndroidColorFont(colrCpal))

        val svgOnly = buildSfntHeader(0x4F54544F, listOf("SVG "))
        assertFalse(OpenTypeColorInspector.isAndroidColorFont(svgOnly))

        val garbage = "not-a-font".toByteArray(StandardCharsets.US_ASCII)
        assertFalse(OpenTypeColorInspector.isAndroidColorFont(garbage))
    }

    @Test
    fun deletingPackBlocksStartingDownloadUntilCleared() {
        EmojiFontStore.setDeletingForTest(EmojiPack.Twemoji, true)
        try {
            assertFalse(EmojiFontStore.canStartDownload(EmojiPack.Twemoji))
            assertFalse(EmojiFontStore.hasActiveJobForTest(EmojiPack.Twemoji))
        } finally {
            EmojiFontStore.setDeletingForTest(EmojiPack.Twemoji, false)
        }
        assertTrue(EmojiFontStore.canStartDownload(EmojiPack.Twemoji))
    }

    @Test
    fun parseInitialAndResolveRedirectValidateRawStringsAndHosts() {
        val base = EmojiFontStore.parseAllowedInitialUrl("https://github.com/org/repo/releases/download/v1/font.ttf")
        assertEquals("https://github.com/org/repo/releases/download/v1/font.ttf", base.toExternalForm())

        assertTrue(EmojiFontStore.isAllowedUrl(URL("https://raw.githubusercontent.com/org/repo/sha/font.ttf")))
        assertFalse(EmojiFontStore.isAllowedUrl(URL("http://github.com/org/repo/font.ttf")))
        assertFalse(EmojiFontStore.isAllowedUrl(URL("https://user@github.com/org/repo/font.ttf")))
        assertFalse(EmojiFontStore.isAllowedUrl(URL("https://github.com:8443/org/repo/font.ttf")))
        assertFalse(EmojiFontStore.isAllowedUrl(URL("https://evil.com/font.ttf")))

        assertEquals(
            "https://github.com/org/repo/releases/download/v1/other.ttf",
            EmojiFontStore.resolveAllowedRedirect(base, "other.ttf").toExternalForm(),
        )
        assertEquals(
            "https://objects.githubusercontent.com/assets/font.ttf",
            EmojiFontStore.resolveAllowedRedirect(base, "https://objects.githubusercontent.com/assets/font.ttf").toExternalForm(),
        )
        assertEquals(
            "https://release-assets.githubusercontent.com/assets/font.ttf",
            EmojiFontStore.resolveAllowedRedirect(base, "https://release-assets.githubusercontent.com/assets/font.ttf").toExternalForm(),
        )

        val parserDifferentialVectors = listOf(
            "https://evil.com%2f.github.com/a.ttf",
            "https://evil.com%40github.com/a.ttf",
            "https://evil.com;a=.github.com/a.ttf",
            "https://evil.com\u202e.github.com/a.ttf",
            "https://evil.com\u00a0.github.com/a.ttf",
            "https://.github.com/a.ttf",
            "https://foo..github.com/a.ttf",
            "https://github.com./a.ttf",
            "https://evil.com\\.github.com/a.ttf",
            "https://evil.com\\@github.com/a.ttf",
            "https://github.com\r\nX: 1/a.ttf",
        )
        val invalidInitial = listOf(
            "",
            "   ",
            " https://github.com/font.ttf",
            "https://github.com/font.ttf ",
            "https://github.com/font.ttf\r\nX-Inject: 1",
            "https://github.com/font\u0000.ttf",
            "https://github.com/font\t.ttf",
            "http://github.com/font.ttf",
            "https://evil.com/font.ttf",
            "//evil.com/x",
        ) + parserDifferentialVectors
        for (raw in invalidInitial) {
            val err = runCatching { EmojiFontStore.parseAllowedInitialUrl(raw) }.exceptionOrNull()
            val label = raw.replace("\r", "\\r").replace("\n", "\\n")
            assertTrue(
                "Expected IllegalStateException or MalformedURLException for $label, got $err",
                err is IllegalStateException || err is MalformedURLException,
            )
        }

        val invalidRedirects = listOf(
            null,
            "",
            "   ",
            " /next.ttf",
            "/next.ttf ",
            "/next.ttf\r\nX-Inject: 1",
            "/next\u0000.ttf",
            "/next\t.ttf",
            "//evil.com/x",
            "http://github.com/font.ttf",
            "https://evil.com/font.ttf",
        ) + parserDifferentialVectors
        for (raw in invalidRedirects) {
            val err = runCatching { EmojiFontStore.resolveAllowedRedirect(base, raw) }.exceptionOrNull()
            val label = raw?.replace("\r", "\\r")?.replace("\n", "\\n")
            assertTrue(
                "Expected IllegalStateException or MalformedURLException for $label, got $err",
                err is IllegalStateException || err is MalformedURLException,
            )
        }
    }

    private fun buildSfntHeader(sfntVersion: Int, tags: List<String>): ByteArray {
        val buf = ByteBuffer.allocate(12 + tags.size * 16)
        buf.putInt(sfntVersion)
        buf.putShort(tags.size.toShort())
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(0)
        for (tag in tags) {
            buf.put(tag.toByteArray(StandardCharsets.US_ASCII))
            buf.putInt(0)
            buf.putInt(0)
            buf.putInt(0)
        }
        return buf.array()
    }
}
