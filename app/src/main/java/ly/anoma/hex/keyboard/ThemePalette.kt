package ly.anoma.hex.keyboard

import kotlin.math.pow

/** Every colour the flat themes draw with, as ARGB ints. Pure data and arithmetic: no Android types,
 * so the choices below (and their contrast) are unit-tested. Classic has no palette here; it reads
 * the system colours from resources. */
internal data class ThemePalette(
    /** Keys have no fill, border, shadow or divider: the glyph alone on the background. */
    val flat: Boolean,
    /** Painted over the picture on Transparent (its alpha is the opacity level), alone otherwise. */
    val background: Int,
    /** A glyph at rest. */
    val letter: Int,
    /** A glyph under the finger, the typed word in the strip, anything chosen. */
    val active: Int,
    /** The thin line under the glyph being pressed. */
    val accent: Int,
    /** Hints and the status line. */
    val quiet: Int,
    /** The accent and menu lists. */
    val panel: Int,
    val panelEdge: Int,
    val panelInk: Int,
    val highlight: Int,
    /** True when glyphs are light on a dark background. */
    val lightGlyphs: Boolean,
    /** A soft shadow under text over a picture, 0 for none. */
    val shadow: Int,
) {
    companion object {
        const val ACCENT = 0xFFE5322D.toInt()
        const val LIGHT_LETTER = 0xFFC8C8C8.toInt()
        const val DARK_LETTER = 0xFF333333.toInt()
        private const val NEUTRAL = 0xFF1C1C1E.toInt()

        /** The palette for [theme], or null for Classic. [imageLuma] is the picture's mean luminance (0 to 1). */
        fun of(theme: KeyboardTheme, opacity: Int, hasImage: Boolean, imageLuma: Float,
               highContrast: Boolean = false, glyphColor: Int? = null, accentColor: Int? = null): ThemePalette? {
            val base = when (theme) {
                KeyboardTheme.Classic -> return null
                KeyboardTheme.BlackOled -> ThemePalette(
                    flat = true, background = 0xFF000000.toInt(), letter = 0xFF8A8A8A.toInt(), active = 0xFFFFFFFF.toInt(),
                    accent = ACCENT, quiet = 0xFF767676.toInt(), panel = 0xFF161616.toInt(), panelEdge = 0xFF2A2A2A.toInt(),
                    panelInk = 0xFFE0E0E0.toInt(), highlight = 0x33FFFFFF, lightGlyphs = true, shadow = 0)
                KeyboardTheme.White -> ThemePalette(
                    flat = true, background = 0xFFFFFFFF.toInt(), letter = 0xFF5A5A5A.toInt(), active = 0xFF000000.toInt(),
                    accent = ACCENT, quiet = 0xFF767676.toInt(), panel = 0xFFF4F4F4.toInt(), panelEdge = 0xFFDCDCDC.toInt(),
                    panelInk = 0xFF222222.toInt(), highlight = 0x1F000000, lightGlyphs = false, shadow = 0)
                KeyboardTheme.Transparent -> transparent(opacity, hasImage, imageLuma)
            }
            val pure = if (base.lightGlyphs) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            val letter = if (highContrast) pure else glyphColor ?: base.letter
            val active = if (highContrast) pure else base.active
            val accent = accentColor ?: base.accent
            return base.copy(letter = letter, active = active, accent = accent)
        }

        fun contrastRatio(color: Int, theme: KeyboardTheme, opacity: Int, hasImage: Boolean, imageLuma: Float): Double {
            val bgLuminance = when (theme) {
                KeyboardTheme.BlackOled -> 0.0
                KeyboardTheme.White -> 1.0
                KeyboardTheme.Transparent -> if (hasImage) effectiveLuminance(imageLuma, opacity) else luminance(NEUTRAL)
                KeyboardTheme.Classic -> return 21.0
            }
            return contrastWithLuminance(luminance(color), bgLuminance)
        }

        fun isLowContrast(color: Int, theme: KeyboardTheme, opacity: Int, hasImage: Boolean, imageLuma: Float): Boolean =
            contrastRatio(color, theme, opacity, hasImage, imageLuma) < FlatChrome.MIN_CONTRAST_RATIO

        private fun transparent(opacity: Int, hasImage: Boolean, imageLuma: Float): ThemePalette {
            // No picture: a flat neutral, with the light glyphs of the dark themes.
            val layer = if (hasImage) (ThemeOpacity.alpha(opacity) shl 24) else NEUTRAL
            val light = !hasImage || contrastWithLuminance(luminance(LIGHT_LETTER), effectiveLuminance(imageLuma, opacity)) >=
                contrastWithLuminance(luminance(DARK_LETTER), effectiveLuminance(imageLuma, opacity))
            return if (light) ThemePalette(
                flat = true, background = layer, letter = LIGHT_LETTER, active = 0xFFFFFFFF.toInt(), accent = ACCENT,
                quiet = 0xFFB4B4B4.toInt(), panel = 0xE6141414.toInt(), panelEdge = 0x33FFFFFF, panelInk = 0xFFEFEFEF.toInt(),
                highlight = 0x33FFFFFF, lightGlyphs = true, shadow = 0xCC000000.toInt())
            else ThemePalette(
                flat = true, background = layer, letter = DARK_LETTER, active = 0xFF000000.toInt(), accent = ACCENT,
                quiet = 0xFF4A4A4A.toInt(),panel = 0xF2F4F4F4.toInt(), panelEdge = 0x33000000, panelInk = 0xFF1A1A1A.toInt(),
                highlight = 0x1F000000, lightGlyphs = false, shadow = 0xB3FFFFFF.toInt())
        }
    }
}

/** WCAG relative luminance of an sRGB colour (alpha ignored), 0 to 1. */
internal fun luminance(color: Int): Double {
    fun channel(shift: Int): Double {
        val c = ((color shr shift) and 0xFF) / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
}

internal fun contrastWithLuminance(a: Double, b: Double): Double {
    val hi = maxOf(a, b); val lo = minOf(a, b)
    return (hi + 0.05) / (lo + 0.05)
}

/** WCAG contrast ratio, 1 to 21. */
internal fun contrast(a: Int, b: Int) = contrastWithLuminance(luminance(a), luminance(b))

/** What the glyphs sit on: a picture of [imageLuma] under a black layer at the [opacity] level. */
internal fun effectiveLuminance(imageLuma: Float, opacity: Int): Double =
    imageLuma.toDouble().coerceIn(0.0, 1.0) * (1.0 - ThemeOpacity.alpha(opacity) / 255.0)

/** The mean luminance of [pixels] (ARGB), 0 for none. */
internal fun meanLuminance(pixels: IntArray): Double =
    if (pixels.isEmpty()) 0.0 else pixels.sumOf { luminance(it) } / pixels.size
