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
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import ly.anoma.hex.R
import ly.anoma.hex.ai.AiTextBarView
import ly.anoma.hex.ai.TextAiAction
import ly.anoma.hex.productivity.ClipboardStore
import ly.anoma.hex.productivity.EditPadView
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.typing.EmojiPrediction
import ly.anoma.hex.typing.Suggestion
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
    val aiBarOpen get() = aiTextBar.visibility == VISIBLE

    private enum class GutterIcon { Flip, Expand, EditPad, Clipboard }

    private val editPadListener = object : EditPadView.Listener {
        override fun onMoveCursor(dx: Int, dy: Int, selecting: Boolean) = ime.engine.moveCursor(dx, dy, selecting)
        override fun onSelectAll() = ime.engine.editSelectAll()
        override fun onCut() = ime.engine.editCut()
        override fun onCopy() = ime.engine.editCopy()
        override fun onPaste() = ime.engine.editPaste()
        override fun onHome() = ime.engine.editHome()
        override fun onEnd() = ime.engine.editEnd()
        override fun onUndo() = ime.engine.editUndo()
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
        contentColumn.addView(mediaPanel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        contentColumn.addView(aiTextBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, aiTextBar.barHeight))
        contentColumn.addView(strip, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, strip.stripHeight))
        contentColumn.addView(keys, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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
            if (editPad.visibility == VISIBLE) closeEditPad() else openEditPad()
        }
        addGutterBtn(GutterIcon.Clipboard, R.string.keyboard_onehanded_clipboard) {
            openClipboard()
        }
        paintGutter()

        if (builtOneHandedMode == OneHandedMode.Left) {
            oneHandedRow.addView(contentColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 0.82f))
            oneHandedRow.addView(gutterView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 0.18f))
        } else {
            oneHandedRow.addView(gutterView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 0.18f))
            oneHandedRow.addView(contentColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 0.82f))
        }
    }

    private fun paintGutter() {
        val d = resources.displayMetrics.density
        val radius = 20f * d
        val fill = if (look.flat) ((look.active and 0x00FFFFFF) or 0x16000000) else look.key
        val pressedFill = if (look.flat) ((look.active and 0x00FFFFFF) or 0x33000000) else look.pressed
        for ((icon, btn) in gutterButtons) {
            btn.setImageDrawable(GutterGlyphDrawable(icon, look.active, d))
            btn.background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply {
                        cornerRadius = radius
                        setColor(pressedFill)
                        setStroke(maxOf(1, d.roundToInt()), look.panelEdge)
                    },
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply {
                        cornerRadius = radius
                        setColor(fill)
                        setStroke(maxOf(1, d.roundToInt()), look.panelEdge)
                    },
                )
            }
        }
    }

    private fun bindAiBar() {
        ime.textRewriteController.setOnStateChanged { state ->
            aiTextBar.render(state, ime.textRewriteController.liveTranslateMode)
            strip.update()
        }
        aiTextBar.onActionClick = ::runAiRewrite
        aiTextBar.onLiveTranslateToggle = {
            val next = ime.textRewriteController.cycleLiveTranslate()
            aiTextBar.render(ime.textRewriteController.state, next)
            strip.update()
        }
        aiTextBar.onUndoClick = {
            val snapshot = ime.textRewriteController.consumeUndo()
            if (snapshot != null) {
                ime.engine.undoAiTextReplacement(snapshot)
            }
        }
        aiTextBar.onCancelClick = {
            ime.textRewriteController.cancel()
        }
        aiTextBar.onRetryClick = {
            lastAiAction?.let(::runAiRewrite) ?: ime.textRewriteController.cancel()
        }
        aiTextBar.onCloseClick = {
            closeAiBar()
        }
    }

    private fun runAiRewrite(action: TextAiAction) {
        if (!ime.engine.allowCloudRewrite || !ime.preferences.hasApiKey()) return
        val target = ime.engine.extractAiTarget()
        if (target == null) {
            showNotice(context.getString(R.string.keyboard_ai_empty_target))
            return
        }
        lastAiAction = action
        ime.textRewriteController.rewrite(
            target = target,
            action = action,
            model = ime.preferences.aiModel,
            allowCloud = ime.engine.allowCloudRewrite && ime.preferences.hasApiKey(),
            secure = ime.engine.secure,
            styleProfile = if (ime.preferences.aiShareEditorContext) ime.learned.styleProfile() else "",
            onApply = { replacement, extracted ->
                ime.engine.applyAiTextReplacement(extracted, replacement).also { applied ->
                    if (!applied) showNotice(context.getString(R.string.keyboard_ai_modified_cancelled))
                }
            },
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyBackgroundBlur()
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
        menu.applyLook()
        editPad.applyLook(look)
        aiTextBar.applyLook(look)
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
        if (window != null) {
            val isFrosted = ime.feedback.theme.theme == KeyboardTheme.FrostedGlass
            val crossBlur = isFrosted && blurPx > 0 &&
                (context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled == true)
            runCatching { window.setBackgroundBlurRadius(if (crossBlur) blurPx else 0) }
        }
    }

    private fun loadTransparentImageIfNeeded() {
        val themeSettings = ime.feedback.theme
        if (themeSettings.theme != KeyboardTheme.Transparent) return
        val path = themeSettings.image ?: return
        if (KeyboardLook.cachedBitmap(path) != null) return
        val expectedSignature = themeSignature
        KeyboardLook.loadBitmapAsync(context, path) { bmp ->
            if (bmp == null || !isAttachedToWindow) return@loadBitmapAsync
            if (themeSignature != expectedSignature) return@loadBitmapAsync
            if (ime.feedback.theme.theme != KeyboardTheme.Transparent || ime.feedback.theme.image != path) return@loadBitmapAsync
            look.copyFrom(look.withBitmap(bmp))
            backgroundLayer.background = look.background
            applyBackgroundBlur()
            ime.updateChrome(look)
        }
    }

    override fun showPage(page: KeyboardPage) = keys.showPage(page)
    override fun suggestions(slots: List<Suggestion>) = strip.suggestions(slots)
    override fun emojiPrediction(prediction: EmojiPrediction?) = strip.emojiPrediction(prediction)

    fun showNotice(text: String) = strip.showNotice(text)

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
        if (strip.recording || !ime.engine.allowCloudRewrite || !ime.preferences.hasApiKey()) return
        OpenCodeGoRewriter.shared(context.applicationContext).warmUpConnection()
        closeMenu()
        closeEmoji()
        closeEditPad()
        aiTextBar.render(ime.textRewriteController.state, ime.textRewriteController.liveTranslateMode)
        aiTextBar.visibility = VISIBLE
        strip.update()
    }

    fun closeAiBar() {
        ime.textRewriteController.cancel()
        if (aiTextBar.visibility == VISIBLE) {
            aiTextBar.visibility = GONE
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
    }

    fun closeEditPad() {
        editPad.cancelGestures()
        if (editPad.visibility != VISIBLE) return
        editPad.visibility = GONE
        editPad.resetSelectionMode()
        keys.visibility = VISIBLE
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
        if (menu.visibility == VISIBLE) menu.back()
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
        strip.status(phase, hint, menu.visibility == VISIBLE)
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
            canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.scale(s, s)
            paint.strokeWidth = 1.65f
            when (icon) {
                GutterIcon.Flip -> {
                    canvas.drawLine(3.5f, 6f, 14.5f, 6f, paint)
                    canvas.drawLine(12f, 3.5f, 14.5f, 6f, paint)
                    canvas.drawLine(12f, 8.5f, 14.5f, 6f, paint)
                    canvas.drawLine(14.5f, 12f, 3.5f, 12f, paint)
                    canvas.drawLine(6f, 9.5f, 3.5f, 12f, paint)
                    canvas.drawLine(6f, 14.5f, 3.5f, 12f, paint)
                }
                GutterIcon.Expand -> {
                    canvas.drawLine(3.5f, 3.5f, 7.5f, 7.5f, paint)
                    canvas.drawLine(3.5f, 3.5f, 7f, 3.5f, paint)
                    canvas.drawLine(3.5f, 3.5f, 3.5f, 7f, paint)
                    canvas.drawLine(14.5f, 14.5f, 10.5f, 10.5f, paint)
                    canvas.drawLine(14.5f, 14.5f, 11f, 14.5f, paint)
                    canvas.drawLine(14.5f, 14.5f, 14.5f, 11f, paint)
                }
                GutterIcon.EditPad -> {
                    box.set(3.2f, 3.2f, 14.8f, 14.8f)
                    canvas.drawRoundRect(box, 2.4f, 2.4f, paint)
                    canvas.drawLine(9f, 5.5f, 9f, 12.5f, paint)
                    canvas.drawLine(5.5f, 9f, 12.5f, 9f, paint)
                }
                GutterIcon.Clipboard -> {
                    box.set(4.2f, 4.2f, 13.8f, 15.2f)
                    canvas.drawRoundRect(box, 1.8f, 1.8f, paint)
                    box.set(6.6f, 2.6f, 11.4f, 5.2f)
                    canvas.drawRoundRect(box, 1.0f, 1.0f, paint)
                    canvas.drawLine(6.5f, 8.5f, 11.5f, 8.5f, paint)
                    canvas.drawLine(6.5f, 11.5f, 10.2f, 11.5f, paint)
                }
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Required by Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
