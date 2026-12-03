package ly.anoma.hex.keyboard

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The keyboard's height setting: a percent of the height Hex ships with, 80 to 130 in steps of 5.
 * Only heights change. The width is the screen's, so the key columns and the horizontal touch
 * model stay as they are.
 *
 * Touch targets never go under [MIN_TOUCH_DP]: a row (or the suggestion strip) that would be
 * shorter is held at 40 dp, which only happens in landscape (rows of 43 dp) and on the strip
 * (44.25 dp). In portrait a row is 58.9 dp, so even 80 % keeps 47.1 dp.
 */
internal object KeyboardHeight {
    const val MIN = 80
    const val MAX = 130
    const val STEP = 5
    const val DEFAULT = 100
    const val MIN_TOUCH_DP = 40f
    /** A glyph follows the key's height to this power: a 30 % taller key gets a 14 % bigger glyph. */
    const val GLYPH_EXPONENT = 0.5f
    val LEVELS: List<Int> = (MIN..MAX step STEP).toList()

    /** The level nearest [percent], clamped into the range. */
    fun nearest(percent: Int): Int = (((percent.coerceIn(MIN, MAX) - MIN) / STEP.toFloat()).roundToInt() * STEP + MIN).coerceIn(MIN, MAX)

    /** How much a vertical size whose touch target is [touchDp] tall grows or shrinks at [percent]. */
    fun factor(percent: Int, touchDp: Float): Float = max(nearest(percent) / 100f, min(1f, MIN_TOUCH_DP / touchDp))

    /** A glyph's size factor for a key (or strip) scaled by [factor]. */
    fun glyph(factor: Float): Float = factor.pow(GLYPH_EXPONENT)

    /** The distance, in dp, from a touch to a neighbour's touch area, as it would be on the 100 % keyboard:
     * the vertical part is divided by the height factor, so a miss of the same fraction of a row reaches the same. */
    fun reachDp(dxPx: Double, dyPx: Double, density: Double, factor: Double): Double =
        hypot(dxPx, dyPx / factor) / density
}

/** The factors one height level gives the views, for portrait or landscape. */
internal class HeightFit(val percent: Int, landscape: Boolean) {
    /** Rows, keycaps, the bottom padding, pads, the emoji grid and the Hex menu. */
    val key = KeyboardHeight.factor(percent, if (landscape) KeyboardMetrics.ROW_LANDSCAPE else KeyboardMetrics.ROW)
    /** The suggestion strip and what sits in it: the Hex key, the recording bar, the words. */
    val strip = KeyboardHeight.factor(percent, if (landscape) KeyboardMetrics.STRIP_LANDSCAPE else KeyboardMetrics.STRIP)
    /** Glyph, label and icon sizes on the keys, and in the strip. */
    val glyph = KeyboardHeight.glyph(key)
    val stripGlyph = KeyboardHeight.glyph(strip)
}
