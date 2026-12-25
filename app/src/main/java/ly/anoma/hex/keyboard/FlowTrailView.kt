package ly.anoma.hex.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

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
    // Zero-allocation dirty-rect tracking for 120 Hz partial invalidation.
    private var prevDirtyLeft = 0
    private var prevDirtyTop = 0
    private var prevDirtyRight = 0
    private var prevDirtyBottom = 0
    private var hasPrevDirty = false
    private var lastUnionLeft = 0
    private var lastUnionTop = 0
    private var lastUnionRight = 0
    private var lastUnionBottom = 0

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
        invalidateTrail(postNext = false)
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
        invalidateTrail(postNext = false)
    }

    fun endStroke() {
        active = false
        if (!ValueAnimator.areAnimatorsEnabled()) {
            clearPoints()
        }
        invalidateTrail(postNext = false)
    }

    fun clear() {
        active = false
        clearPoints()
        invalidateTrail(postNext = false)
    }

    private fun computeUnionBounds(): Boolean {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return false
        val hasCurrent = count > 0
        var curL = 0
        var curT = 0
        var curR = 0
        var curB = 0
        if (hasCurrent) {
            var minX = xs[head]
            var maxX = minX
            var minY = ys[head]
            var maxY = minY
            for (i in 1 until count) {
                val idx = indexAt(i)
                val x = xs[idx]
                val y = ys[idx]
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            val pad = MAX_STROKE_DP * density + 2f
            curL = floor(minX - pad).toInt().coerceIn(0, w)
            curT = floor(minY - pad).toInt().coerceIn(0, h)
            curR = ceil(maxX + pad).toInt().coerceIn(0, w)
            curB = ceil(maxY + pad).toInt().coerceIn(0, h)
        }
        if (hasCurrent && hasPrevDirty) {
            lastUnionLeft = min(curL, prevDirtyLeft)
            lastUnionTop = min(curT, prevDirtyTop)
            lastUnionRight = max(curR, prevDirtyRight)
            lastUnionBottom = max(curB, prevDirtyBottom)
        } else if (hasCurrent) {
            lastUnionLeft = curL; lastUnionTop = curT; lastUnionRight = curR; lastUnionBottom = curB
        } else if (hasPrevDirty) {
            lastUnionLeft = prevDirtyLeft; lastUnionTop = prevDirtyTop; lastUnionRight = prevDirtyRight; lastUnionBottom = prevDirtyBottom
        } else {
            return false
        }
        if (hasCurrent && curR > curL && curB > curT) {
            prevDirtyLeft = curL
            prevDirtyTop = curT
            prevDirtyRight = curR
            prevDirtyBottom = curB
            hasPrevDirty = true
        } else {
            hasPrevDirty = false
        }
        return lastUnionRight > lastUnionLeft && lastUnionBottom > lastUnionTop
    }

    private fun invalidateTrail(postNext: Boolean) {
        if (!computeUnionBounds()) return
        if (postNext) {
            postInvalidateOnAnimation(lastUnionLeft, lastUnionTop, lastUnionRight, lastUnionBottom)
        } else {
            @Suppress("DEPRECATION")
            invalidate(lastUnionLeft, lastUnionTop, lastUnionRight, lastUnionBottom)
        }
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
            if (!reduced && count > 0 && (!active || expiredAny)) invalidateTrail(postNext = true)
            return
        }

        val accent = look.accent
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val baseAlpha = (Color.alpha(accent).coerceAtLeast(180))

        // Batch contiguous quadratic curve segments into at most 6 alpha/width buckets (reusing one Path).
        val segCount = count - 1
        val buckets = minOf(MAX_BUCKETS, segCount)
        val denom = segCount.coerceAtLeast(1).toFloat()
        var prevX = 0f
        var prevY = 0f
        var hasPrev = false
        var p0x = xs[head]
        var p0y = ys[head]
        var segIndex = 1
        for (bucket in 0 until buckets) {
            val bucketEnd = ((bucket + 1) * segCount) / buckets
            if (bucketEnd < segIndex) continue
            path.reset()
            var moved = false
            val midSeg = (segIndex + bucketEnd) * 0.5f
            val frac = (midSeg / denom).coerceIn(0f, 1f)
            val repIdx = indexAt(bucketEnd)
            val ageAlpha = if (reduced) 1f else {
                (1f - (now - ts[repIdx]).coerceAtLeast(0L).toFloat() / TRAIL_LIFE_MS).coerceIn(0f, 1f)
            }
            val alpha = (baseAlpha * frac * ageAlpha).toInt().coerceIn(0, 255)
            while (segIndex <= bucketEnd) {
                val idx = indexAt(segIndex)
                val p1x = xs[idx]
                val p1y = ys[idx]
                if (segIndex == 1 || !hasPrev) {
                    if (!moved) {
                        path.moveTo(p0x, p0y)
                        moved = true
                    }
                    path.lineTo((p0x + p1x) * 0.5f, (p0y + p1y) * 0.5f)
                } else {
                    val mx0 = (prevX + p0x) * 0.5f
                    val my0 = (prevY + p0y) * 0.5f
                    val mx1 = (p0x + p1x) * 0.5f
                    val my1 = (p0y + p1y) * 0.5f
                    if (!moved) {
                        path.moveTo(mx0, my0)
                        moved = true
                    }
                    path.quadTo(p0x, p0y, mx1, my1)
                }
                prevX = p0x
                prevY = p0y
                hasPrev = true
                p0x = p1x
                p0y = p1y
                segIndex++
            }
            if (moved && alpha > 2) {
                paint.color = Color.argb(alpha, r, g, b)
                paint.strokeWidth = (1.5f + 5.0f * frac) * density
                canvas.drawPath(path, paint)
            }
        }

        if (!reduced && count > 0 && (!active || expiredAny)) {
            invalidateTrail(postNext = true)
        }
    }

    private companion object {
        const val TRAIL_LIFE_MS = 280L
        const val MAX_POINTS = 64
        const val MAX_BUCKETS = 6
        const val MAX_STROKE_DP = 6.5f
    }
}
