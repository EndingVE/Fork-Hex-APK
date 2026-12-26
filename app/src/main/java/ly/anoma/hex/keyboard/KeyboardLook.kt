package ly.anoma.hex.keyboard

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.withClip
import java.util.concurrent.Executors
import ly.anoma.hex.R
import kotlin.math.max
import kotlin.math.roundToInt

/** What the keyboard's views draw with: the chosen theme's colours, keycap style, blur and background. */
internal class KeyboardLook(
    var keyStyle: KeyStyle,
    val isClassic: Boolean,
    var background: Drawable,
    /** A glyph at rest, and under the finger. */
    var letter: Int,
    var active: Int,
    var accent: Int,
    var quiet: Int,
    var panel: Int,
    var panelEdge: Int,
    var panelInk: Int,
    var highlight: Int,
    var highlightInk: Int,
    /** Dims the keys behind a held key's list. */
    var scrim: Int,
    var shadow: Int,
    var lightGlyphs: Boolean,
    var navigationBar: Int,
    var keyFill: Int,
    var keyStroke: Int,
    var blurRadiusDp: Int,
    // Keycap/strip surfaces.
    var key: Int,
    var modifier: Int,
    var pressed: Int,
    var well: Int,
    var rule: Int,
    /** The keyboard's height setting, a percent of the shipped height (see [KeyboardHeight]). */
    val height: Int = KeyboardHeight.DEFAULT,
    var backgroundColor: Int = Color.BLACK,
) {
    /** Keys have no fill, border, shadow or divider: the glyph alone on the background. */
    val flat: Boolean get() = keyStyle == KeyStyle.FlatMinimal && !isClassic

    /** What the height setting gives the views in this orientation. */
    fun fit(context: Context) = HeightFit(
        height,
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
    )

    /** A soft shadow under text that sits over a picture. */
    fun shadowed(view: TextView): TextView {
        if (shadow != 0) {
            view.setShadowLayer(
                view.resources.displayMetrics.density * 2.6f,
                0f,
                view.resources.displayMetrics.density * 0.5f,
                shadow,
            )
        } else {
            view.setShadowLayer(0f, 0f, 0f, 0)
        }
        return view
    }

    fun copyFrom(other: KeyboardLook) {
        keyStyle = other.keyStyle
        background = other.background
        letter = other.letter
        active = other.active
        accent = other.accent
        quiet = other.quiet
        panel = other.panel
        panelEdge = other.panelEdge
        panelInk = other.panelInk
        highlight = other.highlight
        highlightInk = other.highlightInk
        scrim = other.scrim
        shadow = other.shadow
        lightGlyphs = other.lightGlyphs
        navigationBar = other.navigationBar
        keyFill = other.keyFill
        keyStroke = other.keyStroke
        blurRadiusDp = other.blurRadiusDp
        key = other.key
        modifier = other.modifier
        pressed = other.pressed
        well = other.well
        rule = other.rule
        backgroundColor = other.backgroundColor
    }

    fun withBitmap(bitmap: Bitmap): KeyboardLook = KeyboardLook(
        keyStyle = keyStyle,
        isClassic = isClassic,
        background = CoverDrawable(bitmap, backgroundColor),
        letter = letter,
        active = active,
        accent = accent,
        quiet = quiet,
        panel = panel,
        panelEdge = panelEdge,
        panelInk = panelInk,
        highlight = highlight,
        highlightInk = highlightInk,
        scrim = scrim,
        shadow = shadow,
        lightGlyphs = lightGlyphs,
        navigationBar = Color.TRANSPARENT,
        keyFill = keyFill,
        keyStroke = keyStroke,
        blurRadiusDp = blurRadiusDp,
        key = key,
        modifier = modifier,
        pressed = pressed,
        well = well,
        rule = rule,
        height = height,
        backgroundColor = backgroundColor,
    )

    companion object {
        private const val BITMAP_CACHE_KB = 8 * 1024
        private val main = Handler(Looper.getMainLooper())
        private val bitmapExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Hex theme bitmap").apply { isDaemon = true }
        }
        private val bitmaps = object : LruCache<String, Bitmap>(BITMAP_CACHE_KB) {
            override fun sizeOf(key: String, value: Bitmap): Int = maxOf(1, value.allocationByteCount / 1024)
        }

        fun cachedBitmap(path: String): Bitmap? = synchronized(bitmaps) { bitmaps.get(path) }

        fun clearBitmapCache() {
            synchronized(bitmaps) { bitmaps.evictAll() }
        }

        fun loadBitmapAsync(context: Context, path: String, onLoaded: (Bitmap?) -> Unit) {
            cachedBitmap(path)?.let {
                onLoaded(it)
                return
            }
            val dm = context.resources.displayMetrics
            val reqWidth = maxOf(1, dm.widthPixels)
            val reqHeight = maxOf(1, dm.heightPixels / 2)
            bitmapExecutor.execute {
                val decoded = runCatching { decodeSampled(path, reqWidth, reqHeight) }.getOrNull()
                if (decoded != null) {
                    synchronized(bitmaps) { bitmaps.put(path, decoded) }
                }
                main.post { onLoaded(decoded) }
            }
        }

        private fun decodeSampled(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while ((opts.outHeight / (sample * 2)) >= reqHeight && (opts.outWidth / (sample * 2)) >= reqWidth) {
                sample *= 2
            }
            opts.inJustDecodeBounds = false
            opts.inSampleSize = sample
            return BitmapFactory.decodeFile(path, opts)
        }

        fun load(context: Context, settings: ThemeSettings): KeyboardLook {
            if (settings.theme == KeyboardTheme.Classic) return classic(context, settings.height)
            val palette = if (settings.theme == KeyboardTheme.MaterialYou) {
                materialYouPalette(context, settings)
            } else {
                settings.palette()
            } ?: return classic(context, settings.height)

            val imagePath = if (settings.theme == KeyboardTheme.Transparent) settings.image else null
            val cached = imagePath?.let(::cachedBitmap)
            val picture = cached != null
            val bgDrawable: Drawable = if (cached != null) {
                CoverDrawable(cached, palette.background)
            } else {
                palette.background.toDrawable()
            }

            val style = palette.keyStyle
            val isFlat = style == KeyStyle.FlatMinimal
            val keyFill = if (isFlat) 0 else (palette.keyFill ?: palette.panel)
            val modifierFill = if (isFlat) 0 else (palette.keyModifier ?: palette.panelEdge)
            val pressedFill = if (isFlat) 0 else (palette.keyPressed ?: compositeOver(palette.highlight, keyFill))
            val stroke = if (style == KeyStyle.OutlinedGlass) maxOf(1, palette.keyStroke) else palette.keyStroke

            return KeyboardLook(
                keyStyle = style,
                isClassic = false,
                background = bgDrawable,
                letter = palette.letter,
                active = palette.active,
                accent = palette.accent,
                quiet = palette.quiet,
                panel = palette.panel,
                panelEdge = palette.panelEdge,
                panelInk = palette.panelInk,
                highlight = palette.highlight,
                highlightInk = palette.active,
                scrim = palette.background or 0xFF000000.toInt(),
                shadow = palette.shadow,
                lightGlyphs = palette.lightGlyphs,
                navigationBar = if (picture) Color.TRANSPARENT else palette.background,
                keyFill = keyFill,
                keyStroke = stroke,
                blurRadiusDp = palette.blurRadiusDp,
                key = keyFill,
                modifier = modifierFill,
                pressed = pressedFill,
                well = palette.panel,
                rule = palette.panelEdge,
                height = settings.height,
                backgroundColor = palette.background,
            )
        }

        private fun materialYouPalette(context: Context, settings: ThemeSettings): ThemePalette {
            val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val base = runCatching {
                val background: Int
                val keyFill: Int
                val keyModifier: Int
                val keyPressed: Int
                val letter: Int
                val active: Int
                val quiet: Int
                val accent: Int
                val panel: Int
                val panelEdge: Int
                val highlight: Int
                if (isNight) {
                    background = context.getColor(android.R.color.system_neutral1_900)
                    keyFill = context.getColor(android.R.color.system_neutral1_800)
                    keyModifier = context.getColor(android.R.color.system_neutral2_800)
                    keyPressed = context.getColor(android.R.color.system_neutral1_700)
                    letter = context.getColor(android.R.color.system_neutral1_100)
                    active = 0xFFFFFFFF.toInt()
                    quiet = context.getColor(android.R.color.system_neutral2_300)
                    accent = context.getColor(android.R.color.system_accent1_200)
                    panel = context.getColor(android.R.color.system_neutral1_800)
                    panelEdge = context.getColor(android.R.color.system_neutral2_700)
                    highlight = 0x33FFFFFF
                } else {
                    background = context.getColor(android.R.color.system_neutral1_100)
                    keyFill = context.getColor(android.R.color.system_neutral1_0)
                    keyModifier = context.getColor(android.R.color.system_neutral2_200)
                    keyPressed = context.getColor(android.R.color.system_neutral1_300)
                    letter = context.getColor(android.R.color.system_neutral1_900)
                    active = 0xFF000000.toInt()
                    quiet = context.getColor(android.R.color.system_neutral2_700)
                    accent = context.getColor(android.R.color.system_accent1_600)
                    panel = context.getColor(android.R.color.system_neutral1_50)
                    panelEdge = context.getColor(android.R.color.system_neutral2_300)
                    highlight = 0x1F000000
                }
                ThemePalette.dynamic(
                    background = background,
                    keyFill = keyFill,
                    letter = letter,
                    active = active,
                    quiet = quiet,
                    accent = accent,
                    panel = panel,
                    panelEdge = panelEdge,
                    panelInk = letter,
                    highlight = highlight,
                    lightGlyphs = isNight,
                    keyStyle = settings.keyStyle(KeyboardTheme.MaterialYou) ?: KeyStyle.Pill,
                    keyModifier = keyModifier,
                    keyPressed = keyPressed,
                    blurRadiusDp = settings.blurRadiusDp,
                )
            }.getOrNull() ?: settings.palette()!!

            val pure = if (base.lightGlyphs) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            val finalLetter = if (settings.highContrast) pure else settings.glyphColor(KeyboardTheme.MaterialYou) ?: base.letter
            val finalActive = if (settings.highContrast) pure else base.active
            val finalAccent = settings.accentColor(KeyboardTheme.MaterialYou) ?: base.accent
            val finalStyle = settings.keyStyle(KeyboardTheme.MaterialYou) ?: base.keyStyle
            return base.copy(
                letter = finalLetter,
                active = finalActive,
                accent = finalAccent,
                panelInk = finalLetter,
                keyStyle = finalStyle,
                blurRadiusDp = settings.blurRadiusDp,
            )
        }

        private fun classic(context: Context, height: Int): KeyboardLook {
            fun c(id: Int) = context.getColor(id)
            val keyColor = c(R.color.key)
            return KeyboardLook(
                keyStyle = KeyStyle.SoftKeycap,
                isClassic = true,
                background = c(R.color.keyboard).toDrawable(),
                letter = c(R.color.ink),
                active = c(R.color.ink),
                accent = c(R.color.ink),
                quiet = c(R.color.quiet),
                panel = c(R.color.sheet),
                panelEdge = c(R.color.modifier),
                panelInk = c(R.color.ink),
                highlight = c(R.color.ink),
                highlightInk = c(R.color.page),
                scrim = c(R.color.keyboard),
                shadow = 0,
                lightGlyphs = !context.resources.getBoolean(R.bool.light_bars),
                navigationBar = c(R.color.keyboard),
                keyFill = keyColor,
                keyStroke = 0,
                blurRadiusDp = 0,
                key = keyColor,
                modifier = c(R.color.modifier),
                pressed = c(R.color.pressed),
                well = c(R.color.sheet),
                rule = c(R.color.rule),
                height = height,
                backgroundColor = c(R.color.keyboard),
            )
        }

        private fun compositeOver(fg: Int, bg: Int): Int {
            val a = Color.alpha(fg) / 255f
            if (a <= 0f) return bg
            if (a >= 1f) return fg
            val inv = 1f - a
            val r = (Color.red(fg) * a + Color.red(bg) * inv).roundToInt().coerceIn(0, 255)
            val g = (Color.green(fg) * a + Color.green(bg) * inv).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(fg) * a + Color.blue(bg) * inv).roundToInt().coerceIn(0, 255)
            val outA = maxOf(Color.alpha(bg), Color.alpha(fg)).coerceIn(0, 255)
            return Color.argb(outA, r, g, b)
        }
    }
}

/** A picture cropped to fill the keyboard, then the theme's dark layer over it. */
internal class CoverDrawable(private val bitmap: Bitmap, private val layer: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint().apply { color = layer }
    private val matrix = Matrix()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        if (bounds.width() <= 0 || bounds.height() <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return
        val scale = max(bounds.width().toFloat() / bitmap.width, bounds.height().toFloat() / bitmap.height)
        matrix.setScale(scale, scale)
        matrix.postTranslate(
            bounds.left + (bounds.width() - bitmap.width * scale) / 2f,
            bounds.top + (bounds.height() - bitmap.height * scale) / 2f,
        )
    }

    override fun draw(canvas: Canvas) {
        canvas.withClip(bounds) {
            drawBitmap(bitmap, this@CoverDrawable.matrix, paint)
        }
        canvas.drawRect(bounds, layerPaint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Required by Drawable") override fun getOpacity() = PixelFormat.OPAQUE
}

/** InsetDrawable that shifts only visual bounds without overwriting View padding in setBackground(). */
internal class VisualInsetDrawable(
    drawable: Drawable,
    insetLeft: Int,
    insetTop: Int,
    insetRight: Int,
    insetBottom: Int,
) : InsetDrawable(drawable, insetLeft, insetTop, insetRight, insetBottom) {
    override fun getPadding(padding: Rect): Boolean {
        padding.set(0, 0, 0, 0)
        return false
    }
}
