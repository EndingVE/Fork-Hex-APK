package ly.anoma.hex.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import ly.anoma.hex.R
import ly.anoma.hex.sensory.HapticEngine
import ly.anoma.hex.sensory.HapticIntensity
import ly.anoma.hex.sensory.KeyCapCraft
import ly.anoma.hex.sensory.KeyFont
import ly.anoma.hex.sensory.KeyFontResolver
import ly.anoma.hex.sensory.KeyRole
import ly.anoma.hex.sensory.KeySoundEngine
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.sensory.SoundProfile
import kotlin.math.roundToInt

/** One key. The whole view is its touch target; its padding places the drawn keycap (KeyRowLayout sets it).
 * On Classic the keycap is a box that darkens when pressed. On the flat themes it has no box at all: its
 * glyphs (the label, an icon, the space line) turn to the active colour and grow a tenth, and a thin accent
 * line grows under them, as it goes down; they ease back as it lifts. */
internal class KeyCap(
    context: Context,
    fill: Int,
    description: String,
    private val haptics: () -> Boolean,
    private val look: KeyboardLook,
    click: () -> Unit,
    private val sensoryPrefs: SensoryPreferences? = null,
    private val hapticEngine: HapticEngine? = null,
    private val keySoundEngine: KeySoundEngine? = null,
    private val audioManager: AudioManager? = null,
    private val isModifier: Boolean = false,
) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var fillColor = fill
    private val isTransparent = fill == android.graphics.Color.TRANSPARENT
    var role: KeyRole = KeyRole.Letter
    var label: TextView? = null
    val face = FrameLayout(context)
    /** The system's key click this key plays as it goes down, when the system's Touch sounds are on. */
    var sound = AudioManager.FX_KEYPRESS_STANDARD
    private var hint: TextView? = null
    private var downAt = 0L
    private var liftAt = 0L

    private val glyphs = ArrayList<View>()
    private var accentLine: View? = null
    private var progress = 0f
    private var animator: ValueAnimator? = null
    /** A glyph's colour at rest; the active colour is [KeyboardLook.active]. */
    var rest = look.letter
        set(value) { field = value; paint() }

    init {
        contentDescription = description
        // The key click below replaces View's own, which would sound again as performClick runs on lifting.
        isFocusable = true; isSoundEffectsEnabled = false; setOnClickListener { click() }
        face.isDuplicateParentStateEnabled = true
        face.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        applyFaceBackground()
        addView(face, LayoutParams(-1, -1))
    }

    private fun applyFaceBackground() {
        if (look.flat || isTransparent) {
            face.background = null
            return
        }
        val d = resources.displayMetrics.density
        val radius = when (look.keyStyle) {
            KeyStyle.FlatMinimal -> KeyboardMetrics.CORNER * d
            KeyStyle.SoftKeycap -> KeyboardMetrics.KEYCAP_SOFT_CORNER * d
            KeyStyle.OutlinedGlass -> KeyboardMetrics.KEYCAP_GLASS_CORNER * d
            KeyStyle.Pill -> 999f * d
        }
        val strokePx = if (look.keyStyle == KeyStyle.OutlinedGlass) {
            (maxOf(1, look.keyStroke) * d).roundToInt()
        } else {
            0
        }
        val paints = StateListDrawable()
        if (look.keyStyle == KeyStyle.OutlinedGlass) {
            val pressedEdge = if (look.lightGlyphs) 0x55FFFFFF else 0x33000000
            val restEdge = if (look.lightGlyphs) 0x38FFFFFF else 0x22000000
            paints.addState(
                intArrayOf(android.R.attr.state_pressed),
                KeyCapCraft.createGlassKeyDrawable(look.pressed, look.panelEdge, pressedEdge, radius, maxOf(1, strokePx)),
            )
            paints.addState(
                intArrayOf(),
                KeyCapCraft.createGlassKeyDrawable(fillColor, look.panelEdge, restEdge, radius, maxOf(1, strokePx)),
            )
        } else {
            fun shape(color: Int) = GradientDrawable().apply {
                cornerRadius = radius
                setColor(color)
                if (strokePx > 0) setStroke(strokePx, look.panelEdge)
            }
            paints.addState(intArrayOf(android.R.attr.state_pressed), shape(look.pressed))
            paints.addState(intArrayOf(), shape(fillColor))
        }
        face.background = paints
    }

    fun applyLook(nextRest: Int = look.letter) {
        fillColor = when {
            isTransparent -> android.graphics.Color.TRANSPARENT
            isModifier -> look.modifier
            else -> look.key
        }
        applyFaceBackground()
        rest = nextRest
        accentLine?.setBackgroundColor(look.accent)
        hint?.setTextColor(look.quiet)
        label?.let { look.shadowed(it) }
        if (!look.flat) {
            for (g in glyphs) {
                when (g) {
                    is TextView -> g.setTextColor(rest)
                    is GlyphImage -> {
                        g.halo = look.shadow
                        g.imageTintList = ColorStateList.valueOf(rest)
                    }
                    is ImageView -> g.imageTintList = ColorStateList.valueOf(rest)
                    else -> g.setBackgroundColor(rest)
                }
            }
        } else {
            for (g in glyphs) {
                if (g is GlyphImage) g.halo = look.shadow
            }
            paint()
        }
    }

    /** Adds [view] to the glyphs the press animation colours and scales. */
    fun glyph(view: View) { glyphs += view; paint() }
    /** [view] keeps its own colour: the press animation leaves it alone. */
    fun unglyph(view: View) { glyphs -= view }

    /** The accent line under the glyph, [drop] px below the key's centre and [width] px long. */
    fun underline(drop: Int, width: Int) {
        if (!look.flat) return
        val line = accentLine ?: View(context).also { v ->
            v.setBackgroundColor(look.accent); v.alpha = progress
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            accentLine = v; addView(v, LayoutParams(width, 1))
        }
        val thin = (2 * resources.displayMetrics.density).roundToInt()
        line.layoutParams = LayoutParams(width, thin, Gravity.CENTER).also { it.topMargin = drop }
        paint()
    }

    /** A key that is itself a line (the space bar) has no accent line under it. */
    fun withoutUnderline() { accentLine?.let(::removeView); accentLine = null }

    private fun paint() {
        if (!look.flat) return
        val scale = 1f + PRESS_SCALE * progress
        val colour = blend(rest, look.active, progress)
        for (g in glyphs) {
            g.scaleX = scale; g.scaleY = scale
            when (g) {
                is TextView -> g.setTextColor(colour)
                is ImageView -> g.setColorFilter(colour)
                else -> g.setBackgroundColor(colour)
            }
        }
        accentLine?.let { it.alpha = progress; it.scaleX = 0.4f + 0.6f * progress }
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) { progress = target; paint(); return }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = if (target > progress) PRESS_MS else RELEASE_MS; interpolator = DECELERATE
            addUpdateListener { progress = it.animatedValue as Float; paint() }
            start()
        }
    }

    override fun setPressed(pressed: Boolean) {
        val changed = pressed != isPressed
        super.setPressed(pressed)
        if (look.flat) {
            if (changed) animateTo(if (pressed) 1f else 0f)
        } else if (!isTransparent && changed) {
            KeyCapCraft.animatePressScale(face, pressed, sensoryPrefs?.keySpringEnabled ?: true)
        }
    }
    override fun onDetachedFromWindow() { animator?.cancel(); face.animate().cancel(); super.onDetachedFromWindow() }

    private fun vibrates() = vibrates(context, haptics())
    // A tap as each key goes down, as on Gboard. Mechanical sound profiles replace system click when enabled.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            downAt = event.eventTime
            val sensory = sensoryPrefs
            val hEngine = hapticEngine
            if (hEngine != null && sensory != null) {
                hEngine.perform(this, role, sensory.hapticIntensity, vibrates())
            } else if (vibrates()) {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            val sEngine = keySoundEngine
            val profile = sensory?.soundProfile
            when {
                sensory == null -> audioManager?.playSoundEffect(sound)
                profile == SoundProfile.Off -> Unit
                profile == SoundProfile.System -> audioManager?.playSoundEffect(sound)
                profile != null && sEngine != null -> sEngine.play(role, profile, sensory.soundVolume)
                else -> audioManager?.playSoundEffect(sound)
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) liftAt = event.eventTime
        return super.dispatchTouchEvent(event)
    }
    /** A key that acts as it lifts lifted: Gboard's second, lighter tick, only after a press of
     * [KeyboardMetrics.RELEASE_TICK_MS] or more (Gboard: none at 190 ms, one at 200 ms). */
    fun typedOnLift() {
        val intensity = sensoryPrefs?.hapticIntensity
        if (intensity == HapticIntensity.Off) return
        if (liftAt - downAt >= KeyboardMetrics.RELEASE_TICK_MS && vibrates()) {
            val hEngine = hapticEngine
            if (hEngine != null && intensity != null) {
                hEngine.perform(
                    view = this,
                    role = KeyRole.Letter,
                    intensity = intensity,
                    enabled = true,
                    fallbackConstant = HapticFeedbackConstants.KEYBOARD_RELEASE,
                )
            } else {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_RELEASE)
            }
        }
    }
    /** Row 1's digit, small in the corner, quiet enough that the key still reads as its letter. The flat
     * themes hide hints unless [showInFlat] is true, in which case they draw a subtle 8.5 sp cue. */
    fun hint(text: String?, showInFlat: Boolean = false) {
        if (text == null || (look.flat && !showInFlat)) { hint?.visibility = GONE; return }
        val h = hint ?: TextView(context).apply {
            KeyFontResolver.apply(this, sensoryPrefs?.keyFont ?: KeyFont.Inter, 500)
            includeFontPadding = false
            setTextColor(look.quiet)
            val d = resources.displayMetrics.density
            face.addView(this, LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = (3 * d).roundToInt(); marginEnd = (4.5f * d).roundToInt() })
        }.also { hint = it }
        val glyph = look.fit(context).glyph
        if (look.flat) {
            h.textSize = 8.5f * glyph
            h.alpha = 0.45f
        } else {
            h.textSize = 9.5f * glyph
            h.alpha = 1f
        }
        h.setTextColor(look.quiet)
        h.text = text
        h.visibility = VISIBLE
    }
    // View normally posts its click after UP. Letter gestures commit on UP itself;
    // posting space or shift behind the next letter can reorder fast input.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> isPressed = true
            MotionEvent.ACTION_MOVE -> if (event.x < -slop || event.x > width + slop ||
                event.y < -slop || event.y > height + slop) isPressed = false
            MotionEvent.ACTION_UP -> { val click = isPressed; isPressed = false; if (click) performClick() }
            MotionEvent.ACTION_CANCEL -> isPressed = false
        }
        return true
    }
    override fun performClick(): Boolean = super.performClick()
    override fun getAccessibilityClassName() = "android.widget.Button"

    companion object {
        val DECELERATE = DecelerateInterpolator()
        const val PRESS_SCALE = 0.1f
        const val PRESS_MS = 120L
        const val RELEASE_MS = 150L
        /** The flat themes' letters: a lighter stroke and 8.8 % smaller than the first cut (0.85). */
        const val LETTER_SCALE = 0.775f
        const val LETTER_WEIGHT = 280
        /** The period is a bare dot: a heavier stroke and a larger size give it the comma's visual weight. */
        const val PERIOD_WEIGHT = 700
        const val PERIOD_SCALE = 1.25f
    }
}

/** Hex's Haptics setting and the system's Keyboard vibration both on. */
internal fun vibrates(context: Context, haptics: Boolean) = haptics && KeyboardVibration.enabled(context)

/** The system's keyboard-vibration setting, read once and refreshed by one content observer instead
 * of a Binder IPC on every key down/up. */
private object KeyboardVibration {
    @Volatile private var cached: Int? = null
    @Volatile private var observed = false
    fun enabled(context: Context): Boolean {
        val app = context.applicationContext
        if (!observed) synchronized(this) {
            if (!observed) {
                cached = runCatching { Settings.System.getInt(app.contentResolver, "keyboard_vibration_enabled", 1) }.getOrDefault(1)
                runCatching {
                    val uri = Settings.System.getUriFor("keyboard_vibration_enabled")
                    app.contentResolver.registerContentObserver(uri, false,
                        object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                            override fun onChange(selfChange: Boolean) { cached = null }
                        })
                }
                observed = true
            }
        }
        return (cached ?: runCatching { Settings.System.getInt(app.contentResolver, "keyboard_vibration_enabled", 1) }.getOrDefault(1).also { cached = it }) != 0
    }
}

/** Builds keys with the keyboard's look, sensory preferences, and haptics setting. */
internal class KeyCaps(
    private val context: Context,
    val look: KeyboardLook,
    private val haptics: () -> Boolean,
    private val sensoryPrefs: SensoryPreferences? = null,
    private val hapticEngine: HapticEngine? = null,
    private val keySoundEngine: KeySoundEngine? = null,
) {
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private fun dp(value: Float) = (value * context.resources.displayMetrics.density).roundToInt()
    private val audioManager: AudioManager? = context.applicationContext.getSystemService(AudioManager::class.java)
    val flat get() = look.flat
    val ink get() = look.letter
    val key get() = look.key
    val modifier get() = look.modifier
    /** The keyboard's height setting scales every glyph by this (see [HeightFit.glyph]): text sizes, icons, the lines under them. */
    val fit = look.fit(context)
    val glyph = fit.glyph

    /** Letters are Gboard's size (19.4 dp capitals); labels such as ?123 are smaller. The flat themes set
     * them lighter and a little smaller, and their small labels in spaced capitals. */
    /** [wide] labels (ENTER, ?123 and the like, several letters in a fixed-width key) shrink with the height but never grow past their 100 % size: they would no longer fit. */
    fun size(sp: Float, mark: Boolean = false, wide: Boolean = false) = (if (wide) minOf(glyph, 1f) else glyph) * (if (!flat || mark) sp else if (sp >= 20f) sp * KeyCap.LETTER_SCALE else sp * 0.8f)
    /** A text key's label: the flat themes drop Gboard's question mark from ?123. */
    fun caption(s: String) = if (flat && s.length > 1) s.removePrefix("?") else s

    fun cap(
        s: String,
        desc: String,
        fill: Int = key,
        sp: Float = 26f,
        isModifier: Boolean = false,
        click: () -> Unit,
    ): KeyCap {
        val c = KeyCap(context, fill, desc, haptics, look, click, sensoryPrefs, hapticEngine, keySoundEngine, audioManager, isModifier)
        // Punctuation keeps its size and a heavier stroke: at a letter's lightness a comma all but vanishes.
        val mark = s.length == 1 && !s[0].isLetterOrDigit()
        val weight = if (!flat) {
            if (sp >= 20f) 400 else 500
        } else if (s == ".") {
            KeyCap.PERIOD_WEIGHT
        } else if (mark) {
            450
        } else if (sp >= 20f) {
            KeyCap.LETTER_WEIGHT
        } else {
            450
        }
        c.label = TextView(context).apply {
            text = caption(s); textSize = size(sp, mark, s.length != 1) * (if (flat && s == ".") KeyCap.PERIOD_SCALE else 1f)
            KeyFontResolver.apply(this, sensoryPrefs?.keyFont ?: KeyFont.Inter, weight)
            if (flat && sp < 20f) letterSpacing = 0.08f
            gravity = Gravity.CENTER; includeFontPadding = false
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTextColor(ink)
            look.shadowed(this)
            c.face.addView(this, FrameLayout.LayoutParams(-1, -1))
        }
        c.glyph(c.label!!)
        // A line under the glyph: clears lowercase descenders (g, j, p, q, y) while staying inside the keycap.
        c.underline(dp(FlatChrome.letterUnderlineDrop(size(sp, wide = s.length != 1), glyph)), if (sp >= 20f || s.length < 2) dp(20) else dp(size(sp, wide = true) * 0.62f * s.length.coerceAtMost(7) + 4f))
        return c
    }
    fun icon(
        res: Int,
        desc: String,
        fill: Int,
        click: () -> Unit,
        tint: Int = ink,
        size: Int = 24,
        isModifier: Boolean = false,
    ): KeyCap {
        val c = KeyCap(context, fill, desc, haptics, look, click, sensoryPrefs, hapticEngine, keySoundEngine, audioManager, isModifier)
        val image = GlyphImage(context, look.shadow).apply {
            setImageResource(res); imageTintList = ColorStateList.valueOf(tint)
        }
        val box = dp(size * glyph)
        c.face.addView(image, FrameLayout.LayoutParams(box, box, Gravity.CENTER))
        c.glyph(image)
        c.underline(dp((size / 2 + 5) * glyph), dp(20))
        return c
    }
    /** A key that is a thin horizontal line (the flat themes' space bar), its [label] small beneath. */
    fun bar(desc: String, click: () -> Unit): KeyCap {
        val c = cap("", desc, key, 14f, click = click)
        val line = View(context)
        val lp = FrameLayout.LayoutParams(dp(60), maxOf(1, dp(1.5f)), Gravity.CENTER)
        lp.topMargin = -dp(5f * glyph)
        c.face.addView(line, lp)
        c.glyph(line)
        c.face.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = ((r - l) * 0.42f).roundToInt()
            if (w > 0 && lp.width != w) { lp.width = w; line.layoutParams = lp }
        }
        c.withoutUnderline()
        c.label?.let { tv ->
            tv.gravity = Gravity.CENTER; tv.translationY = dp(10f * glyph).toFloat(); c.unglyph(tv); tv.setTextColor(look.quiet)
        }
        return c
    }
}

/** [from] eased towards [to] by [t] (0 to 1), channel by channel. */
internal fun blend(from: Int, to: Int, t: Float): Int {
    fun channel(shift: Int): Int {
        val a = (from shr shift) and 0xFF; val b = (to shr shift) and 0xFF
        return (a + (b - a) * t).roundToInt().coerceIn(0, 255)
    }
    return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}
