package ly.anoma.hex.keyboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.withTranslation
import androidx.core.view.isNotEmpty
import ly.anoma.hex.R
import ly.anoma.hex.labelRes
import ly.anoma.hex.speech.AiPreset
import ly.anoma.hex.speech.DictationLanguage
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/** Stays inside the IME window; opening a choice never changes the active editor. */
internal class SpeechMenu(
    context: Context,
    private val ime: HexKeyboard,
    private val look: KeyboardLook,
    private val title: (String) -> Unit,
    private val close: () -> Unit,
    private val onOpenAiBar: () -> Unit = {},
    private val onOpenEditPad: () -> Unit = {},
    private val onOpenClipboard: () -> Unit = {},
) : ScrollView(context) {
    private enum class Page(val title: Int) {
        Home(R.string.keyboard_menu),
        Language(R.string.keyboard_menu_language),
        NextDictation(R.string.keyboard_menu_next_dictation),
        Feedback(R.string.keyboard_menu_feedback),
        Accents(R.string.keyboard_menu_accents),
        AiPreset(R.string.keyboard_menu_ai_preset),
    }

    private enum class MenuIcon {
        Ai, Preset, Language, Translate, Feedback, EditPad, Clipboard, NextIme
    }

    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var page = Page.Home
    private var lastAccents: Pair<List<String>, (String) -> Unit>? = null
    private val prefs get() = ime.preferences

    init {
        addView(body)
        isFillViewport = true
    }

    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private val fit = look.fit(context)
    private fun s(id: Int) = context.getString(id)
    private fun more(value: String) = context.getString(R.string.keyboard_menu_more_value, value)
    private fun onOff(on: Boolean) = s(if (on) R.string.keyboard_on else R.string.keyboard_off)
    private val chosen get() = s(R.string.keyboard_menu_chosen)

    fun home() = show(Page.Home)
    fun language() = show(Page.Language)
    fun accents(values: List<String>, pick: (String) -> Unit) {
        page = Page.Accents
        lastAccents = values to pick
        title(s(page.title))
        body.removeAllViews()
        scrollTo(0, 0)
        values.forEach { v -> row(v, "") { pick(v) } }
    }

    fun back() {
        if (page == Page.Home) close() else home()
    }

    fun applyLook() {
        if (visibility != VISIBLE) return
        val acc = lastAccents
        if (page == Page.Accents && acc != null) {
            accents(acc.first, acc.second)
        } else {
            show(page, resetScroll = false)
        }
    }

    private fun show(next: Page, resetScroll: Boolean = true) {
        page = next
        if (next != Page.Accents) lastAccents = null
        title(s(next.title))
        body.removeAllViews()
        if (resetScroll) scrollTo(0, 0)
        when (next) {
            Page.Home -> {
                sectionHeader(s(R.string.keyboard_menu_section_dictation))
                if (prefs.hasApiKey()) {
                    row(s(R.string.keyboard_menu_ai_structuring), onOff(prefs.aiRewrite), MenuIcon.Ai) {
                        prefs.aiRewrite = !prefs.aiRewrite
                        if (prefs.aiRewrite) OpenCodeGoRewriter.shared(ime).resetCircuit()
                        show(Page.Home, resetScroll = false)
                    }
                    if (prefs.aiRewrite) {
                        row(s(R.string.keyboard_menu_ai_preset), more(s(prefs.aiPreset.labelRes())), MenuIcon.Preset) {
                            show(Page.AiPreset)
                        }
                    }
                }
                if (ime.engine.allowCloudRewrite) {
                    row(s(R.string.keyboard_menu_ai_bar), "", MenuIcon.Ai) {
                        close()
                        onOpenAiBar()
                    }
                }
                row(
                    s(R.string.keyboard_menu_language),
                    more(prefs.language?.label ?: s(R.string.keyboard_menu_automatic)),
                    MenuIcon.Language,
                ) { show(Page.Language) }
                if (prefs.translation && prefs.spoken == DictationLanguage.Spanish) {
                    row(
                        s(R.string.keyboard_menu_next_dictation),
                        more(s(if (ime.nextEnglish != false) R.string.keyboard_paste_english else R.string.keyboard_paste_spoken)),
                        MenuIcon.Translate,
                    ) { show(Page.NextDictation) }
                }
                row(s(R.string.keyboard_menu_translate), onOff(prefs.translation), MenuIcon.Translate) {
                    prefs.translation = !prefs.translation
                    ime.nextEnglish = null
                    show(Page.Home, resetScroll = false)
                }
                sectionHeader(s(R.string.keyboard_menu_section_keyboard))
                row(s(R.string.keyboard_menu_edit_pad), "", MenuIcon.EditPad) {
                    close()
                    onOpenEditPad()
                }
                row(s(R.string.keyboard_menu_clipboard), "", MenuIcon.Clipboard) {
                    close()
                    onOpenClipboard()
                }
                row(s(R.string.keyboard_menu_feedback), s(R.string.keyboard_menu_arrow), MenuIcon.Feedback) {
                    show(Page.Feedback)
                }
                // The system's own switcher sits in the navigation bar; this reaches the next keyboard without it.
                row(s(R.string.keyboard_next), "", MenuIcon.NextIme) { close(); ime.nextIme() }
            }
            Page.Feedback -> {
                val f = ime.feedback
                row(s(R.string.keyboard_menu_popups), onOff(f.popups)) { f.popups = !f.popups; show(next, resetScroll = false) }
                row(s(R.string.keyboard_menu_haptics), onOff(f.haptics)) { f.haptics = !f.haptics; show(next, resetScroll = false) }
            }
            Page.Language -> (listOf(null) + DictationLanguage.entries).forEach { value ->
                row(value?.label ?: s(R.string.keyboard_menu_automatic), if (prefs.language == value) chosen else "") {
                    prefs.language = value
                    ime.nextEnglish = null
                    close()
                }
            }
            Page.NextDictation -> listOf(true, false).forEach { english ->
                row(
                    s(if (english) R.string.keyboard_paste_english else R.string.keyboard_paste_spoken),
                    if ((ime.nextEnglish ?: true) == english) chosen else "",
                ) {
                    ime.nextEnglish = english
                    close()
                }
            }
            Page.AiPreset -> AiPreset.entries.forEach { value ->
                row(s(value.labelRes()), if (prefs.aiPreset == value) chosen else "") {
                    prefs.aiPreset = value
                    close()
                }
            }
            Page.Accents -> Unit
        }
    }

    private fun sectionHeader(label: String) {
        if (body.isNotEmpty()) {
            body.addView(
                View(context).apply { setBackgroundColor(look.rule) },
                LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply {
                    marginStart = dp(16)
                    marginEnd = dp(16)
                    topMargin = dp(4)
                },
            )
        }
        val tv = TextView(context).apply {
            text = label
            textSize = 11.5f * fit.glyph
            useInter(600)
            includeFontPadding = false
            letterSpacing = 0.04f
            setTextColor(look.quiet)
            setPadding(dp(16), dp(8), dp(16), dp(2))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            look.shadowed(this)
        }
        body.addView(tv)
    }

    private fun row(label: String, value: String, icon: MenuIcon? = null, click: () -> Unit) {
        val line = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            minimumHeight = dp(maxOf(KeyboardHeight.MIN_TOUCH_DP, 42f * fit.key).roundToInt())
            isFocusable = true
            contentDescription = if (value.isEmpty()) label else label + ", " + value.trimEnd(' ', '›')
            setOnClickListener { click() }
        }
        if (icon != null) {
            val size = (18f * fit.glyph * resources.displayMetrics.density).roundToInt()
            val iv = ImageView(context).apply {
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                if (icon == MenuIcon.NextIme) {
                    setImageResource(R.drawable.ic_action_next)
                    imageTintList = ColorStateList.valueOf(look.quiet)
                } else {
                    setImageDrawable(MenuGlyphDrawable(icon, look.quiet, resources.displayMetrics.density))
                }
            }
            line.addView(iv, LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) })
        }
        fun text(s: String, weight: Int, color: Int) = TextView(context).apply {
            text = s
            textSize = 15f * fit.glyph
            useInter(weight)
            includeFontPadding = false
            setTextColor(color)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            look.shadowed(this)
        }
        line.addView(text(label, if (look.flat) 400 else 500, look.active), LinearLayout.LayoutParams(0, -2, 1f))
        val valueColor = if (value == chosen) look.accent else look.quiet
        line.addView(text(value, 450, valueColor))
        body.addView(line)
    }

    /** Crisp 18dp-box thin-stroke icons matching Hex's minimal 1.7dp stroke weight. */
    private class MenuGlyphDrawable(
        private val icon: MenuIcon,
        color: Int,
        private val density: Float,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.55f * density
        }
        private val box = RectF()

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val s = minOf(w, h) / 18f
            canvas.withTranslation(bounds.left.toFloat(), bounds.top.toFloat()) {
                scale(s, s)
                paint.strokeWidth = 1.55f
                when (icon) {
                    MenuIcon.Ai -> {
                        drawLine(9f, 2.5f, 9f, 15.5f, paint)
                        drawLine(2.5f, 9f, 15.5f, 9f, paint)
                        drawLine(4.8f, 4.8f, 13.2f, 13.2f, paint)
                        drawLine(13.2f, 4.8f, 4.8f, 13.2f, paint)
                    }
                    MenuIcon.Preset -> {
                        drawLine(3.5f, 6f, 14.5f, 6f, paint)
                        drawLine(3.5f, 12f, 14.5f, 12f, paint)
                        drawCircle(6.5f, 6f, 1.8f, paint)
                        drawCircle(11.5f, 12f, 1.8f, paint)
                    }
                    MenuIcon.Language -> {
                        drawCircle(9f, 9f, 6.2f, paint)
                        box.set(6.2f, 2.8f, 11.8f, 15.2f)
                        drawOval(box, paint)
                        drawLine(3f, 9f, 15f, 9f, paint)
                    }
                    MenuIcon.Translate -> {
                        drawLine(3.5f, 6f, 13.5f, 6f, paint)
                        drawLine(11f, 3.5f, 13.5f, 6f, paint)
                        drawLine(11f, 8.5f, 13.5f, 6f, paint)
                        drawLine(14.5f, 12f, 4.5f, 12f, paint)
                        drawLine(7f, 9.5f, 4.5f, 12f, paint)
                        drawLine(7f, 14.5f, 4.5f, 12f, paint)
                    }
                    MenuIcon.Feedback -> {
                        box.set(3.5f, 5f, 14.5f, 13f)
                        drawRoundRect(box, 2.2f, 2.2f, paint)
                        drawLine(6.5f, 9f, 11.5f, 9f, paint)
                    }
                    MenuIcon.EditPad -> {
                        box.set(3.2f, 3.2f, 14.8f, 14.8f)
                        drawRoundRect(box, 2.4f, 2.4f, paint)
                        drawLine(9f, 5.5f, 9f, 12.5f, paint)
                        drawLine(5.5f, 9f, 12.5f, 9f, paint)
                    }
                    MenuIcon.Clipboard -> {
                        box.set(4.2f, 4.2f, 13.8f, 15.2f)
                        drawRoundRect(box, 1.8f, 1.8f, paint)
                        box.set(6.6f, 2.6f, 11.4f, 5.2f)
                        drawRoundRect(box, 1.0f, 1.0f, paint)
                        drawLine(6.5f, 8.5f, 11.5f, 8.5f, paint)
                        drawLine(6.5f, 11.5f, 10.2f, 11.5f, paint)
                    }
                    MenuIcon.NextIme -> Unit
                }
            }
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Required by Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
