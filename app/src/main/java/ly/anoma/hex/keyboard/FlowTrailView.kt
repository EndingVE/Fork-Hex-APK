package ly.anoma.hex.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View

/**
 * Lightweight overlay over the letter rows that draws a smooth, tapered glide trail
 * in [KeyboardLook.accent], fading out over ~280 ms. Respects reduced animations.
 */
internal class FlowTrailView(context: Context, private val look: KeyboardLook) : View(context) {
    private data class TrailPoint(val x: Float, val y: Float, val timeMs: Long)

    private val density = resources.displayMetrics.density
    // A deque drops its oldest point in O(1); ArrayList.removeAt(0) copied the whole trail per frame.
    private val points = java.util.ArrayDeque<TrailPoint>(64)
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var active = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthMeasureSpec) else 0
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec) else 0
        setMeasuredDimension(w, h)
    }

    fun start(x: Float, y: Float, timeMs: Long = SystemClock.uptimeMillis()) {
        points.clear()
        points.add(TrailPoint(x, y, timeMs))
        active = true
        invalidate()
    }

    fun addPoint(x: Float, y: Float, timeMs: Long = SystemClock.uptimeMillis()) {
        if (!active) return
        val last = points.peekLast()
        if (last != null) {
            val dx = x - last.x
            val dy = y - last.y
            if (dx * dx + dy * dy < 4f) return
        }
        points.add(TrailPoint(x, y, timeMs))
        if (points.size > MAX_POINTS) points.removeFirst()
        invalidate()
    }

    fun endStroke() {
        active = false
        if (!ValueAnimator.areAnimatorsEnabled()) {
            points.clear()
        }
        invalidate()
    }

    fun clear() {
        active = false
        points.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (points.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val reduced = !ValueAnimator.areAnimatorsEnabled()
        if (!reduced) {
            val cutoff = now - TRAIL_LIFE_MS
            while (points.size > 1 && (points.peekFirst()?.timeMs ?: Long.MAX_VALUE) < cutoff) {
                points.removeFirst()
            }
            if (!active && points.size == 1 && (points.peekFirst()?.timeMs ?: Long.MAX_VALUE) < cutoff) {
                points.clear()
                return
            }
        }
        if (points.size < 2) {
            if (!reduced && (active || points.isNotEmpty())) postInvalidateOnAnimation()
            return
        }

        val accent = look.accent
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val baseAlpha = (Color.alpha(accent).coerceAtLeast(180))

        // Draw segmented quadratic curves so width & alpha taper smoothly from tail to finger.
        val count = points.size
        val denom = (count - 1).coerceAtLeast(1).toFloat()
        var prev: TrailPoint? = null
        var p0: TrailPoint? = null
        var i = 0
        for (p1 in points) {
            if (i >= 1 && p0 != null) {
                val frac = i.toFloat() / denom
                val ageAlpha = if (reduced) 1f else (1f - (now - p1.timeMs).coerceAtLeast(0L).toFloat() / TRAIL_LIFE_MS).coerceIn(0f, 1f)
                val alpha = (baseAlpha * frac * ageAlpha).toInt().coerceIn(0, 255)
                if (alpha > 2) {
                    paint.color = Color.argb(alpha, r, g, b)
                    paint.strokeWidth = (1.5f + 5.0f * frac) * density
                    path.reset()
                    if (i == 1 || prev == null) {
                        path.moveTo(p0.x, p0.y)
                        path.lineTo((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f)
                    } else {
                        val mx0 = (prev.x + p0.x) * 0.5f
                        val my0 = (prev.y + p0.y) * 0.5f
                        val mx1 = (p0.x + p1.x) * 0.5f
                        val my1 = (p0.y + p1.y) * 0.5f
                        path.moveTo(mx0, my0)
                        path.quadTo(p0.x, p0.y, mx1, my1)
                    }
                    canvas.drawPath(path, paint)
                }
            }
            prev = p0
            p0 = p1
            i++
        }

        if (!reduced && points.isNotEmpty()) {
            postInvalidateOnAnimation()
        }
    }

    private companion object {
        const val TRAIL_LIFE_MS = 280L
        const val MAX_POINTS = 64
    }
}
