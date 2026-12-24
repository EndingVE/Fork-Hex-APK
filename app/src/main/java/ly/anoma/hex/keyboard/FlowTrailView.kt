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
    private val density = resources.displayMetrics.density
    // Primitive ring buffer avoids per-point allocations on 120 Hz touch streams.
    private val xs = FloatArray(MAX_POINTS)
    private val ys = FloatArray(MAX_POINTS)
    private val ts = LongArray(MAX_POINTS)
    private var head = 0
    private var count = 0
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

    private fun indexAt(offset: Int): Int = (head + offset) % MAX_POINTS

    private fun pushPoint(x: Float, y: Float, timeMs: Long) {
        if (count == MAX_POINTS) {
            xs[head] = x
            ys[head] = y
            ts[head] = timeMs
            head = (head + 1) % MAX_POINTS
        } else {
            val tail = indexAt(count)
            xs[tail] = x
            ys[tail] = y
            ts[tail] = timeMs
            count++
        }
    }

    private fun dropOldest() {
        head = (head + 1) % MAX_POINTS
        count--
    }

    private fun clearPoints() {
        head = 0
        count = 0
    }

    fun start(x: Float, y: Float, timeMs: Long = SystemClock.uptimeMillis()) {
        clearPoints()
        pushPoint(x, y, timeMs)
        active = true
        invalidate()
    }

    fun addPoint(x: Float, y: Float, timeMs: Long = SystemClock.uptimeMillis()) {
        if (!active) return
        if (count > 0) {
            val last = indexAt(count - 1)
            val dx = x - xs[last]
            val dy = y - ys[last]
            if (dx * dx + dy * dy < 4f) return
        }
        pushPoint(x, y, timeMs)
        invalidate()
    }

    fun endStroke() {
        active = false
        if (!ValueAnimator.areAnimatorsEnabled()) {
            clearPoints()
        }
        invalidate()
    }

    fun clear() {
        active = false
        clearPoints()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (count == 0) return
        val now = SystemClock.uptimeMillis()
        val reduced = !ValueAnimator.areAnimatorsEnabled()
        var expiredAny = false
        if (!reduced) {
            val cutoff = now - TRAIL_LIFE_MS
            while (count > 1 && ts[head] < cutoff) {
                dropOldest()
                expiredAny = true
            }
            if (!active && count == 1 && ts[head] < cutoff) {
                clearPoints()
                return
            }
        }
        if (count < 2) {
            if (!reduced && count > 0 && (!active || expiredAny)) postInvalidateOnAnimation()
            return
        }

        val accent = look.accent
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val baseAlpha = (Color.alpha(accent).coerceAtLeast(180))

        // Draw segmented quadratic curves so width & alpha taper smoothly from tail to finger.
        val denom = (count - 1).coerceAtLeast(1).toFloat()
        var prevX = 0f
        var prevY = 0f
        var hasPrev = false
        val first = head
        var p0x = xs[first]
        var p0y = ys[first]
        for (i in 1 until count) {
            val idx = indexAt(i)
            val p1x = xs[idx]
            val p1y = ys[idx]
            val p1t = ts[idx]
            val frac = i.toFloat() / denom
            val ageAlpha = if (reduced) 1f else (1f - (now - p1t).coerceAtLeast(0L).toFloat() / TRAIL_LIFE_MS).coerceIn(0f, 1f)
            val alpha = (baseAlpha * frac * ageAlpha).toInt().coerceIn(0, 255)
            if (alpha > 2) {
                paint.color = Color.argb(alpha, r, g, b)
                paint.strokeWidth = (1.5f + 5.0f * frac) * density
                path.reset()
                if (i == 1 || !hasPrev) {
                    path.moveTo(p0x, p0y)
                    path.lineTo((p0x + p1x) * 0.5f, (p0y + p1y) * 0.5f)
                } else {
                    val mx0 = (prevX + p0x) * 0.5f
                    val my0 = (prevY + p0y) * 0.5f
                    val mx1 = (p0x + p1x) * 0.5f
                    val my1 = (p0y + p1y) * 0.5f
                    path.moveTo(mx0, my0)
                    path.quadTo(p0x, p0y, mx1, my1)
                }
                canvas.drawPath(path, paint)
            }
            prevX = p0x
            prevY = p0y
            hasPrev = true
            p0x = p1x
            p0y = p1y
        }

        if (!reduced && count > 0 && (!active || expiredAny)) {
            postInvalidateOnAnimation()
        }
    }

    private companion object {
        const val TRAIL_LIFE_MS = 280L
        const val MAX_POINTS = 64
    }
}
