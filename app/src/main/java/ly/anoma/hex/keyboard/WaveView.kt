package ly.anoma.hex.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.max

/**
 * The recording bar's wave on the flat themes: thin rounded bars that follow the real microphone level,
 * newest at the key's side, scrolling smoothly between steps, accent-coloured and fading out towards both
 * ends. In silence they rest as dots that swell slowly. It reveals from the key outwards as the wave
 * channel rises and draws nothing when it is at zero. Everything it shows comes from [motion].
 */
internal class WaveView(context: Context, private val look: KeyboardLook, private val motion: () -> DictationMotion) : View(context) {
    /** One dp, scaled by the height setting's glyph factor: the drawing keeps its proportions at every keyboard height. */
    private val d = resources.displayMetrics.density * look.fit(context).stripGlyph
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = BAR * d }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private var glowWidth = -1f
    private var glowHeight = -1f

    fun applyLook() {
        if (width > 0 && height > 0) {
            glowWidth = width.toFloat()
            glowHeight = height.toFloat()
            glow.shader = RadialGradient(
                width / 2f, height / 2f, width * 0.5f,
                intArrayOf(look.accent, look.accent and 0x00FFFFFF),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
            )
        } else {
            glowWidth = -1f
            glowHeight = -1f
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        glowWidth = w.toFloat(); glowHeight = h.toFloat()
        glow.shader = RadialGradient(w / 2f, h / 2f, w * 0.5f,
            intArrayOf(look.accent, look.accent and 0x00FFFFFF), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val m = motion()
        val wave = m.wave.coerceIn(0f, 1.08f)
        if (wave <= 0.002f) return
        val n = m.bars.size
        val w = width.toFloat(); val h = height.toFloat()
        val cy = h / 2f
        val step = w / (n - 1)
        val maxH = h * 0.86f
        val dot = BAR * d
        val phase = m.bars.phase
        val shown = wave.coerceIn(0f, 1f)

        // A faint breathing glow behind the bars: it is what stays alive when the room is quiet.
        val strength = (0.05f + 0.10f * m.breath * (1f - m.smoothLevel) + 0.10f * m.smoothLevel) * shown
        if (glowWidth != w || glowHeight != h) onSizeChanged(width, height, width, height)
        glow.alpha = (strength * 255f).toInt().coerceIn(0, 255)
        canvas.save(); canvas.scale(1f, h / w * 2.2f, w / 2f, cy)
        canvas.drawCircle(w / 2f, cy, w * 0.5f, glow)
        canvas.restore()

        val edgeColour = if (look.shadow != 0) look.shadow else 0
        for (pass in 0..(if (edgeColour != 0) 1 else 0)) {
            for (i in 0 until n) {
                val pos = i / (n - 1f)
                val x = (i - phase) * step
                if (x < -step || x > w + step) continue
                // The bars next to the key appear first, the far ones follow.
                val local = ((wave * 1.7f - (1f - pos) * 0.7f)).coerceIn(0f, 1.06f)
                if (local <= 0.002f) continue
                val level = m.bars.bar(i)
                val hgt = WaveShape.height(level, m.breath * WaveShape.edgeFade(pos), maxH, dot) * local
                val len = max(dot, hgt)
                val fade = WaveShape.edgeFade((x / w).coerceIn(0f, 1f)) * local.coerceAtMost(1f)
                if (pass == 0 && edgeColour != 0) {
                    bar.strokeWidth = (BAR + 1.6f) * d; bar.color = withAlpha(edgeColour, 0.30f * fade)
                } else {
                    bar.strokeWidth = BAR * d; bar.color = withAlpha(look.accent, fade)
                }
                val half = (len - bar.strokeWidth) / 2f
                canvas.drawLine(x, cy - max(0f, half), x, cy + max(0f, half), bar)
            }
        }
    }

    private fun withAlpha(c: Int, alpha: Float): Int = (((c ushr 24) * alpha.coerceIn(0f, 1f)).toInt() shl 24) or (c and 0x00FFFFFF)

    private companion object { const val BAR = 2.2f }
}
