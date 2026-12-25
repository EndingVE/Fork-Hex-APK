package ly.anoma.hex.keyboard

import androidx.annotation.StringRes
import kotlin.math.abs
import kotlin.math.roundToInt
import ly.anoma.hex.R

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

    @StringRes
    fun titleRes(): Int = when (this) {
        BlackOled -> R.string.theme_name_oled
        Transparent -> R.string.theme_name_transparent
        White -> R.string.theme_name_white
        Classic -> R.string.theme_name_classic
        MaterialYou -> R.string.theme_name_material_you
        FrostedGlass -> R.string.theme_name_frosted_glass
        Carbon -> R.string.theme_name_carbon
        Nord -> R.string.theme_name_nord
        WarmPaper -> R.string.theme_name_warm_paper
        Forest -> R.string.theme_name_forest
        Sunset -> R.string.theme_name_sunset
    }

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

    @StringRes
    fun labelRes(): Int = when (this) {
        FlatMinimal -> R.string.theme_key_style_flat
        SoftKeycap -> R.string.theme_key_style_keycap
        OutlinedGlass -> R.string.theme_key_style_glass
        Pill -> R.string.theme_key_style_pill
    }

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
