package ly.anoma.hex.keyboard

/** Pure-Kotlin visibility and timing rules for the flat themes' clean chrome. */
internal object FlatChrome {
    const val SPACE_HOLD_MS = 1200L
    const val SPACE_FADE_MS = 250L
    const val MIN_CONTRAST_RATIO = 3.0

    /** Flat themes always draw the thin-stroke ⏎ icon on the enter key, never action text. */
    fun enterShowsText(flat: Boolean): Boolean = !flat

    /** Flat themes keep the idle strip free of hint text unless a menu page title is shown. */
    fun showIdleHint(flat: Boolean, choosing: Boolean): Boolean = !flat || choosing

    /** Shift key's three visual states. */
    enum class ShiftVisualState { OFF, SHIFTED, CAPS_LOCK }

    /** Letter label shown on a key across all themes (lowercase when unshifted, uppercase when shifted/locked). */
    fun shownLetter(c: Char, symbols: Boolean, shifted: Boolean, locked: Boolean = false): String =
        if (!symbols && (shifted || locked)) c.uppercaseChar().toString() else c.toString()

    fun shiftVisualState(shifted: Boolean, locked: Boolean): ShiftVisualState = when {
        locked -> ShiftVisualState.CAPS_LOCK
        shifted -> ShiftVisualState.SHIFTED
        else -> ShiftVisualState.OFF
    }

    /** Shift glyph tint: uses accent when active across all themes (flat and keycap) so it stays distinct even in high contrast. */
    fun shiftTint(flat: Boolean, state: ShiftVisualState, letterColor: Int, accentColor: Int): Int =
        if (state != ShiftVisualState.OFF) accentColor else letterColor

    /** Whether the bottom caps-lock indicator bar should be shown across every theme. */
    fun capsLockBarVisible(state: ShiftVisualState): Boolean = state == ShiftVisualState.CAPS_LOCK

    /** Distance in dp below a key's centre for the press underline, clearing lowercase descenders (g, j, p, q, y). */
    fun letterUnderlineDrop(textSizeSp: Float, glyphScale: Float): Float =
        textSizeSp * 0.73f / 2f + 8.5f * glyphScale

    /** Alpha of the spacebar's language label [elapsedMs] after opening or switching language. */
    fun spaceLabelAlpha(elapsedMs: Long, fadeMs: Long = SPACE_FADE_MS, holdMs: Long = SPACE_HOLD_MS): Float {
        if (elapsedMs <= holdMs) return 1f
        if (fadeMs <= 0L) return 0f
        return (1f - (elapsedMs - holdMs).toFloat() / fadeMs).coerceIn(0f, 1f)
    }
}
