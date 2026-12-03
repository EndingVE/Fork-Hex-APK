package ly.anoma.hex.keyboard

import kotlin.math.abs
import kotlin.math.roundToInt

/** The keyboard's look, chosen in Settings › Keyboard › Theme. The ids are stored, so never rename them. */
internal enum class KeyboardTheme(val id: String, val title: String) {
    BlackOled("oled", "Black OLED"),
    Transparent("transparent", "Transparent"),
    White("white", "White"),
    /** The keycaps Hex shipped with: Gboard's boxes in the system's light or dark colours. */
    Classic("classic", "Classic");

    companion object {
        val DEFAULT = BlackOled
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: DEFAULT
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
