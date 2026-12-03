package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HexColorTest {
    @Test fun parsesSixDigitHexWithOrWithoutHash() {
        assertEquals(0xFFE5322D.toInt(), HexColor.parse("#E5322D"))
        assertEquals(0xFFE5322D.toInt(), HexColor.parse("e5322d"))
        assertEquals(0xFF38BDF8.toInt(), HexColor.parse("  #38bdf8  "))
        assertEquals(0xFF000000.toInt(), HexColor.parse("#000000"))
        assertEquals(0xFFFFFFFF.toInt(), HexColor.parse("#FFFFFF"))
    }

    @Test fun rejectsMalformedHexStrings() {
        assertNull(HexColor.parse(""))
        assertNull(HexColor.parse("#"))
        assertNull(HexColor.parse("#12345"))
        assertNull(HexColor.parse("#1234567"))
        assertNull(HexColor.parse("#12345678"))
        assertNull(HexColor.parse("#GGGGGG"))
    }

    @Test fun formatsRgbAsUppercaseHex() {
        assertEquals("#E5322D", HexColor.format(0xFFE5322D.toInt()))
        assertEquals("#000000", HexColor.format(0xFF000000.toInt()))
        assertEquals("#FFFFFF", HexColor.format(0xFFFFFFFF.toInt()))
        assertEquals("#0A1B2C", HexColor.format(0x000A1B2C))
    }

    @Test fun hsvRoundTripsPrimaryAndAccentColors() {
        for (color in listOf(0xFFE5322D.toInt(), 0xFF38BDF8.toInt(), 0xFF34C759.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt())) {
            val (h, s, v) = HexColor.toHsv(color)
            assertEquals(color, HexColor.fromHsv(h, s, v))
        }
    }
}
