package ly.anoma.hex.emoji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class OpenTypeColorInspectorTest {

    private fun buildSfnt(magic: Int, tables: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        writeIntBE(out, magic)
        writeShortBE(out, tables.size)
        writeShortBE(out, 0) // searchRange
        writeShortBE(out, 0) // entrySelector
        writeShortBE(out, 0) // rangeShift
        for ((index, tag) in tables.withIndex()) {
            val tagBytes = tag.toByteArray(StandardCharsets.US_ASCII)
            require(tagBytes.size == 4) { "Tag must be 4 bytes: $tag" }
            out.write(tagBytes)
            writeIntBE(out, 0x11223344) // checkSum
            writeIntBE(out, 12 + tables.size * 16 + index * 32) // offset
            writeIntBE(out, 32) // length
        }
        return out.toByteArray()
    }

    private fun writeIntBE(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeShortBE(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    @Test fun detectsColrCpalWithTrueTypeMagic() {
        val bytes = buildSfnt(0x00010000, listOf("head", "cmap", "COLR", "CPAL", "glyf"))
        val tables = OpenTypeColorInspector.detectColorTables(bytes)
        assertEquals(setOf("COLR", "CPAL"), tables)
        assertTrue(OpenTypeColorInspector.isAndroidColorFont(tables))
    }

    @Test fun detectsCbdtCblcWithOttoMagic() {
        val bytes = buildSfnt(0x4F54544F, listOf("CFF ", "CBLC", "CBDT", "hmtx"))
        val tables = OpenTypeColorInspector.detectColorTables(bytes)
        assertEquals(setOf("CBLC", "CBDT"), tables)
        assertTrue(OpenTypeColorInspector.isAndroidColorFont(tables))
    }

    @Test fun detectsSbixWithAppleTrueMagic() {
        val bytes = buildSfnt(0x74727565, listOf("head", "sbix", "loca"))
        val tables = OpenTypeColorInspector.detectColorTables(bytes)
        assertEquals(setOf("sbix"), tables)
        assertTrue(OpenTypeColorInspector.isAndroidColorFont(tables))
    }

    @Test fun rejectsSvgOnlyAsAndroidColorFont() {
        val bytes = buildSfnt(0x4F54544F, listOf("head", "SVG ", "cmap"))
        val tables = OpenTypeColorInspector.detectColorTables(bytes)
        assertEquals(setOf("SVG "), tables)
        assertFalse(OpenTypeColorInspector.isAndroidColorFont(tables))
    }

    @Test fun acceptsSvgWhenPairedWithColrAndCpal() {
        val bytes = buildSfnt(0x00010000, listOf("SVG ", "COLR", "CPAL"))
        val tables = OpenTypeColorInspector.detectColorTables(bytes)
        assertEquals(setOf("SVG ", "COLR", "CPAL"), tables)
        assertTrue(OpenTypeColorInspector.isAndroidColorFont(tables))
    }

    @Test fun rejectsIncompleteColorTablePairsAndPlainFonts() {
        val onlyColr = buildSfnt(0x00010000, listOf("head", "COLR"))
        assertFalse(OpenTypeColorInspector.isAndroidColorFont(onlyColr))

        val onlyCbdt = buildSfnt(0x00010000, listOf("head", "CBDT"))
        assertFalse(OpenTypeColorInspector.isAndroidColorFont(onlyCbdt))

        val mono = buildSfnt(0x00010000, listOf("head", "hhea", "cmap", "glyf"))
        assertEquals(emptySet<String>(), OpenTypeColorInspector.detectColorTables(mono))
        assertFalse(OpenTypeColorInspector.isAndroidColorFont(mono))
    }

    @Test fun handlesInvalidShortAndTruncatedHeadersSafely() {
        assertEquals(emptySet<String>(), OpenTypeColorInspector.detectColorTables(ByteArray(0)))
        assertEquals(emptySet<String>(), OpenTypeColorInspector.detectColorTables(ByteArray(11)))

        val badMagic = buildSfnt(0x74746366, listOf("COLR", "CPAL")) // "ttcf"
        assertEquals(emptySet<String>(), OpenTypeColorInspector.detectColorTables(badMagic))

        val zeroTables = buildSfnt(0x00010000, emptyList())
        assertEquals(emptySet<String>(), OpenTypeColorInspector.detectColorTables(zeroTables))

        // Claims 500 tables, but buffer only contains 2 records.
        val truncated = buildSfnt(0x00010000, listOf("COLR", "CPAL"))
        truncated[4] = 0x01
        truncated[5] = 0xF4.toByte()
        assertEquals(setOf("COLR", "CPAL"), OpenTypeColorInspector.detectColorTables(truncated))
    }

    @Test fun emojiPackMetadataAndLookupAreConsistent() {
        assertEquals(EmojiPack.System, EmojiPack.fromId("system"))
        assertEquals(EmojiPack.Tossface, EmojiPack.fromId("tossface"))
        assertEquals(EmojiPack.FluentColor, EmojiPack.fromId("fluent_color"))
        assertEquals(EmojiPack.NotoColor, EmojiPack.fromId("noto_color"))
        assertEquals(EmojiPack.Twemoji, EmojiPack.fromId("twemoji"))
        assertEquals(EmojiPack.Custom, EmojiPack.fromId("custom"))
        assertNull(EmojiPack.fromId("unknown"))

        assertFalse(EmojiPack.System.downloadable)
        assertFalse(EmojiPack.Custom.downloadable)
        for (pack in listOf(EmojiPack.Tossface, EmojiPack.FluentColor, EmojiPack.NotoColor, EmojiPack.Twemoji)) {
            assertTrue(pack.downloadable)
            assertTrue(pack.url!!.startsWith("https://"))
            assertTrue(pack.approxSizeBytes > 0L)
        }
    }
}
