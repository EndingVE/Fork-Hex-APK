package ly.anoma.hex.keyboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.widget.TextView
import ly.anoma.hex.R
import kotlin.math.max

/** What the keyboard's views draw with: the chosen theme's colours and background. Flat themes
 * (Black OLED, Transparent, White) draw the glyph alone; Classic keeps Hex's keycaps and reads the
 * system's light or dark colours from resources. */
internal class KeyboardLook(
    val flat: Boolean,
    val background: Drawable,
    /** A glyph at rest, and under the finger. */
    val letter: Int,
    val active: Int,
    val accent: Int,
    val quiet: Int,
    val panel: Int,
    val panelEdge: Int,
    val panelInk: Int,
    val highlight: Int,
    val highlightInk: Int,
    /** Dims the keys behind a held key's list. */
    val scrim: Int,
    val shadow: Int,
    val lightGlyphs: Boolean,
    val navigationBar: Int,
    val emojiStyle: Int,
    // Classic's keycaps.
    val key: Int,
    val modifier: Int,
    val pressed: Int,
    val well: Int,
    val rule: Int,
    /** The keyboard's height setting, a percent of the shipped height (see [KeyboardHeight]). */
    val height: Int = KeyboardHeight.DEFAULT,
) {
    /** What the height setting gives the views in this orientation. */
    fun fit(context: Context) = HeightFit(height, context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)

    /** A soft shadow under text that sits over a picture. */
    fun shadowed(view: TextView): TextView {
        if (shadow != 0) view.setShadowLayer(view.resources.displayMetrics.density * 2.6f, 0f, view.resources.displayMetrics.density * 0.5f, shadow)
        return view
    }

    companion object {
        private val bitmaps = android.util.LruCache<String, Bitmap>(3)
        private fun decodeCached(path: String): Bitmap? = synchronized(bitmaps) {
            bitmaps.get(path) ?: BitmapFactory.decodeFile(path)?.also { bitmaps.put(path, it) }
        }
        fun load(context: Context, settings: ThemeSettings): KeyboardLook {
            val bitmap = settings.image?.let(::decodeCached)
            // A picture that cannot be read leaves the neutral background, as if none were chosen.
            val palette = if (bitmap == null) ThemePalette.of(
                settings.theme, settings.opacity, false, 0f,
                settings.highContrast, settings.glyphColor(settings.theme), settings.accentColor(settings.theme)
            ) else settings.palette()
            if (palette == null) return classic(context, settings.height)
            val picture = bitmap != null && settings.theme == KeyboardTheme.Transparent
            val background = if (picture) CoverDrawable(bitmap!!, palette.background) else ColorDrawable(palette.background)
            return KeyboardLook(
                flat = true, background = background, letter = palette.letter, active = palette.active, accent = palette.accent,
                quiet = palette.quiet, panel = palette.panel, panelEdge = palette.panelEdge, panelInk = palette.panelInk,
                highlight = palette.highlight, highlightInk = palette.active, scrim = palette.background or 0xFF000000.toInt(),
                shadow = palette.shadow, lightGlyphs = palette.lightGlyphs,
                navigationBar = if (picture) android.graphics.Color.TRANSPARENT else palette.background,
                emojiStyle = if (palette.lightGlyphs) R.style.HexEmojiLight else R.style.HexEmojiDark,
                key = 0, modifier = 0, pressed = 0, well = 0, rule = 0, height = settings.height)
        }

        private fun classic(context: Context, height: Int): KeyboardLook {
            fun c(id: Int) = context.getColor(id)
            return KeyboardLook(
                flat = false, background = ColorDrawable(c(R.color.keyboard)), letter = c(R.color.ink), active = c(R.color.ink),
                accent = c(R.color.ink), quiet = c(R.color.quiet), panel = c(R.color.sheet), panelEdge = c(R.color.modifier),
                panelInk = c(R.color.ink), highlight = c(R.color.ink), highlightInk = c(R.color.page), scrim = c(R.color.keyboard),
                shadow = 0, lightGlyphs = !context.resources.getBoolean(R.bool.light_bars), navigationBar = c(R.color.keyboard),
                emojiStyle = R.style.HexEmoji, key = c(R.color.key), modifier = c(R.color.modifier), pressed = c(R.color.pressed),
                well = c(R.color.sheet), rule = c(R.color.rule), height = height)
        }
    }
}

/** A picture cropped to fill the keyboard, then the theme's dark layer over it. */
internal class CoverDrawable(private val bitmap: Bitmap, private val layer: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint().apply { color = layer }
    private val matrix = Matrix()
    override fun onBoundsChange(bounds: android.graphics.Rect) {
        val scale = max(bounds.width().toFloat() / bitmap.width, bounds.height().toFloat() / bitmap.height)
        matrix.setScale(scale, scale)
        matrix.postTranslate(bounds.left + (bounds.width() - bitmap.width * scale) / 2f, bounds.top + (bounds.height() - bitmap.height * scale) / 2f)
    }
    override fun draw(canvas: Canvas) {
        canvas.save(); canvas.clipRect(bounds)
        canvas.drawBitmap(bitmap, matrix, paint)
        canvas.restore()
        canvas.drawRect(bounds, layerPaint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Required by Drawable") override fun getOpacity() = PixelFormat.OPAQUE
}
