package ly.anoma.hex.keyboard

import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import ly.anoma.hex.R
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/** Both callouts live inside the input window. No popup takes focus away from the editor. */
internal class LetterFeedback(private val host: ViewGroup, private val look: KeyboardLook) {
    private val context = host.context
    private fun dp(n: Int) = (context.resources.displayMetrics.density * n).roundToInt()
    private fun face(color: Int, radius: Int, border: Boolean = false) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        if (border) setStroke(dp(1), look.panelEdge)
    }
    private var panel: LinearLayout? = null
    // The one-letter popup shown on nearly every tap is reused; only a held key's multi-cell panel
    // is built for its shape.
    private var singlePanel: LinearLayout? = null
    private var singleLabel: TextView? = null
    // While a held key's list is open the keys behind it fade, as Gboard's do, so the list's edges never
    // sit against half a key.
    private val scrim = View(context).apply {
        setBackgroundColor(look.scrim); alpha = 0.67f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var dimmed = false
    // The options shown, nearest the key first; a held key's options are chosen by sliding.
    private var rows: List<List<String>> = emptyList()
    private var row = 0
    private var index = 0
    private var left = 0
    private var bottom = 0
    private var cell = 0
    private var holding = false
    private val pad get() = dp(3)
    /** The pop-up's rows and letters follow the height setting like the keys' glyphs. */
    private val glyph = look.fit(context).glyph
    private val rowHeight get() = (dp(36) * glyph).roundToInt()
    val choosing get() = holding
    fun selected() = rows.getOrNull(row)?.getOrNull(index)
    fun applyLook() {
        scrim.setBackgroundColor(look.scrim)
        singlePanel?.let { bar ->
            bar.background = face(look.panel, 10, true)
            singleLabel?.apply {
                setTextColor(look.panelInk)
                useInter(if (look.flat) 400 else 500)
            }
            bar.invalidate()
        }
        panel?.let { bar ->
            if (bar !== singlePanel) {
                bar.background = face(look.panel, 10, true)
                highlight()
                bar.invalidate()
            }
        }
        scrim.invalidate()
    }
    fun clear() {
        panel?.let { host.overlay.remove(it) }; panel = null; rows = emptyList(); holding = false
        if (dimmed) { host.overlay.remove(scrim); dimmed = false }
    }
    /** The key's pop-up: one option shows the letter above the finger; more are a held key's list in one
     * row, the first under the finger and the rest reading away from the nearer edge. */
    fun present(key: View, options: List<String>) = show(key, listOf(options), 0, options.size > 1)
    /** A held key's options in rows, the first row nearest the key, with [default] of it under the finger;
     * held with a single option, that option still types on lifting. */
    fun hold(key: View, options: List<List<String>>, default: Int = 0) = show(key, options, default, true)
    private fun show(key: View, options: List<List<String>>, default: Int, hold: Boolean) {
        clear()
        if (host.width <= 0 || options.firstOrNull().isNullOrEmpty()) return
        val r = Rect(0, 0, key.width, key.height); host.offsetDescendantRectToMyCoords(key, r)
        val reverse = hold && options.size == 1 && options[0].size > 1 && r.centerX() > host.width * .52
        rows = if (reverse) listOf(options[0].reversed()) else options
        holding = hold; row = 0
        index = (if (reverse) rows[0].lastIndex - default else default).coerceIn(0, rows[0].lastIndex)
        val columns = rows.maxOf { it.size }
        val edge = dp(4)
        cell = if (hold) minOf(key.width.coerceIn(dp(28), dp(38)), (host.width - 2 * (edge + pad)) / columns) else key.width + dp(6)
        val w = cell * columns + 2 * pad; val h = rowHeight * rows.size + 2 * pad
        left = (r.centerX() - pad - cell * index - cell / 2).coerceIn(edge, host.width - w - edge)
        val y = (r.top - h - dp(2)).coerceAtLeast(0)
        bottom = y + h
        val simple = !hold && rows.size == 1 && rows[0].size == 1
        val bar = if (simple) {
            singlePanel ?: LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = face(look.panel, 10, true)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                val label = TextView(context).apply {
                    gravity = Gravity.CENTER; setTextColor(look.panelInk)
                    useInter(if (look.flat) 400 else 500); includeFontPadding = false
                }
                singleLabel = label
                addView(label, LinearLayout.LayoutParams(-1, -1))
                singlePanel = this
            }
        } else LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = face(look.panel, 10, true)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        bar.setPadding(pad, pad, pad, pad)
        if (simple) singleLabel?.apply {
            text = rows[0][0]; textSize = 27f * glyph; setTextColor(look.panelInk)
        } else for (line in rows.asReversed()) bar.addView(LinearLayout(context).apply {
            for (s in line) addView(TextView(context).apply {
                text = s; gravity = Gravity.CENTER; setTextColor(look.panelInk)
                useInter(if (look.flat) 400 else 500); textSize = (if (hold) 21f else 27f) * glyph; includeFontPadding = false
            }, LinearLayout.LayoutParams(cell, -1))
        }, LinearLayout.LayoutParams(-1, rowHeight))
        panel = bar; highlight()
        bar.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        bar.layout(left, y, left + w, y + h)
        if (hold) { scrim.layout(0, 0, host.width, host.height); host.overlay.add(scrim); dimmed = true }
        host.overlay.add(bar)
    }
    /** The finger moved to ([x], [y]) in the host's coordinates: the option under it, the nearest row's below the list. */
    fun move(x: Float, y: Float) {
        if (!holding) return
        val nextRow = ((bottom - pad - y) / rowHeight).toInt().coerceIn(0, rows.lastIndex)
        val next = ((x - left - pad) / cell).toInt().coerceIn(0, rows[nextRow].lastIndex)
        if (row != nextRow || index != next) { row = nextRow; index = next; highlight() }
    }
    private fun highlight() {
        val bar = panel ?: return
        if (bar === singlePanel) {
            singleLabel?.setTextColor(look.panelInk)
            return
        }
        for ((r, line) in rows.withIndex()) {
            val cells = bar.getChildAt(rows.lastIndex - r) as LinearLayout
            for (i in line.indices) {
                val label = cells.getChildAt(i) as TextView
                val on = holding && r == row && i == index
                label.background = if (on) face(look.highlight, 7) else null
                label.setTextColor(if (on) look.highlightInk else look.panelInk)
            }
        }
    }
    companion object {
        private val accents = mapOf('e' to "eèéêëēėę", 'a' to "aàáâäæãåā", 'i' to "iìíîïīį",
            'o' to "oôöòóœøōõ", 'u' to "uûüùúū", 'y' to "yÿ", 'n' to "nñń", 'c' to "cçćč",
            's' to "sßśš", 'z' to "zžźż", 'l' to "lł", 'ñ' to "ñn")
        fun options(c: Char, language: String): List<String> {
            val lower = c.lowercaseChar()
            val raw = when (language) {
                "es" -> when (lower) {
                    'a' -> "aáàäâãåąæāª"; 'e' -> "eéèëêęėē"; 'i' -> "iíïìîįī"; 'o' -> "oóòöôõøœōº"; 'u' -> "uúüùûū"; 'n' -> "nńñ"; else -> accents[lower]
                }
                "nb" -> when (lower) {
                    'a' -> "aàáâäãā"; 'o' -> "oôöòóœōõ"; 'æ' -> "æä"; 'ø' -> "øö"; else -> accents[lower]
                }
                // Gboard's French and Italian long-press lists (Pixel 8 emulator, black box), most used first;
                // the apostrophe key holds the typographic quotes Gboard offers there.
                "fr" -> when (lower) {
                    'a' -> "aàâæáäãåāª"; 'e' -> "eéèêëēęė"; 'i' -> "iîïìíīįĩ"; 'o' -> "oôœöòóõøōº"; 'u' -> "uùûüúūũ"
                    'y' -> "yÿ"; 'c' -> "cçćč"; 'n' -> "nñ"; 's' -> "sß"; '\'' -> "'’‘‚‹›"; else -> null
                }
                "it" -> when (lower) {
                    'a' -> "aàáâäæãåāª"; 'e' -> "eèéêëęėē"; 'i' -> "iìíîïĩīį"; 'o' -> "oòóôöõøœōº"; 'u' -> "uùúûüũū"
                    'c' -> "cçčć"; 'n' -> "nñ"; 's' -> "sß"; else -> null
                }
                "de" -> when (lower) {
                    'a' -> "aàáâæãåā"; 'o' -> "oôòóœøōõ"; 'u' -> "uûùúū"; else -> accents[lower]
                }
                else -> accents[lower]
            }
            return raw.orEmpty().map { (if (c.isUpperCase()) (if (it == 'ß') 'ẞ' else it.uppercaseChar()) else it).toString() }
        }

        /** What a held letter offers: on row 1 its digit first, under the finger (Gboard types the digit
         * when a held q to p lifts), then its accents with the letter itself. */
        fun holds(c: Char, language: String, digit: Char?): List<String> {
            val accents = options(c, language)
            return if (digit == null) accents else listOf(digit.toString()) + accents
        }

        // Gboard's held symbols (Pixel 8 emulator, API 36, black box) on the keys Hex's pages share with
        // its: the option Gboard selects first, then the rest left to right. Digits offer themselves first.
        private val symbols = mapOf('1' to "1½⅓¼⅕⅙⅐⅛⅑⅒", '2' to "2⅔⅖", '3' to "3⅗¾⅜", '4' to "4⅘", '5' to "5⅝⅚",
            '7' to "7⅞", '0' to "0∅ⁿ", '#' to "№", '$' to "¢€£₹¥₱", '-' to "_—–·", '+' to "±", '(' to "<[{",
            ')' to ">]}", '*' to "†★‡", '"' to "”„“«»", '\'' to "’‚‘‹›", '!' to "¡", '?' to "¿‽", '.' to "…",
            '%' to "‰℅", '^' to "↑←↓→", '=' to "≠∞≈", '<' to "≤«‹⟨", '>' to "≥⟩»›", '•' to "♪♣♠♥♦")
        fun symbolHolds(c: Char): List<String> = symbols[c].orEmpty().map { it.toString() }

        /** The period key's held punctuation on the letters page, as Gboard's three rows (nearest the key
         * first), with the comma under the finger. */
        val periodHolds = listOf(listOf("(", ")", "#", "!", ",", "?"), listOf("-", ":", "@", "'", "/", ";"),
            listOf("·", "_", "&", "%", "\"", "+"))
        /** Spanish adds inverted ¿ and ¡ on the first row while keeping the comma at [PERIOD_DEFAULT]. */
        val spanishPeriodHolds = listOf(listOf("(", ")", "¡", "!", ",", "?", "¿"), listOf("-", ":", "@", "'", "/", ";"),
            listOf("·", "_", "&", "%", "\"", "+", "#"))
        /** Domain suffixes offered on long-pressing period in URL and email fields. */
        val urlEmailPeriodHolds = listOf(listOf(".com", ".es", ".org", ".net", ".io"))
        const val PERIOD_DEFAULT = 4

        fun periodHoldsFor(language: String, fieldKind: FieldKind = FieldKind.Text): List<List<String>> = when {
            fieldKind == FieldKind.Url || fieldKind == FieldKind.Email -> urlEmailPeriodHolds
            language == "es" -> spanishPeriodHolds
            else -> periodHolds
        }
    }
}
