package ly.anoma.hex.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.withTranslation
import androidx.core.view.isVisible
import ly.anoma.hex.R
import ly.anoma.hex.ai.AiPreviewMode
import ly.anoma.hex.ai.AiTextBarView
import ly.anoma.hex.ai.ExtractedTarget
import ly.anoma.hex.ai.PrivacyGate
import ly.anoma.hex.ai.TextAiAction
import ly.anoma.hex.ai.TextRewriteController
import ly.anoma.hex.ai.TranslateLanguage
import ly.anoma.hex.productivity.ClipboardListView
import ly.anoma.hex.productivity.ClipboardStore
import ly.anoma.hex.productivity.EditPadView
import ly.anoma.hex.productivity.SnippetStore
import ly.anoma.hex.sensory.KeyRole
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.typing.EmojiLexicon
import ly.anoma.hex.typing.EmojiPrediction
import ly.anoma.hex.typing.Suggestion
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/** The keyboard's root view: a dedicated background layer (with optional blur) behind the strip, AI bar,
 * keys, media panel, edit pad, one-handed gutter, and Hex menu. */
internal class KeyboardView(context: Context, private val ime: HexKeyboard) : FrameLayout(context), KeyboardSurface {
    /** The look this view was built with; updated in place when structure/height stay unchanged. */
    var themeSignature = ime.feedback.theme.signature
        private set
    private val builtNumberRow = ime.sensoryPrefs.numberRowEnabled
    private val builtOneHandedMode = ime.sensoryPrefs.oneHandedMode
    private val builtKeyFont = ime.sensoryPrefs.keyFont
    val look = KeyboardLook.load(context, ime.feedback.theme)
    private val backgroundLayer = object : View(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthMeasureSpec) else 0
            val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec) else 0
            setMeasuredDimension(w, h)
        }
    }.apply {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val oneHandedRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    private val contentColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    private val gutterView = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    private val gutterButtons = ArrayList<Pair<GutterIcon, ImageView>>()
    private val feedback = LetterFeedback(this, look)
    private val mediaPanel = MediaPanelView(context, ime, this, look).apply { visibility = GONE }
    private val aiTextBar = AiTextBarView(context, look).apply { visibility = GONE }
    private val customPromptRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
    }
    private val customPromptText = TextView(context)
    private val customPromptSend = TextView(context)
    private val customPromptClose = ImageView(context)
    private var customPromptQuery = ""
    private var customPromptTarget: ExtractedTarget? = null
    private val customPromptBuffer = SearchBufferTarget(
        onQueryChanged = { q ->
            customPromptQuery = q
            paintCustomPromptBar()
        },
        onSubmit = { q -> submitCustomPrompt(q) },
    )
    private val clipboardSearchRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
    }
    private val clipboardSearchText = TextView(context)
    private val clipboardSearchClose = ImageView(context)
    private var clipboardSearchOpen = false
    private val clipboardSearchBuffer = SearchBufferTarget(
        onQueryChanged = { q ->
            clipboardListView?.setSearchQuery(q)
            paintClipboardSearchBar(q)
        },
        onSubmit = { closeClipboardSearch() },
    )
    private val clipboardListView: ClipboardListView? by lazy { findClipboardListView(mediaPanel) }
    private var selectedTranslateLanguage: TranslateLanguage? = null
    private val strip = StripView(context, ime, this, look)
    private val keys = KeyPlaneView(context, ime, this, feedback, look)
    private val menu: SpeechMenu
    private val editPad: EditPadView
    private var lastAiAction: TextAiAction? = null
    private val clipboardListener = ClipboardStore.Listener {
        post { refreshClipboard() }
    }
    var mediaOpen = false
        private set
    private var editPadOpen = false
    private var destroyed = false
    private var loadedTransparentPath: String? = null
    val aiBarOpen get() = aiTextBar.isVisible

    private enum class GutterIcon { Flip, Expand, EditPad, Clipboard }

    private val editPadListener = object : EditPadView.Listener {
        override fun onMoveCursor(dx: Int, dy: Int, selecting: Boolean) = ime.engine.moveCursor(dx, dy, selecting)
        override fun onSelectAll() = ime.engine.editSelectAll()
        override fun onCut() = ime.engine.editCut()
        override fun onCopy() = ime.engine.editCopy()
        override fun onPaste() = ime.engine.editPaste()
        override fun onHome() = ime.engine.editHome(false)
        override fun onHome(selecting: Boolean) = ime.engine.editHome(selecting)
        override fun onEnd() = ime.engine.editEnd(false)
        override fun onEnd(selecting: Boolean) = ime.engine.editEnd(selecting)
        override fun onUndo() = ime.engine.editUndo()
        override fun onRedo() = ime.engine.editRedo()
        override fun onPadFeedback() {
            ime.hapticEngine.perform(this@KeyboardView, KeyRole.Letter, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
            ime.keySoundEngine.play(KeyRole.Letter, ime.sensoryPrefs.soundProfile, ime.sensoryPrefs.soundVolume)
        }
        override fun onBackspace() = ime.engine.editBackspace()
        override fun onClose() = closeEditPad()
    }

    init {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        clipChildren = true
        backgroundLayer.background = look.background
        addView(backgroundLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // On edge-to-edge IME windows the system draws its back and switcher buttons and the
        // gesture handle over the bottom of our window: keep the background layer edge-to-edge
        // while padding the interactive controls above system bars.
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            oneHandedRow.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        buildInlinePromptRows()
        contentColumn.addView(mediaPanel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        contentColumn.addView(clipboardSearchRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, strip.stripHeight))
        contentColumn.addView(aiTextBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, aiTextBar.barHeight))
        contentColumn.addView(customPromptRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, strip.stripHeight))
        contentColumn.addView(strip, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, strip.stripHeight))
        contentColumn.addView(keys, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        wireClipboardListView()
        menu = SpeechMenu(
            context = context,
            ime = ime,
            look = look,
            title = strip::title,
            close = ::closeMenu,
            onOpenAiBar = ::openAiBar,
            onOpenEditPad = ::openEditPad,
            onOpenClipboard = ::openClipboard,
        ).apply { visibility = GONE }
        contentColumn.addView(menu, LinearLayout.LayoutParams(-1, keys.menuHeight))
        editPad = EditPadView(context, look, editPadListener).apply { visibility = GONE }
        contentColumn.addView(editPad, LinearLayout.LayoutParams(-1, keys.menuHeight))

        buildOneHandedLayout()
        addView(oneHandedRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bindAiBar()
        ime.clipboardStore.addListener(clipboardListener)
        status(SpeechPhase.Idle, context.getString(R.string.keyboard_hint_hold))
        loadTransparentImageIfNeeded()
    }

    private fun buildOneHandedLayout() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()
        gutterView.removeAllViews()
        gutterButtons.clear()

        if (builtOneHandedMode == OneHandedMode.Off) {
            gutterView.visibility = GONE
            oneHandedRow.addView(contentColumn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return
        }

        gutterView.visibility = VISIBLE
        gutterView.setPadding(dp(4), dp(8), dp(4), dp(8))
        fun addGutterBtn(icon: GutterIcon, descRes: Int, onClick: () -> Unit) {
            val btn = ImageView(context).apply {
                contentDescription = context.getString(descRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                isFocusable = true
                setOnClickListener { onClick() }
            }
            gutterButtons += icon to btn
            gutterView.addView(
                btn,
                LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                },
            )
        }
        addGutterBtn(GutterIcon.Flip, R.string.keyboard_onehanded_flip) {
            ime.sensoryPrefs.oneHandedMode =
                if (builtOneHandedMode == OneHandedMode.Left) OneHandedMode.Right else OneHandedMode.Left
        }
        addGutterBtn(GutterIcon.Expand, R.string.keyboard_onehanded_expand) {
            ime.sensoryPrefs.oneHandedMode = OneHandedMode.Off
        }
        addGutterBtn(GutterIcon.EditPad, R.string.keyboard_onehanded_edit_pad) {
            if (editPad.isVisible) closeEditPad() else openEditPad()
        }
        addGutterBtn(GutterIcon.Clipboard, R.string.keyboard_onehanded_clipboard) {
            openClipboard()
        }
        paintGutter()

        val screenWidthPx = resources.displayMetrics.widthPixels
        val minOneHandedPx = dp(296)
        val gutterWidthPx = (screenWidthPx * 0.18f).roundToInt()
        val keyboardWidthPx = maxOf(minOneHandedPx, screenWidthPx - gutterWidthPx).coerceAtMost(screenWidthPx - dp(44))
        val effectiveGutterPx = (screenWidthPx - keyboardWidthPx).coerceAtLeast(dp(44))
        if (builtOneHandedMode == OneHandedMode.Left) {
            oneHandedRow.addView(contentColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, keyboardWidthPx.toFloat()))
            oneHandedRow.addView(gutterView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, effectiveGutterPx.toFloat()))
        } else {
            oneHandedRow.addView(gutterView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, effectiveGutterPx.toFloat()))
            oneHandedRow.addView(contentColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, keyboardWidthPx.toFloat()))
        }
    }

    private fun paintGutter() {
        val d = resources.displayMetrics.density
        val radius = 20f * d
        val fill = if (look.flat) ((look.active and 0x00FFFFFF) or 0x16000000) else look.key
        val pressedFill = if (look.flat) ((look.active and 0x00FFFFFF) or 0x33000000) else look.pressed
        val editPadActive = editPadOpen
        for ((icon, btn) in gutterButtons) {
            val active = icon == GutterIcon.EditPad && editPadActive
            val iconColor = if (active) look.accent else look.active
            val restFill = if (active) ((look.accent and 0x00FFFFFF) or 0x2E000000) else fill
            val restStroke = if (active) look.accent else look.panelEdge
            btn.setImageDrawable(GutterGlyphDrawable(icon, iconColor, d))
            btn.background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply {
                        cornerRadius = radius
                        setColor(pressedFill)
                        setStroke(maxOf(1, d.roundToInt()), restStroke)
                    },
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply {
                        cornerRadius = radius
                        setColor(restFill)
                        setStroke(maxOf(1, d.roundToInt()), restStroke)
                    },
                )
            }
        }
    }

    private fun buildInlinePromptRows() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()

        customPromptRow.setPadding(dp(8), dp(4), dp(6), dp(4))
        customPromptText.apply {
            textSize = 13.5f * look.fit(context).stripGlyph
            useInter(450)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        customPromptSend.apply {
            text = context.getString(R.string.ai_bar_apply)
            textSize = 12.5f * look.fit(context).stripGlyph
            useInter(600)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isFocusable = true
            setOnClickListener { submitCustomPrompt(customPromptQuery) }
        }
        customPromptClose.apply {
            setImageResource(R.drawable.ic_cancel)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = context.getString(R.string.ai_bar_close)
            isFocusable = true
            setOnClickListener { closeCustomPrompt() }
        }
        customPromptRow.addView(customPromptText, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(6) })
        customPromptRow.addView(customPromptSend, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(32)).apply { marginEnd = dp(4) })
        customPromptRow.addView(customPromptClose, LinearLayout.LayoutParams(dp(40), dp(40)))
        paintCustomPromptBar()

        clipboardSearchRow.setPadding(dp(8), dp(4), dp(6), dp(4))
        clipboardSearchText.apply {
            textSize = 13.5f * look.fit(context).stripGlyph
            useInter(450)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        clipboardSearchClose.apply {
            setImageResource(R.drawable.ic_cancel)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = context.getString(R.string.media_clear_search)
            isFocusable = true
            setOnClickListener { closeClipboardSearch() }
        }
        clipboardSearchRow.addView(clipboardSearchText, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(4) })
        clipboardSearchRow.addView(clipboardSearchClose, LinearLayout.LayoutParams(dp(40), dp(40)))
        paintClipboardSearchBar("")
    }

    private fun paintCustomPromptBar() {
        val d = resources.displayMetrics.density
        customPromptRow.setBackgroundColor(if (look.flat) 0x00000000 else look.panel)
        customPromptText.background = GradientDrawable().apply {
            cornerRadius = 10f * d
            setColor(look.key)
            setStroke(maxOf(1, d.roundToInt()), look.panelEdge)
        }
        if (customPromptQuery.isEmpty()) {
            customPromptText.text = context.getString(R.string.ai_custom_prompt_hint)
            customPromptText.setTextColor(look.quiet)
        } else {
            customPromptText.text = customPromptQuery
            customPromptText.setTextColor(look.active)
        }
        customPromptSend.setTextColor(look.accent)
        customPromptSend.background = GradientDrawable().apply {
            cornerRadius = 14f * d
            setColor((look.accent and 0x00FFFFFF) or 0x26000000)
            setStroke(maxOf(1, d.roundToInt()), look.accent)
        }
        customPromptClose.imageTintList = android.content.res.ColorStateList.valueOf(look.quiet)
    }

    private fun paintClipboardSearchBar(query: String) {
        val d = resources.displayMetrics.density
        clipboardSearchRow.setBackgroundColor(if (look.flat) 0x00000000 else look.panel)
        clipboardSearchText.background = GradientDrawable().apply {
            cornerRadius = 10f * d
            setColor(look.key)
            setStroke(maxOf(1, d.roundToInt()), look.panelEdge)
        }
        if (query.isEmpty()) {
            clipboardSearchText.text = context.getString(R.string.media_search)
            clipboardSearchText.setTextColor(look.quiet)
        } else {
            clipboardSearchText.text = query
            clipboardSearchText.setTextColor(look.active)
        }
        clipboardSearchClose.imageTintList = android.content.res.ColorStateList.valueOf(look.quiet)
    }

    private fun findClipboardListView(root: ViewGroup): ClipboardListView? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is ClipboardListView) return child
            if (child is ViewGroup) {
                findClipboardListView(child)?.let { return it }
            }
        }
        return null
    }

    private fun wireClipboardListView() {
        val list = clipboardListView ?: return
        list.onSearchFocus = { openClipboardSearch() }
        list.onSaveAsSnippet = { clipText -> saveClipboardAsSnippet(clipText) }
    }

    private fun openClipboardSearch() {
        if (!mediaOpen || clipboardSearchOpen) return
        clipboardSearchOpen = true
        clipboardSearchBuffer.clear()
        paintClipboardSearchBar("")
        clipboardSearchRow.visibility = VISIBLE
        mediaPanel.layoutParams?.let { lp ->
            val targetH = keys.searchPanelHeight()
            if (lp.height != targetH) {
                lp.height = targetH
                mediaPanel.layoutParams = lp
                mediaPanel.requestLayout()
            }
        }
        ime.engine.setSearchTarget(clipboardSearchBuffer)
        keys.visibility = VISIBLE
    }

    private fun closeClipboardSearch() {
        if (!clipboardSearchOpen) return
        clipboardSearchOpen = false
        clipboardSearchRow.visibility = GONE
        mediaPanel.layoutParams?.let { lp ->
            val targetH = keys.fullPanelHeight(strip.stripHeight)
            if (lp.height != targetH) {
                lp.height = targetH
                mediaPanel.layoutParams = lp
                mediaPanel.requestLayout()
            }
        }
        ime.engine.clearSearchTarget(reconfigure = false)
        if (mediaOpen) {
            keys.visibility = GONE
        }
    }

    private fun saveClipboardAsSnippet(rawText: String) {
        val cleaned = rawText.trim()
        val words = cleaned.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val rawSlug = words.take(2).joinToString("") { w ->
            EmojiLexicon.foldAscii(w).orEmpty().filter { it in 'a'..'z' || it in '0'..'9' }
        }.take(12)
        val baseTrigger = if (rawSlug.length >= 2) rawSlug else "clip${System.currentTimeMillis() % 1000}"
        ime.executeBackground {
            val existingByTrigger = ime.snippetStore.list().associateBy { it.trigger }
            var trigger = baseTrigger
            var suffix = 2
            while (true) {
                val existing = existingByTrigger[trigger]
                if (existing == null || existing.expansion.trimEnd() == cleaned.trimEnd()) break
                val suffixStr = suffix.toString()
                trigger = baseTrigger.take(SnippetStore.MAX_TRIGGER_LEN - suffixStr.length) + suffixStr
                suffix++
            }
            val saved = ime.snippetStore.upsertQuickSnippet(trigger, cleaned, words.take(3).joinToString(" "))
            post {
                if (destroyed) return@post
                val msg = if (saved) context.getString(R.string.ai_saved_snippet_notice, trigger)
                else context.getString(R.string.ai_saved_snippet_failed)
                if (mediaOpen) mediaPanel.showPanelNotice(msg) else showNotice(msg)
            }
        }
    }

    private fun openCustomPrompt() {
        if (!aiBarOpen) return
        customPromptTarget = ime.engine.extractAiTarget()
        customPromptQuery = ""
        customPromptBuffer.clear()
        paintCustomPromptBar()
        customPromptRow.visibility = VISIBLE
        updateAiBarHeight(ime.textRewriteController.state)
        ime.engine.setSearchTarget(customPromptBuffer)
        keys.visibility = VISIBLE
    }

    private fun closeCustomPrompt() {
        if (customPromptRow.visibility != VISIBLE) return
        customPromptRow.visibility = GONE
        customPromptQuery = ""
        customPromptBuffer.clear()
        ime.engine.clearSearchTarget(reconfigure = true)
        updateAiBarHeight(ime.textRewriteController.state)
    }

    private fun submitCustomPrompt(rawInstruction: String) {
        val instruction = rawInstruction.trim()
        if (instruction.isEmpty()) {
            showNotice(context.getString(R.string.ai_custom_prompt_empty))
            return
        }
        val savedTarget = customPromptTarget
        closeCustomPrompt()
        runAiRewrite(TextAiAction.Custom, customInstruction = instruction, targetOverride = savedTarget)
    }

    private fun updateAiBarHeight(state: TextRewriteController.UiState) {
        val lp = aiTextBar.layoutParams ?: return
        val wantsExpand = state is TextRewriteController.UiState.Preview
        val nextHeight = if (wantsExpand) LayoutParams.WRAP_CONTENT else aiTextBar.barHeight
        if (lp.height != nextHeight) {
            lp.height = nextHeight
            aiTextBar.layoutParams = lp
        }
    }

    private fun bindAiBar() {
        ime.textRewriteController.setOnStateChanged { state ->
            updateAiBarHeight(state)
            aiTextBar.render(state, ime.textRewriteController.liveTranslateMode, selectedTranslateLanguage)
            strip.update()
        }
        aiTextBar.onActionClick = { action -> runAiRewrite(action) }
        aiTextBar.onLiveTranslateToggle = {
            val next = ime.textRewriteController.cycleLiveTranslate()
            aiTextBar.render(ime.textRewriteController.state, next, selectedTranslateLanguage)
            strip.update()
        }
        aiTextBar.onUndoClick = {
            val snapshot = ime.textRewriteController.peekUndo()
            if (snapshot != null && ime.engine.undoAiTextReplacement(snapshot)) {
                ime.textRewriteController.commitUndoPop()
            } else if (snapshot != null) {
                showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
            }
        }
        aiTextBar.onConfirmPreviewClick = {
            val ok = ime.textRewriteController.confirmPreview { replacement, extracted ->
                ime.engine.applyAiTextReplacement(extracted, replacement).also { applied ->
                    if (!applied) showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
                }
            }
            if (!ok) {
                showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
            }
        }
        aiTextBar.onDiscardPreviewClick = {
            ime.textRewriteController.discardPreview()
        }
        aiTextBar.onRerollClick = {
            val previewMode = AiPreviewMode.fromId(ime.preferences.aiPreviewMode)
            ime.textRewriteController.reroll(previewModeOverride = previewMode) { replacement, extracted ->
                ime.engine.applyAiTextReplacement(extracted, replacement).also { applied ->
                    if (!applied) showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
                }
            }
        }
        aiTextBar.onCustomPromptClick = {
            if (customPromptRow.isVisible) closeCustomPrompt() else openCustomPrompt()
        }
        aiTextBar.onTranslateLanguageClick = {
            val langs = TranslateLanguage.entries
            val cur = selectedTranslateLanguage
            val nextIdx = if (cur == null) 0 else (langs.indexOf(cur) + 1) % (langs.size + 1)
            selectedTranslateLanguage = langs.getOrNull(nextIdx)
            aiTextBar.render(ime.textRewriteController.state, ime.textRewriteController.liveTranslateMode, selectedTranslateLanguage)
        }
        aiTextBar.onCancelClick = {
            ime.textRewriteController.cancel()
        }
        aiTextBar.onRetryClick = {
            val previewMode = AiPreviewMode.fromId(ime.preferences.aiPreviewMode)
            val retried = ime.textRewriteController.reroll(previewModeOverride = previewMode) { replacement, extracted ->
                ime.engine.applyAiTextReplacement(extracted, replacement).also { applied ->
                    if (!applied) showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
                }
            }
            if (!retried) {
                lastAiAction?.let { runAiRewrite(it) } ?: ime.textRewriteController.cancel()
            }
        }
        aiTextBar.onCloseClick = {
            closeAiBar()
        }
    }

    private fun runAiRewrite(
        action: TextAiAction,
        customInstruction: String = "",
        targetOverride: ExtractedTarget? = null,
    ) {
        if (!ime.preferences.hasApiKey()) {
            showNotice(context.getString(R.string.keyboard_ai_missing_key_notice))
            return
        }
        val gate = PrivacyGate(
            secure = ime.engine.secure,
            incognito = ime.engine.isIncognito,
            sensitiveEditor = ime.engine.isSensitiveEditor,
            allowCloud = ime.engine.allowCloudRewrite && ime.preferences.hasApiKey(),
        )
        if (!gate.permitsCloud) return
        val target = targetOverride ?: ime.engine.extractAiTarget()
        if (target == null) {
            showNotice(context.getString(R.string.keyboard_ai_empty_target))
            return
        }
        lastAiAction = action
        val previewMode = AiPreviewMode.fromId(ime.preferences.aiPreviewMode)
        val clipboardHint = if (action == TextAiAction.SmartReply &&
            ime.preferences.aiShareEditorContext &&
            !ime.isClipboardRestricted
        ) {
            ime.clipboardStore.recents().firstOrNull()?.text
        } else {
            null
        }
        val targetLang = if (action == TextAiAction.TranslateToEnglish || action == TextAiAction.TranslateToSpanish) {
            selectedTranslateLanguage
        } else {
            null
        }
        ime.textRewriteController.rewrite(
            target = target,
            action = action,
            model = ime.preferences.aiModel,
            allowCloud = gate.allowCloud,
            secure = gate.secure,
            styleProfile = if (ime.preferences.aiShareEditorContext) ime.learned.styleProfile() else "",
            privacyGate = gate,
            personalContext = ime.personalPromptContext(allowStyle = ime.preferences.aiShareEditorContext),
            customInstruction = customInstruction,
            targetLanguage = targetLang,
            previewMode = previewMode,
            clipboardHint = clipboardHint,
            language = if (ime.engine.activeBilingualPair != null) null else ime.layoutLanguage.layoutCode,
            onApply = { replacement, extracted ->
                ime.engine.applyAiTextReplacement(extracted, replacement).also { applied ->
                    if (!applied) showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
                }
            },
        )
    }

    fun runPostDictationOriginal() {
        val d = ime.activeLastDictation() ?: return
        val leadingWs = d.insertedText.takeWhile(Char::isWhitespace)
        val trailingWs = if (leadingWs.length < d.insertedText.length) {
            d.insertedText.takeLastWhile(Char::isWhitespace)
        } else {
            ""
        }
        val coreInserted = d.insertedText.trim()
        val rawCore = d.rawAsr.trim()
        val localCore = d.formattedLocal.trim()
        val targetCore = if (rawCore.isNotEmpty() && rawCore != coreInserted) rawCore else localCore
        val targetText = if (targetCore.isNotEmpty()) leadingWs + targetCore + trailingWs else ""
        if (targetText.isNotEmpty() && targetText != d.insertedText) {
            ime.replaceLastDictation(targetText)
        } else {
            ime.dismissLastDictation()
        }
    }

    fun runPostDictationFormal() = runPostDictationTransform(TextAiAction.Formal)

    fun runPostDictationList() = runPostDictationTransform(TextAiAction.Bullets)

    private fun runPostDictationTransform(action: TextAiAction) {
        val d = ime.activeLastDictation() ?: return
        if (!ime.preferences.hasApiKey()) {
            showNotice(context.getString(R.string.keyboard_ai_missing_key_notice))
            return
        }
        if (!ime.engine.allowCloudRewrite) return
        val target = ExtractedTarget(
            text = d.insertedText.trim(),
            isSelection = false,
            deleteBeforeCount = d.insertedText.length,
            leadingWhitespace = d.insertedText.takeWhile(Char::isWhitespace),
            trailingWhitespace = d.insertedText.takeLastWhile(Char::isWhitespace),
        )
        ime.dismissLastDictation()
        openAiBar()
        runAiRewrite(action, targetOverride = target)
    }

    fun runPostDictationUndo() {
        ime.undoLastDictation()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ime.updateChrome(look)
        loadTransparentImageIfNeeded()
        applyBackgroundBlur()
        requestApplyInsets()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        measureChildWithMargins(oneHandedRow, widthMeasureSpec, 0, heightMeasureSpec, 0)
        val lp = oneHandedRow.layoutParams as MarginLayoutParams
        val w = resolveSize(
            oneHandedRow.measuredWidth + paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
            widthMeasureSpec,
        )
        val h = resolveSize(
            oneHandedRow.measuredHeight + paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin,
            heightMeasureSpec,
        )
        backgroundLayer.measure(
            MeasureSpec.makeMeasureSpec((w - paddingLeft - paddingRight).coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((h - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(w, h)
    }

    fun canApplyInPlace(nextLook: KeyboardLook): Boolean =
        look.height == nextLook.height && look.isClassic == nextLook.isClassic && look.flat == nextLook.flat

    fun canApplySensoryInPlace(prefs: SensoryPreferences): Boolean =
        prefs.numberRowEnabled == builtNumberRow &&
            prefs.oneHandedMode == builtOneHandedMode &&
            prefs.keyFont == builtKeyFont

    fun applySensoryInPlace() {
        keys.applySensoryInPlace()
    }

    fun applyLookInPlace(nextLook: KeyboardLook, nextSignature: String) {
        look.copyFrom(nextLook)
        themeSignature = nextSignature
        backgroundLayer.background = look.background
        applyBackgroundBlur()
        strip.applyLook()
        keys.applyLook()
        feedback.applyLook()
        menu.applyLook()
        editPad.applyLook(look)
        aiTextBar.applyLook(look)
        paintCustomPromptBar()
        paintClipboardSearchBar(clipboardSearchBuffer.query)
        mediaPanel.applyLook(look)
        paintGutter()
        loadTransparentImageIfNeeded()
    }

    private fun applyBackgroundBlur() {
        val blurPx = (look.blurRadiusDp * resources.displayMetrics.density).roundToInt()
        if (backgroundLayer.background is CoverDrawable && blurPx > 0 && backgroundLayer.isHardwareAccelerated) {
            val r = blurPx.toFloat()
            backgroundLayer.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
        } else {
            backgroundLayer.setRenderEffect(null)
        }
        val window = ime.window?.window
        val isFrosted = ime.feedback.theme.theme == KeyboardTheme.FrostedGlass
        val crossBlur = isFrosted && blurPx > 0 &&
            (context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled == true)
        if (isFrosted && !crossBlur) {
            val opaqueBg = (look.backgroundColor and 0x00FFFFFF) or (0xEC shl 24)
            backgroundLayer.setBackgroundColor(opaqueBg)
        } else {
            backgroundLayer.background = look.background
        }
        if (window != null) {
            runCatching { window.setBackgroundBlurRadius(if (crossBlur) blurPx else 0) }
        }
    }

    private fun loadTransparentImageIfNeeded() {
        val themeSettings = ime.feedback.theme
        if (themeSettings.theme != KeyboardTheme.Transparent) {
            loadedTransparentPath = null
            return
        }
        val path = themeSettings.image ?: return
        if (backgroundLayer.background is CoverDrawable && loadedTransparentPath == path) return
        KeyboardLook.cachedBitmap(path)?.let { bmp ->
            loadedTransparentPath = path
            look.copyFrom(look.withBitmap(bmp))
            backgroundLayer.background = look.background
            applyBackgroundBlur()
            ime.updateChrome(look)
            return
        }
        val expectedSignature = themeSignature
        KeyboardLook.loadBitmapAsync(context, path) { bmp ->
            if (bmp == null || destroyed) return@loadBitmapAsync
            if (themeSignature != expectedSignature) return@loadBitmapAsync
            if (ime.feedback.theme.theme != KeyboardTheme.Transparent || ime.feedback.theme.image != path) return@loadBitmapAsync
            loadedTransparentPath = path
            look.copyFrom(look.withBitmap(bmp))
            backgroundLayer.background = look.background
            applyBackgroundBlur()
            ime.updateChrome(look)
        }
    }

    override fun showPage(page: KeyboardPage) = keys.showPage(page)
    override fun suggestions(slots: List<Suggestion>) = strip.suggestions(slots)
    override fun emojiPrediction(prediction: EmojiPrediction?) = strip.emojiPrediction(prediction)
    override fun undoChip(chip: UndoChip?) = strip.undoChip(chip)

    fun showNotice(text: String) = strip.showNotice(text)
    fun showRecordingWarning(text: String) = strip.showRecordingWarning(text)
    fun showGestureBanner(text: String?) = strip.showGestureBanner(text)
    fun refreshStrip() = strip.update()
    fun refreshKeyHints() = keys.refreshKeyHints()
    internal fun refreshSpace() = keys.refreshSpace()

    fun refreshClipboard() {
        mediaPanel.refreshClipboard()
        strip.update()
    }

    fun refreshEmojiPrefs() {
        mediaPanel.refreshEmojiPrefs()
        strip.refreshEmojiPrefs()
    }

    fun toggleAiBar() {
        if (aiBarOpen) closeAiBar() else openAiBar()
    }

    fun openAiBar() {
        if (strip.recording) return
        if (!ime.preferences.hasApiKey()) {
            showNotice(context.getString(R.string.keyboard_ai_missing_key_notice))
            return
        }
        if (!ime.engine.allowCloudRewrite) return
        OpenCodeGoRewriter.shared(context.applicationContext).warmUpConnection()
        closeMenu()
        closeEmoji()
        closeEditPad()
        updateAiBarHeight(ime.textRewriteController.state)
        aiTextBar.render(ime.textRewriteController.state, ime.textRewriteController.liveTranslateMode, selectedTranslateLanguage)
        strip.visibility = GONE
        aiTextBar.visibility = VISIBLE
        strip.update()
    }

    fun closeAiBar() {
        closeCustomPrompt()
        ime.textRewriteController.cancel()
        if (aiTextBar.isVisible) {
            aiTextBar.visibility = GONE
            if (!mediaOpen) strip.visibility = VISIBLE
            strip.update()
        }
    }

    fun runLiveTranslate() {
        val action = ime.textRewriteController.activeTranslateAction() ?: return
        openAiBar()
        runAiRewrite(action)
    }

    fun openEditPad() {
        if (strip.recording) return
        closeMenu()
        closeEmoji()
        closeAiBar()
        editPad.resetSelectionMode()
        keys.visibility = GONE
        editPad.visibility = VISIBLE
        editPadOpen = true
        paintGutter()
    }

    fun closeEditPad() {
        editPad.cancelGestures()
        if (editPad.visibility != VISIBLE) return
        editPad.visibility = GONE
        editPadOpen = false
        editPad.resetSelectionMode()
        keys.visibility = VISIBLE
        paintGutter()
    }

    fun openClipboard() {
        if (strip.recording) return
        closeMenu()
        closeEditPad()
        closeAiBar()
        ime.engine.clearForDictation()
        strip.visibility = GONE
        keys.visibility = GONE
        mediaOpen = true
        mediaPanel.openTab(MediaPanelView.Tab.Clipboard, keys.fullPanelHeight(strip.stripHeight), keys.searchPanelHeight())
    }

    /** Media panel (Emojis, GIFs & Clipboard) replaces the strip and keys, or collapses for inline search. */
    fun openEmoji() {
        if (strip.recording) return
        closeMenu()
        closeEditPad()
        closeAiBar()
        ime.engine.clearForDictation()
        strip.visibility = GONE
        keys.visibility = GONE
        mediaOpen = true
        mediaPanel.open(keys.fullPanelHeight(strip.stripHeight), keys.searchPanelHeight())
    }

    fun onMediaSearchChanged(searching: Boolean) {
        if (!mediaOpen) return
        keys.visibility = if (searching) VISIBLE else GONE
    }

    fun closeEmoji() {
        if (!mediaOpen) return
        closeClipboardSearch()
        mediaOpen = false
        mediaPanel.close()
        keys.visibility = VISIBLE
        strip.visibility = VISIBLE
        strip.update()
        ime.purgeShareFilesAsync()
    }

    fun openMenu() {
        if (strip.recording) return
        closeEmoji()
        closeEditPad()
        closeAiBar()
        keys.visibility = GONE
        menu.visibility = VISIBLE
        strip.choosing = true
        strip.menuOpened()
        menu.home()
        strip.update()
    }

    fun openLanguageMenu() {
        openMenu()
        menu.language()
    }

    fun openAccents(accents: List<String>) {
        openMenu()
        menu.accents(accents) { accent ->
            closeMenu()
            ime.engine.type(accent)
        }
    }

    fun backInMenu() {
        if (menu.isVisible) menu.back()
    }

    fun closeMenu() {
        if (menu.visibility != VISIBLE) return
        menu.visibility = GONE
        keys.visibility = VISIBLE
        strip.choosing = false
        strip.menuClosed()
        keys.refreshSpace()
        ime.engine.configureTyping(keepWord = true)
        strip.update()
    }

    fun status(phase: SpeechPhase, hint: String) {
        val idle = phase == SpeechPhase.Idle
        strip.prepare(phase, hint)
        if (!idle) {
            closeMenu()
            closeEmoji()
            closeEditPad()
            closeAiBar()
        }
        strip.status(phase, hint, menu.isVisible)
        // Keep the snapshotted paste language visible until this dictation has finished.
        if (idle) keys.refreshSpace()
        strip.update()
    }

    fun setLevel(value: Float) = strip.setLevel(value)

    /** The dictated text went in: the flat themes' Hex key draws its check. */
    fun dictationDone() = strip.dictationDone()

    fun flashSpaceLanguage() = keys.flashSpaceLabel()

    fun cancelGestures() {
        strip.cancelGestures()
        keys.cancelGestures()
        editPad.cancelGestures()
    }

    /** The editor went away: the next one starts on the letters. */
    fun reset() {
        closeMenu()
        closeEmoji()
        closeEditPad()
        closeAiBar()
        ime.textRewriteController.onEditorChanged()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        cancelGestures()
        ime.clipboardStore.removeListener(clipboardListener)
        ime.textRewriteController.setOnStateChanged {}
        mediaPanel.destroy()
    }

    private class GutterGlyphDrawable(
        private val icon: GutterIcon,
        color: Int,
        density: Float,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.65f * density
        }
        private val box = RectF()

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val s = minOf(w, h) / 18f
            canvas.withTranslation(bounds.left.toFloat(), bounds.top.toFloat()) {
                scale(s, s)
                paint.strokeWidth = 1.65f
                when (icon) {
                    GutterIcon.Flip -> {
                        drawLine(3.5f, 6f, 14.5f, 6f, paint)
                        drawLine(12f, 3.5f, 14.5f, 6f, paint)
                        drawLine(12f, 8.5f, 14.5f, 6f, paint)
                        drawLine(14.5f, 12f, 3.5f, 12f, paint)
                        drawLine(6f, 9.5f, 3.5f, 12f, paint)
                        drawLine(6f, 14.5f, 3.5f, 12f, paint)
                    }
                    GutterIcon.Expand -> {
                        drawLine(3.5f, 3.5f, 7.5f, 7.5f, paint)
                        drawLine(3.5f, 3.5f, 7f, 3.5f, paint)
                        drawLine(3.5f, 3.5f, 3.5f, 7f, paint)
                        drawLine(14.5f, 14.5f, 10.5f, 10.5f, paint)
                        drawLine(14.5f, 14.5f, 11f, 14.5f, paint)
                        drawLine(14.5f, 14.5f, 14.5f, 11f, paint)
                    }
                    GutterIcon.EditPad -> {
                        box.set(3.2f, 3.2f, 14.8f, 14.8f)
                        drawRoundRect(box, 2.4f, 2.4f, paint)
                        drawLine(9f, 5.5f, 9f, 12.5f, paint)
                        drawLine(5.5f, 9f, 12.5f, 9f, paint)
                    }
                    GutterIcon.Clipboard -> {
                        box.set(4.2f, 4.2f, 13.8f, 15.2f)
                        drawRoundRect(box, 1.8f, 1.8f, paint)
                        box.set(6.6f, 2.6f, 11.4f, 5.2f)
                        drawRoundRect(box, 1.0f, 1.0f, paint)
                        drawLine(6.5f, 8.5f, 11.5f, 8.5f, paint)
                        drawLine(6.5f, 11.5f, 10.2f, 11.5f, paint)
                    }
                }
            }
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Required by Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
