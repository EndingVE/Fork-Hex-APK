package ly.anoma.hex.keyboard

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor

/**
 * Rolling history of smoothed levels, one bar per [stepMs]. [phase] is how far the next step has
 * advanced (0..1) so the bars can scroll sub-step instead of hopping.
 */
class WaveHistory(val size: Int, private val stepMs: Float) {
    private val bars = FloatArray(size)
    private var acc = 0.0
    val phase: Float get() = (acc / stepMs).toFloat().coerceIn(0f, 1f)

    fun bar(i: Int): Float = bars[i]

    /** Returns how many bars were pushed this call (at most one screenful after a stall). */
    fun advance(ms: Float, level: Float): Int {
        acc += ms
        val due = floor(acc / stepMs).toInt()
        if (due <= 0) return 0
        acc -= due * stepMs.toDouble()
        val pushes = due.coerceAtMost(size)
        System.arraycopy(bars, pushes, bars, 0, size - pushes)
        for (i in size - pushes until size) bars[i] = level
        return pushes
    }

    fun clear() {
        bars.fill(0f); acc = 0.0
    }
}

object WaveShape {
    /** Opacity multiplier across the wave: full in the middle, nearly gone at both ends. */
    fun edgeFade(x: Float): Float {
        val d = (kotlin.math.abs(x.coerceIn(0f, 1f) - 0.5f)) * 2f
        return (1f - 0.88f * d * d).coerceIn(0f, 1f)
    }

    /** Bar height: a dot at rest, a gentle swell with [breath] while quiet, the real level when loud. */
    fun height(level: Float, breath: Float, max: Float, dot: Float): Float {
        val l = level.coerceIn(0f, 1f)
        val swell = breath.coerceIn(0f, 1f) * (1f - l) * dot * 0.75f
        return (dot + (max - dot) * l + swell).coerceIn(dot, max)
    }
}

/** Thin spinner arc: it grows and shrinks around a point that turns steadily. */
object SpinnerArc {
    const val PERIOD_MS = 1400f
    const val ROTATE_MS = 1000f
    const val MIN_SWEEP = 0.08f
    const val MAX_SWEEP = 0.72f

    /** Fraction of the circle covered at [ms]. */
    fun sweep(ms: Float): Float {
        val s = 0.5 - 0.5 * cos(2.0 * PI * (ms / PERIOD_MS))
        return (MIN_SWEEP + (MAX_SWEEP - MIN_SWEEP) * s).toFloat()
    }

    /** Degrees turned at [ms], wrapping every [ROTATE_MS]. */
    fun rotation(ms: Float): Float = 360f * ((ms % ROTATE_MS) / ROTATE_MS)
}
