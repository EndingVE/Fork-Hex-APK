package ly.anoma.hex.keyboard

import kotlin.math.pow

/** Every colour the flat themes draw with, as ARGB ints. Pure data and arithmetic: no Android types,
 * so the choices below (and their contrast) are unit-tested. Classic has no palette here; it reads
 * the system colours from resources. */
internal data class ThemePalette(
    /** How the key surface is drawn; [flat] remains the compatibility view of the flat style. */
    val keyStyle: KeyStyle = KeyStyle.FlatMinimal,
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
    /** The normal key fill, null when the style draws no surface. */
    val keyFill: Int? = null,
    /** The modifier key fill when it differs from [keyFill]. */
    val keyModifier: Int? = null,
    /** The pressed key fill when it differs from [keyFill]. */
    val keyPressed: Int? = null,
    /** Key outline width in dp, 0 for none. */
    val keyStroke: Int = 0,
    /** Background blur radius in dp, 0 when unsupported or disabled. */
    val blurRadiusDp: Int = 0,
) {
    /** Keys have no fill, border, shadow or divider: the glyph alone on the background. */
    val flat: Boolean get() = keyStyle == KeyStyle.FlatMinimal

    constructor(
        flat: Boolean,
        background: Int,
        letter: Int,
        active: Int,
        accent: Int,
        quiet: Int,
        panel: Int,
        panelEdge: Int,
        panelInk: Int,
        highlight: Int,
        lightGlyphs: Boolean,
        shadow: Int,
    ) : this(
        keyStyle = if (flat) KeyStyle.FlatMinimal else KeyStyle.SoftKeycap,
        background = background, letter = letter, active = active, accent = accent, quiet = quiet,
        panel = panel, panelEdge = panelEdge, panelInk = panelInk, highlight = highlight,
        lightGlyphs = lightGlyphs, shadow = shadow)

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
                    keyStyle = KeyStyle.FlatMinimal, background = 0xFF000000.toInt(), letter = 0xFF8A8A8A.toInt(), active = 0xFFFFFFFF.toInt(),
                    accent = ACCENT, quiet = 0xFF767676.toInt(), panel = 0xFF161616.toInt(), panelEdge = 0xFF2A2A2A.toInt(),
                    panelInk = 0xFFE0E0E0.toInt(), highlight = 0x33FFFFFF, lightGlyphs = true, shadow = 0)
                KeyboardTheme.White -> ThemePalette(
                    keyStyle = KeyStyle.FlatMinimal, background = 0xFFFFFFFF.toInt(), letter = 0xFF5A5A5A.toInt(), active = 0xFF000000.toInt(),
                    accent = ACCENT, quiet = 0xFF767676.toInt(), panel = 0xFFF4F4F4.toInt(), panelEdge = 0xFFDCDCDC.toInt(),
                    panelInk = 0xFF222222.toInt(), highlight = 0x1F000000, lightGlyphs = false, shadow = 0)
                KeyboardTheme.Transparent -> transparent(opacity, hasImage, imageLuma)
                KeyboardTheme.MaterialYou -> materialYouFallback()
                KeyboardTheme.FrostedGlass -> ThemePalette(
                    keyStyle = KeyStyle.OutlinedGlass, background = 0xCC141418.toInt(), keyFill = 0x442A2A32.toInt(),
                    letter = 0xFFE5E7EB.toInt(), active = 0xFFFFFFFF.toInt(), quiet = 0xFFB4B8C2.toInt(), accent = 0xFF60A5FA.toInt(),
                    panel = 0xE618181E.toInt(), panelEdge = 0x33FFFFFF, panelInk = 0xFFF3F4F6.toInt(), highlight = 0x33FFFFFF,
                    lightGlyphs = true, shadow = 0, keyStroke = 1, blurRadiusDp = 12)
                KeyboardTheme.Carbon -> ThemePalette(
                    keyStyle = KeyStyle.SoftKeycap, background = 0xFF111317.toInt(), keyFill = 0xFF1E2229.toInt(),
                    letter = 0xFFD8DEE9.toInt(), active = 0xFFFFFFFF.toInt(), quiet = 0xFF94A3B8.toInt(), accent = 0xFF38BDF8.toInt(),
                    panel = 0xFF181C22.toInt(), panelEdge = 0xFF2D3340.toInt(), panelInk = 0xFFE5E9F0.toInt(), highlight = 0x33FFFFFF,
                    lightGlyphs = true, shadow = 0)
                KeyboardTheme.Nord -> ThemePalette(
                    keyStyle = KeyStyle.SoftKeycap, background = 0xFF242933.toInt(), keyFill = 0xFF2E3440.toInt(),
                    letter = 0xFFD8DEE9.toInt(), active = 0xFFECEFF4.toInt(), quiet = 0xFF9AA5B8.toInt(), accent = 0xFF88C0D0.toInt(),
                    panel = 0xFF2E3440.toInt(), panelEdge = 0xFF3B4252.toInt(), panelInk = 0xFFECEFF4.toInt(), highlight = 0x33FFFFFF,
                    lightGlyphs = true, shadow = 0)
                KeyboardTheme.WarmPaper -> ThemePalette(
                    keyStyle = KeyStyle.SoftKeycap, background = 0xFFEFE9DC.toInt(), keyFill = 0xFFFCF9F2.toInt(),
                    letter = 0xFF2F2923.toInt(), active = 0xFF14110E.toInt(), quiet = 0xFF6B6257.toInt(), accent = 0xFFC84B28.toInt(),
                    panel = 0xFFF5F0E6.toInt(), panelEdge = 0xFFDED5C4.toInt(), panelInk = 0xFF2F2923.toInt(), highlight = 0x1F000000,
                    lightGlyphs = false, shadow = 0)
                KeyboardTheme.Forest -> ThemePalette(
                    keyStyle = KeyStyle.OutlinedGlass, background = 0xFF0B1612.toInt(), keyFill = 0xFF142820.toInt(),
                    letter = 0xFFD1EAE0.toInt(), active = 0xFFFFFFFF.toInt(), quiet = 0xFF7FA897.toInt(), accent = 0xFF34D399.toInt(),
                    panel = 0xFF11221B.toInt(), panelEdge = 0xFF224436.toInt(), panelInk = 0xFFE2F5ED.toInt(), highlight = 0x33FFFFFF,
                    lightGlyphs = true, shadow = 0, keyStroke = 1)
                KeyboardTheme.Sunset -> ThemePalette(
                    keyStyle = KeyStyle.SoftKeycap, background = 0xFF1B1214.toInt(), keyFill = 0xFF2B1C20.toInt(),
                    letter = 0xFFF5DFDA.toInt(), active = 0xFFFFFFFF.toInt(), quiet = 0xFFC49A94.toInt(), accent = 0xFFFB7185.toInt(),
                    panel = 0xFF24171B.toInt(), panelEdge = 0xFF432B32.toInt(), panelInk = 0xFFFAEEEB.toInt(), highlight = 0x33FFFFFF,
                    lightGlyphs = true, shadow = 0)
            }
            val pure = if (base.lightGlyphs) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            val letter = if (highContrast) pure else glyphColor ?: base.letter
            val active = if (highContrast) pure else base.active
            val accent = accentColor ?: base.accent
            return base.copy(letter = letter, active = active, accent = accent)
        }

        /** A Material You palette from colours already resolved by the platform layer. Keeping the
         * Android color extraction outside this type leaves the contract pure JVM and deterministic. */
        fun dynamic(
            background: Int,
            keyFill: Int,
            letter: Int,
            active: Int,
            quiet: Int,
            accent: Int,
            panel: Int = keyFill,
            panelEdge: Int = keyFill,
            panelInk: Int = letter,
            highlight: Int = 0x33FFFFFF,
            lightGlyphs: Boolean = true,
            keyStyle: KeyStyle = KeyStyle.Pill,
            keyModifier: Int? = null,
            keyPressed: Int? = null,
            keyStroke: Int = 0,
            blurRadiusDp: Int = 0,
            shadow: Int = 0,
        ) = ThemePalette(
            keyStyle = keyStyle, background = background, letter = letter, active = active, accent = accent,
            quiet = quiet, panel = panel, panelEdge = panelEdge, panelInk = panelInk, highlight = highlight,
            lightGlyphs = lightGlyphs, shadow = shadow, keyFill = keyFill, keyModifier = keyModifier,
            keyPressed = keyPressed, keyStroke = keyStroke, blurRadiusDp = blurRadiusDp)

        private fun materialYouFallback() = dynamic(
            background = 0xFF141218.toInt(),
            keyFill = 0xFF2B2930.toInt(),
            letter = 0xFFE6E0E9.toInt(),
            active = 0xFFFFFFFF.toInt(),
            quiet = 0xFFCAC4D0.toInt(),
            accent = 0xFFD0BCFF.toInt(),
            panel = 0xFF2B2930.toInt(),
            panelEdge = 0xFF49454F.toInt(),
            panelInk = 0xFFE6E0E9.toInt(),
            keyModifier = 0xFF49454F.toInt(),
            keyPressed = 0xFF3A383E.toInt())

        fun contrastRatio(color: Int, theme: KeyboardTheme, opacity: Int, hasImage: Boolean, imageLuma: Float): Double {
            val palette = of(theme, opacity, hasImage, imageLuma)
            palette?.keyFill?.let { return contrast(color, it) }
            val bgLuminance = when (theme) {
                KeyboardTheme.BlackOled -> 0.0
                KeyboardTheme.White -> 1.0
                KeyboardTheme.Transparent -> if (hasImage) effectiveLuminance(imageLuma, opacity) else luminance(NEUTRAL)
                KeyboardTheme.Classic -> return 21.0
                else -> luminance(palette?.background ?: NEUTRAL)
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
                keyStyle = KeyStyle.FlatMinimal, background = layer, letter = LIGHT_LETTER, active = 0xFFFFFFFF.toInt(), accent = ACCENT,
                quiet = 0xFFB4B4B4.toInt(), panel = 0xE6141414.toInt(), panelEdge = 0x33FFFFFF, panelInk = 0xFFEFEFEF.toInt(),
                highlight = 0x33FFFFFF, lightGlyphs = true, shadow = 0xCC000000.toInt())
            else ThemePalette(
                keyStyle = KeyStyle.FlatMinimal, background = layer, letter = DARK_LETTER, active = 0xFF000000.toInt(), accent = ACCENT,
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
