package ly.anoma.hex

import ly.anoma.hex.emoji.EmojiPack
import ly.anoma.hex.keyboard.KeyStyle
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.sensory.HapticIntensity
import ly.anoma.hex.sensory.KeyFont
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SoundProfile
import ly.anoma.hex.speech.FallbackReason
import ly.anoma.hex.typing.TypingPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun `ai preview mode options normalize and map to labels`() {
        assertEquals(listOf("smart", "always", "direct"), AI_PREVIEW_MODE_OPTIONS)
        assertEquals("smart", normalizeAiPreviewMode("smart"))
        assertEquals("always", normalizeAiPreviewMode("ALWAYS"))
        assertEquals("direct", normalizeAiPreviewMode(" direct "))
        assertEquals("smart", normalizeAiPreviewMode("unknown"))
        assertEquals("smart", normalizeAiPreviewMode(null))

        assertEquals(R.string.ai_preview_mode_smart, aiPreviewModeLabelRes("smart"))
        assertEquals(R.string.ai_preview_mode_always, aiPreviewModeLabelRes("always"))
        assertEquals(R.string.ai_preview_mode_direct, aiPreviewModeLabelRes("direct"))
        assertEquals(R.string.ai_preview_mode_smart_summary, aiPreviewModeSummaryRes("invalid"))
        assertEquals(R.string.ai_preview_mode_always_summary, aiPreviewModeSummaryRes("always"))
        assertEquals(R.string.ai_preview_mode_direct_summary, aiPreviewModeSummaryRes("direct"))
    }

    @Test
    fun `formatRewriteFailureDetail avoids duplicate reason text and handles status`() {
        assertEquals(
            "Request timed out",
            formatRewriteFailureDetail("Request timed out", "Request timed out", 0),
        )
        assertEquals(
            "Server error (503)",
            formatRewriteFailureDetail("Server error", "", 503),
        )
        assertEquals(
            "Rate limited (429) · Retry after 5s",
            formatRewriteFailureDetail("Rate limited (429)", "Retry after 5s", 429),
        )
        assertEquals(R.string.ai_err_auth_rejected, FallbackReason.AuthRejected.errorLabelRes())
        assertEquals(R.string.ai_err_timeout, FallbackReason.Timeout.errorLabelRes())
    }

    @Test
    fun `vad auto-stop options normalize and format labels`() {
        assertEquals(listOf(0, 2, 3, 4), VAD_AUTO_STOP_OPTIONS)
        assertEquals(0, normalizeVadAutoStopSec(0))
        assertEquals(2, normalizeVadAutoStopSec(2))
        assertEquals(3, normalizeVadAutoStopSec(3))
        assertEquals(4, normalizeVadAutoStopSec(4))
        assertEquals(0, normalizeVadAutoStopSec(1))
        assertEquals(0, normalizeVadAutoStopSec(9))
        assertEquals(0, normalizeVadAutoStopSec(-2))

        assertEquals("Off", formatVadAutoStopLabel(0, "Off"))
        assertEquals("Off", formatVadAutoStopLabel(99, "Off"))
        assertEquals("2 s", formatVadAutoStopLabel(2, "Off"))
        assertEquals("3 s", formatVadAutoStopLabel(3, "Off"))
        assertEquals("4 s", formatVadAutoStopLabel(4, "Off"))
    }

    @Test
    fun `secondary language normalizes and resolves against primary layout`() {
        assertEquals(
            listOf(TypingPreferences.SECONDARY_AUTO, "en", "es", TypingPreferences.SECONDARY_NONE),
            SECONDARY_LANGUAGE_OPTIONS,
        )
        assertEquals("auto", normalizeSecondaryLanguage(null))
        assertEquals("auto", normalizeSecondaryLanguage("fr"))
        assertEquals("en", normalizeSecondaryLanguage(" EN "))
        assertEquals("es", normalizeSecondaryLanguage("es"))
        assertEquals("none", normalizeSecondaryLanguage("NONE"))

        assertEquals("en", resolveSecondaryLanguageCode("es", "auto"))
        assertNull(resolveSecondaryLanguageCode("en", "auto"))
        assertEquals("es", resolveSecondaryLanguageCode("en", "es"))
        assertNull(resolveSecondaryLanguageCode("es", "es"))
        assertNull(resolveSecondaryLanguageCode("es", "none"))

        assertEquals(R.string.keyboard_secondary_lang_auto, secondaryLanguageLabelRes("auto"))
        assertEquals(R.string.keyboard_secondary_lang_en, secondaryLanguageLabelRes("en"))
        assertEquals(R.string.keyboard_secondary_lang_es, secondaryLanguageLabelRes("es"))
        assertEquals(R.string.keyboard_secondary_lang_none, secondaryLanguageLabelRes("none"))
    }

    @Test
    fun `haptic sync helpers prevent silent contradiction`() {
        assertEquals(
            true to HapticIntensity.Medium,
            reconcileHapticToggle(enabled = true, currentIntensity = HapticIntensity.Off),
        )
        assertEquals(
            true to HapticIntensity.Strong,
            reconcileHapticToggle(enabled = true, currentIntensity = HapticIntensity.Strong),
        )
        assertEquals(
            false to HapticIntensity.Light,
            reconcileHapticToggle(enabled = false, currentIntensity = HapticIntensity.Light),
        )
        assertEquals(
            false to HapticIntensity.Off,
            reconcileHapticIntensity(HapticIntensity.Off),
        )
        assertEquals(
            true to HapticIntensity.Light,
            reconcileHapticIntensity(HapticIntensity.Light),
        )
        assertEquals(
            true to HapticIntensity.System,
            reconcileHapticIntensity(HapticIntensity.System),
        )
    }

    @Test
    fun `theme and key style expose unique localized string resources`() {
        val styleResIds = KeyStyle.entries.map { it.labelRes() }
        assertEquals(KeyStyle.entries.size, styleResIds.toSet().size)
        val themeResIds = KeyboardTheme.entries.map { it.titleRes() }
        assertEquals(KeyboardTheme.entries.size, themeResIds.toSet().size)
    }
}
