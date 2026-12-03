package ly.anoma.hex.keyboard

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Turns the raw RMS the recogniser publishes (0..1, one reading every ~40–75 ms) into a level that can
 * be drawn at 60 fps without jitter: noise gate, square-root compression, then an exponential filter
 * with a fast attack and a slow release, computed from the real frame time so it behaves the same at
 * any refresh rate.
 */
class AmplitudeSmoother {
    var level = 0f
        private set
    private var goal = 0f
    private var sinceFeedMs = STALE_MS

    val quiet: Boolean get() = level < QUIET_BELOW

    fun feed(rms: Float) {
        goal = shape(rms)
        sinceFeedMs = 0f
    }

    fun advance(ms: Float) {
        sinceFeedMs += ms
        if (sinceFeedMs > STALE_MS) goal = 0f
        val tau = if (goal > level) ATTACK_MS else RELEASE_MS
        val k = 1f - exp(-ms / tau)
        level += (goal - level) * k
        if (goal == 0f && level < 0.004f) level = 0f
        level = level.coerceIn(0f, 1f)
    }

    fun reset() {
        level = 0f; goal = 0f; sinceFeedMs = STALE_MS
    }

    companion object {
        const val ATTACK_MS = 40f
        const val RELEASE_MS = 260f
        const val STALE_MS = 250f
        const val QUIET_BELOW = 0.03f
        private const val GATE = 0.003f
        private const val FULL = 0.08f

        /** Raw RMS to a 0..1 drawing level. Speech sits around 0.01–0.1, room noise below the gate. */
        fun shape(rms: Float): Float {
            if (rms.isNaN() || rms <= GATE) return 0f
            val x = ((rms - GATE) / (FULL - GATE)).coerceIn(0f, 1f)
            return sqrt(x)
        }
    }
}

/** Slow 0..1 swell that keeps the wave alive in silence. Starts at rest so it never pops in. */
object Breath {
    const val PERIOD_MS = 2600f
    fun at(ms: Float): Float = (0.5 - 0.5 * cos(2.0 * PI * (ms / PERIOD_MS))).toFloat().coerceIn(0f, 1f)
}
