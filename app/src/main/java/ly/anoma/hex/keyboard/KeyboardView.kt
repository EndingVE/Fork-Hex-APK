package ly.anoma.hex.keyboard

import android.content.Context
import android.graphics.RenderEffect
import android.graphics.Shader
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import ly.anoma.hex.R
import ly.anoma.hex.media.GifCache
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.typing.EmojiPrediction
import ly.anoma.hex.typing.Suggestion

/** The keyboard's root view: a dedicated background layer (with optional blur) behind the strip, keys,
 * media panel, and Hex menu. */
internal class KeyboardView(context: Context, private val ime: HexKeyboard) : FrameLayout(context), KeyboardSurface {
    /** The look this view was built with; updated in place when structure/height stay unchanged. */
    var themeSignature = ime.feedback.theme.signature
        private set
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
    private val contentColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    private val feedback = LetterFeedback(this, look)
    private val mediaPanel = MediaPanelView(context, ime, this, look).apply { visibility = GONE }
    private val strip = StripView(context, ime, this, look)
    private val keys = KeyPlaneView(context, ime, this, feedback, look)
    private val menu: SpeechMenu
    var mediaOpen = false
        private set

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
            contentColumn.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        contentColumn.addView(mediaPanel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        contentColumn.addView(strip, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, strip.stripHeight))
        contentColumn.addView(keys, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        menu = SpeechMenu(context, ime, look, strip::title, ::closeMenu).apply { visibility = GONE }
        contentColumn.addView(menu, LinearLayout.LayoutParams(-1, keys.menuHeight))
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        status(SpeechPhase.Idle, context.getString(R.string.keyboard_hint_hold))
        loadTransparentImageIfNeeded()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyBackgroundBlur()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        measureChildWithMargins(contentColumn, widthMeasureSpec, 0, heightMeasureSpec, 0)
        val lp = contentColumn.layoutParams as MarginLayoutParams
        val w = resolveSize(
            contentColumn.measuredWidth + paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
            widthMeasureSpec,
        )
        val h = resolveSize(
            contentColumn.measuredHeight + paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin,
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

    fun applyLookInPlace(nextLook: KeyboardLook, nextSignature: String) {
        look.copyFrom(nextLook)
        themeSignature = nextSignature
        backgroundLayer.background = look.background
        applyBackgroundBlur()
        strip.applyLook()
        keys.applyLook()
        menu.applyLook()
        mediaPanel.applyLook(look)
        loadTransparentImageIfNeeded()
    }

    private fun applyBackgroundBlur() {
        val r = look.blurRadiusDp * resources.displayMetrics.density
        if (r > 0f && backgroundLayer.isHardwareAccelerated) {
            backgroundLayer.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
        } else {
            backgroundLayer.setRenderEffect(null)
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

    /** Media panel (Emojis & GIFs) replaces the strip and keys, or collapses for inline search. */
    fun openEmoji() {
        if (strip.recording) return
        closeMenu()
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
        GifCache.purgeShareFiles(context.cacheDir)
    }

    fun openMenu() {
        if (strip.recording) return
        closeEmoji()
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
    }

    /** The editor went away: the next one starts on the letters. */
    fun reset() {
        closeMenu()
        closeEmoji()
    }

    fun destroy() {
        mediaPanel.destroy()
    }
}
