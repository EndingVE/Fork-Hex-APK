package ly.anoma.hex.keyboard

import android.view.KeyEvent

/**
 * In-memory [KeyboardTextTarget] used by inline emoji/GIF search so keystrokes operate on the
 * search bar without touching the external editor or recording into personal history.
 */
internal class SearchBufferTarget(
    private val onQueryChanged: (String) -> Unit,
    private val onSubmit: ((String) -> Unit)? = null,
) : KeyboardTextTarget {
    private val buffer = StringBuilder()
    private var selStart = 0
    private var selEnd = 0
    private var batchDepth = 0
    private var dirtyInBatch = false
    private var lastNotified = ""

    override val connected: Boolean = true

    val query: String
        get() = buffer.toString()

    fun clear() {
        if (buffer.isEmpty()) {
            selStart = 0
            selEnd = 0
            return
        }
        buffer.clear()
        selStart = 0
        selEnd = 0
        notifyIfChanged()
    }

    override fun before(length: Int): String {
        if (length <= 0) return ""
        val start = minOf(selStart, selEnd).coerceIn(0, buffer.length)
        val from = (start - length).coerceAtLeast(0)
        return buffer.substring(from, start)
    }

    override fun after(length: Int): String {
        if (length <= 0) return ""
        val end = maxOf(selStart, selEnd).coerceIn(0, buffer.length)
        val to = (end + length).coerceAtMost(buffer.length)
        return buffer.substring(end, to)
    }

    override fun selected(): String {
        if (selStart == selEnd) return ""
        return buffer.substring(minOf(selStart, selEnd), maxOf(selStart, selEnd))
    }

    override fun capsMode(mask: Int): Int = 0

    override fun commit(text: String): Boolean {
        val lo = minOf(selStart, selEnd).coerceIn(0, buffer.length)
        val hi = maxOf(selStart, selEnd).coerceIn(0, buffer.length)
        buffer.replace(lo, hi, text)
        val caret = lo + text.length
        selStart = caret
        selEnd = caret
        notifyIfChanged()
        return true
    }

    override fun deleteBefore(length: Int): Boolean {
        if (length < 0) return false
        val lo = minOf(selStart, selEnd).coerceIn(0, buffer.length)
        val hi = maxOf(selStart, selEnd).coerceIn(0, buffer.length)
        if (lo != hi) {
            buffer.delete(lo, hi)
            selStart = lo
            selEnd = lo
            notifyIfChanged()
            return true
        }
        if (length == 0 || lo == 0) return true
        val from = (lo - length).coerceAtLeast(0)
        buffer.delete(from, lo)
        selStart = from
        selEnd = from
        notifyIfChanged()
        return true
    }

    override fun deleteCodePointsBefore(count: Int): Boolean {
        if (count < 0) return false
        val lo = minOf(selStart, selEnd).coerceIn(0, buffer.length)
        val hi = maxOf(selStart, selEnd).coerceIn(0, buffer.length)
        if (lo != hi) {
            buffer.delete(lo, hi)
            selStart = lo
            selEnd = lo
            notifyIfChanged()
            return true
        }
        if (count == 0 || lo == 0) return true
        var pos = lo
        var remaining = count
        while (remaining > 0 && pos > 0) {
            val cp = Character.codePointBefore(buffer, pos)
            pos -= Character.charCount(cp)
            remaining--
        }
        buffer.delete(pos, lo)
        selStart = pos
        selEnd = pos
        notifyIfChanged()
        return true
    }

    fun replace(oldLength: Int, replacement: String): Boolean {
        beginBatch()
        return try {
            deleteBefore(oldLength) && commit(replacement)
        } finally {
            endBatch()
        }
    }

    override fun beginBatch() {
        batchDepth++
    }

    override fun endBatch() {
        if (batchDepth <= 0) return
        batchDepth--
        if (batchDepth == 0 && dirtyInBatch) {
            dirtyInBatch = false
            notifyIfChanged()
        }
    }

    override fun setSelection(start: Int, end: Int): Boolean {
        val s = start.coerceIn(0, buffer.length)
        val e = end.coerceIn(0, buffer.length)
        selStart = minOf(s, e)
        selEnd = maxOf(s, e)
        return true
    }

    override fun performEditorAction(id: Int): Boolean {
        onSubmit?.invoke(buffer.toString())
        return true
    }

    override fun defaultEditorAction(): Boolean {
        onSubmit?.invoke(buffer.toString())
        return true
    }

    override fun sendKey(code: Int) {
        when (code) {
            KeyEvent.KEYCODE_DEL -> deleteCodePointsBefore(1)
            KeyEvent.KEYCODE_ENTER -> defaultEditorAction()
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val caret = when {
                    selStart != selEnd -> minOf(selStart, selEnd)
                    selStart > 0 -> selStart - Character.charCount(Character.codePointBefore(buffer, selStart))
                    else -> 0
                }
                selStart = caret
                selEnd = caret
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val caret = when {
                    selStart != selEnd -> maxOf(selStart, selEnd)
                    selEnd < buffer.length -> selEnd + Character.charCount(Character.codePointAt(buffer, selEnd))
                    else -> buffer.length
                }
                selStart = caret
                selEnd = caret
            }
            KeyEvent.KEYCODE_MOVE_HOME -> {
                selStart = 0
                selEnd = 0
            }
            KeyEvent.KEYCODE_MOVE_END -> {
                selStart = buffer.length
                selEnd = buffer.length
            }
        }
    }

    private fun notifyIfChanged() {
        if (batchDepth > 0) {
            dirtyInBatch = true
            return
        }
        val current = buffer.toString()
        if (current != lastNotified) {
            lastNotified = current
            onQueryChanged(current)
        }
    }
}
