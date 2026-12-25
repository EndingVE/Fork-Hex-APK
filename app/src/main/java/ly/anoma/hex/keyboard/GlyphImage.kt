package ly.anoma.hex.keyboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.widget.ImageView
import kotlin.math.ceil

/** An icon that, over a picture, carries a thin halo of [halo] (the contrasting colour of the theme's shadow),
 * so a line icon stays readable on both the bright and the dark parts of the picture. Text has
 * setShadowLayer; an image has no such thing, so this caches the haloed bitmap off-centre in all
 * directions, flattened to the halo's colour, behind itself. No halo when [halo] is 0. */
internal class GlyphImage(context: Context, halo: Int) : ImageView(context) {
    private val reach = resources.displayMetrics.density * 1.0f
    private val pad = ceil(reach).toInt()
    private val flatten = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedHalo: Bitmap? = null
    private var haloDirty = true
    private var buildingCache = false
    private var lastDrawable: Drawable? = null
    private var lastEffectiveTint = 0
    private var lastHasTint = false
    private var lastTintValid = false

    var halo: Int = halo
        set(value) {
            if (field == value) return
            field = value
            updateHaloFilter()
            invalidateHaloCache()
            invalidate()
        }

    init {
        updateHaloFilter()
    }

    private fun updateHaloFilter() {
        flatten.colorFilter = if (halo != 0) {
            PorterDuffColorFilter(((halo ushr 24) * 55 / 100 shl 24) or (halo and 0x00FFFFFF), PorterDuff.Mode.SRC_IN)
        } else {
            null
        }
    }

    private fun invalidateHaloCache() {
        haloDirty = true
    }

    private fun recycleHaloCache() {
        cachedHalo?.recycle()
        cachedHalo = null
        haloDirty = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) recycleHaloCache()
    }

    override fun setImageResource(resId: Int) {
        super.setImageResource(resId)
        invalidateHaloCache()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        invalidateHaloCache()
    }

    override fun setImageTintList(tint: ColorStateList?) {
        super.setImageTintList(tint)
        invalidateHaloCache()
    }

    override fun setColorFilter(cf: ColorFilter?) {
        super.setColorFilter(cf)
        invalidateHaloCache()
    }

    private fun effectiveTintColor(): Int {
        val tint = imageTintList ?: return 0
        return tint.getColorForState(drawableState, tint.defaultColor)
    }

    private fun syncVisualSnapshot() {
        lastDrawable = drawable
        lastHasTint = imageTintList != null
        lastEffectiveTint = if (lastHasTint) effectiveTintColor() else 0
        lastTintValid = true
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val dr = drawable
        val hasTint = imageTintList != null
        val tint = if (hasTint) effectiveTintColor() else 0
        if (dr !== lastDrawable || !lastTintValid || hasTint != lastHasTint || tint != lastEffectiveTint) {
            lastDrawable = dr
            lastHasTint = hasTint
            lastEffectiveTint = tint
            lastTintValid = true
            invalidateHaloCache()
        }
    }

    override fun invalidateDrawable(dr: Drawable) {
        invalidateHaloCache()
        super.invalidateDrawable(dr)
    }

    override fun onDetachedFromWindow() {
        recycleHaloCache()
        super.onDetachedFromWindow()
    }

    private fun ensureHaloBitmap(w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0 || drawable == null) return null
        val targetW = w + pad * 2
        val targetH = h + pad * 2
        val existing = cachedHalo
        if (!haloDirty && existing != null && !existing.isRecycled && existing.width == targetW && existing.height == targetH) {
            return existing
        }
        val iconBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bmp = if (existing != null && !existing.isRecycled && existing.width == targetW && existing.height == targetH) {
            existing.eraseColor(0)
            existing
        } else {
            existing?.recycle()
            Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        }
        buildingCache = true
        try {
            val iconCanvas = Canvas(iconBmp)
            super.onDraw(iconCanvas)
            val haloCanvas = Canvas(bmp)
            for ((dx, dy) in DIRECTIONS) {
                haloCanvas.drawBitmap(iconBmp, pad + dx * reach, pad + dy * reach, flatten)
            }
            haloCanvas.drawBitmap(iconBmp, pad.toFloat(), pad.toFloat(), null)
        } finally {
            buildingCache = false
            iconBmp.recycle()
        }
        cachedHalo = bmp
        haloDirty = false
        syncVisualSnapshot()
        return bmp
    }

    override fun onDraw(canvas: Canvas) {
        if (buildingCache || halo == 0 || drawable == null) {
            super.onDraw(canvas)
            return
        }
        val bmp = ensureHaloBitmap(width, height)
        if (bmp != null) {
            canvas.drawBitmap(bmp, -pad.toFloat(), -pad.toFloat(), null)
        } else {
            super.onDraw(canvas)
        }
    }

    private companion object {
        val DIRECTIONS = listOf(-1f to 0f, 1f to 0f, 0f to -1f, 0f to 1f, -0.7f to -0.7f, 0.7f to -0.7f, -0.7f to 0.7f, 0.7f to 0.7f)
    }
}
