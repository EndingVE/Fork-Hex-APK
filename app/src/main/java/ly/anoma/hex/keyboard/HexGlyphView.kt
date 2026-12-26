package ly.anoma.hex.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import kotlin.math.max

/**
 * The Hex key's picture on the flat themes, drawn with paths in a 24-unit box (1 unit = 1 dp) with the
 * same 1.7 stroke as shift and delete: a thin-line microphone that turns, without a cut, into an accent
 * ring around a small orb (recording), the ring into a short turning arc (transcribing), and the arc into a
 * check drawn by its stroke. What it shows comes from [motion]; it only draws.
 * It also carries the letters' press response: +10 % size, grey to the active colour, accent line below.
 */
internal class HexGlyphView(context: Context, private val look: KeyboardLook, private val motion: () -> DictationMotion) : View(context) {
    /** One dp, scaled by the height setting's glyph factor: the drawing keeps its proportions at every keyboard height. */
    private val d = resources.displayMetrics.density * look.fit(context).stripGlyph
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; strokeWidth = STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capsule = RectF()
    private val ring = RectF(12f - RING, 12f - RING, 12f + RING, 12f + RING)
    private val cradle = RectF(5.5f, 5f, 18.5f, 18f)
    private val tick = Path().apply { moveTo(5.2f, 12.6f); lineTo(10.3f, 17.6f); lineTo(19f, 7.4f) }
    private val tickMeasure = PathMeasure(tick, false)
    private val tickLength = tickMeasure.length
    private val part = Path()
    private var press = 0f
    private var pressAnim: ValueAnimator? = null

    fun setPress(pressed: Boolean) {
        val target = if (pressed) 1f else 0f
        pressAnim?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) { press = target; invalidate(); return }
        pressAnim = ValueAnimator.ofFloat(press, target).apply {
            duration = if (target > press) KeyCap.PRESS_MS else KeyCap.RELEASE_MS; interpolator = KeyCap.DECELERATE
            addUpdateListener { press = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() { pressAnim?.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val m = motion()
        canvas.withTranslation(width / 2f, height / 2f) {
            val grow = d * (1f + KeyCap.PRESS_SCALE * press)
            scale(grow, grow)
            translate(-12f, -12f)
            if (press > 0.01f && m.mic > 0.5f) underline(this, m.mic * press)
            // Over a picture the theme's contrasting colour makes a soft, thin edge behind the lines, as the other icons have.
            if (look.flat && look.shadow != 0) {
                val edge = ((look.shadow ushr 24) * 40 / 100 shl 24) or (look.shadow and 0x00FFFFFF)
                for ((dx, dy) in EDGE) { withTranslation(dx, dy) { paintAll(this, m, edge) } }
            }
            paintAll(this, m, 0)
        }
    }

    /** One pass of the picture. With a non-zero [edge] every line is drawn in that single colour instead. */
    private fun paintAll(canvas: Canvas, m: DictationMotion, edge: Int) {
        fun tint(c: Int, alpha: Float): Int =
            if (edge != 0) withAlpha(edge, alpha) else withAlpha(c, alpha)
        val reduced = m.reduced
        val orb = m.wave.coerceIn(0f, 1f)
        val mic = m.mic.coerceIn(0f, 1f)
        val level = m.smoothLevel
        val ink = blend(look.letter, look.active, press)
        line.strokeWidth = STROKE

        // The ring around everything while recording, the short turning arc while transcribing.
        val sweep = if (reduced) (if (m.stage == DictationStage.Recording) 1f else REDUCED_SWEEP) else m.arc.coerceIn(0f, 1f)
        val ringFade = if (reduced) (m.arc * 3f).coerceIn(0f, 1f) else 1f
        if (sweep > 0.002f && ringFade > 0f) {
            val energy = (level * 0.8f + m.breath * 0.2f * (1f - level)).coerceIn(0f, 1f)
            val a = ringFade * lerp(1f, RING_REST + (1f - RING_REST) * energy, orb)
            line.color = tint(look.accent, a)
            if (sweep >= 0.999f) canvas.drawOval(ring, line)
            else canvas.drawArc(ring, -90f + m.spin - sweep * 180f, sweep * 360f, false, line)
            if (edge == 0 && orb > 0.02f && !reduced) glow(canvas, orb, level, m.breath)
        }

        // The cradle, stem and base shrink away as the capsule becomes the orb in the middle.
        val lower = if (reduced) mic else mic * mic
        if (lower > 0.01f) {
            val s = if (reduced) 1f else 0.55f + 0.45f * mic
            canvas.withScale(s, s, 12f, 12f) {
                line.color = tint(ink, lower)
                drawArc(cradle, 0f, 180f, false, line)
                part.rewind(); part.moveTo(12f, 18f); part.lineTo(12f, 20.8f); part.moveTo(9f, 20.8f); part.lineTo(15f, 20.8f)
                drawPath(part, line)
            }
        }
        if (reduced) {
            // Plain fades: the microphone's capsule leaves and a still dot arrives, with no shape change between them.
            if (mic > 0.01f) {
                capsule.set(9f, 3.2f, 15f, 14f)
                line.color = tint(ink, mic)
                canvas.drawRoundRect(capsule, 3f, 3f, line)
            }
            if (orb > 0.01f) { fill.color = tint(look.accent, orb); canvas.drawCircle(12f, 12f, ORB + 0.6f, fill) }
        } else {
            val shown = max(mic, orb)
            if (shown > 0.002f) {
                val r = ORB + ORB_GAIN * level
                val w = lerp(r * 2f, 6f, mic)
                val h = lerp(r * 2f, 10.8f, mic)
                val cy = lerp(12f, 8.6f, mic)
                capsule.set(12f - w / 2f, cy - h / 2f, 12f + w / 2f, cy + h / 2f)
                line.color = tint(blend(look.accent, ink, mic), shown.coerceIn(0f, 1f))
                canvas.drawRoundRect(capsule, w / 2f, w / 2f, line)
                val orbOnly = (1f - mic) * orb
                if (orbOnly > 0.01f) { fill.color = tint(look.accent, orbOnly); canvas.drawRoundRect(capsule, w / 2f, w / 2f, fill) }
            }
        }

        // The check is drawn by its stroke while it appears, and fades when it leaves (or both ways, with reduced motion).
        val c = m.check
        if (c > 0.002f) {
            val drawing = m.stage == DictationStage.Done && !reduced
            line.color = tint(look.active, if (drawing) 1f else c)
            line.strokeWidth = STROKE * 1.1f
            if (!drawing || c >= 0.999f) canvas.drawPath(tick, line)
            else { part.rewind(); tickMeasure.getSegment(0f, tickLength * c, part, true); canvas.drawPath(part, line) }
        }
    }

    /** A soft accent halo around the ring: wider, fainter strokes that swell with the voice and, in silence, with the breath. */
    private fun glow(canvas: Canvas, orb: Float, level: Float, breath: Float) {
        val strength = (0.10f + 0.24f * level + 0.10f * breath * (1f - level)) * orb
        for (i in 1..3) {
            line.strokeWidth = STROKE + i * 1.6f
            line.color = withAlpha(look.accent, strength / (i * 1.4f))
            canvas.drawOval(ring, line)
        }
        line.strokeWidth = STROKE
    }

    private fun underline(canvas: Canvas, k: Float) {
        line.strokeWidth = 2f; line.strokeCap = Paint.Cap.BUTT; line.color = withAlpha(look.accent, k)
        val half = 10f * (0.4f + 0.6f * k)
        canvas.drawLine(12f - half, 26.2f, 12f + half, 26.2f, line)
        line.strokeCap = Paint.Cap.ROUND; line.strokeWidth = STROKE
    }

    private companion object {
        const val STROKE = 1.7f
        const val RING = 10.1f
        const val ORB = 2.0f
        const val ORB_GAIN = 1.6f
        const val RING_REST = 0.62f
        const val REDUCED_SWEEP = 0.35f
        val EDGE = listOf(-0.9f to 0f, 0.9f to 0f, 0f to -0.9f, 0f to 0.9f)
        fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
        fun withAlpha(c: Int, alpha: Float): Int = (((c ushr 24) * alpha.coerceIn(0f, 1f)).toInt() shl 24) or (c and 0x00FFFFFF)
    }
}
