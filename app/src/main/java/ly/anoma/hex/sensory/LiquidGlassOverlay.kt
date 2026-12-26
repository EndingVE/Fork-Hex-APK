package ly.anoma.hex.sensory

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.Choreographer
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import ly.anoma.hex.keyboard.KeyboardLook

/**
 * Non-interactive hardware-accelerated overlay rendering a specular liquid-glass touch halo
 * around the active finger position. Uses AGSL [RuntimeShader] on API 33+ and falls back to
 * a zero-allocation matrix-transformed [RadialGradient] on API 31-32.
 */
internal class LiquidGlassOverlay(
    context: Context,
    private var look: KeyboardLook,
) : View(context) {

    private val haloRadiusPx = HALO_RADIUS_DP * resources.displayMetrics.density
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackMatrix = Matrix()

    private var fallbackGradient: RadialGradient? = null
    private var runtimeShader: RuntimeShader? = null
    private var shaderInitAttempted = false
    private var shaderFailed = false

    private var touchX = 0f
    private var touchY = 0f
    private var intensity = 0f
    private var targetIntensity = 0f
    private var isActive = false
    private var effectEnabled = true

    // Zero-allocation dirty-rect tracking for 120 Hz partial invalidation.
    private var prevDirtyLeft = 0
    private var prevDirtyTop = 0
    private var prevDirtyRight = 0
    private var prevDirtyBottom = 0
    private var hasPrevDirty = false

    private var accentR = 1f
    private var accentG = 1f
    private var accentB = 1f

    private var lastFrameNanos = 0L
    private var frameLoopScheduled = false
    private val choreographer: Choreographer by lazy(LazyThreadSafetyMode.NONE) {
        Choreographer.getInstance()
    }
    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        onFrame(frameTimeNanos)
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        syncLookColors()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(widthMeasureSpec)
        } else {
            0
        }
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            0
        }
        setMeasuredDimension(w, h)
    }

    fun onTouchSpot(x: Float, y: Float, active: Boolean) {
        isActive = active
        if (!effectEnabled) {
            intensity = 0f
            targetIntensity = 0f
            stopLoop()
            return
        }

        touchX = x
        touchY = y

        if (!ValueAnimator.areAnimatorsEnabled()) {
            intensity = if (active) REDUCED_MOTION_ALPHA else 0f
            targetIntensity = intensity
            stopLoop()
            invalidateHalo()
            return
        }

        targetIntensity = if (active) 1f else 0f
        if (active && intensity < 0.35f) {
            intensity = 0.45f
        }
        invalidateHalo()
        if (abs(intensity - targetIntensity) >= SETTLE_EPSILON) {
            startLoop()
        } else {
            intensity = targetIntensity
            stopLoop()
        }
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        syncLookColors()
        invalidateHalo()
    }

    fun setEffectEnabled(enabled: Boolean) {
        if (effectEnabled == enabled) return
        effectEnabled = enabled
        if (!enabled) {
            isActive = false
            intensity = 0f
            targetIntensity = 0f
            stopLoop()
        }
        invalidateHalo()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureShader()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (!effectEnabled || (!isActive && intensity <= SETTLE_EPSILON) || intensity <= DRAW_EPSILON || width <= 0 || height <= 0) return

        val shader = ensureShader()
        if (shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && canvas.isHardwareAccelerated) {
            shader.setFloatUniform("uCenter", touchX, touchY)
            shader.setFloatUniform("uRadius", haloRadiusPx)
            shader.setFloatUniform("uIntensity", intensity)
            shader.setFloatUniform("uAccent", accentR, accentG, accentB)
            val left = max(0f, touchX - haloRadiusPx)
            val top = max(0f, touchY - haloRadiusPx)
            val right = min(width.toFloat(), touchX + haloRadiusPx)
            val bottom = min(height.toFloat(), touchY + haloRadiusPx)
            if (right > left && bottom > top) {
                canvas.drawRect(left, top, right, bottom, shaderPaint)
            }
            return
        }

        val gradient = fallbackGradient ?: return
        fallbackMatrix.setScale(haloRadiusPx, haloRadiusPx)
        fallbackMatrix.postTranslate(touchX, touchY)
        gradient.setLocalMatrix(fallbackMatrix)
        fallbackPaint.alpha = (intensity * 255f).roundToInt().coerceIn(0, 255)
        canvas.drawCircle(touchX, touchY, haloRadiusPx, fallbackPaint)
    }

    private fun invalidateHalo() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val hasCurrent = effectEnabled && (isActive || intensity > SETTLE_EPSILON) && intensity > DRAW_EPSILON
        var curL = 0
        var curT = 0
        var curR = 0
        var curB = 0
        if (hasCurrent) {
            curL = floor(touchX - haloRadiusPx - DIRTY_PAD_PX).toInt().coerceIn(0, w)
            curT = floor(touchY - haloRadiusPx - DIRTY_PAD_PX).toInt().coerceIn(0, h)
            curR = ceil(touchX + haloRadiusPx + DIRTY_PAD_PX).toInt().coerceIn(0, w)
            curB = ceil(touchY + haloRadiusPx + DIRTY_PAD_PX).toInt().coerceIn(0, h)
        }
        val uL: Int
        val uT: Int
        val uR: Int
        val uB: Int
        if (hasCurrent && hasPrevDirty) {
            uL = min(curL, prevDirtyLeft)
            uT = min(curT, prevDirtyTop)
            uR = max(curR, prevDirtyRight)
            uB = max(curB, prevDirtyBottom)
        } else if (hasCurrent) {
            uL = curL; uT = curT; uR = curR; uB = curB
        } else if (hasPrevDirty) {
            uL = prevDirtyLeft; uT = prevDirtyTop; uR = prevDirtyRight; uB = prevDirtyBottom
        } else {
            return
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
        if (uR > uL && uB > uT) {
            @Suppress("DEPRECATION")
            invalidate(uL, uT, uR, uB)
        }
    }

    private fun onFrame(frameTimeNanos: Long) {
        frameLoopScheduled = false
        if (!isAttachedToWindow || !effectEnabled || !ValueAnimator.areAnimatorsEnabled()) {
            isActive = false
            intensity = 0f
            targetIntensity = 0f
            lastFrameNanos = 0L
            invalidateHalo()
            return
        }

        val dtSec = if (lastFrameNanos == 0L) {
            0.016f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos

        val rate = if (targetIntensity > intensity) ATTACK_RATE else DECAY_RATE
        val step = 1f - exp(-rate * dtSec)
        intensity += (targetIntensity - intensity) * step

        val settled = abs(intensity - targetIntensity) < SETTLE_EPSILON
        if (settled) {
            intensity = targetIntensity
        }

        invalidateHalo()

        if (!settled && intensity != targetIntensity) {
            startLoop()
        } else {
            lastFrameNanos = 0L
        }
    }

    private fun startLoop() {
        if (frameLoopScheduled || !isAttachedToWindow) return
        frameLoopScheduled = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        if (frameLoopScheduled) {
            choreographer.removeFrameCallback(frameCallback)
            frameLoopScheduled = false
        }
        lastFrameNanos = 0L
    }

    private fun syncLookColors() {
        val accent = look.accent
        accentR = Color.red(accent) / 255f
        accentG = Color.green(accent) / 255f
        accentB = Color.blue(accent) / 255f

        val coreColor = blendChannel(accent, Color.WHITE, 0.42f, 84)
        val midColor = withAlpha(accent, 44)
        val gradient = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(coreColor, midColor, Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        fallbackGradient = gradient
        fallbackPaint.shader = gradient
    }

    private fun ensureShader(): RuntimeShader? {
        if (shaderFailed || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        if (!shaderInitAttempted) {
            shaderInitAttempted = true
            val compiled = runCatching { RuntimeShader(LIQUID_GLASS_AGSL) }.getOrNull()
            if (compiled == null) {
                shaderFailed = true
            } else {
                runtimeShader = compiled
                shaderPaint.shader = compiled
            }
        }
        return runtimeShader
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun blendChannel(from: Int, to: Int, t: Float, alpha: Int): Int {
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt().coerceIn(0, 255)
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt().coerceIn(0, 255)
        return Color.argb(alpha.coerceIn(0, 255), r, g, b)
    }

    private companion object {
        const val HALO_RADIUS_DP = 76f
        const val DIRTY_PAD_PX = 2f
        const val ATTACK_RATE = 18f
        const val DECAY_RATE = 8.5f
        const val SETTLE_EPSILON = 0.008f
        const val DRAW_EPSILON = 0.004f
        const val REDUCED_MOTION_ALPHA = 0.75f

        const val LIQUID_GLASS_AGSL = """
            uniform float2 uCenter;
            uniform float uRadius;
            uniform float uIntensity;
            uniform float3 uAccent;

            half4 main(float2 fragCoord) {
                float dist = distance(fragCoord, uCenter);
                float norm = clamp(dist / max(uRadius, 1.0), 0.0, 1.0);
                float falloff = (1.0 - norm) * (1.0 - norm);
                float core = exp(-norm * norm * 4.5);
                float ring = smoothstep(0.18, 0.52, norm) * (1.0 - smoothstep(0.52, 0.95, norm));
                float3 col = mix(uAccent, float3(1.0, 1.0, 1.0), 0.42 * core + 0.18 * ring);
                float alpha = (0.20 * falloff + 0.12 * core + 0.08 * ring) * uIntensity;
                return half4(col * alpha, alpha);
            }
        """
    }
}

/** Tactile keycap spring animation and layered glass surface helpers. */
object KeyCapCraft {
    private const val PRESSED_SCALE = 0.94f
    private const val PRESS_DURATION_MS = 75L
    private const val RELEASE_DURATION_MS = 120L

    private val PRESS_INTERPOLATOR = DecelerateInterpolator(1.5f)
    private val RELEASE_INTERPOLATOR = OvershootInterpolator(1.6f)

    fun animatePressScale(target: View, pressed: Boolean, enabled: Boolean) {
        target.animate().cancel()
        if (!enabled || !ValueAnimator.areAnimatorsEnabled()) {
            target.scaleX = 1f
            target.scaleY = 1f
            return
        }
        val scale = if (pressed) PRESSED_SCALE else 1f
        val duration = if (pressed) PRESS_DURATION_MS else RELEASE_DURATION_MS
        val interpolator = if (pressed) PRESS_INTERPOLATOR else RELEASE_INTERPOLATOR
        target.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(duration)
            .setInterpolator(interpolator)
            .start()
    }

    fun createGlassKeyDrawable(
        fillColor: Int,
        strokeColor: Int,
        highlightEdgeColor: Int,
        radiusPx: Float,
        strokePx: Int,
    ): Drawable {
        val base = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }
        val midAlpha = (Color.alpha(highlightEdgeColor) * 0.18f).roundToInt().coerceIn(0, 255)
        val midHighlight = (highlightEdgeColor and 0x00FFFFFF) or (midAlpha shl 24)
        val highlight = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(highlightEdgeColor, midHighlight, Color.TRANSPARENT),
        ).apply {
            cornerRadius = max(0f, radiusPx - strokePx)
        }
        return LayerDrawable(arrayOf(base, highlight)).apply {
            if (strokePx > 0) {
                setLayerInset(1, strokePx, strokePx, strokePx, strokePx)
            }
        }
    }
}
