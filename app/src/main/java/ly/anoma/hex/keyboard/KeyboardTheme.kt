package ly.anoma.hex.keyboard

import kotlin.math.abs
import kotlin.math.roundToInt

/** The keyboard's look, chosen in Settings › Keyboard › Theme. The ids are stored, so never rename them. */
internal enum class KeyboardTheme(val id: String, val title: String) {
    BlackOled("oled", "Black OLED"),
    Transparent("transparent", "Transparent"),
    White("white", "White"),
    /** The keycaps Hex shipped with: Gboard's boxes in the system's light or dark colours. */
    Classic("classic", "Classic"),
    MaterialYou("material_you", "Material You"),
    FrostedGlass("frosted_glass", "Frosted Glass"),
    Carbon("carbon", "Carbon Graphite"),
    Nord("nord", "Midnight Nord"),
    WarmPaper("warm_paper", "Warm Paper"),
    Forest("forest", "Emerald Forest"),
    Sunset("sunset", "Terracotta Sunset");

    companion object {
        val DEFAULT = BlackOled
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/** How the keys themselves are drawn within a theme. The ids are stored, so never rename them. */
internal enum class KeyStyle(val id: String, val label: String) {
    FlatMinimal("flat", "Flat"),
    SoftKeycap("keycap", "Keycaps"),
    OutlinedGlass("glass", "Glass"),
    Pill("pill", "Pill");

    companion object {
        fun fromId(id: String?, fallback: KeyStyle) = entries.firstOrNull { it.id == id } ?: fallback
    }
}

/** How much of the keyboard's dark layer covers the picture on the Transparent theme: 0 % shows it
 * untouched, 90 % leaves a hint of it. */
internal object ThemeOpacity {
    val LEVELS = listOf(0, 25, 50, 75, 90)
    const val DEFAULT = 50
    fun nearest(percent: Int) = LEVELS.minByOrNull { abs(it - percent) } ?: DEFAULT
    /** The layer's alpha channel for [percent]. */
    fun alpha(percent: Int) = (nearest(percent) * 255 / 100.0).roundToInt()
}
