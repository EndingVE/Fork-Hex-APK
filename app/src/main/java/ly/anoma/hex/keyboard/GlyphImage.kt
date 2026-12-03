package ly.anoma.hex.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.widget.ImageView

/** An icon that, over a picture, carries a thin halo of [halo] (the contrasting colour of the theme's shadow),
 * so a line icon stays readable on both the bright and the dark parts of the picture. Text has
 * setShadowLayer; an image has no such thing, so this redraws the icon a little off-centre in all
 * directions, flattened to the halo's colour, behind itself. No halo when [halo] is 0. */
internal class GlyphImage(context: Context, private val halo: Int) : ImageView(context) {
    // Softer than the text's shadow: a hard edge all round an icon reads as a sticker.
    private val flatten = Paint().apply {
        colorFilter = PorterDuffColorFilter(((halo ushr 24) * 55 / 100 shl 24) or (halo and 0x00FFFFFF), PorterDuff.Mode.SRC_IN)
    }
    private val bounds = RectF()
    private val reach = resources.displayMetrics.density * 1.0f

    override fun onDraw(canvas: Canvas) {
        if (halo != 0 && drawable != null) {
            bounds.set(0f, 0f, width.toFloat(), height.toFloat())
            val layer = canvas.saveLayer(bounds, flatten)
            for ((dx, dy) in DIRECTIONS) {
                canvas.save(); canvas.translate(dx * reach, dy * reach)
                super.onDraw(canvas)
                canvas.restore()
            }
            canvas.restoreToCount(layer)
        }
        super.onDraw(canvas)
    }

    private companion object {
        val DIRECTIONS = listOf(-1f to 0f, 1f to 0f, 0f to -1f, 0f to 1f, -0.7f to -0.7f, 0.7f to -0.7f, -0.7f to 0.7f, 0.7f to 0.7f)
    }
}
