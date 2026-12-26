package ly.anoma.hex.productivity

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import ly.anoma.hex.R
import ly.anoma.hex.keyboard.KeyboardLook
import ly.anoma.hex.useInter
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Text-editing & cursor trackpad panel styled with [KeyboardLook].
 * Features a 2D trackpad surface on the left/center and a compact action grid on the right + bottom.
 */
@SuppressLint("ViewConstructor")
internal class EditPadView(
    context: Context,
    private var look: KeyboardLook,
    private val listener: Listener,
) : LinearLayout(context) {

    interface Listener {
        fun onMoveCursor(dx: Int, dy: Int, selecting: Boolean)
        fun onSelectAll()
        fun onCut()
        fun onCopy()
        fun onPaste()
        fun onHome()
        fun onHome(selecting: Boolean) = onHome()
        fun onEnd()
        fun onEnd(selecting: Boolean) = onEnd()
        fun onUndo()
        fun onRedo() {}
        fun onPadFeedback() {}
        fun onBackspace()
        fun onClose()
    }

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val fit get() = look.fit(context)

    private var selecting = false

    private val topSection = LinearLayout(context).apply {
        orientation = HORIZONTAL
    }
    private val trackpad = TrackpadSurface(context)
    private val sideGrid = LinearLayout(context).apply {
        orientation = VERTICAL
    }
    private val bottomBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
    }

    private lateinit var selectBtn: TextView
    private lateinit var selectAllBtn: TextView
    private lateinit var copyBtn: TextView
    private lateinit var cutBtn: TextView
    private lateinit var pasteBtn: TextView
    private lateinit var undoBtn: TextView
    private lateinit var redoBtn: TextView
    private lateinit var homeBtn: TextView
    private lateinit var endBtn: TextView
    private lateinit var backspaceBtn: ImageView
    private lateinit var abcBtn: TextView

    private val actionButtons = ArrayList<TextView>()
    private var cachedSelectActiveBg: GradientDrawable? = null
    private var cachedSelectIdleBg: StateListDrawable? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var backspaceRepeating = false
    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (!backspaceRepeating) return
            listener.onPadFeedback()
            listener.onBackspace()
            mainHandler.postDelayed(this, BACKSPACE_REPEAT_MS)
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(6), dp(6), dp(6), dp(6))
        buildUi()
        applyLook(look)
    }

    private fun buildUi() {
        // Left/center (weight 1.6): 2D Trackpad surface
        topSection.addView(trackpad, LayoutParams(0, LayoutParams.MATCH_PARENT, 1.6f))

        // Right (weight 1.0): 3 rows x 2 columns compact action grid
        val gap = dp(6)
        sideGrid.apply {
            val row1 = LinearLayout(context).apply { orientation = HORIZONTAL }
            val row2 = LinearLayout(context).apply { orientation = HORIZONTAL }
            val row3 = LinearLayout(context).apply { orientation = HORIZONTAL }

            selectBtn = makeButton(context.getString(R.string.edit_pad_select)) {
                selecting = !selecting
                paintSelectState()
                trackpad.invalidate()
            }
            selectAllBtn = makeButton(context.getString(R.string.edit_pad_all)) { listener.onSelectAll() }
            copyBtn = makeButton(context.getString(R.string.edit_pad_copy)) { listener.onCopy() }
            cutBtn = makeButton(context.getString(R.string.edit_pad_cut)) { listener.onCut() }
            pasteBtn = makeButton(context.getString(R.string.edit_pad_paste)) { listener.onPaste() }
            undoBtn = makeButton("↶") { listener.onUndo() }.apply {
                textSize = 17f * fit.glyph
                contentDescription = context.getString(R.string.edit_pad_undo)
            }
            redoBtn = makeButton("↷") { listener.onRedo() }.apply {
                textSize = 17f * fit.glyph
                contentDescription = context.getString(R.string.edit_pad_redo)
            }

            row1.addView(selectBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
            row1.addView(selectAllBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

            row2.addView(copyBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
            row2.addView(cutBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

            row3.addView(undoBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
            row3.addView(redoBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

            addView(row1, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = gap })
            addView(row2, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = gap })
            addView(row3, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
        topSection.addView(sideGrid, LayoutParams(0, LayoutParams.MATCH_PARENT, 1.0f).apply { marginStart = gap })
        addView(topSection, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom bar: Home, End, Paste, ⌫, ABC (keeps undo/redo >= 40 dp wide on 360 dp screens)
        homeBtn = makeButton(context.getString(R.string.edit_pad_home)) { listener.onHome(selecting) }
        endBtn = makeButton(context.getString(R.string.edit_pad_end)) { listener.onEnd(selecting) }
        backspaceBtn = makeBackspaceButton()
        abcBtn = makeButton(context.getString(R.string.keyboard_letters_label)) { listener.onClose() }

        bottomBar.addView(homeBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
        bottomBar.addView(endBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
        bottomBar.addView(pasteBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
        bottomBar.addView(backspaceBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = gap })
        bottomBar.addView(abcBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        val bottomH = (44f * fit.key * density).roundToInt().coerceAtLeast(dp(40))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, bottomH).apply { topMargin = gap })
    }

    private fun makeButton(label: String, onClick: () -> Unit): TextView {
        val tv = TextView(context).apply {
            text = label
            textSize = 12.5f * fit.glyph
            useInter(550)
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            isFocusable = true
            setPadding(dp(4), dp(2), dp(4), dp(2))
            setOnClickListener {
                listener.onPadFeedback()
                onClick()
            }
        }
        actionButtons.add(tv)
        return tv
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeBackspaceButton(): ImageView {
        var handledByTouch = false
        return ImageView(context).apply {
            setImageResource(R.drawable.ic_delete)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = context.getString(R.string.edit_pad_delete)
            isFocusable = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener {
                if (handledByTouch) {
                    handledByTouch = false
                    return@setOnClickListener
                }
                listener.onPadFeedback()
                listener.onBackspace()
            }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        listener.onPadFeedback()
                        listener.onBackspace()
                        backspaceRepeating = true
                        mainHandler.removeCallbacks(backspaceRepeatRunnable)
                        mainHandler.postDelayed(backspaceRepeatRunnable, BACKSPACE_INITIAL_DELAY_MS)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        stopBackspaceRepeat()
                        val wasPressed = v.isPressed
                        v.isPressed = false
                        if (wasPressed) {
                            handledByTouch = true
                            v.performClick()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        stopBackspaceRepeat()
                        v.isPressed = false
                        true
                    }
                    else -> false
                }
            }
        }
    }

    fun cancelGestures() {
        stopBackspaceRepeat()
        if (::backspaceBtn.isInitialized) {
            backspaceBtn.isPressed = false
        }
    }

    private fun stopBackspaceRepeat() {
        backspaceRepeating = false
        mainHandler.removeCallbacks(backspaceRepeatRunnable)
    }

    fun resetSelectionMode() {
        if (!selecting) return
        selecting = false
        paintSelectState()
        trackpad.invalidate()
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        cachedSelectActiveBg = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(look.highlight)
            setStroke(maxOf(1, dp(1)), look.accent)
        }
        cachedSelectIdleBg = buildButtonStateList(isModifier = false)
        for (btn in actionButtons) {
            if (btn === selectBtn) continue
            val isMod = btn === abcBtn
            btn.setTextColor(if (isMod) look.active else look.panelInk)
            look.shadowed(btn)
            btn.background = buildButtonStateList(isModifier = isMod)
        }
        backspaceBtn.imageTintList = ColorStateList.valueOf(look.active)
        backspaceBtn.background = buildButtonStateList(isModifier = true)
        paintSelectState()
        trackpad.applyLook(nextLook)
    }

    private fun paintSelectState() {
        if (selecting) {
            selectBtn.setTextColor(look.active)
            selectBtn.background = cachedSelectActiveBg
        } else {
            selectBtn.setTextColor(look.panelInk)
            selectBtn.background = cachedSelectIdleBg
        }
        look.shadowed(selectBtn)
    }

    private fun buildButtonStateList(isModifier: Boolean): StateListDrawable {
        val radius = dp(8).toFloat()
        val strokeWidth = if (look.keyStroke > 0) dp(look.keyStroke) else maxOf(1, dp(1))
        val pressedFill = if (look.pressed != 0) look.pressed else look.highlight
        val normalFill = when {
            isModifier -> if (look.modifier != 0) look.modifier else look.panelEdge
            else -> if (look.keyFill != 0) look.keyFill else look.panel
        }
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(pressedFill)
                    setStroke(strokeWidth, look.panelEdge)
                },
            )
            addState(
                intArrayOf(),
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(normalFill)
                    setStroke(strokeWidth, look.panelEdge)
                },
            )
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopBackspaceRepeat()
    }

    private inner class TrackpadSurface(context: Context) : View(context) {
        private val stepX = STEP_X_DP * density
        private val stepY = STEP_Y_DP * density

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }

        private var lastX = 0f
        private var lastY = 0f
        private var lastMoveTimeMs = 0L
        private var accumX = 0f
        private var accumY = 0f
        private var touchActive = false
        private var thumbX = 0f
        private var thumbY = 0f
        private var rippleAlpha = 0

        init {
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.edit_pad_trackpad_cd)
        }

        fun applyLook(nextLook: KeyboardLook) {
            bgPaint.color = nextLook.panel
            borderPaint.color = nextLook.panelEdge
            borderPaint.strokeWidth = maxOf(1f, density)
            guidePaint.color = withAlpha(nextLook.quiet, 0.24f)
            guidePaint.strokeWidth = maxOf(1f, density)
            dotPaint.color = withAlpha(nextLook.quiet, 0.35f)
            invalidate()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    lastX = event.x
                    lastY = event.y
                    lastMoveTimeMs = event.eventTime
                    accumX = 0f
                    accumY = 0f
                    touchActive = true
                    thumbX = event.x.coerceIn(0f, width.toFloat())
                    thumbY = event.y.coerceIn(0f, height.toFloat())
                    rippleAlpha = 110
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    val dtMs = (event.eventTime - lastMoveTimeMs).coerceAtLeast(1L)
                    lastX = event.x
                    lastY = event.y
                    lastMoveTimeMs = event.eventTime
                    val mult = trackpadMultiplier(hypot(dx, dy) / dtMs.toFloat())
                    accumX += dx * mult
                    accumY += dy * mult

                    thumbX = event.x.coerceIn(0f, width.toFloat())
                    thumbY = event.y.coerceIn(0f, height.toFloat())

                    val stepsX = (accumX / stepX).toInt()
                    val stepsY = (accumY / stepY).toInt()
                    if (stepsX != 0 || stepsY != 0) {
                        accumX -= stepsX * stepX
                        accumY -= stepsY * stepY
                        rippleAlpha = 180
                        listener.onPadFeedback()
                        listener.onMoveCursor(stepsX, stepsY, selecting)
                    } else if (rippleAlpha > 60) {
                        rippleAlpha = (rippleAlpha - 12).coerceAtLeast(60)
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    touchActive = false
                    accumX = 0f
                    accumY = 0f
                    rippleAlpha = 0
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val radius = 12f * density
            val inset = maxOf(1f, density * 0.5f)
            canvas.drawRoundRect(inset, inset, w - inset, h - inset, radius, radius, bgPaint)

            borderPaint.color = if (selecting) look.accent else look.panelEdge
            canvas.drawRoundRect(inset, inset, w - inset, h - inset, radius, radius, borderPaint)

            // Center crosshair & subtle 3x3 guide dots
            val cx = w * 0.5f
            val cy = h * 0.5f
            val arm = 10f * density
            canvas.drawLine(cx - arm, cy, cx + arm, cy, guidePaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, guidePaint)

            val dotR = 1.6f * density
            val spacingX = w * 0.22f
            val spacingY = h * 0.22f
            for (gx in -1..1) {
                for (gy in -1..1) {
                    if (gx == 0 && gy == 0) continue
                    canvas.drawCircle(cx + gx * spacingX, cy + gy * spacingY, dotR, dotPaint)
                }
            }

            if (touchActive) {
                val activeColor = if (selecting) look.accent else look.letter
                thumbPaint.color = withAlpha(activeColor, 0.28f)
                canvas.drawCircle(thumbX, thumbY, 16f * density, thumbPaint)
                thumbPaint.color = withAlpha(activeColor, 0.85f)
                canvas.drawCircle(thumbX, thumbY, 5f * density, thumbPaint)

                if (rippleAlpha > 0) {
                    ripplePaint.color = (activeColor and 0x00FFFFFF) or (rippleAlpha shl 24)
                    ripplePaint.strokeWidth = 1.5f * density
                    canvas.drawCircle(thumbX, thumbY, 24f * density, ripplePaint)
                }
            }
        }

        private fun withAlpha(color: Int, fraction: Float): Int {
            val baseAlpha = (color ushr 24) and 0xFF
            val scaled = ((if (baseAlpha == 0) 255 else baseAlpha) * fraction).roundToInt().coerceIn(0, 255)
            return (color and 0x00FFFFFF) or (scaled shl 24)
        }
    }

    companion object {
        private const val STEP_X_DP = 14f
        private const val STEP_Y_DP = 24f
        private const val BACKSPACE_INITIAL_DELAY_MS = 400L
        private const val BACKSPACE_REPEAT_MS = 50L
        private const val MEDIUM_SPEED_PX_PER_MS = 0.45f
        private const val FAST_SPEED_PX_PER_MS = 1.2f

        /** Velocity acceleration multiplier for trackpad cursor movement: 1x slow, 2x medium, 3x fast. */
        internal fun trackpadMultiplier(speedPxPerMs: Float): Int = when {
            !speedPxPerMs.isFinite() || speedPxPerMs < 0f -> 1
            speedPxPerMs >= FAST_SPEED_PX_PER_MS -> 3
            speedPxPerMs >= MEDIUM_SPEED_PX_PER_MS -> 2
            else -> 1
        }
    }
}
