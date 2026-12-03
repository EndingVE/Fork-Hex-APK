package ly.anoma.hex.keyboard

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Damped spring used for every shape change of the dictation key.
 * Stiffness 170 and damping 18 give a damping ratio of about 0.69: a soft start, a 5 % overshoot
 * and a settle in roughly 0.7 s (the morph itself reads in about a third of a second). Time is in
 * milliseconds, values in whatever unit the caller animates. The integration is split into steps of at most 4 ms so different frame lengths agree.
 */
class Spring(initial: Float = 0f, private val stiffness: Float = 170f, private val damping: Float = 18f) {
    var value = initial
        private set
    var velocity = 0f
        private set
    var target = initial

    val settled: Boolean get() = abs(value - target) < EPS_VALUE && abs(velocity) < EPS_SPEED

    fun advance(ms: Float) {
        if (settled) { snap(target); return }
        val dt = ms.coerceIn(0f, MAX_FRAME_MS)
        if (dt == 0f) return
        val steps = ceil(dt / STEP_MS).toInt().coerceAtLeast(1)
        val h = dt / steps / 1000f
        repeat(steps) {
            val force = -stiffness * (value - target) - damping * velocity
            velocity += force * h
            value += velocity * h
        }
        if (settled) snap(target)
    }

    fun snap(to: Float) {
        value = to; target = to; velocity = 0f
    }

    private companion object {
        const val STEP_MS = 4f
        const val MAX_FRAME_MS = 100f
        const val EPS_VALUE = 0.002f
        const val EPS_SPEED = 0.05f
    }
}

/** Ease-out (cubic) tween with an exact duration. Used where the brief asks for a stroke drawn in ~250 ms. */
class Tween(private val durationMs: Float) {
    var value = 0f
        private set
    var done = true
        private set
    private var from = 0f
    private var to = 0f
    private var elapsed = 0f

    fun start(from: Float, to: Float) {
        this.from = from; this.to = to; elapsed = 0f
        value = from
        done = from == to
    }

    fun advance(ms: Float) {
        if (done) return
        elapsed += ms
        val p = elapsed / durationMs
        if (p >= 1f) { value = to; done = true; return }
        val inv = 1f - p
        value = from + (to - from) * (1f - inv * inv * inv)
    }
}
