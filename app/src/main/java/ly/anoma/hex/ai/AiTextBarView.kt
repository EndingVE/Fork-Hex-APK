package ly.anoma.hex.ai

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import ly.anoma.hex.R
import ly.anoma.hex.keyboard.KeyboardLook
import ly.anoma.hex.keyboard.KeyboardMetrics
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/**
 * Compact AI rewrite and live-translation strip styled with [KeyboardLook].
 */
internal class AiTextBarView(
    context: Context,
    private var look: KeyboardLook,
) : FrameLayout(context) {

    var onActionClick: ((TextAiAction) -> Unit)? = null
    var onLiveTranslateToggle: (() -> Unit)? = null
    var onUndoClick: (() -> Unit)? = null
    var onCancelClick: (() -> Unit)? = null
    var onRetryClick: (() -> Unit)? = null
    var onCloseClick: (() -> Unit)? = null

    private val density get() = resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).roundToInt()
    private fun px(value: Float): Int = (value * density).roundToInt()

    private val scrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        isFillViewport = false
    }
    private val chipRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val trailingButton = FrameLayout(context).apply {
        isFocusable = true
    }
    private val trailingIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_cancel)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val bottomDivider = View(context)

    private var currentState: TextRewriteController.UiState = TextRewriteController.UiState.Idle
    private var currentLiveMode: LiveTranslateMode = LiveTranslateMode.Off

    val barHeight: Int
        get() {
            val fit = look.fit(context)
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val base = if (landscape) KeyboardMetrics.STRIP_LANDSCAPE else KeyboardMetrics.STRIP
            return px(base * fit.strip)
        }

    init {
        clipChildren = false
        val rootRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sidePad = px(KeyboardMetrics.SIDE)
        chipRow.setPadding(dp(6) + sidePad, 0, dp(4), 0)
        scrollView.addView(chipRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))

        rootRow.addView(scrollView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        val iconSize = dp(18)
        trailingButton.addView(trailingIcon, LayoutParams(iconSize, iconSize, Gravity.CENTER))
        rootRow.addView(
            trailingButton,
            LinearLayout.LayoutParams(dp(40), LayoutParams.MATCH_PARENT).apply {
                marginEnd = sidePad
            },
        )

        addView(rootRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            bottomDivider,
            LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2), Gravity.BOTTOM),
        )

        applyLook(look)
        render(currentState, currentLiveMode)
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        minimumHeight = barHeight
        if (look.flat) {
            background = null
            bottomDivider.setBackgroundColor(look.rule)
        } else {
            setBackgroundColor(look.panel)
            bottomDivider.setBackgroundColor(look.panelEdge)
        }
        trailingIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        trailingButton.background = ovalPressable()
        rebuildContents()
    }

    fun render(state: TextRewriteController.UiState, liveMode: LiveTranslateMode) {
        if (state == currentState && liveMode == currentLiveMode && chipRow.childCount > 0) return
        currentState = state
        currentLiveMode = liveMode
        rebuildContents()
    }

    private fun rebuildContents() {
        chipRow.removeAllViews()
        scrollView.scrollTo(0, 0)

        when (val state = currentState) {
            is TextRewriteController.UiState.Idle -> {
                IDLE_ACTIONS.forEach { action ->
                    addChip(label = action.chipLabel, accented = false) {
                        onActionClick?.invoke(action)
                    }
                }
                addLiveTranslateChip()
                configureTrailing(isCancel = false)
            }

            is TextRewriteController.UiState.Working -> {
                val spinner = ProgressBar(context, null, 0, android.R.style.Widget_Material_ProgressBar_Small).apply {
                    indeterminateTintList = ColorStateList.valueOf(look.accent)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val spinnerSize = dp(16)
                chipRow.addView(
                    spinner,
                    LinearLayout.LayoutParams(spinnerSize, spinnerSize).apply {
                        marginStart = dp(4)
                        marginEnd = dp(8)
                    },
                )
                addStatusText("${state.action.chipLabel}\u2026", look.active)
                configureTrailing(isCancel = true)
            }

            is TextRewriteController.UiState.ReadyUndo -> {
                addChip(label = "Deshacer", accented = true, bold = true) {
                    onUndoClick?.invoke()
                }
                addStatusText("Listo", look.quiet)
                IDLE_ACTIONS.filter { it != state.action }.forEach { action ->
                    addChip(label = action.chipLabel, accented = false) {
                        onActionClick?.invoke(action)
                    }
                }
                addLiveTranslateChip()
                configureTrailing(isCancel = false)
            }

            is TextRewriteController.UiState.Error -> {
                addStatusText(state.message, look.quiet)
                addChip(label = "Reintentar", accented = false) {
                    onRetryClick?.invoke()
                }
                configureTrailing(isCancel = false)
            }
        }
    }

    private fun configureTrailing(isCancel: Boolean) {
        trailingIcon.imageTintList = ColorStateList.valueOf(if (isCancel) look.active else look.quiet)
        trailingButton.contentDescription = if (isCancel) {
            context.getString(R.string.keyboard_cancel_dictation)
        } else {
            "Cerrar"
        }
        trailingButton.setOnClickListener {
            if (isCancel) onCancelClick?.invoke() else onCloseClick?.invoke()
        }
    }

    private fun addStatusText(text: String, color: Int) {
        val fit = look.fit(context)
        val tv = TextView(context).apply {
            this.text = text
            textSize = 13f * fit.stripGlyph
            useInter(500)
            includeFontPadding = false
            setTextColor(color)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(8), 0)
            look.shadowed(this)
        }
        chipRow.addView(
            tv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun addLiveTranslateChip() {
        val liveActive = currentLiveMode != LiveTranslateMode.Off
        val liveLabel = if (liveActive) currentLiveMode.label else "ES↔EN"
        addChip(label = liveLabel, accented = liveActive) {
            onLiveTranslateToggle?.invoke()
        }
    }

    private fun addChip(
        label: String,
        accented: Boolean,
        bold: Boolean = false,
        onClick: () -> Unit,
    ) {
        val fit = look.fit(context)
        val chipHeight = px(30f * fit.strip)
        val tv = TextView(context).apply {
            text = label
            textSize = 13f * fit.stripGlyph
            useInter(if (bold || accented) 600 else 500)
            includeFontPadding = false
            setTextColor(if (accented) look.accent else look.active)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(11), 0, dp(11), 0)
            minHeight = chipHeight
            isFocusable = true
            contentDescription = label
            background = chipBackground(accented)
            look.shadowed(this)
            setOnClickListener { onClick() }
        }
        chipRow.addView(
            tv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, chipHeight).apply {
                marginEnd = dp(6)
            },
        )
    }

    private fun chipBackground(accented: Boolean): StateListDrawable {
        val radius = dp(15).toFloat()
        val strokeWidth = maxOf(1, dp(1))
        val normalFill = when {
            accented -> withAlpha(look.accent, 0x36)
            look.flat -> withAlpha(look.active, 0x16)
            else -> look.key
        }
        val normalStroke = when {
            accented -> look.accent
            else -> look.panelEdge
        }
        val pressedFill = if (look.flat) withAlpha(look.active, 0x2E) else look.pressed
        val pressedStroke = if (accented) look.accent else look.panelEdge

        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(pressedFill)
                    setStroke(strokeWidth, pressedStroke)
                },
            )
            addState(
                intArrayOf(),
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(normalFill)
                    setStroke(strokeWidth, normalStroke)
                },
            )
        }
    }

    private fun ovalPressable(): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_pressed),
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (look.flat) withAlpha(look.active, 0x28) else look.pressed)
            },
        )
        addState(
            intArrayOf(),
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            },
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private companion object {
        val IDLE_ACTIONS = listOf(
            TextAiAction.Polish,
            TextAiAction.Formal,
            TextAiAction.Concise,
            TextAiAction.Grammar,
            TextAiAction.Casual,
            TextAiAction.TranslateToEnglish,
            TextAiAction.TranslateToSpanish,
        )
    }
}
