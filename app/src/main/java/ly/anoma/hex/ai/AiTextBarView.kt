package ly.anoma.hex.ai

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.toColorInt
import androidx.core.view.isNotEmpty
import ly.anoma.hex.R
import ly.anoma.hex.keyboard.KeyStyle
import ly.anoma.hex.keyboard.KeyboardLook
import ly.anoma.hex.keyboard.KeyboardMetrics
import ly.anoma.hex.keyboard.VisualInsetDrawable
import ly.anoma.hex.useInter
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Compact AI rewrite, streaming preview diff, and live-translation strip styled with [KeyboardLook].
 */
internal class AiTextBarView(
    context: Context,
    private var look: KeyboardLook,
) : LinearLayout(context) {

    var onActionClick: ((TextAiAction) -> Unit)? = null
    var onLiveTranslateToggle: (() -> Unit)? = null
    var onUndoClick: (() -> Unit)? = null
    var onCancelClick: (() -> Unit)? = null
    var onRetryClick: (() -> Unit)? = null
    var onCloseClick: (() -> Unit)? = null
    var onConfirmPreviewClick: (() -> Unit)? = null
    var onDiscardPreviewClick: (() -> Unit)? = null
    var onRerollClick: (() -> Unit)? = null
    var onCustomPromptClick: (() -> Unit)? = null
    var onTranslateLanguageClick: (() -> Unit)? = null

    private val density get() = resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).roundToInt()
    private fun px(value: Float): Int = (value * density).roundToInt()

    private val topRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val scrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        isFillViewport = false
    }
    private val chipRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val trailingButton = FrameLayout(context).apply {
        isFocusable = true
    }
    private val trailingIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_cancel)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val previewDiffScroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxH = dp(96)
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val clampedH = if (mode == MeasureSpec.UNSPECIFIED || size > maxH) {
                MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
            } else {
                heightMeasureSpec
            }
            super.onMeasure(widthMeasureSpec, clampedH)
        }
    }.apply {
        visibility = GONE
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
    }
    private val previewDiffText = TextView(context).apply {
        includeFontPadding = false
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val bottomDivider = View(context)

    private var currentState: TextRewriteController.UiState = TextRewriteController.UiState.Idle
    private var currentLiveMode: LiveTranslateMode = LiveTranslateMode.Off
    private var currentTargetLanguage: TranslateLanguage? = null
    private var workingStatusView: TextView? = null
    private var workingAnnounced = false

    val barHeight: Int
        get() {
            val fit = look.fit(context)
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val base = if (landscape) KeyboardMetrics.STRIP_LANDSCAPE else KeyboardMetrics.STRIP
            return px(base * fit.strip)
        }

    init {
        orientation = VERTICAL
        clipChildren = false
        val sidePad = px(KeyboardMetrics.SIDE)
        chipRow.setPadding(dp(6) + sidePad, 0, dp(4), 0)
        scrollView.addView(chipRow, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))

        topRow.addView(scrollView, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        val iconSize = dp(18)
        trailingButton.addView(trailingIcon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        topRow.addView(
            trailingButton,
            LayoutParams(dp(40), LayoutParams.MATCH_PARENT).apply {
                marginEnd = sidePad
            },
        )

        previewDiffText.setPadding(dp(8) + sidePad, dp(4), dp(8) + sidePad, dp(6))
        previewDiffScroll.addView(
            previewDiffText,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )

        addView(topRow, LayoutParams(LayoutParams.MATCH_PARENT, barHeight))
        addView(previewDiffScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(
            bottomDivider,
            LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2)),
        )

        applyLook(look)
        render(currentState, currentLiveMode)
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        minimumHeight = barHeight
        topRow.layoutParams = (topRow.layoutParams as LayoutParams).apply {
            height = barHeight
        }
        val fit = look.fit(context)
        previewDiffText.apply {
            textSize = 13f * fit.stripGlyph
            useInter(500)
            setTextColor(look.active)
            look.shadowed(this)
        }
        when {
            look.flat -> {
                background = null
                bottomDivider.setBackgroundColor(look.rule)
            }
            look.blurRadiusDp > 0 || look.keyStyle == KeyStyle.OutlinedGlass -> {
                setBackgroundColor(withAlpha(look.panel, GLASS_PANEL_ALPHA))
                bottomDivider.setBackgroundColor(withAlpha(look.panelEdge, GLASS_EDGE_ALPHA))
            }
            else -> {
                setBackgroundColor(look.panel)
                bottomDivider.setBackgroundColor(look.panelEdge)
            }
        }
        trailingIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        trailingButton.background = ovalPressable()
        rebuildContents(preserveScroll = true)
    }

    fun render(
        state: TextRewriteController.UiState,
        liveMode: LiveTranslateMode,
        targetLanguage: TranslateLanguage? = currentTargetLanguage,
    ) {
        if (
            state == currentState &&
            liveMode == currentLiveMode &&
            targetLanguage == currentTargetLanguage &&
            chipRow.isNotEmpty()
        ) {
            return
        }

        val previous = currentState
        val sameLiveAndLang = liveMode == currentLiveMode && targetLanguage == currentTargetLanguage
        if (
            sameLiveAndLang &&
            previous is TextRewriteController.UiState.Working &&
            state is TextRewriteController.UiState.Working &&
            previous.action == state.action &&
            previous.customInstruction == state.customInstruction &&
            workingStatusView != null
        ) {
            currentState = state
            workingStatusView?.let { tv ->
                if (tv.accessibilityLiveRegion != ACCESSIBILITY_LIVE_REGION_NONE) {
                    tv.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_NONE
                }
                tv.text = formatWorkingText(state)
            }
            return
        }

        if (state !is TextRewriteController.UiState.Working) {
            workingAnnounced = false
        }
        val preserveScroll = sameStateBucket(previous, state)
        currentState = state
        currentLiveMode = liveMode
        currentTargetLanguage = targetLanguage
        rebuildContents(preserveScroll = preserveScroll)
    }

    private fun sameStateBucket(
        previous: TextRewriteController.UiState,
        next: TextRewriteController.UiState,
    ): Boolean = when {
        previous is TextRewriteController.UiState.Idle && next is TextRewriteController.UiState.Idle -> true
        previous is TextRewriteController.UiState.ReadyUndo && next is TextRewriteController.UiState.ReadyUndo -> true
        else -> false
    }

    private fun rebuildContents(preserveScroll: Boolean) {
        val savedScrollX = if (preserveScroll) scrollView.scrollX else 0
        chipRow.removeAllViews()
        workingStatusView = null
        previewDiffScroll.visibility = GONE

        when (val state = currentState) {
            is TextRewriteController.UiState.Idle -> {
                IDLE_ACTIONS.forEach { action ->
                    addChip(label = localizedActionLabel(action), accented = false) {
                        onActionClick?.invoke(action)
                    }
                }
                addCustomPromptChip()
                addLanguagePickerChip()
                addLiveTranslateChip()
                configureTrailing(isCancel = false)
            }

            is TextRewriteController.UiState.Working -> {
                if (ValueAnimator.areAnimatorsEnabled()) {
                    val spinner = ProgressBar(context, null, 0, android.R.style.Widget_Material_ProgressBar_Small).apply {
                        indeterminateTintList = ColorStateList.valueOf(look.accent)
                        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    val spinnerSize = dp(16)
                    chipRow.addView(
                        spinner,
                        LayoutParams(spinnerSize, spinnerSize).apply {
                            marginStart = dp(4)
                            marginEnd = dp(8)
                        },
                    )
                }
                val shouldAnnounce = !workingAnnounced && state.partialText.isBlank()
                val tv = addStatusText(formatWorkingText(state), look.active, liveRegion = shouldAnnounce)
                workingAnnounced = true
                workingStatusView = tv
                configureTrailing(isCancel = true)
            }

            is TextRewriteController.UiState.Preview -> {
                addChip(label = context.getString(R.string.ai_bar_apply), accented = true, bold = true) {
                    onConfirmPreviewClick?.invoke()
                }
                addChip(label = context.getString(R.string.ai_bar_reroll), accented = false) {
                    onRerollClick?.invoke()
                }
                addChip(label = context.getString(R.string.ai_bar_discard), accented = false) {
                    onDiscardPreviewClick?.invoke()
                }
                previewDiffText.text = buildWordDiff(state.target.text, state.proposal)
                previewDiffScroll.visibility = VISIBLE
                previewDiffScroll.scrollTo(0, 0)
                configureTrailing(isCancel = false)
            }

            is TextRewriteController.UiState.ReadyUndo -> {
                val undoLabel = if (state.undoDepth > 1) {
                    context.getString(R.string.ai_bar_undo_count, state.undoDepth)
                } else {
                    context.getString(R.string.ai_bar_undo)
                }
                addChip(label = undoLabel, accented = true, bold = true) {
                    onUndoClick?.invoke()
                }
                addStatusText(context.getString(R.string.ai_bar_ready), look.quiet)
                IDLE_ACTIONS.filter { it != state.action }.forEach { action ->
                    addChip(label = localizedActionLabel(action), accented = false) {
                        onActionClick?.invoke(action)
                    }
                }
                addCustomPromptChip()
                addLanguagePickerChip()
                addLiveTranslateChip()
                configureTrailing(isCancel = false)
            }

            is TextRewriteController.UiState.Error -> {
                addStatusText(localizedError(state), look.quiet, liveRegion = true)
                if (state.retryable) {
                    addChip(label = context.getString(R.string.ai_bar_retry), accented = false) {
                        onRetryClick?.invoke()
                    }
                }
                configureTrailing(isCancel = false)
            }
        }

        if (preserveScroll) {
            scrollView.post { scrollView.scrollTo(savedScrollX, 0) }
        } else {
            scrollView.scrollTo(0, 0)
        }
    }

    private fun formatWorkingText(state: TextRewriteController.UiState.Working): String {
        val partial = state.partialText.trim()
        if (partial.isEmpty()) {
            return "${localizedActionLabel(state.action)}\u2026"
        }
        val wordCount = partial.split(WHITESPACE).count { it.isNotEmpty() }
        val header = context.resources.getQuantityString(R.plurals.ai_bar_writing_words, wordCount, wordCount)
        val singleLine = partial.replace('\n', ' ')
        val tail = if (singleLine.length > MAX_STREAM_TAIL_CHARS) {
            "\u2026" + singleLine.takeLast(MAX_STREAM_TAIL_CHARS)
        } else {
            singleLine
        }
        return "$header \u00B7 $tail"
    }

    private fun localizedActionLabel(action: TextAiAction): String = context.getString(
        when (action) {
            TextAiAction.Polish -> R.string.ai_bar_action_polish
            TextAiAction.Grammar -> R.string.ai_bar_action_grammar
            TextAiAction.Formal -> R.string.ai_bar_action_formal
            TextAiAction.Concise -> R.string.ai_bar_action_concise
            TextAiAction.Casual -> R.string.ai_bar_action_casual
            TextAiAction.TranslateToEnglish -> R.string.ai_bar_action_to_en
            TextAiAction.TranslateToSpanish -> R.string.ai_bar_action_to_es
            TextAiAction.Continue -> R.string.ai_bar_action_continue
            TextAiAction.Bullets -> R.string.ai_bar_action_bullets
            TextAiAction.Expand -> R.string.ai_bar_action_expand
            TextAiAction.SmartReply -> R.string.ai_bar_action_smart_reply
            TextAiAction.Custom -> R.string.ai_bar_action_custom
        },
    )

    private fun localizedError(state: TextRewriteController.UiState.Error): String {
        val waitSecs = state.retryAfterMs?.takeIf { it > 0L }?.let { ceil(it / 1000.0).toInt().coerceAtLeast(1) }
        return when (state.kind) {
            RewriteErrorKind.Secure -> context.getString(R.string.ai_bar_err_secure)
            RewriteErrorKind.Disabled -> context.getString(R.string.ai_bar_err_disabled)
            RewriteErrorKind.TooLong -> context.getString(R.string.ai_bar_err_too_long)
            RewriteErrorKind.SelectionUnreadable -> context.getString(R.string.ai_bar_err_selection_unreadable)
            RewriteErrorKind.Sensitive -> context.getString(R.string.ai_bar_err_sensitive)
            RewriteErrorKind.InvalidResponse -> context.getString(R.string.ai_bar_err_invalid)
            RewriteErrorKind.MissingKey -> context.getString(R.string.ai_bar_err_missing_key)
            RewriteErrorKind.KeystoreLocked -> context.getString(R.string.ai_bar_err_keystore_locked)
            RewriteErrorKind.KeystoreInvalidated -> context.getString(R.string.ai_bar_err_keystore_invalidated)
            RewriteErrorKind.AuthRejected -> context.getString(R.string.ai_bar_err_auth)
            RewriteErrorKind.Forbidden -> context.getString(R.string.ai_bar_err_forbidden)
            RewriteErrorKind.ModelNotFound -> context.getString(R.string.ai_bar_err_model_not_found)
            RewriteErrorKind.RateLimited -> if (waitSecs != null) {
                context.getString(R.string.ai_bar_err_rate_wait, waitSecs)
            } else {
                context.getString(R.string.ai_bar_err_rate)
            }
            RewriteErrorKind.Timeout -> context.getString(R.string.ai_bar_err_timeout)
            RewriteErrorKind.ServerError -> context.getString(R.string.ai_bar_err_server)
            RewriteErrorKind.NetworkError -> context.getString(R.string.ai_bar_err_network)
        }
    }

    private fun buildWordDiff(original: String, proposal: String): SpannableStringBuilder {
        val origTokens = original.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        val propTokens = proposal.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        val removedColor = if (look.lightGlyphs) REMOVED_COLOR_DARK else REMOVED_COLOR_LIGHT
        val addedBg = withAlpha(look.accent, ADDED_BG_ALPHA)
        val out = SpannableStringBuilder()

        fun appendToken(token: String, kind: DiffKind) {
            if (out.isNotEmpty()) out.append(' ')
            val start = out.length
            out.append(token)
            val end = out.length
            when (kind) {
                DiffKind.Same -> Unit
                DiffKind.Removed -> {
                    out.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(removedColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                DiffKind.Added -> {
                    out.setSpan(ForegroundColorSpan(look.accent), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(addedBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }

        if (origTokens.size > MAX_DIFF_TOKENS || propTokens.size > MAX_DIFF_TOKENS) {
            var prefix = 0
            val minLen = minOf(origTokens.size, propTokens.size)
            while (prefix < minLen && origTokens[prefix] == propTokens[prefix]) prefix++
            var suffix = 0
            while (suffix < minLen - prefix &&
                origTokens[origTokens.size - 1 - suffix] == propTokens[propTokens.size - 1 - suffix]
            ) {
                suffix++
            }
            for (i in 0 until prefix) appendToken(origTokens[i], DiffKind.Same)
            for (i in prefix until origTokens.size - suffix) appendToken(origTokens[i], DiffKind.Removed)
            for (i in prefix until propTokens.size - suffix) appendToken(propTokens[i], DiffKind.Added)
            for (i in propTokens.size - suffix until propTokens.size) appendToken(propTokens[i], DiffKind.Same)
            return out
        }

        val m = origTokens.size
        val n = propTokens.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (origTokens[i] == propTokens[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }

        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                origTokens[i] == propTokens[j] -> {
                    appendToken(origTokens[i], DiffKind.Same)
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    appendToken(origTokens[i], DiffKind.Removed)
                    i++
                }
                else -> {
                    appendToken(propTokens[j], DiffKind.Added)
                    j++
                }
            }
        }
        while (i < m) appendToken(origTokens[i++], DiffKind.Removed)
        while (j < n) appendToken(propTokens[j++], DiffKind.Added)
        return out
    }

    private enum class DiffKind { Same, Removed, Added }

    private fun configureTrailing(isCancel: Boolean) {
        trailingIcon.imageTintList = ColorStateList.valueOf(if (isCancel) look.active else look.quiet)
        trailingButton.contentDescription = context.getString(
            if (isCancel) R.string.ai_bar_cancel else R.string.ai_bar_close,
        )
        trailingButton.setOnClickListener {
            if (isCancel) onCancelClick?.invoke() else onCloseClick?.invoke()
        }
    }

    private fun addStatusText(
        text: CharSequence,
        color: Int,
        liveRegion: Boolean = false,
        maxLines: Int = 1,
    ): TextView {
        val fit = look.fit(context)
        val tv = TextView(context).apply {
            this.text = text
            textSize = 13f * fit.stripGlyph
            useInter(500)
            includeFontPadding = false
            setTextColor(color)
            this.maxLines = maxLines
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(8), 0)
            if (liveRegion) {
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            }
            look.shadowed(this)
        }
        chipRow.addView(
            tv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return tv
    }

    private fun addCustomPromptChip() {
        addChip(label = context.getString(R.string.ai_bar_action_custom), accented = false) {
            onCustomPromptClick?.invoke()
        }
    }

    private fun addLanguagePickerChip() {
        val label = currentTargetLanguage?.let { "\u2192 ${it.label}" }
            ?: context.getString(R.string.ai_bar_lang_picker)
        addChip(label = label, accented = currentTargetLanguage != null) {
            onTranslateLanguageClick?.invoke()
        }
    }

    private fun addLiveTranslateChip() {
        val liveActive = currentLiveMode != LiveTranslateMode.Off
        val liveLabel = if (liveActive) currentLiveMode.label else context.getString(R.string.ai_bar_live_toggle)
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
        val visualHeight = px(30f * fit.strip)
        val touchHeight = maxOf(dp(40), visualHeight)
        val insetY = ((touchHeight - visualHeight) / 2).coerceAtLeast(0)
        val tv = TextView(context).apply {
            text = label
            textSize = 13f * fit.stripGlyph
            useInter(if (bold || accented) 600 else 500)
            includeFontPadding = false
            setTextColor(if (accented) look.accent else look.active)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(11), 0, dp(11), 0)
            minHeight = touchHeight
            isFocusable = true
            contentDescription = label
            background = VisualInsetDrawable(chipBackground(accented), 0, insetY, 0, insetY)
            look.shadowed(this)
            setOnClickListener { onClick() }
        }
        chipRow.addView(
            tv,
            LayoutParams(LayoutParams.WRAP_CONTENT, touchHeight).apply {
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
            look.blurRadiusDp > 0 || look.keyStyle == KeyStyle.OutlinedGlass -> withAlpha(look.key, 0xB8)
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
        const val GLASS_PANEL_ALPHA = 0x99
        const val GLASS_EDGE_ALPHA = 0x80
        const val ADDED_BG_ALPHA = 0x28
        const val MAX_STREAM_TAIL_CHARS = 36
        const val MAX_DIFF_TOKENS = 64
        val REMOVED_COLOR_DARK = "#E08A8A".toColorInt()
        val REMOVED_COLOR_LIGHT = "#B54747".toColorInt()
        val WHITESPACE = Regex("\\s+")

        val IDLE_ACTIONS = listOf(
            TextAiAction.Polish,
            TextAiAction.Formal,
            TextAiAction.Concise,
            TextAiAction.Grammar,
            TextAiAction.Casual,
            TextAiAction.Continue,
            TextAiAction.Bullets,
            TextAiAction.Expand,
            TextAiAction.SmartReply,
            TextAiAction.TranslateToEnglish,
            TextAiAction.TranslateToSpanish,
        )
    }
}
