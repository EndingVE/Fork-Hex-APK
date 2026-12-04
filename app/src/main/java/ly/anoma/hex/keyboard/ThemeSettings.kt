package ly.anoma.hex.keyboard

/** Where the theme choices live. Strings only: the Android side is a SharedPreferences, the tests a map. */
internal interface SettingsStore {
    operator fun get(key: String): String?
    operator fun set(key: String, value: String?)
}

/** The theme, its opacity level, the picture's private copy and the keyboard's height. The activity writes them and the
 * keyboard reads them; [signature] changes whenever the look does. [exists] says whether a stored
 * file is still there (the app's storage can be cleared). */
internal class ThemeSettings(private val store: SettingsStore, private val exists: (String) -> Boolean) {
    var theme: KeyboardTheme
        get() = KeyboardTheme.fromId(store[THEME])
        set(value) { store[THEME] = value.id }
    var opacity: Int
        get() = store[OPACITY]?.toIntOrNull()?.let(ThemeOpacity::nearest) ?: ThemeOpacity.DEFAULT
        set(value) { store[OPACITY] = ThemeOpacity.nearest(value).toString() }
    /** The path of the picture's copy in the app's private storage, if it is still there. */
    val image: String? get() = store[IMAGE]?.takeIf(exists)
    val imageLuma: Float get() = store[LUMA]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f
    /** The keyboard's height as a percent of the shipped one, snapped to the settings' levels. */
    var height: Int
        get() = store[HEIGHT]?.toIntOrNull()?.let(KeyboardHeight::nearest) ?: KeyboardHeight.DEFAULT
        set(value) { store[HEIGHT] = KeyboardHeight.nearest(value).toString() }
    var highContrast: Boolean
        get() = store[HIGH_CONTRAST] == "true"
        set(value) { store[HIGH_CONTRAST] = if (value) "true" else null }

    /** The key style explicitly chosen for this theme, or null when the theme's own default is used. */
    fun keyStyle(forTheme: KeyboardTheme = theme): KeyStyle? =
        store[keyStyleKey(forTheme)]?.let { id -> KeyStyle.entries.firstOrNull { it.id == id } }
    fun setKeyStyle(forTheme: KeyboardTheme, style: KeyStyle?) {
        store[keyStyleKey(forTheme)] = style?.id
    }

    /** The background blur level in dp. Frosted Glass defaults to its glass blur; the other themes
     * default to no blur, and explicit values snap to 0, 12 or 24. */
    var blurRadiusDp: Int
        get() = store[BLUR_RADIUS]?.toIntOrNull()?.let(::nearestBlurRadius) ?: defaultBlurRadius(theme)
        set(value) { store[BLUR_RADIUS] = nearestBlurRadius(value).toString() }

    fun glyphColor(forTheme: KeyboardTheme = theme): Int? = store[glyphKey(forTheme)]?.let(HexColor::parse)
    fun setGlyphColor(forTheme: KeyboardTheme, color: Int?) {
        store[glyphKey(forTheme)] = color?.let(HexColor::format)
    }

    fun accentColor(forTheme: KeyboardTheme = theme): Int? = store[accentKey(forTheme)]?.let(HexColor::parse)
    fun setAccentColor(forTheme: KeyboardTheme, color: Int?) {
        store[accentKey(forTheme)] = color?.let(HexColor::format)
    }

    fun resetColors(forTheme: KeyboardTheme = theme) {
        setGlyphColor(forTheme, null)
        setAccentColor(forTheme, null)
    }

    fun setImage(path: String, luma: Float) { store[IMAGE] = path; store[LUMA] = luma.toString() }
    fun clearImage() { store[IMAGE] = null; store[LUMA] = null }

    private fun effectiveKeyStyle(base: ThemePalette?) = keyStyle(theme) ?: base?.keyStyle ?: KeyStyle.FlatMinimal

    /** The palette for the current choices, null on Classic. */
    fun palette(): ThemePalette? {
        val base = ThemePalette.of(theme, opacity, image != null, imageLuma, highContrast, glyphColor(theme), accentColor(theme))
            ?: return null
        val style = effectiveKeyStyle(base)
        val blur = blurRadiusDp
        return if (style == base.keyStyle && blur == base.blurRadiusDp) base else base.copy(keyStyle = style, blurRadiusDp = blur)
    }

    val signature get() = listOf(
        theme.id, opacity, store[IMAGE].orEmpty(), imageLuma, height, highContrast,
        glyphColor(theme)?.let(HexColor::format).orEmpty(),
        accentColor(theme)?.let(HexColor::format).orEmpty(),
        effectiveKeyStyle(ThemePalette.of(theme, opacity, image != null, imageLuma)).id,
        blurRadiusDp
    ).joinToString("|")

    companion object {
        private const val THEME = "theme"
        private const val OPACITY = "themeOpacity"
        private const val IMAGE = "themeImage"
        private const val LUMA = "themeImageLuma"
        private const val HEIGHT = "keyboardHeight"
        private const val HIGH_CONTRAST = "themeHighContrast"
        private const val BLUR_RADIUS = "themeBlurRadiusDp"
        val BLUR_LEVELS = listOf(0, 12, 24)
        private fun glyphKey(theme: KeyboardTheme) = "themeGlyph_${theme.id}"
        private fun accentKey(theme: KeyboardTheme) = "themeAccent_${theme.id}"
        private fun keyStyleKey(theme: KeyboardTheme) = "themeKeyStyle_${theme.id}"
        private fun nearestBlurRadius(value: Int) = BLUR_LEVELS.minByOrNull { kotlin.math.abs(it - value) } ?: 0
        private fun defaultBlurRadius(theme: KeyboardTheme) = if (theme == KeyboardTheme.FrostedGlass) 12 else 0
        /** The preference keys that change the look, for a listener. */
        val KEYS = setOf(THEME, OPACITY, IMAGE, LUMA, HEIGHT, HIGH_CONTRAST, BLUR_RADIUS) +
            KeyboardTheme.entries.flatMap { listOf(glyphKey(it), accentKey(it), keyStyleKey(it)) }
    }
}
