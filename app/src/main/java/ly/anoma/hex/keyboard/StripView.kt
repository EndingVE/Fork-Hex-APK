package ly.anoma.hex.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import ly.anoma.hex.R
import ly.anoma.hex.ai.LiveTranslateMode
import ly.anoma.hex.emoji.EmojiFontStore
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.typing.EmojiPrediction
import ly.anoma.hex.typing.Suggestion
import ly.anoma.hex.useInter
import kotlin.math.hypot
import kotlin.math.roundToInt

/** The strip above the keys, with the Hex mark at its trailing end where Gboard has its mic.
 * Idle it shows three suggestions (the likeliest, or the autocorrection in a small chip, in the
 * middle) or a hint and the Hex menu button. Dictating, the mark becomes ✓ and the strip becomes
 * the recording bar: the dot waveform's well grows out of it, with ✕ beside ✓. */
internal class StripView(context: Context, private val ime: HexKeyboard, private val host: KeyboardView,
                         private val look: KeyboardLook) : FrameLayout(context) {
    /** A view that fades while pressed: the flat themes' pressed state, with no box to darken. */
    private inner class FadeFrame(private val fades: Boolean = true) : FrameLayout(context) {
        var onPress: ((Boolean) -> Unit)? = null
        override fun performClick(): Boolean = super.performClick()
        override fun setPressed(pressed: Boolean) {
            val changed = pressed != isPressed
            super.setPressed(pressed)
            if (changed) onPress?.invoke(pressed)
            if (look.flat && fades && changed) animate().alpha(if (pressed) 0.55f else 1f).setDuration(if (pressed) 100L else 150L).start()
        }
    }
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private fun px(value: Float) = (value * density).roundToInt()
    private fun color(id: Int) = context.getColor(id)
    private val ink get() = look.letter
    private val quiet get() = look.quiet
    private val key get() = look.key
    private val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    /** The height setting: the strip and what sits in it scale by [HeightFit.strip] (never under a 40 dp touch target), glyphs by its square root; widths stay. */
    private val fit = look.fit(context)
    private val glyphScale = fit.stripGlyph
    val stripHeight = px((if (landscape) KeyboardMetrics.STRIP_LANDSCAPE else KeyboardMetrics.STRIP) * fit.strip)
    private val centre = px((if (landscape) KeyboardMetrics.STRIP_CENTER_LANDSCAPE else KeyboardMetrics.STRIP_CENTER) * fit.strip)
    private val side = px(KeyboardMetrics.SIDE)
    private val hexWidth = px(KeyboardMetrics.HEX_KEY)
    private val pill = px(KeyboardMetrics.PILL * fit.strip)
    private val cancelWidth = dp(40)

    private val idleRow = LinearLayout(context)
    private val leftSlot = FrameLayout(context)
    private val statusText = TextView(context)
    private val otpPill = TextView(context)
    private val actionChip = TextView(context)
    private val postDictationScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        visibility = GONE
    }
    private val postDictationRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val slotRow = LinearLayout(context)
    private val slotViews = List(3) { FadeFrame() }
    private val fixLines = List(3) { View(context) }
    private val words = List(3) { TextView(context) }
    private val dividers = List(2) { View(context) }
    private var offered = arrayOfNulls<String>(3)
    private var offeredKinds = arrayOfNulls<Suggestion.Kind>(3)
    private var pendingUndoChip: UndoChip? = null
    private var gestureBanner: String? = null
    private var emojiPrediction: EmojiPrediction? = null
    private val emojiHintView = FadeFrame()
    private val emojiHintText = TextView(context)
    private val liveTranslateChip = TextView(context)
    private val aiKey = FadeFrame()
    private val aiKeyText = TextView(context)
    private var activeNotice: String? = null
    private val clearNotice = Runnable { activeNotice = null; update() }
    private val menuKey = TextView(context)
    private val menuDotsKey = FadeFrame()
    private val menuDotsIcon = icon(R.drawable.ic_menu_dots)

    private val well = FrameLayout(context)
    private val scope = DotScopeView(context, look)
    private val recordingWarning = TextView(context)
    private var recordingWarningText: String? = null
    private val clearRecordingWarning = Runnable {
        recordingWarningText = null
        recordingWarning.visibility = GONE
    }
    private val cancelKey = FadeFrame()
    private val cancelIcon = icon(R.drawable.ic_cancel)
    private val hexKey = FadeFrame(fades = !look.flat)
    private val hexFace = View(context)
    private val mark = GlyphImage(context, look.shadow)
    private val check = GlyphImage(context, look.shadow)
    private val spinner = ProgressBar(context, null, 0, android.R.style.Widget_Material_ProgressBar_Small)

    // The flat themes' dictation: one motion model drives the mic, the ring and the check on the key,
    // the wave in the well and the strip's cross-fade; a Choreographer loop runs only while it moves.
    private var motion = DictationMotion(reduced = !ValueAnimator.areAnimatorsEnabled())
    private val glyph = HexGlyphView(context, look) { motion }
    private val waveView = WaveView(context, look) { motion }
    private val busy = TextView(context)
    private val revealClip = Rect()
    private var lastFrame = 0L
    private var running = false
    private var waveWasDrawn = false
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val dt = if (lastFrame == 0L) 16.667f else ((frameTimeNanos - lastFrame) / 1_000_000f).coerceIn(0f, 100f)
            lastFrame = frameTimeNanos
            val more = motion.advance(dt)
            applyMotion()
            if (more) Choreographer.getInstance().postFrameCallback(this) else { running = false; lastFrame = 0L }
        }
    }

    private var idle = true
    private var reveal: ValueAnimator? = null
    var hint = context.getString(R.string.keyboard_hint_hold)
        private set
    /** The Hex menu replaces the keys. */
    var choosing = false
    val recording get() = !idle

    // The Hex key: a tap dictates (✓ then finishes), a still hold of 350 ms is push to talk, and
    // a slide of 10 dp opens the menu, as on iPhone. It stays mounted while it turns into ✓, so
    // a hold's own finger-up finishes the dictation it started.
    private var held = false
    private var tracking = false
    private var originX = 0f
    private var originY = 0f
    private val slide = 10 * density
    private val hold = Runnable { if (tracking) held = ime.beginSpeech() }

    init {
        // Everything centres on the line Gboard's toolbar icons sit on, a little above the middle.
        setPadding(0, 0, 0, (stripHeight - 2 * centre).coerceAtLeast(0))
        clipChildren = false

        statusText.apply {
            useInter(500); setTextColor(quiet); textSize = 14f * glyphScale; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; look.shadowed(this)
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), 0, dp(4), 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener { if (choosing) host.backInMenu() }
        }
        otpPill.apply {
            useInter(600); textSize = 12.5f * glyphScale; includeFontPadding = false
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isFocusable = true
            visibility = GONE
            paintOtpPill()
            setOnClickListener {
                val otp = ime.clipboardStore.activeOtp()
                if (otp != null && !ime.isClipboardRestricted) {
                    ime.engine.commitMediaText(otp.code)
                    ime.clipboardStore.dismissOtp()
                }
                update()
            }
        }
        actionChip.apply {
            useInter(600); textSize = 12.5f * glyphScale; includeFontPadding = false
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            setPadding(dp(11), dp(4), dp(11), dp(4))
            isFocusable = true
            visibility = GONE
            paintActionChip()
        }
        buildPostDictationBar()
        leftSlot.addView(statusText, LayoutParams(-1, -1))
        val stripChipTouchH = minOf(dp(40), (2 * centre).coerceAtLeast(dp(38)))
        leftSlot.addView(
            otpPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, stripChipTouchH, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = dp(8)
                marginEnd = dp(4)
            },
        )
        leftSlot.addView(
            actionChip,
            LayoutParams(LayoutParams.WRAP_CONTENT, stripChipTouchH, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = dp(8)
                marginEnd = dp(4)
            },
        )
        postDictationScroll.addView(postDictationRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        leftSlot.addView(postDictationScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        idleRow.addView(leftSlot, LinearLayout.LayoutParams(0, -1, 1f))
        for (i in 0..2) {
            if (i > 0) slotRow.addView(dividers[i - 1].apply { setBackgroundColor(look.rule); visibility = if (look.flat) GONE else VISIBLE },
                LinearLayout.LayoutParams(maxOf(1, dp(1) / 2 + 1), px(20f * fit.strip)).apply { gravity = Gravity.CENTER_VERTICAL })
            words[i].apply {
                useInter(if (look.flat) 350 else 450); gravity = Gravity.CENTER; setTextColor(ink); textSize = 16f * glyphScale; look.shadowed(this)
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
                setPadding(dp(10), 0, dp(10), 0); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            slotViews[i].apply {
                isFocusable = true
                setOnClickListener { offered[i]?.let(ime.engine::pickSuggestion) }
                setOnLongClickListener {
                    val word = offered[i] ?: return@setOnLongClickListener false
                    if (offeredKinds[i] == Suggestion.Kind.Typed) return@setOnLongClickListener false
                    if (!ime.engine.canLearnPersonal || ime.editorIncognito) return@setOnLongClickListener false
                    val lang = ime.layoutLanguage.layoutCode
                    ime.learned.demoteWord(lang, word, penalty = 5)
                    showNotice(context.getString(R.string.strip_word_forgotten, word))
                    true
                }
                addView(words[i], LayoutParams(LayoutParams.WRAP_CONTENT, px(30f * fit.strip), Gravity.CENTER))
                // The flat themes mark the autocorrection with a thin accent line, not a chip.
                addView(fixLines[i].apply { setBackgroundColor(look.accent); visibility = GONE },
                    LayoutParams(dp(18), maxOf(1, dp(2)), Gravity.CENTER).apply { topMargin = px(15f * fit.strip) })
            }
            slotRow.addView(slotViews[i], LinearLayout.LayoutParams(0, -1, 1f))
        }
        idleRow.addView(slotRow, LinearLayout.LayoutParams(0, -1, 1f))
        emojiHintText.apply {
            textSize = 20f * glyphScale
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        applyEmojiTypeface()
        emojiHintView.apply {
            isFocusable = true
            visibility = GONE
            setOnClickListener { emojiPrediction?.emoji?.let(ime.engine::pickEmoji) }
            setOnLongClickListener {
                val alts = emojiPrediction?.alternatives.orEmpty()
                if (alts.isEmpty()) return@setOnLongClickListener false
                host.openAccents(alts)
                true
            }
            addView(emojiHintText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        idleRow.addView(emojiHintView, LinearLayout.LayoutParams(dp(40), -1))
        liveTranslateChip.apply {
            useInter(600); textSize = 11.5f * glyphScale; includeFontPadding = false
            maxLines = 1; gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isFocusable = true
            visibility = GONE
            paintLiveChip()
            setOnClickListener { host.runLiveTranslate() }
        }
        idleRow.addView(
            liveTranslateChip,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, stripChipTouchH).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = dp(2)
            },
        )
        aiKeyText.apply {
            text = "✦"
            useInter(600)
            textSize = 15.5f * glyphScale
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(ink)
            look.shadowed(this)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        aiKey.apply {
            contentDescription = context.getString(R.string.keyboard_ai_trigger)
            isFocusable = true
            visibility = GONE
            setOnClickListener { host.toggleAiBar() }
            addView(aiKeyText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        idleRow.addView(aiKey, LinearLayout.LayoutParams(dp(40), -1))
        menuKey.apply {
            useInter(550); gravity = Gravity.CENTER; textSize = 14f * glyphScale; setTextColor(ink); look.shadowed(this)
            setOnClickListener { if (choosing) host.closeMenu() else host.openMenu() }
            setPadding(dp(8), 0, dp(8), 0); isFocusable = true; minimumWidth = dp(40)
        }
        idleRow.addView(menuKey, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, -1))
        menuDotsKey.apply {
            contentDescription = context.getString(R.string.keyboard_menu); isFocusable = true
            setOnClickListener { host.openMenu() }
            addView(menuDotsIcon, LayoutParams(px(20f * glyphScale), px(20f * glyphScale), Gravity.CENTER))
        }
        idleRow.addView(menuDotsKey, LinearLayout.LayoutParams(dp(40), -1))
        addView(idleRow, LayoutParams(-1, -1).apply { marginStart = side; marginEnd = side + hexWidth })

        if (!look.flat) well.background = shape(look.well, pill / 2f)
        well.clipToOutline = true
        if (look.flat) {
            well.addView(waveView, LayoutParams(-1, -1).apply { marginStart = dp(14); marginEnd = dp(14) })
            busy.apply {
                useInter(500); setTextColor(quiet); textSize = 14f * glyphScale; maxLines = 1; gravity = Gravity.CENTER; alpha = 0f
                text = context.getString(R.string.keyboard_transcribing_progress); look.shadowed(this)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            well.addView(busy, LayoutParams(-1, -1))
        } else well.addView(scope, LayoutParams(-1, -1).apply { marginStart = dp(10); marginEnd = dp(10) })
        recordingWarning.apply {
            useInter(600); textSize = 12f * glyphScale; includeFontPadding = false
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            setPadding(dp(10), dp(3), dp(10), dp(3))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = GONE
            paintRecordingWarning()
        }
        well.addView(
            recordingWarning,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        val wellStart = side + px(KeyboardMetrics.GAP / 2)
        addView(well, LayoutParams(-1, pill, Gravity.CENTER_VERTICAL).apply {
            marginStart = wellStart; marginEnd = side + hexWidth + cancelWidth - (cancelWidth - pill) / 2 + dp(6)
        })

        cancelKey.apply {
            contentDescription = context.getString(R.string.keyboard_cancel_dictation); isFocusable = true
            setOnClickListener { ime.cancelSpeech() }
            if (!look.flat) addView(View(context).apply { isDuplicateParentStateEnabled = true; background = pressable(look.modifier) },
                LayoutParams(pill, pill, Gravity.CENTER))
            addView(cancelIcon, LayoutParams(px(19f * glyphScale), px(19f * glyphScale), Gravity.CENTER))
        }
        addView(cancelKey, LayoutParams(cancelWidth, -1, Gravity.END).apply { marginEnd = side + hexWidth })

        hexKey.apply {
            isFocusable = true
            hexFace.isDuplicateParentStateEnabled = true
            addView(hexFace, LayoutParams(pill, pill, Gravity.CENTER))
            if (look.flat) {
                onPress = glyph::setPress
                addView(glyph, LayoutParams(pill, pill, Gravity.CENTER))
            } else {
                mark.setImageResource(R.drawable.hex_mark); mark.imageTintList = ColorStateList.valueOf(ink)
                addView(mark, LayoutParams(px(KeyboardMetrics.MARK * glyphScale), px(KeyboardMetrics.MARK * glyphScale), Gravity.CENTER))
                check.setImageResource(R.drawable.ic_check); check.imageTintList = ColorStateList.valueOf(ink)
                addView(check, LayoutParams(px(19f * glyphScale), px(19f * glyphScale), Gravity.CENTER))
                spinner.indeterminateTintList = ColorStateList.valueOf(ink)
                spinner.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(spinner, LayoutParams(px(18f * glyphScale), px(18f * glyphScale), Gravity.CENTER))
            }
            setOnClickListener { ime.toggleSpeech() }
            setOnTouchListener { v, e ->
                val handled = hexTouch(v, e)
                if (!handled && e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                handled
            }
        }
        addView(hexKey, LayoutParams(hexWidth, -1, Gravity.END).apply { marginEnd = side })
        showIdle(true)
    }

    private fun hexTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (idle) ime.prewarmSpeech()
                held = false; tracking = true; originX = e.x; originY = e.y; v.isPressed = true
                postDelayed(hold, 350)
            }
            MotionEvent.ACTION_MOVE -> if (!held && tracking && hypot(originX - e.x, originY - e.y) > slide) {
                removeCallbacks(hold); host.openMenu()
                tracking = false; v.isPressed = false
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold); v.isPressed = false
                if (held) ime.finishSpeech() else if (tracking) v.performClick()
                held = false; tracking = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold); if (held) ime.cancelSpeech()
                held = false; tracking = false; v.isPressed = false
            }
        }
        return true
    }

    /** The typing model's slots in its order. With what was typed among them they show as given: typed
     * in quotes on the left, then the fix (in a chip) or the likeliest word in the middle. Without it,
     * the likeliest word takes the middle, the next the left, as Gboard and iPhone place them. */
    fun suggestions(slots: List<Suggestion>) {
        if (slots.isNotEmpty() && activeNotice != null) {
            removeCallbacks(clearNotice)
            activeNotice = null
        }
        val capToTwo = ime.sensoryPrefs.oneHandedMode != OneHandedMode.Off ||
            ime.textRewriteController.liveTranslateMode != LiveTranslateMode.Off
        val limitedSlots = if (capToTwo) slots.take(2) else slots.take(3)
        val shown = arrayOfNulls<Suggestion>(3)
        if (capToTwo) {
            limitedSlots.forEachIndexed { i, slot -> shown[i] = slot }
        } else if (limitedSlots.any { it.kind == Suggestion.Kind.Typed }) {
            limitedSlots.forEachIndexed { i, slot -> shown[i] = slot }
        } else {
            shown[1] = limitedSlots.getOrNull(0)
            shown[0] = limitedSlots.getOrNull(1)
            shown[2] = limitedSlots.getOrNull(2)
        }
        offered = Array(3) { shown[it]?.text }
        offeredKinds = Array(3) { shown[it]?.kind }
        var chip = -1
        val needsWidth = capToTwo || shown.any { (it?.text?.length ?: 0) > 14 }
        for (i in 0..2) {
            val slot = shown[i]
            val s = slot?.text.orEmpty()
            val typed = slot?.kind == Suggestion.Kind.Typed
            val fix = slot?.kind == Suggestion.Kind.Fix
            if (fix) chip = i
            this.words[i].ellipsize = if (s.length > 14) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
            this.words[i].text = if (typed) context.getString(R.string.keyboard_literal, s) else s
            this.words[i].background = if (fix && !look.flat) fixChip() else null
            slotViews[i].visibility = if (capToTwo && i == 2) GONE else if (needsWidth && s.isEmpty()) GONE else VISIBLE
            // On the flat themes the middle word, the one a space or a tap puts in, is the active one.
            val activeSlot = if (capToTwo) i == 0 else i == 1
            this.words[i].setTextColor(if (look.flat && activeSlot && !typed) look.active else ink)
            fixLines[i].visibility = if (look.flat && fix) VISIBLE else GONE
            slotViews[i].contentDescription = when {
                s.isEmpty() -> null
                typed -> context.getString(R.string.keyboard_keep, s)
                fix -> context.getString(R.string.keyboard_correction, s)
                else -> context.getString(R.string.keyboard_suggest, s)
            }
            slotViews[i].isEnabled = s.isNotEmpty()
        }
        dividers[0].visibility = if (look.flat || chip == 0 || chip == 1) INVISIBLE else VISIBLE
        dividers[1].visibility = if (capToTwo || look.flat || chip == 1 || chip == 2) GONE else VISIBLE
        update()
    }

    fun undoChip(chip: UndoChip?) {
        pendingUndoChip = chip
        update()
    }

    fun showGestureBanner(text: String?) {
        if (gestureBanner == text) return
        gestureBanner = text
        update()
    }

    fun emojiPrediction(prediction: EmojiPrediction?) {
        emojiPrediction = prediction
        update()
    }

    fun showNotice(text: String) {
        removeCallbacks(clearNotice)
        activeNotice = text
        update()
        postDelayed(clearNotice, NOTICE_DURATION_MS)
    }

    fun showRecordingWarning(text: String) {
        if (!recording) {
            showNotice(text)
            return
        }
        removeCallbacks(clearRecordingWarning)
        recordingWarningText = text
        recordingWarning.text = text
        recordingWarning.visibility = VISIBLE
        postDelayed(clearRecordingWarning, RECORDING_WARNING_DURATION_MS)
    }

    fun applyLook() {
        statusText.setTextColor(quiet)
        look.shadowed(statusText)
        paintOtpPill()
        paintActionChip()
        paintLiveChip()
        paintRecordingWarning()
        buildPostDictationBar()
        applyEmojiTypeface()
        aiKeyText.setTextColor(if (host.aiBarOpen) look.accent else ink)
        look.shadowed(aiKeyText)
        for (i in 0..2) {
            val w = words[i]
            val typed = offered[i]?.let { w.text?.toString() == context.getString(R.string.keyboard_literal, it) } == true
            w.setTextColor(if (look.flat && i == 1 && !typed) look.active else ink)
            look.shadowed(w)
            fixLines[i].setBackgroundColor(look.accent)
            if (w.background != null && !look.flat) w.background = fixChip()
        }
        dividers.forEach { it.setBackgroundColor(look.rule) }
        menuKey.setTextColor(ink)
        look.shadowed(menuKey)
        menuDotsIcon.imageTintList = ColorStateList.valueOf(ink)
        cancelIcon.imageTintList = ColorStateList.valueOf(ink)
        busy.setTextColor(quiet)
        look.shadowed(busy)
        if (!look.flat) {
            well.background = shape(look.well, pill / 2f)
            mark.halo = look.shadow
            mark.imageTintList = ColorStateList.valueOf(ink)
            check.halo = look.shadow
            check.imageTintList = ColorStateList.valueOf(ink)
            spinner.indeterminateTintList = ColorStateList.valueOf(ink)
            scope.applyLook()
            hexFace.background = if (idle) pressable(android.graphics.Color.TRANSPARENT) else pressable(key)
        } else {
            waveView.applyLook()
            if (motion.wave > 0.002f) waveView.invalidate()
            glyph.invalidate()
        }
        menuDotsIcon.halo = look.shadow
        cancelIcon.halo = look.shadow
        update()
    }

    fun refreshEmojiPrefs() {
        applyEmojiTypeface()
    }

    private fun applyEmojiTypeface() {
        val pack = ime.emojiPrefs.selectedPack
        val cached = EmojiFontStore.cachedTypefaceFor(context, pack)
        emojiHintText.typeface = cached
        if (pack != ly.anoma.hex.emoji.EmojiPack.System && cached == null) {
            EmojiFontStore.loadTypefaceAsync(context, pack) { loaded ->
                if (ime.emojiPrefs.selectedPack == pack && emojiHintText.typeface !== loaded) {
                    emojiHintText.typeface = loaded
                    emojiHintText.invalidate()
                }
            }
        }
    }

    fun update() {
        val banner = if (idle && !choosing) gestureBanner else null
        val notice = if (idle && !choosing && banner == null) activeNotice else null
        val hasAnySlot = offered.any { it != null }
        val onlyNextSlots = hasAnySlot && offeredKinds.filterNotNull().all { it == Suggestion.Kind.Next }
        val undo = if (idle && !choosing && banner == null && notice == null) pendingUndoChip else null
        val rescue = if (idle && !choosing && banner == null && notice == null && undo == null) {
            ime.pendingDictationForRescue()
        } else {
            null
        }
        val postDictation = if (idle && !choosing && banner == null && notice == null && undo == null && rescue == null) {
            ime.activeLastDictation()?.takeIf { !hasAnySlot || onlyNextSlots }
        } else {
            null
        }
        val otp = if (idle && !choosing && banner == null && notice == null && undo == null && rescue == null &&
            postDictation == null && (!hasAnySlot || onlyNextSlots) && !ime.isClipboardRestricted
        ) {
            ime.clipboardStore.activeOtp()
        } else {
            null
        }

        val showSlots = (idle || look.flat) && !choosing && banner == null && notice == null &&
            undo == null && rescue == null && postDictation == null && otp == null && hasAnySlot
        slotRow.visibility = if (showSlots) VISIBLE else GONE

        val pred = if (idle && !choosing && banner == null && notice == null && postDictation == null && undo == null && rescue == null) {
            emojiPrediction
        } else {
            null
        }
        emojiHintView.visibility = if (pred != null) VISIBLE else GONE
        if (pred != null) {
            emojiHintText.text = pred.emoji
            emojiHintView.contentDescription = context.getString(R.string.keyboard_suggest, pred.emoji)
        }

        when {
            undo != null -> {
                actionChip.visibility = VISIBLE
                actionChip.text = if (undo.wordCount > 1) {
                    context.getString(R.string.strip_undo_words, undo.wordCount)
                } else {
                    context.getString(R.string.strip_undo_word)
                }
                actionChip.setOnClickListener { ime.engine.undoLast() }
            }
            rescue != null -> {
                actionChip.visibility = VISIBLE
                actionChip.text = context.getString(R.string.strip_reinsert_dictation)
                actionChip.setOnClickListener { ime.rescuePendingDictation() }
            }
            else -> {
                actionChip.visibility = GONE
                actionChip.setOnClickListener(null)
            }
        }

        postDictationScroll.visibility = if (postDictation != null) VISIBLE else GONE
        otpPill.visibility = if (otp != null) VISIBLE else GONE
        if (otp != null) {
            otpPill.text = context.getString(R.string.keyboard_otp_pill, otp.code)
        }

        val hasOverlayControl = undo != null || rescue != null || postDictation != null || otp != null
        val showHint = !hasOverlayControl && (banner != null || notice != null || (idle && !showSlots && FlatChrome.showIdleHint(look.flat, choosing)))
        when {
            banner != null -> statusText.text = banner
            notice != null -> statusText.text = notice
            !choosing -> statusText.text = hint
        }
        // Keep statusText INVISIBLE (rather than GONE) on flat idle or chips so menuDotsKey stays beside the mic.
        statusText.visibility = when {
            showHint -> VISIBLE
            hasOverlayControl || (idle && !showSlots && look.flat) -> INVISIBLE
            else -> GONE
        }
        leftSlot.visibility = if (showSlots) GONE else VISIBLE

        val showAi = idle && !choosing && banner == null && postDictation == null && ime.engine.allowCloudRewrite
        aiKey.visibility = if (showAi) VISIBLE else GONE
        aiKeyText.setTextColor(if (host.aiBarOpen) look.accent else ink)
        val liveMode = if (showAi && ime.preferences.hasApiKey()) ime.textRewriteController.liveTranslateMode else LiveTranslateMode.Off
        liveTranslateChip.visibility = if (liveMode != LiveTranslateMode.Off) VISIBLE else GONE
        if (liveMode != LiveTranslateMode.Off) {
            liveTranslateChip.text = liveMode.label
        }

        val useDots = look.flat && !choosing
        menuKey.visibility = if (useDots) GONE else VISIBLE
        menuDotsKey.visibility = if (useDots) VISIBLE else GONE
        menuKey.text = context.getString(when { choosing -> R.string.keyboard_menu_done; showSlots -> R.string.keyboard_menu_more; else -> R.string.keyboard_menu_open })
        menuKey.contentDescription = context.getString(if (choosing) R.string.keyboard_menu_done else R.string.keyboard_menu)
    }
    /** The menu opened: the hint line shows its page's title and goes back a page when tapped. */
    fun menuOpened() { statusText.isClickable = true }
    fun menuClosed() { statusText.isClickable = false; menuKey.text = context.getString(R.string.keyboard_menu_open); statusText.text = hint }
    fun title(text: String) { statusText.text = text }

    /** Shows [phase]'s strip. The caller has already closed the menu if dictation is running. */
    fun status(phase: SpeechPhase, hint: String, menuVisible: Boolean) {
        this.hint = hint
        val wasIdle = idleRow.visibility == VISIBLE
        idle = phase == SpeechPhase.Idle
        val processing = phase == SpeechPhase.Transcribing || phase == SpeechPhase.Structuring
        if (!menuVisible) { statusText.isClickable = false; menuKey.text = context.getString(R.string.keyboard_menu_open); statusText.text = hint }
        if (idle != wasIdle) showIdle(idle)
        if (look.flat) {
            busy.text = context.getString(if (phase == SpeechPhase.Structuring) R.string.keyboard_structuring_progress else R.string.keyboard_transcribing_progress)
            dictation(phase)
        } else {
            spinner.visibility = if (processing) VISIBLE else GONE
            check.visibility = if (!idle && !processing) VISIBLE else GONE
        }
        hexKey.contentDescription = context.getString(when {
            idle -> R.string.keyboard_hex
            phase == SpeechPhase.Structuring -> R.string.keyboard_structuring
            processing -> R.string.keyboard_transcribing
            else -> R.string.keyboard_finish_dictation
        })
        scope.contentDescription = context.getString(when {
            phase == SpeechPhase.Structuring -> R.string.keyboard_structuring
            processing -> R.string.keyboard_transcribing
            else -> R.string.keyboard_recording
        })
        if (idle || phase == SpeechPhase.Opening) scope.clear()
        if (idle && recordingWarningText != null) {
            removeCallbacks(clearRecordingWarning)
            recordingWarningText = null
            recordingWarning.visibility = GONE
        }
    }

    /** The flat themes: the motion model takes the phase and the loop starts if anything has to move. */
    private fun dictation(phase: SpeechPhase) {
        val reduced = !ValueAnimator.areAnimatorsEnabled()
        if (reduced != motion.reduced && motion.stage == DictationStage.Mic && !running) motion = DictationMotion(reduced)
        motion.phase(phase)
        kick()
    }

    /** The text was inserted: the key draws its check. */
    fun dictationDone() { if (look.flat) { motion.done(); kick() } }

    private fun kick() {
        if (!isAttachedToWindow) { applyMotion(); return }
        if (running) return
        running = true; lastFrame = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(frame); running = false; lastFrame = 0L
        removeCallbacks(hold); reveal?.cancel(); reveal = null
        removeCallbacks(clearNotice)
        removeCallbacks(clearRecordingWarning)
        super.onDetachedFromWindow()
    }

    /** Puts the model's numbers on the views: the strip cross-fades to the recording bar and back. */
    private fun applyMotion() {
        val strip = motion.strip.coerceIn(0f, 1.08f)
        val shown = strip.coerceIn(0f, 1f)
        idleRow.alpha = 1f - shown
        val idleVisibility = if (shown >= 0.99f) INVISIBLE else VISIBLE
        if (idleRow.visibility != idleVisibility) idleRow.visibility = idleVisibility
        // GONE only at the ends of the cross-fade; while it moves the fixed strip layout does not thrash.
        val cancelVisibility = if (shown <= 0.01f) GONE else VISIBLE
        if (cancelKey.visibility != cancelVisibility) cancelKey.visibility = cancelVisibility
        cancelIcon.alpha = shown
        val grow = if (motion.reduced) 1f else 0.78f + 0.22f * strip
        cancelIcon.scaleX = grow; cancelIcon.scaleY = grow
        busy.alpha = (shown - motion.wave.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        val waveActive = motion.wave > 0.002f && (!idle || running)
        if (waveActive || (waveWasDrawn && (running || motion.wave > 0.002f))) {
            waveWasDrawn = motion.wave > 0.002f
            waveView.invalidate()
        } else if (waveWasDrawn && motion.wave <= 0.002f) {
            waveWasDrawn = false
            waveView.invalidate()
        }
        glyph.invalidate()
    }
    /** Before [status]: this phase's hint and whether it is idle, so the caller can close the menu first. */
    fun prepare(phase: SpeechPhase, hint: String) { this.hint = hint; idle = phase == SpeechPhase.Idle }
    fun setLevel(value: Float) { if (look.flat) { motion.level(value); kick() } else scope.push(value) }

    /** Idle: suggestions and the Hex mark. Dictating: the mark is ✓ and the well grows leftwards out of it. */
    private fun showIdle(idle: Boolean) {
        reveal?.cancel(); reveal = null
        if (look.flat) { well.visibility = VISIBLE; hexFace.background = null; applyMotion(); return }
        idleRow.visibility = if (idle) VISIBLE else GONE
        well.visibility = if (idle) GONE else VISIBLE
        cancelKey.visibility = if (idle) GONE else VISIBLE
        mark.visibility = if (idle) VISIBLE else GONE
        hexFace.background = if (look.flat) null else if (idle) pressable(android.graphics.Color.TRANSPARENT) else pressable(key)
        well.clipBounds = null
        if (idle || !ValueAnimator.areAnimatorsEnabled()) return
        cancelKey.alpha = 0f
        reveal = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240; interpolator = KeyCap.DECELERATE
            addUpdateListener {
                val f = it.animatedValue as Float
                val w = well.width
                if (w > 0) {
                    revealClip.set((w * (1 - f)).roundToInt(), 0, w, well.height)
                    well.clipBounds = revealClip
                }
                cancelKey.alpha = f
            }
            start()
        }
    }

    fun cancelGestures() {
        removeCallbacks(hold)
        held = false; tracking = false
        hexKey.isPressed = false
    }

    private fun paintActionChip() {
        actionChip.setTextColor(look.active)
        look.shadowed(actionChip)
        val fill = if (look.flat) withAlpha(look.accent, 0x2E) else look.key
        val visualH = px(28f * fit.strip)
        val touchH = minOf(dp(40), (2 * centre).coerceAtLeast(dp(38)))
        val insetY = ((touchH - visualH) / 2).coerceAtLeast(0)
        actionChip.minHeight = dp(40)
        actionChip.background = InsetDrawable(
            GradientDrawable().apply {
                cornerRadius = px(14f * fit.strip).toFloat()
                setColor(fill)
                setStroke(maxOf(1, dp(1)), look.accent)
            },
            0,
            insetY,
            0,
            insetY,
        )
    }

    private fun buildPostDictationBar() {
        postDictationRow.removeAllViews()
        postDictationRow.setPadding(dp(6), 0, dp(2), 0)
        val visualH = px(27f * fit.strip)
        val touchH = minOf(dp(40), (2 * centre).coerceAtLeast(dp(38)))
        val insetY = ((touchH - visualH) / 2).coerceAtLeast(0)
        fun addBtn(labelRes: Int, accented: Boolean = false, onClick: () -> Unit) {
            val tv = TextView(context).apply {
                text = context.getString(labelRes)
                textSize = 12f * glyphScale
                useInter(if (accented) 600 else 500)
                includeFontPadding = false
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                minHeight = dp(40)
                setTextColor(if (accented) look.accent else look.active)
                look.shadowed(this)
                isFocusable = true
                background = InsetDrawable(
                    GradientDrawable().apply {
                        cornerRadius = px(13f * fit.strip).toFloat()
                        setColor(if (accented) withAlpha(look.accent, 0x26) else if (look.flat) withAlpha(look.active, 0x16) else look.key)
                        setStroke(maxOf(1, dp(1)), if (accented) look.accent else look.panelEdge)
                    },
                    0,
                    insetY,
                    0,
                    insetY,
                )
                setOnClickListener { onClick() }
            }
            postDictationRow.addView(
                tv,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, touchH).apply {
                    marginEnd = dp(5)
                },
            )
        }
        addBtn(R.string.strip_post_original) { host.runPostDictationOriginal() }
        addBtn(R.string.strip_post_formal) { host.runPostDictationFormal() }
        addBtn(R.string.strip_post_list) { host.runPostDictationList() }
        addBtn(R.string.strip_post_undo, accented = true) { host.runPostDictationUndo() }
        val dismissBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_cancel)
            imageTintList = ColorStateList.valueOf(look.quiet)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            minimumWidth = dp(40)
            minimumHeight = dp(40)
            isFocusable = true
            contentDescription = context.getString(R.string.strip_dismiss_post_dictation)
            background = pressable(android.graphics.Color.TRANSPARENT)
            setOnClickListener {
                ime.clearLastDictation()
                update()
            }
        }
        postDictationRow.addView(
            dismissBtn,
            LinearLayout.LayoutParams(dp(40), touchH),
        )
    }

    private fun paintOtpPill() {
        otpPill.setTextColor(look.active)
        look.shadowed(otpPill)
        val fill = if (look.flat) withAlpha(look.accent, 0x2A) else look.key
        val visualH = px(28f * fit.strip)
        val touchH = minOf(dp(40), (2 * centre).coerceAtLeast(dp(38)))
        val insetY = ((touchH - visualH) / 2).coerceAtLeast(0)
        otpPill.minHeight = dp(40)
        otpPill.background = InsetDrawable(
            GradientDrawable().apply {
                cornerRadius = px(14f * fit.strip).toFloat()
                setColor(fill)
                setStroke(maxOf(1, dp(1)), look.accent)
            },
            0,
            insetY,
            0,
            insetY,
        )
    }

    private fun paintLiveChip() {
        liveTranslateChip.setTextColor(look.active)
        look.shadowed(liveTranslateChip)
        val visualH = px(26f * fit.strip)
        val touchH = minOf(dp(40), (2 * centre).coerceAtLeast(dp(38)))
        val insetY = ((touchH - visualH) / 2).coerceAtLeast(0)
        liveTranslateChip.minHeight = dp(40)
        liveTranslateChip.background = InsetDrawable(
            GradientDrawable().apply {
                cornerRadius = px(13f * fit.strip).toFloat()
                setColor(withAlpha(look.accent, 0x2E))
                setStroke(maxOf(1, dp(1)), look.accent)
            },
            0,
            insetY,
            0,
            insetY,
        )
    }

    private fun paintRecordingWarning() {
        recordingWarning.setTextColor(look.active)
        look.shadowed(recordingWarning)
        val fill = if (look.flat) withAlpha(look.panel, 0xE6) else look.key
        recordingWarning.background = GradientDrawable().apply {
            cornerRadius = px(12f * fit.strip).toFloat()
            setColor(fill)
            setStroke(maxOf(1, dp(1)), look.accent)
        }
        recordingWarning.elevation = dp(2).toFloat()
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    private fun icon(res: Int) = GlyphImage(context, look.shadow).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(ink) }
    private fun shape(fill: Int, radius: Float) = GradientDrawable().apply { setColor(fill); cornerRadius = radius }
    private var pooledFixChip: GradientDrawable? = null
    private fun fixChip(): GradientDrawable {
        val radius = px(15f * fit.strip).toFloat()
        return pooledFixChip?.takeIf { it.cornerRadius == radius }?.apply { setColor(key) }
            ?: shape(key, radius).also { pooledFixChip = it }
    }
    private fun pressable(fill: Int) = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(look.pressed) })
        addState(intArrayOf(), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) })
    }

    private companion object {
        const val NOTICE_DURATION_MS = 2_800L
        const val RECORDING_WARNING_DURATION_MS = 3_500L
    }
}
