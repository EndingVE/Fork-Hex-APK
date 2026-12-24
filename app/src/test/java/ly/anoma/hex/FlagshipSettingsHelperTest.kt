package ly.anoma.hex

import ly.anoma.hex.emoji.EmojiPack
import ly.anoma.hex.sensory.HapticIntensity
import ly.anoma.hex.sensory.KeyFont
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SoundProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class FlagshipSettingsHelperTest {
    @Test
    fun `formatEmojiSummary formats pack columns and integer sp`() {
        assertEquals(
            "Tossface · 7 cols · 31 sp",
            formatEmojiSummary(EmojiPack.Tossface, 7, 31f),
        )
        assertEquals(
            "Sistema · 6 cols · 26 sp",
            formatEmojiSummary(EmojiPack.System, 6, 26f),
        )
    }

    @Test
    fun `formatSensorySummary includes optional active modes`() {
        assertEquals(
            "Medium · Inter",
            formatSensorySummary(
                haptic = HapticIntensity.Medium,
                sound = SoundProfile.Off,
                keyFont = KeyFont.Inter,
                numberRow = false,
                oneHanded = OneHandedMode.Off,
                numberRowLabel = "Fila 1–0",
            ),
        )
        assertEquals(
            "Medium · System · Inter",
            formatSensorySummary(
                haptic = HapticIntensity.Medium,
                sound = SoundProfile.System,
                keyFont = KeyFont.Inter,
                numberRow = false,
                oneHanded = OneHandedMode.Off,
                numberRowLabel = "Fila 1–0",
            ),
        )
        assertEquals(
            "Strong · Thock · Mono · Fila 1–0 · Left",
            formatSensorySummary(
                haptic = HapticIntensity.Strong,
                sound = SoundProfile.Thock,
                keyFont = KeyFont.Mono,
                numberRow = true,
                oneHanded = OneHandedMode.Left,
                numberRowLabel = "Fila 1–0",
            ),
        )
    }

    @Test
    fun `nearestSoundVolume and nearestEmojiSize snap to pill options`() {
        assertEquals(0.25f, nearestSoundVolume(0.1f), 0.0001f)
        assertEquals(0.55f, nearestSoundVolume(0.54f), 0.0001f)
        assertEquals(0.80f, nearestSoundVolume(0.79f), 0.0001f)
        assertEquals(1.0f, nearestSoundVolume(0.95f), 0.0001f)

        assertEquals(26f, nearestEmojiSize(26f), 0.0001f)
        assertEquals(28f, nearestEmojiSize(28.4f), 0.0001f)
        assertEquals(31f, nearestEmojiSize(30.5f), 0.0001f)
        assertEquals(34f, nearestEmojiSize(34f), 0.0001f)
    }

    @Test
    fun `formatImportSuccessBanner renders detected tables`() {
        assertEquals(
            "Fuente importada (CBDT/CBLC)",
            formatImportSuccessBanner(linkedSetOf("CBDT", "CBLC")),
        )
        assertEquals(
            "Fuente importada",
            formatImportSuccessBanner(emptySet()),
        )
    }
}
