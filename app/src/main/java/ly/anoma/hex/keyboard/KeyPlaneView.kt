package ly.anoma.hex.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isVisible
import ly.anoma.hex.R
import ly.anoma.hex.sensory.KeyFontResolver
import ly.anoma.hex.sensory.KeyRole
import ly.anoma.hex.sensory.LiquidGlassOverlay
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.KeyPoint
import ly.anoma.hex.typing.KeyRect
import ly.anoma.hex.typing.TypingWord
import kotlin.math.roundToInt

/** The keys: optional number row, three rows from the page's layout, then ?123, comma, space, period and enter. Every
 * point of the area types a key (KeyRowLayout); the bottom row stays mounted across page changes.
 * Keys that type as they lift do so in the order the fingers went down ([Rollover]). */
internal class KeyPlaneView(context: Context, private val ime: HexKeyboard, private val host: KeyboardView,
                            private val feedback: LetterFeedback, private val look: KeyboardLook) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private fun px(value: Float) = (value * density).roundToInt()
    private val caps = KeyCaps(
        context = context,
        look = look,
        haptics = { ime.feedback.haptics },
        sensoryPrefs = ime.sensoryPrefs,
        hapticEngine = ime.hapticEngine,
        keySoundEngine = ime.keySoundEngine,
    )
    private val ink get() = look.letter
    private val modifier get() = look.modifier
    private val quiet get() = look.quiet
    private val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    /** The height setting: every vertical size here is the shipped one times this; widths stay. */
    private val fit = look.fit(context)
    private val rowHeight = px((if (landscape) KeyboardMetrics.ROW_LANDSCAPE else KeyboardMetrics.ROW) * fit.key)
    private val keyHeight = px((if (landscape) KeyboardMetrics.KEY_HEIGHT_LANDSCAPE else KeyboardMetrics.KEY_HEIGHT) * fit.key)
    private val insetTop = (rowHeight - keyHeight) / 2
    private val insetBottom = rowHeight - keyHeight - insetTop
    private val bottomExtra = px((if (landscape) KeyboardMetrics.BOTTOM_LANDSCAPE else KeyboardMetrics.BOTTOM) * fit.key)
    private val reach = if (landscape) 0 else px(KeyboardMetrics.ROW1_REACH * fit.key)
    private val side = KeyboardMetrics.SIDE * density
    private val gap = KeyboardMetrics.GAP * density
    private val numberRowHeight get() = (rowHeight * NUMBER_ROW_HEIGHT_RATIO).roundToInt()
    private val numberKeyHeight get() = (keyHeight * NUMBER_ROW_HEIGHT_RATIO).roundToInt()
    private val numberInsetTop get() = (numberRowHeight - numberKeyHeight) / 2
    private val numberInsetBottom get() = numberRowHeight - numberKeyHeight - numberInsetTop
    private val extraNumberRowHeight get() = if (ime.sensoryPrefs.numberRowEnabled) numberRowHeight else 0
    val menuHeight get() = rowHeight * KeyboardMetrics.MENU_ROWS + bottomExtra + reach + extraNumberRowHeight
    private val letters = LinkedHashMap<Char, KeyCap>()
    private var grid: KeyGrid? = null
    private var pendingAccents: Runnable? = null
    private val plane = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val rowsHost = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            measureChildWithMargins(rows, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val lp = rows.layoutParams as MarginLayoutParams
            val w = resolveSize(
                rows.measuredWidth + paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
                widthMeasureSpec,
            )
            val h = resolveSize(
                rows.measuredHeight + paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin,
                heightMeasureSpec,
            )
            trail.measure(
                MeasureSpec.makeMeasureSpec((w - paddingLeft - paddingRight).coerceAtLeast(0), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((h - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.EXACTLY),
            )
            setMeasuredDimension(w, h)
        }
        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = handleFlowIntercept(ev) || super.onInterceptTouchEvent(ev)
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (handleFlowTouch(event)) {
                if (event.actionMasked == MotionEvent.ACTION_UP && !flowActive) performClick()
                return true
            }
            return super.onTouchEvent(event)
        }
        override fun performClick(): Boolean = super.performClick()
    }
    private val rows = LinearLayout(context)
    private val liquidGlass = LiquidGlassOverlay(context, look)
    private val trail = FlowTrailView(context, look)
    private var flowPointerId = -1
    private var flowOrigin = KeyPoint(0.0, 0.0)
    private var flowActive = false
    private val flowPoints = ArrayList<KeyPoint>(64)
    private val bottom = KeyRowLayout(context, 10f, side, gap, insetTop, insetBottom + bottomExtra)
    private val modeKey: KeyCap
    private val enterKey: KeyCap
    private val enterIcon = GlyphImage(context, look.shadow)
    private val spaceKey: KeyCap
    private var deleteKey: KeyCap? = null
    private val comma: KeyCap
    private val emojiKey: KeyCap
    private val period: KeyCap
    private var commaText = ","
    private val roll = Rollover()
    // A slide from ?123 or shift types the key it lifts on: the keys it can type, and the one under it.
    private val slides = HashMap<KeyCap, (KeyPoint) -> Unit>()
    private val bottomSlides = HashMap<KeyCap, (KeyPoint) -> Unit>()
    private var slidOnto: KeyCap? = null
    private val onScreen = IntArray(2)
    private val hostAt = IntArray(2)
    private var deleting = false
    private var repeated = false
    private var lastSpaceLabel: String? = null
    private var spaceBarBaseRest = look.quiet
    private var capsLockBar: View? = null
    private val fadeSpaceRunnable = Runnable {
        val tv = spaceKey.label ?: return@Runnable
        if (!look.flat) return@Runnable
        val targetAlpha = if (ime.engine.activeBilingualPair != null) BILINGUAL_SPACE_ALPHA else 0f
        if (!ValueAnimator.areAnimatorsEnabled()) tv.alpha = targetAlpha
        else tv.animate().alpha(targetAlpha).setDuration(FlatChrome.SPACE_FADE_MS).start()
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val spaceGesture = SpaceGesture(KeyboardMetrics.CURSOR_START * density, KeyboardMetrics.CURSOR_STEP * density, slop.toFloat())
    private var cursorSlide: CursorSlide? = null
    private var lastCursorStep: Int? = null
    private var spacePoint: KeyPoint? = null
    // The page the keys show; a change of shift alone relabels them in place, so a held shift key
    // stays mounted and its own finger-up ends a chord.
    private var current: KeyboardPage? = null
    private var hasNumberRow = false
    private val caseKeys = ArrayList<Pair<Char, KeyCap>>()
    private var shiftIcon: ImageView? = null
    private var shiftKey: KeyCap? = null
    private val switchLanguage = Runnable {
        if (spaceKey.isPressed && spaceGesture.still) {
            spaceKey.isPressed = false
            ime.hapticEngine.perform(spaceKey, KeyRole.LongPress, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
            host.openLanguageMenu()
        }
    }
    private val deleteGesture = DeleteGesture(KeyboardMetrics.DELETE_START * density, KeyboardMetrics.DELETE_STEP * density,
        KeyboardMetrics.DELETE_CANCEL * density, slop.toFloat())
    private var deleteSlide: DeleteSlide? = null
    private val repeatDelete = object : Runnable {
        override fun run() {
            if (deleting) { repeated = true; ime.engine.delete(); postDelayed(this, KeyboardMetrics.DELETE_REPEAT_EVERY) }
        }
    }

    init {
        rows.orientation = LinearLayout.VERTICAL
        rowsHost.addView(rows, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        rowsHost.addView(trail, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        plane.addView(rowsHost, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        plane.addView(bottom, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, rowHeight + bottomExtra))
        addView(plane, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(liquidGlass, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        liquidGlass.setEffectEnabled(ime.sensoryPrefs.liquidGlassEnabled)
        modeKey = caps.cap(context.getString(R.string.keyboard_numbers_label), context.getString(R.string.keyboard_numbers),
            modifier, 17f, isModifier = true, click = ime.engine::mode).apply { role = KeyRole.Modifier }
        // ?123 switches pages as it goes down, as Gboard's; a slide onto a key types it and comes back.
        modeKey.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { roll.down(v); v.isPressed = true; endSlide(); v.performClick() }
                MotionEvent.ACTION_MOVE -> slideOver(v, e)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    roll.up(v); v.isPressed = false
                    val onto = slidOnto; endSlide()
                    if (onto != null && e.actionMasked == MotionEvent.ACTION_UP && typeSlid(onto, e)) ime.engine.mode()
                }
            }
            true
        }
        comma = caps.cap(",", context.getString(R.string.keyboard_comma), modifier, isModifier = true) { ime.engine.type(commaText) }.apply {
            role = KeyRole.Modifier
        }
        typesOnLift(comma, preview = { null }, holds = { emptyList() }, type = {}, clickOnPlainTap = true)
        bottomSlides[comma] = { ime.engine.type(commaText) }
        // Emoji on the letters; on the symbol pages Gboard's 1234 key, which opens its number pad.
        emojiKey = caps.icon(R.drawable.ic_emoji, context.getString(R.string.keyboard_emoji), caps.key,
            { if (current?.symbols == true) ime.engine.pad(Pad.Symbols) else host.openEmoji() }).apply {
            role = KeyRole.Emoji
        }
        emojiKey.face.addView(TextView(context).apply {
            text = context.getString(R.string.keyboard_pad_label); textSize = caps.size(13f)
            KeyFontResolver.apply(this, ime.sensoryPrefs.keyFont, 500)
            setTextColor(ink)
            gravity = Gravity.CENTER; includeFontPadding = false; setLineSpacing(0f, 0.9f); visibility = GONE
            emojiKey.glyph(this); look.shadowed(this)
        }, FrameLayout.LayoutParams(-1, -1))
        typesOnLift(emojiKey, preview = { null }, holds = { emptyList() }, type = {}, clickOnPlainTap = true)
        val typeSpace = { ime.engine.space(spacePoint, if (current?.symbols == false) geometry() else null); spacePoint = null }
        // The flat themes draw the space bar as a thin line, its language beneath.
        spaceKey = (if (look.flat) caps.bar(context.getString(R.string.keyboard_space), typeSpace)
            else caps.cap("", context.getString(R.string.keyboard_space), caps.key, 14f) { typeSpace() }).apply {
            role = KeyRole.Space
        }
        spaceKey.sound = AudioManager.FX_KEYPRESS_SPACEBAR
        spaceKey.label?.setTextColor(quiet)
        if (look.flat) spaceKey.label?.alpha = 0f
        spaceKey.setOnLongClickListener { host.openLanguageMenu(); true }
        // A press that leaves the key still types its space on lifting: a quick tap that drifts must
        // never lose it. Only a slide that moved the cursor, or the long press's menu, types none.
        spaceKey.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Another key going down while space is held types the space first, unless it moved the cursor.
                    roll.down(v) {
                        removeCallbacks(switchLanguage); val typing = v.isPressed && cursorSlide == null
                        v.isPressed = false; cursorSlide = null; lastCursorStep = null
                        if (typing) v.performClick()
                    }
                    v.isPressed = true; cursorSlide = null; lastCursorStep = null; spaceGesture.down(e.x, e.y, e.eventTime)
                    spacePoint = KeyPoint((v.left + e.x).toDouble(), (bottom.top - rowsHost.top + e.y).toDouble())
                    postDelayed(switchLanguage, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> if (v.isPressed) {
                    val characters = spaceGesture.move(e.x, e.y, e.eventTime)
                    if (!spaceGesture.still) removeCallbacks(switchLanguage)
                    if (characters != null) {
                        val starting = cursorSlide == null
                        (cursorSlide ?: ime.engine.cursorSlide().also { cursorSlide = it }).moveTo(characters)
                        if (starting) {
                            spaceKey.rest = look.accent
                            spaceKey.label?.setTextColor(look.accent)
                            host.showGestureBanner(context.getString(R.string.strip_cursor_mode))
                        }
                        if (characters != lastCursorStep) {
                            lastCursorStep = characters
                            ime.hapticEngine.perform(v, KeyRole.Letter, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
                        }
                    }
                }
                MotionEvent.ACTION_UP -> if (roll.up(v)) {
                    removeCallbacks(switchLanguage); val pressed = v.isPressed; v.isPressed = false
                    if (pressed && spaceGesture.up()) v.performClick()
                    if (pressed) spaceKey.typedOnLift()
                    if (cursorSlide != null) {
                        spaceKey.rest = spaceBarBaseRest
                        spaceKey.label?.setTextColor(quiet)
                        host.showGestureBanner(null)
                    }
                    cursorSlide = null; lastCursorStep = null
                }
                MotionEvent.ACTION_CANCEL -> {
                    roll.up(v); removeCallbacks(switchLanguage); v.isPressed = false
                    if (cursorSlide != null) {
                        spaceKey.rest = spaceBarBaseRest
                        spaceKey.label?.setTextColor(quiet)
                        host.showGestureBanner(null)
                    }
                    cursorSlide = null; lastCursorStep = null
                }
            }
            true
        }
        period = caps.cap(".", context.getString(R.string.keyboard_period), modifier, isModifier = true) { ime.engine.type(".") }.apply {
            role = KeyRole.Modifier
        }
        // Held on the letters page, period offers punctuation (with ¿/¡ for Spanish or TLDs for URL/Email); on symbols an ellipsis.
        typesOnLift(period, preview = { null },
            holds = {
                val p = current
                if (p != null && !p.symbols) LetterFeedback.periodHoldsFor(p.language.code, p.kind)
                else listOf(LetterFeedback.symbolHolds('.'))
            },
            default = {
                val p = current
                if (p != null && !p.symbols) {
                    val holds = LetterFeedback.periodHoldsFor(p.language.code, p.kind)
                    if (holds.size == 1) 0 else LetterFeedback.PERIOD_DEFAULT
                } else {
                    0
                }
            },
            type = { option -> if (option != null) ime.engine.type(option) else period.performClick() })
        bottomSlides[period] = { ime.engine.type(".") }
        enterKey = caps.cap("", context.getString(R.string.keyboard_return), modifier, 17f, isModifier = true, click = ime.engine::enter).apply {
            role = KeyRole.Enter
        }
        enterKey.sound = AudioManager.FX_KEYPRESS_RETURN
        typesOnLift(enterKey, preview = { null }, holds = { emptyList() }, type = {}, clickOnPlainTap = true)
        enterIcon.setImageResource(R.drawable.ic_enter)
        enterIcon.imageTintList = ColorStateList.valueOf(ink)
        enterKey.face.addView(enterIcon, FrameLayout.LayoutParams(px(24f * fit.glyph), px(24f * fit.glyph), Gravity.CENTER))
        enterKey.glyph(enterIcon)
        var at = 0f
        for ((key, width) in listOf(modeKey to KeyboardMetrics.MODE, comma to KeyboardMetrics.COMMA, emojiKey to KeyboardMetrics.EMOJI,
                spaceKey to KeyboardMetrics.SPACE, period to KeyboardMetrics.PERIOD, enterKey to KeyboardMetrics.ENTER)) { bottom.add(key, at, width); at += width }
    }

    private fun cased(c: Char) = FlatChrome.shownLetter(c, current?.symbols == true, current?.shifted == true, current?.locked == true)
    /** What a letter key shows: follows Shift / Caps Lock across all themes. */
    private fun shown(c: Char) = cased(c)

    fun showPage(page: KeyboardPage) {
        val numberRow = ime.sensoryPrefs.numberRowEnabled && !page.symbols && page.pad == null
        val shown = current
        if (shown != null && !page.symbols && hasNumberRow == numberRow &&
            page.copy(shifted = shown.shifted, locked = shown.locked) == shown
        ) {
            current = page; relabel(page); return
        }
        current = page
        hasNumberRow = numberRow
        clearCallout(); endSlide(); grid = null; letters.clear(); caseKeys.clear(); slides.clear(); shiftIcon = null; shiftKey = null; capsLockBar = null
        rows.removeAllViews()
        page.pad?.let { showPad(page, it); return }
        bottom.visibility = VISIBLE
        val language = page.language
        val symbols = page.symbols
        val lines = page.lines
        val columns = KeyboardMetrics.columns(lines).toFloat()
        val side = KeyboardMetrics.sideWidth(page, lines)
        if (numberRow) {
            val numRow = KeyRowLayout(context, 10f, this.side, gap, numberInsetTop + reach, numberInsetBottom)
            rows.addView(numRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, numberRowHeight + reach))
            val digits = "1234567890"
            for ((pos, dChar) in digits.withIndex()) {
                val dText = dChar.toString()
                val k = caps.cap(dText, dText, caps.key, 19f) { ime.engine.type(dText) }.apply {
                    role = KeyRole.Letter
                }
                numRow.add(k, pos.toFloat(), 1f)
                slides[k] = { ime.engine.type(dText) }
                typesOnLift(
                    k,
                    preview = { dText },
                    holds = {
                        val h = LetterFeedback.symbolHolds(dChar)
                        if (h.isEmpty()) emptyList() else listOf(h)
                    },
                    type = { option -> ime.engine.type(option ?: dText) },
                )
            }
        }
        for ((index, line) in lines.withIndex()) {
            val top = if (!numberRow && index == 0) reach else 0
            val row = KeyRowLayout(context, columns, this.side, gap, insetTop + top, insetBottom)
            rows.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, rowHeight + top))
            // Rows 1 and 2 centre their letters; row 3's share what shift and delete leave.
            var at = if (index < 2) (columns - line.length) / 2f else 0f
            val width = if (index < 2) 1f else (columns - 2 * side) / line.length
            if (index == 2) {
                var shiftDownHandled = false
                val switch = (if (symbols) caps.cap(context.getString(if (page.more) R.string.keyboard_page_numbers else R.string.keyboard_page_symbols),
                    context.getString(R.string.keyboard_more_symbols), modifier, 15f, isModifier = true, click = ime.engine::shiftUp)
                else caps.icon(shiftIconFor(page), shiftDescription(page), modifier, {
                    if (shiftDownHandled) {
                        shiftDownHandled = false
                        ime.engine.shiftUp()
                    } else {
                        ime.engine.shiftDown()
                        ime.engine.shiftUp()
                    }
                }, isModifier = true).also { key ->
                    shiftIcon = key.face.getChildAt(0) as ImageView
                    shiftKey = key
                    // Shift acts as it goes down and again as it lifts: a chord types capitals, and a slide
                    // onto a letter types its capital (Gboard), then shift goes off.
                    key.setOnTouchListener { v, e ->
                        when (e.actionMasked) {
                            MotionEvent.ACTION_DOWN -> { roll.down(v); v.isPressed = true; endSlide(); ime.engine.shiftDown() }
                            MotionEvent.ACTION_MOVE -> if (v.isPressed) slideOver(v, e)
                            MotionEvent.ACTION_UP -> {
                                roll.up(v)
                                val onto = slidOnto; endSlide()
                                if (onto != null) typeSlid(onto, e)
                                if (v.isPressed) {
                                    shiftDownHandled = true
                                    v.isPressed = false
                                    v.performClick()
                                }
                            }
                            MotionEvent.ACTION_CANCEL -> {
                                roll.up(v); endSlide()
                                if (v.isPressed) { v.isPressed = false; ime.engine.shiftUp() }
                            }
                        }
                        true
                    }
                }).apply { role = KeyRole.Modifier }
                row.add(switch, 0f, side); at = side
            }
            for ((position, c) in line.withIndex()) {
                var touch: KeyPoint? = null
                // The letter as it was when the finger went down, so shift lifting mid-press can't change it.
                var downText: String? = null
                val k = caps.cap(shown(c), cased(c)) {
                    val g = if (symbols) null else geometry()
                    val p = touch ?: g?.centres?.get(c)
                    val base = downText ?: cased(c)
                    if (g != null && p != null) {
                        val near = if (!symbols && touch != null) nearKeys(c, base, touch!!) else emptyMap()
                        ime.engine.letter(base, p.x, p.y, g, near = near, keys = letters.keys)
                    } else {
                        ime.engine.type(base)
                    }
                }.apply {
                    role = if (symbols) KeyRole.Modifier else KeyRole.Letter
                }
                row.add(k, at, width); at += width
                if (!symbols) { letters[c] = k; caseKeys.add(c to k) }
                val digit = if (symbols) null else KeyboardLetters.digit(index, position)
                k.hint(if (numberRow) null else digit?.toString(), showInFlat = ime.feedback.showKeyHints)
                fun holds() = if (symbols) LetterFeedback.symbolHolds(c)
                    else LetterFeedback.holds(cased(c).single(), language.layoutCode, if (numberRow) null else digit)
                if (holds().isNotEmpty()) k.setOnLongClickListener { host.openAccents(holds()); true }
                slides[k] = { p ->
                    val g = if (symbols) null else geometry()
                    if (g != null) ime.engine.letter(cased(c), p.x, p.y, g) else ime.engine.type(cased(c))
                }
                typesOnLift(k, preview = { cased(c) }, holds = { listOf(holds()) },
                    down = { e ->
                        downText = cased(c)
                        touch = KeyPoint((k.left + e.getX(e.actionIndex)).toDouble(), (row.top + e.getY(e.actionIndex)).toDouble())
                    },
                    type = { option ->
                        val text = downText ?: cased(c)
                        if (option != null && option != text) {
                            val g = geometry(); val p = touch
                            if (g != null && p != null) ime.engine.letter(option, p.x, p.y, g, explicit = true) else ime.engine.type(option)
                        } else k.performClick()
                    },
                    done = { touch = null; downText = null })
            }
            if (index == 2) deleteKey = newDeleteKey().also { row.add(it, columns - side, side) }
        }
        paintShift(page)
        (emojiKey.face.getChildAt(0)).visibility = if (symbols) GONE else VISIBLE
        (emojiKey.face.getChildAt(1)).visibility = if (symbols) VISIBLE else GONE
        emojiKey.role = if (symbols) KeyRole.Modifier else KeyRole.Emoji
        emojiKey.contentDescription = context.getString(if (symbols) R.string.keyboard_pad else R.string.keyboard_emoji)
        modeKey.label?.text = caps.caption(context.getString(if (symbols) R.string.keyboard_letters_label else R.string.keyboard_numbers_label))
        modeKey.contentDescription = context.getString(if (symbols) R.string.keyboard_letters else R.string.keyboard_numbers)
        commaText = if (symbols) "," else page.kind.mark
        comma.label?.text = commaText
        comma.label?.textSize = caps.size(if (commaText == "@") 21f else 26f, mark = true)
        comma.contentDescription = context.getString(when (commaText) { "@" -> R.string.keyboard_at; "/" -> R.string.keyboard_slash; else -> R.string.keyboard_comma })
        // An app's own label, else Gboard's symbol for the editor's action.
        val label = page.enter.label
        val showText = FlatChrome.enterShowsText(look.flat)
        val named = if (showText) label else null
        enterKey.role = if (page.enter.action != EnterKey.RETURN) KeyRole.Action else KeyRole.Enter
        enterKey.label?.text = named.orEmpty()
        enterIcon.setImageResource(if (showText) actionIcon(page.enter.action) else R.drawable.ic_enter)
        enterIcon.visibility = if (named == null) View.VISIBLE else View.GONE
        enterKey.contentDescription = label ?: actionLabel(page.enter.action) ?: context.getString(R.string.keyboard_return)
    }

    /** A pad in place of the letter rows and the bottom row (Gboard's for number, phone and date fields,
     * and the number pad of its symbol page): its keys 53.3 dp tall on the letters' rows. */
    private fun showPad(page: KeyboardPage, pad: Pad) {
        bottom.visibility = GONE
        val cells = KeyPads.cells(pad)
        val padKey = maxOf(keyHeight, rowHeight - px(KeyboardMetrics.PAD_ROW_GAP * fit.key))
        val top = (rowHeight - padKey) / 2; val under = rowHeight - padKey - top
        val lines = KeyPads.rows(pad)
        // The symbol pad's operators stand in one column beside its first three rows.
        val block = if (pad == Pad.Symbols) PadBlock(cells, reach + top, under).also {
            rows.addView(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 3 * rowHeight + reach))
        } else null
        for ((index, line) in lines.withIndex()) {
            val first = index == 0; val last = index == lines.lastIndex
            // The symbol pad ends on the letters' bottom row, as Gboard's does.
            val t = if (last && pad == Pad.Symbols) insetTop else top
            val b = if (last && pad == Pad.Symbols) insetBottom else under
            val row = KeyRowLayout(context, cells, side, gap, t + (if (first) reach else 0), b + (if (last) bottomExtra else 0))
            val height = rowHeight + (if (first) reach else 0) + (if (last) bottomExtra else 0)
            (if (block != null && !last) block.lines else rows).addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, height))
            for (key in line) row.add(padKeyView(key, page), key.start, key.width)
        }
    }

    private fun padKeyView(key: PadKey, page: KeyboardPage): KeyCap {
        val fill = if (key.modifier) modifier else caps.key
        val label = if (key.word != 0) context.getString(key.word) else key.label
        val k = when (key.action) {
            PadAction.Delete -> return newDeleteKey()
            PadAction.Space -> (if (look.flat) caps.bar(context.getString(R.string.keyboard_space)) { ime.engine.space() }
                else caps.icon(R.drawable.ic_space, context.getString(R.string.keyboard_space), fill, { ime.engine.space() }, isModifier = key.modifier))
                .also { it.sound = AudioManager.FX_KEYPRESS_SPACEBAR; it.role = KeyRole.Space }
            PadAction.Enter -> (if (!FlatChrome.enterShowsText(look.flat))
                caps.icon(R.drawable.ic_enter, actionLabel(page.enter.action) ?: context.getString(R.string.keyboard_return), fill, ime.engine::enter, isModifier = key.modifier)
            else page.enter.label?.let { caps.cap(it, it, fill, 17f, isModifier = key.modifier, click = ime.engine::enter) }
                ?: caps.icon(actionIcon(page.enter.action), actionLabel(page.enter.action) ?: context.getString(R.string.keyboard_return),
                    fill, ime.engine::enter, isModifier = key.modifier)).also {
                it.sound = AudioManager.FX_KEYPRESS_RETURN
                it.role = if (page.enter.action != EnterKey.RETURN) KeyRole.Action else KeyRole.Enter
            }
            else -> caps.cap(label, if (key.action is PadAction.Go && key.word == 0) context.getString(R.string.keyboard_phone_symbols) else label,
                fill, when { key.word != 0 -> 17f; label.length > 1 -> 21f; else -> 26f }, isModifier = key.modifier) { act(key.action) }.also {
                it.role = if (key.modifier) KeyRole.Modifier else KeyRole.Letter
            }
        }
        // A phone digit's letters beside it, small and quiet, as Gboard's.
        key.letters?.let { letters ->
            k.label?.text = SpannableString("$label  $letters").apply {
                setSpan(RelativeSizeSpan(0.46f), label.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(quiet), label.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(Centred, label.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        typesOnLift(k, preview = { null }, holds = { key.hold?.let { listOf(listOf(it)) } ?: emptyList() },
            type = { option -> if (option != null) ime.engine.type(option) }, clickOnPlainTap = true)
        return k
    }
    /** Small letters beside a big digit sit at its middle, not on its baseline. */
    private object Centred : MetricAffectingSpan() {
        private fun raise(paint: TextPaint) { paint.baselineShift -= (paint.textSize * 0.62f).roundToInt() }
        override fun updateDrawState(paint: TextPaint) = raise(paint)
        override fun updateMeasureState(paint: TextPaint) = raise(paint)
    }
    private fun act(action: PadAction) = when (action) {
        is PadAction.Text -> ime.engine.type(action.text)
        is PadAction.Go -> ime.engine.pad(action.pad)
        PadAction.Letters -> ime.engine.letters()
        PadAction.SymbolsPage -> ime.engine.symbolsPage()
        PadAction.Space -> ime.engine.space()
        PadAction.Enter -> ime.engine.enter()
        PadAction.Delete -> ime.engine.delete()
    }

    /** The symbol pad's first three rows with its operator column laid over their first cells: one
     * pill of the modifier colour that scrolls, four operators showing, as Gboard's. */
    private inner class PadBlock(private val cells: Float, private val top: Int, private val under: Int) : FrameLayout(context) {
        val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val column = ScrollView(context).apply {
            if (!look.flat) background = GradientDrawable().apply { cornerRadius = KeyboardMetrics.CORNER * density; setColor(modifier) }
            clipToOutline = true; isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER
        }
        private val items = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        init {
            addView(lines, LayoutParams(-1, -1)); addView(column); column.addView(items)
            for (op in KeyPads.operators) {
                val k = caps.cap(op, op, Color.TRANSPARENT, 21f) { ime.engine.type(op) }
                typesOnLift(k, preview = { null }, holds = { emptyList() }, type = {}, clickOnPlainTap = true)
                items.addView(k)
            }
        }
        fun applyLook() {
            column.background = if (look.flat) null else GradientDrawable().apply {
                cornerRadius = KeyboardMetrics.CORNER * density
                setColor(modifier)
            }
            for (i in 0 until lines.childCount) {
                val row = lines.getChildAt(i)
                if (row is KeyRowLayout) {
                    for (j in 0 until row.childCount) {
                        (row.getChildAt(j) as? KeyCap)?.applyLook()
                    }
                }
            }
            for (i in 0 until items.childCount) {
                (items.getChildAt(i) as? KeyCap)?.applyLook()
            }
        }
        private fun cell() = (measuredWidth - 2 * side) / cells
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val w = ((side + 1.5f * cell() - gap / 2) - (side + gap / 2)).roundToInt().coerceAtLeast(0)
            val h = (measuredHeight - top - under).coerceAtLeast(0)
            val itemH = h / 4
            for (i in 0 until items.childCount) {
                val child = items.getChildAt(i)
                val existing = child.layoutParams
                if (existing != null && (existing.width != w || existing.height != itemH)) {
                    existing.width = w
                    existing.height = itemH
                }
            }
            column.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            lines.layout(0, 0, r - l, b - t)
            val left = (side + gap / 2).roundToInt()
            column.layout(left, top, left + column.measuredWidth, top + column.measuredHeight)
        }
    }

    /** Delete: a lifted press deletes once; held still it repeats, slid left it selects words to delete. */
    private fun newDeleteKey(): KeyCap = caps.icon(R.drawable.ic_delete, context.getString(R.string.keyboard_delete), modifier, ime.engine::delete, isModifier = true).also { k ->
        k.sound = AudioManager.FX_KEYPRESS_DELETE
        k.role = KeyRole.Delete
        fun lift(typing: Boolean, fireClick: Boolean = true) {
            removeCallbacks(repeatDelete); val pressed = k.isPressed; k.isPressed = false
            val slide = deleteSlide
            when {
                slide != null -> if (slide.words > 0) ime.engine.deleteSelection()
                fireClick && typing && deleting && !repeated && deleteGesture.tap -> k.performClick()
            }
            if (typing && pressed) k.typedOnLift()
            deleting = false; deleteSlide = null
        }
        k.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    roll.down(v) { lift(typing = true) }
                    repeated = false; deleting = true; v.isPressed = true; deleteSlide = null
                    deleteGesture.down(e.x)
                    postDelayed(repeatDelete, KeyboardMetrics.DELETE_REPEAT_DELAY)
                }
                MotionEvent.ACTION_MOVE -> if (deleting) {
                    val words = deleteGesture.move(e.x)
                    if (words > 0 && deleteSlide == null && !repeated) {
                        removeCallbacks(repeatDelete)
                        deleteSlide = ime.engine.deleteSlide()
                    }
                    if (!deleteGesture.still) removeCallbacks(repeatDelete)
                    val prevWords = deleteSlide?.words ?: 0
                    deleteSlide?.select(words)
                    val nextWords = deleteSlide?.words ?: 0
                    if (nextWords != prevWords) {
                        ime.hapticEngine.perform(v, KeyRole.WordDelete, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
                        host.showGestureBanner(
                            if (nextWords <= 0) null
                            else context.resources.getQuantityString(R.plurals.strip_delete_slide, nextWords, nextWords),
                        )
                    }
                }
                MotionEvent.ACTION_UP -> if (roll.up(v)) {
                    host.showGestureBanner(null)
                    if (deleteSlide == null && deleting && !repeated && deleteGesture.tap) v.performClick()
                    lift(typing = true, fireClick = false)
                }
                MotionEvent.ACTION_CANCEL -> {
                    host.showGestureBanner(null)
                    roll.up(v); removeCallbacks(repeatDelete); deleting = false; v.isPressed = false
                    deleteSlide?.select(0); deleteSlide = null
                }
            }
            true
        }
    }

    fun fullPanelHeight(extra: Int): Int {
        val keyboard = (if (height > 0) height else (menuHeight + rowHeight + bottomExtra)) + extra
        val share = if (landscape) 0.67f else 0.6f
        val grow = minOf(
            px(KeyboardMetrics.EMOJI_GROW * fit.key),
            (resources.displayMetrics.heightPixels * share).toInt() - keyboard,
        ).coerceAtLeast(0)
        return 3 * rowHeight + extraNumberRowHeight + reach + extra + grow
    }

    fun searchPanelHeight(): Int {
        val desired = px(
            KeyboardMetrics.MEDIA_HEADER * fit.strip +
                KeyboardMetrics.MEDIA_SEARCH_ROWS * KeyboardMetrics.MEDIA_EMOJI_CELL * fit.key,
        )
        val cap = maxOf(px(KeyboardMetrics.MEDIA_HEADER * fit.strip + 64f), (resources.displayMetrics.heightPixels * 0.36f).toInt())
        return minOf(desired, cap)
    }

    fun applySensoryInPlace() {
        liquidGlass.applyLook(look)
        liquidGlass.setEffectEnabled(ime.sensoryPrefs.liquidGlassEnabled)
    }

    fun applyLook() {
        for (i in 0 until rows.childCount) {
            val child = rows.getChildAt(i)
            when (child) {
                is KeyRowLayout -> for (j in 0 until child.childCount) {
                    (child.getChildAt(j) as? KeyCap)?.applyLook()
                }
                is PadBlock -> child.applyLook()
            }
        }
        for (i in 0 until bottom.childCount) {
            val cap = bottom.getChildAt(i) as? KeyCap ?: continue
            if (cap === spaceKey && look.flat) {
                spaceBarBaseRest = quiet
                cap.applyLook(if (cursorSlide != null) look.accent else quiet)
                spaceKey.label?.setTextColor(quiet)
            } else if (cap === spaceKey) {
                spaceBarBaseRest = look.letter
                cap.applyLook(if (cursorSlide != null) look.accent else look.letter)
            } else {
                cap.applyLook()
            }
        }
        enterIcon.halo = look.shadow
        enterIcon.imageTintList = ColorStateList.valueOf(ink)
        current?.let(::paintShift)
        liquidGlass.applyLook(look)
        trail.invalidate()
    }

    /** Touches for a key that types as it lifts: pressed, its pop-up, after [KeyboardMetrics.HOLD_MS] its held
     * options to slide over, and on lifting (or when another key goes down first) [type] with the option
     * chosen, or null for the key's own. */
    private fun typesOnLift(k: KeyCap, preview: () -> String?, holds: () -> List<List<String>>, default: () -> Int = { 0 },
                            down: (MotionEvent) -> Unit = {}, type: (String?) -> Unit, done: () -> Unit = {},
                            clickOnPlainTap: Boolean = false) {
        fun finish(): Boolean {
            val option = if (feedback.choosing) feedback.selected() else null
            val pressed = k.isPressed; k.isPressed = false; clearCallout()
            if (pressed) type(option)
            done()
            return pressed && option == null
        }
        k.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                // A second finger on the same key is a second press: the first types now.
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && roll.up(k) && finish() && clickOnPlainTap) k.performClick()
                    roll.down(k) { if (finish() && clickOnPlainTap) k.performClick() }
                    clearCallout(); v.isPressed = true
                    down(e)
                    val shown = preview()
                    // The flat themes have no pop-up: the key itself lights as it goes down.
                    if (shown != null && !look.flat && ime.feedback.popups && ime.previewAllowed) feedback.present(k.face, listOf(shown))
                    pendingAccents = Runnable {
                        if (v.isPressed) {
                            val options = holds()
                            if (options.firstOrNull().isNullOrEmpty().not()) {
                                ime.hapticEngine.perform(v, KeyRole.LongPress, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
                                feedback.hold(k.face, options, default())
                            }
                        }
                    }
                    postDelayed(pendingAccents!!, KeyboardMetrics.HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (feedback.choosing && v.isPressed) { val (x, y) = inHost(v, e); feedback.move(x, y) }
                    else if (e.x < -slop || e.x > v.width + slop || e.y < -slop || e.y > v.height + slop) {
                        if (v.isPressed) clearCallout()
                        v.isPressed = false
                    }
                }
                // Gboard's lighter second tick when a key types as it lifts, but not for a held option.
                MotionEvent.ACTION_UP -> if (roll.up(k)) {
                    val plainTap = finish()
                    if (plainTap) {
                        if (clickOnPlainTap) v.performClick()
                        k.typedOnLift()
                    }
                }
                MotionEvent.ACTION_CANCEL -> if (roll.up(k)) { v.isPressed = false; clearCallout(); done() }
            }
            true
        }
    }

    /** A slide from ?123 or shift moved: the key under the finger shows pressed, with its pop-up. */
    private fun slideOver(from: View, e: MotionEvent) {
        val over = keyAt(e.rawX, e.rawY)?.takeIf { it !== from }
        if (over === slidOnto) return
        slidOnto?.isPressed = false; feedback.clear()
        slidOnto = over
        if (over == null) return
        over.isPressed = true
        val text = over.label?.text?.toString()
        if (!text.isNullOrEmpty() && !look.flat && ime.feedback.popups && ime.previewAllowed) feedback.present(over.face, listOf(text))
    }
    private fun endSlide() { slidOnto?.isPressed = false; slidOnto = null; feedback.clear() }
    /** The slide lifted on [key]: it types, with the lift point in the rows' coordinates for the spatial model. */
    private fun typeSlid(key: KeyCap, e: MotionEvent): Boolean {
        val type = slides[key] ?: bottomSlides[key] ?: return false
        rows.getLocationOnScreen(onScreen)
        type(KeyPoint((e.rawX - onScreen[0]).toDouble(), (e.rawY - onScreen[1]).toDouble()))
        return true
    }
    private fun keyAt(x: Float, y: Float): KeyCap? {
        rows.getLocationOnScreen(onScreen)
        val rx = x - onScreen[0]
        val ry = y - onScreen[1]
        for (key in slides.keys) {
            val row = key.parent as? View ?: continue
            if (rx >= row.left + key.left && rx < row.left + key.right &&
                ry >= row.top + key.top && ry < row.top + key.bottom) {
                return key
            }
        }
        if (bottom.isVisible) {
            bottom.getLocationOnScreen(onScreen)
            val bx = x - onScreen[0]
            val by = y - onScreen[1]
            for (key in bottomSlides.keys) {
                if (bx >= key.left && bx < key.right && by >= key.top && by < key.bottom) {
                    return key
                }
            }
        }
        return null
    }
    /** A touch in the host's coordinates, where the pop-ups are drawn. */
    private fun inHost(v: View, e: MotionEvent): Pair<Float, Float> {
        host.getLocationInWindow(hostAt); v.getLocationInWindow(onScreen)
        return (onScreen[0] - hostAt[0] + e.x) to (onScreen[1] - hostAt[1] + e.y)
    }

    private fun shiftIconFor(page: KeyboardPage) = when { page.locked -> R.drawable.ic_caps_lock; page.shifted -> R.drawable.ic_shift_on; else -> R.drawable.ic_shift }
    /** On the flat themes shift reads as on by its icon and accent tint, staying distinct in high contrast. */
    private fun paintShift(page: KeyboardPage) {
        val state = FlatChrome.shiftVisualState(page.shifted, page.locked)
        shiftKey?.rest = FlatChrome.shiftTint(look.flat, state, look.letter, look.accent)
        val key = shiftKey ?: return
        val bar = capsLockBar ?: View(context).also { v ->
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val lp = FrameLayout.LayoutParams(dp(18), maxOf(2, dp(2)), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(6)
            }
            key.face.addView(v, lp)
            capsLockBar = v
        }
        bar.setBackgroundColor(look.accent)
        bar.visibility = if (FlatChrome.capsLockBarVisible(state)) VISIBLE else GONE
    }
    private fun shiftDescription(page: KeyboardPage) = context.getString(if (page.locked) R.string.keyboard_caps_lock else R.string.keyboard_shift)
    /** Shift changed and nothing else: new labels on the same keys. */
    private fun relabel(page: KeyboardPage) {
        for ((c, key) in caseKeys) { val text = cased(c); key.label?.text = shown(c); key.contentDescription = text }
        shiftIcon?.setImageResource(shiftIconFor(page))
        paintShift(page)
        (shiftIcon?.parent?.parent as? View)?.contentDescription = shiftDescription(page)
    }

    private fun actionLabel(action: Int) = when (action) {
        EditorInfo.IME_ACTION_DONE -> R.string.keyboard_action_done
        EditorInfo.IME_ACTION_GO -> R.string.keyboard_action_go
        EditorInfo.IME_ACTION_NEXT -> R.string.keyboard_action_next
        EditorInfo.IME_ACTION_PREVIOUS -> R.string.keyboard_action_previous
        EditorInfo.IME_ACTION_SEARCH -> R.string.keyboard_action_search
        EditorInfo.IME_ACTION_SEND -> R.string.keyboard_action_send
        else -> null
    }?.let(context::getString)
    // Gboard's symbols (Pixel 8 emulator): ✓ done, → go, →| next, |← previous, a magnifier, send, else return.
    private fun actionIcon(action: Int) = when (action) {
        EditorInfo.IME_ACTION_DONE -> R.drawable.ic_action_done
        EditorInfo.IME_ACTION_GO -> R.drawable.ic_action_go
        EditorInfo.IME_ACTION_NEXT -> R.drawable.ic_action_next
        EditorInfo.IME_ACTION_PREVIOUS -> R.drawable.ic_action_previous
        EditorInfo.IME_ACTION_SEARCH -> R.drawable.ic_action_search
        EditorInfo.IME_ACTION_SEND -> R.drawable.ic_action_send
        else -> R.drawable.ic_enter
    }

    /** Neighbour keys within TypingWord.REACH dp of [touch] and their dp distance. */
    private fun nearKeys(c: Char, text: String, touch: KeyPoint): Map<Char, Double> {
        val near = HashMap<Char, Double>()
        val upper = text.single().isUpperCase()
        for ((other, cap) in letters) {
            if (other == c) continue
            val row = cap.parent as View
            val dx = maxOf(cap.left - touch.x, 0.0, touch.x - cap.right)
            val dy = maxOf(row.top - touch.y, 0.0, touch.y - row.bottom)
            val dp = KeyboardHeight.reachDp(dx, dy, density.toDouble(), fit.key.toDouble())
            if (dp < TypingWord.REACH) near[if (upper) other.uppercaseChar() else other] = dp
        }
        return near
    }

    /** Each letter's drawn keycap centre, in the rows' coordinates, which the touches use too. */
    private fun capCentre(cap: KeyCap) = KeyPoint(cap.left + cap.paddingLeft + (cap.width - cap.paddingLeft - cap.paddingRight) / 2.0,
        (cap.parent as View).top + cap.paddingTop + (cap.height - cap.paddingTop - cap.paddingBottom) / 2.0)
    private fun spaceRect(): KeyRect? {
        if (spaceKey.width == 0) return null
        val top = bottom.top - rowsHost.top + spaceKey.paddingTop.toDouble()
        return KeyRect(spaceKey.left + spaceKey.paddingLeft.toDouble(), top, spaceKey.right - spaceKey.paddingRight.toDouble(),
            top + spaceKey.height - spaceKey.paddingTop - spaceKey.paddingBottom)
    }
    private fun geometry(): KeyGrid? {
        grid?.let { return it }
        val lines = current?.lines ?: return null
        if (lines.size < 2 || lines[0].length < 2 || lines[1].isEmpty()) return null
        val k00 = letters[lines[0][0]] ?: return null
        val k01 = letters[lines[0][1]] ?: return null
        val k10 = letters[lines[1][0]] ?: return null
        if (k00.width == 0 || k01.left == k00.left) return null
        val centres = letters.mapValues { (_, cap) -> capCentre(cap) }
        val c00 = centres.getValue(lines[0][0])
        val c01 = centres.getValue(lines[0][1])
        val c10 = centres.getValue(lines[1][0])
        val pitchX = kotlin.math.abs(c01.x - c00.x).takeIf { it > 0.0 } ?: k00.width.toDouble().coerceAtLeast(1.0)
        val pitchY = kotlin.math.abs(c10.y - c00.y).takeIf { it > 0.0 } ?: rowHeight.toDouble().coerceAtLeast(1.0)
        return KeyGrid(centres, pitchX, pitchY, spaceRect(), fit.key.toDouble()).also { grid = it }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        measureChildWithMargins(plane, widthMeasureSpec, 0, heightMeasureSpec, 0)
        val lp = plane.layoutParams as MarginLayoutParams
        val w = resolveSize(
            plane.measuredWidth + paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
            widthMeasureSpec,
        )
        val h = resolveSize(
            plane.measuredHeight + paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin,
            heightMeasureSpec,
        )
        liquidGlass.measure(
            MeasureSpec.makeMeasureSpec((w - paddingLeft - paddingRight).coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((h - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(w, h)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (changed) grid = null
    }
    fun clearCallout() {
        pendingAccents?.let(::removeCallbacks); pendingAccents = null; feedback.clear()
    }
    fun refreshKeyHints() {
        val page = current ?: return
        if (page.symbols || page.pad != null) return
        val numberRow = ime.sensoryPrefs.numberRowEnabled
        val showInFlat = ime.feedback.showKeyHints
        for ((index, line) in page.lines.withIndex()) {
            for ((position, c) in line.withIndex()) {
                val digit = KeyboardLetters.digit(index, position)
                letters[c]?.hint(if (numberRow) null else digit?.toString(), showInFlat = showInFlat)
            }
        }
    }

    fun refreshSpace(flash: Boolean = false) {
        val next = ime.preferences.options(ime.nextEnglish)
        val bilingual = ime.engine.activeBilingualPair
        spaceKey.contentDescription = context.getString(R.string.keyboard_space_language, next.spoken.label)
        val labelText = when {
            next.translate -> context.getString(R.string.keyboard_space_translate, next.spoken.label)
            bilingual != null -> "${bilingual.first.uppercase()} · ${bilingual.second.uppercase()}"
            else -> next.spoken.label
        }
        val changed = lastSpaceLabel != null && lastSpaceLabel != labelText
        lastSpaceLabel = labelText
        spaceKey.label?.text = labelText
        spaceKey.label?.textSize = caps.size(if (next.translate) 12f else if (bilingual != null) 12f else 14f)
        if (look.flat) {
            if (flash || changed) flashSpaceLabel()
            else if (bilingual != null) spaceKey.label?.alpha = BILINGUAL_SPACE_ALPHA
        } else {
            spaceKey.label?.alpha = if (bilingual != null) BILINGUAL_SPACE_ALPHA else 1f
        }
    }
    fun flashSpaceLabel() {
        val tv = spaceKey.label ?: return
        if (!look.flat) {
            tv.alpha = if (ime.engine.activeBilingualPair != null) BILINGUAL_SPACE_ALPHA else 1f
            return
        }
        removeCallbacks(fadeSpaceRunnable)
        tv.animate().cancel()
        tv.alpha = 1f
        postDelayed(fadeSpaceRunnable, FlatChrome.SPACE_HOLD_MS)
    }
    fun cancelGestures() {
        clearCallout(); endSlide(); roll.clear()
        flowActive = false; flowPointerId = -1; flowPoints.clear(); trail.clear()
        liquidGlass.onTouchSpot(0f, 0f, false)
        removeCallbacks(repeatDelete); removeCallbacks(switchLanguage)
        spaceKey.isPressed = false
        if (cursorSlide != null) {
            spaceKey.rest = spaceBarBaseRest
            spaceKey.label?.setTextColor(quiet)
        }
        cursorSlide = null; lastCursorStep = null
        deleting = false
        deleteKey?.isPressed = false
        host.showGestureBanner(null)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        updateLiquidGlassSpot(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun updateLiquidGlassSpot(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                liquidGlass.onTouchSpot(ev.x, ev.y, true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = ev.actionIndex
                liquidGlass.onTouchSpot(ev.getX(idx), ev.getY(idx), true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                liquidGlass.onTouchSpot(ev.x, ev.y, false)
            }
        }
    }

    private fun isOnLetterKey(x: Float, y: Float): Boolean {
        for (cap in letters.values) {
            val row = cap.parent as? View ?: continue
            if (x >= cap.left && x < cap.right && y >= row.top && y < row.bottom) return true
        }
        return false
    }

    private fun handleFlowIntercept(e: MotionEvent): Boolean {
        if (!ime.engine.flowAllowed || current?.symbols == true || current?.pad != null || !isVisible) {
            if (flowActive) { flowActive = false; flowPointerId = -1; trail.clear() }
            return false
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flowActive = false
                flowPoints.clear()
                if (isOnLetterKey(e.x, e.y)) {
                    flowPointerId = e.getPointerId(0)
                    flowOrigin = KeyPoint(e.x.toDouble(), e.y.toDouble())
                    flowPoints.add(flowOrigin)
                } else {
                    flowPointerId = -1
                }
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!flowActive) flowPointerId = -1
                return flowActive
            }
            MotionEvent.ACTION_MOVE -> {
                if (flowActive) return true
                val idx = if (flowPointerId >= 0) e.findPointerIndex(flowPointerId) else -1
                if (idx < 0 || feedback.choosing || deleting) return false
                val x = e.getX(idx)
                val y = e.getY(idx)
                val dist = kotlin.math.hypot(x - flowOrigin.x, y - flowOrigin.y)
                val threshold = maxOf(slop.toDouble(), 0.35 * (geometry()?.pitchX ?: (36.0 * density)))
                if (dist >= threshold) {
                    flowActive = true
                    clearCallout()
                    roll.clear()
                    for (cap in letters.values) cap.isPressed = false
                    trail.start(flowOrigin.x.toFloat(), flowOrigin.y.toFloat(), e.downTime)
                    for (h in 0 until e.historySize) {
                        val hx = e.getHistoricalX(idx, h)
                        val hy = e.getHistoricalY(idx, h)
                        flowPoints.add(KeyPoint(hx.toDouble(), hy.toDouble()))
                        trail.addPoint(hx, hy, e.getHistoricalEventTime(h))
                    }
                    flowPoints.add(KeyPoint(x.toDouble(), y.toDouble()))
                    trail.addPoint(x, y, e.eventTime)
                    rowsHost.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasActive = flowActive
                flowPointerId = -1
                flowActive = false
                return wasActive
            }
            else -> return flowActive
        }
    }

    private fun handleFlowTouch(e: MotionEvent): Boolean {
        if (!flowActive) return false
        val idx = e.findPointerIndex(flowPointerId)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (idx >= 0) {
                    for (h in 0 until e.historySize) {
                        val hx = e.getHistoricalX(idx, h)
                        val hy = e.getHistoricalY(idx, h)
                        flowPoints.add(KeyPoint(hx.toDouble(), hy.toDouble()))
                        trail.addPoint(hx, hy, e.getHistoricalEventTime(h))
                    }
                    val x = e.getX(idx)
                    val y = e.getY(idx)
                    flowPoints.add(KeyPoint(x.toDouble(), y.toDouble()))
                    trail.addPoint(x, y, e.eventTime)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (idx >= 0) {
                    val x = e.getX(idx)
                    val y = e.getY(idx)
                    flowPoints.add(KeyPoint(x.toDouble(), y.toDouble()))
                    trail.addPoint(x, y, e.eventTime)
                }
                trail.endStroke()
                val pts = ArrayList(flowPoints)
                flowActive = false; flowPointerId = -1; flowPoints.clear()
                ime.engine.flow(pts, geometry())
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (e.getPointerId(e.actionIndex) == flowPointerId) {
                    val pIdx = e.actionIndex
                    val x = e.getX(pIdx)
                    val y = e.getY(pIdx)
                    flowPoints.add(KeyPoint(x.toDouble(), y.toDouble()))
                    trail.addPoint(x, y, e.eventTime)
                    trail.endStroke()
                    val pts = ArrayList(flowPoints)
                    flowActive = false; flowPointerId = -1; flowPoints.clear()
                    ime.engine.flow(pts, geometry())
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                flowActive = false; flowPointerId = -1; flowPoints.clear()
                trail.clear()
                return true
            }
        }
        return true
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(fadeSpaceRunnable); spaceKey.label?.animate()?.cancel()
        cancelGestures(); super.onDetachedFromWindow()
    }

    private companion object {
        const val NUMBER_ROW_HEIGHT_RATIO = 0.78f
        const val BILINGUAL_SPACE_ALPHA = 0.55f
    }
}
