package ly.anoma.hex.typing

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class CapitalsTest {
    private fun capitalsOf(text: String) = Capitals(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)))

    @Test fun findsFirstLastAndMultibyteEntries() {
        val entries = listOf(
            "alpha\t95",
            "josé\t99",
            "méxico\t100",
            "zurich\t97",
        ).sortedBy { it.substringBefore('\t').toByteArray(Charsets.UTF_8).joinToString(",") { b -> (b.toInt() and 255).toString().padStart(3, '0') } }
        val caps = capitalsOf(entries.joinToString("\n") + "\n")

        assertEquals(95, caps.percent("alpha"))
        assertEquals(99, caps.percent("josé"))
        assertEquals(100, caps.percent("méxico"))
        assertEquals(97, caps.percent("zurich"))
        assertEquals(-1, caps.percent("missing"))
        assertEquals(-1, caps.percent("aaa"))
        assertEquals(-1, caps.percent("zzz"))
    }

    @Test fun handlesMissingTrailingNewline() {
        val caps = capitalsOf("alpha\t95\njosé\t99\nméxico\t100")
        assertEquals(95, caps.percent("alpha"))
        assertEquals(99, caps.percent("josé"))
        assertEquals(100, caps.percent("méxico"))
        assertEquals(-1, caps.percent("omega"))
    }

    @Test fun handlesEmptyAndMalformedBuffersWithoutThrowing() {
        assertEquals(-1, Capitals(ByteBuffer.allocate(0)).percent("hola"))
        assertEquals(-1, capitalsOf("no-tab-at-all").percent("no-tab-at-all"))
        assertEquals(-1, capitalsOf("no-tab-at-all\n").percent("anything"))
        assertEquals(-1, capitalsOf("bad\t").percent("bad"))
        assertEquals(-1, capitalsOf("bad\tabc\n").percent("bad"))
        assertEquals(-1, capitalsOf("\t95\n").percent("hola"))
        assertEquals(-1, capitalsOf("alpha\t95\nmalformed\nomega\t98").percent("malformed"))
    }
}
