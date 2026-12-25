package ly.anoma.hex.keyboard

import java.util.ArrayDeque

internal enum class UndoKind {
    Autocorrect,
    DeleteSlide,
    Snippet,
    Dictation,
    DoubleSpace,
    Replacement,
}

internal data class TextUndoEntry(
    val kind: UndoKind,
    val original: String,
    val inserted: String,
    val trailing: String = "",
    val language: String = "",
    val wordCount: Int = 0,
    val cursorOffset: Int = -1,
    val createdAtMs: Long = 0L,
)

/**
 * Bounded undo/redo stack (default depth 10) for local keyboard mutations such as
 * autocorrections, delete-slides, snippet expansions, dictation inserts, double-space periods,
 * and text replacements.
 */
internal class TextUndoStack(private val maxDepth: Int = DEFAULT_MAX_DEPTH) {
    private val undoDeque = ArrayDeque<TextUndoEntry>()
    private val redoDeque = ArrayDeque<TextUndoEntry>()

    val size: Int get() = undoDeque.size
    val redoSize: Int get() = redoDeque.size
    val canUndo: Boolean get() = undoDeque.isNotEmpty()
    val canRedo: Boolean get() = redoDeque.isNotEmpty()

    fun push(entry: TextUndoEntry) {
        if (maxDepth <= 0) return
        redoDeque.clear()
        while (undoDeque.size >= maxDepth) {
            undoDeque.pollFirst()
        }
        undoDeque.addLast(entry)
    }

    fun peek(): TextUndoEntry? = undoDeque.peekLast()

    fun peekRedo(): TextUndoEntry? = redoDeque.peekLast()

    fun popUndo(): TextUndoEntry? {
        val entry = undoDeque.pollLast() ?: return null
        while (redoDeque.size >= maxDepth) {
            redoDeque.pollFirst()
        }
        redoDeque.addLast(entry)
        return entry
    }

    fun popRedo(): TextUndoEntry? {
        val entry = redoDeque.pollLast() ?: return null
        while (undoDeque.size >= maxDepth) {
            undoDeque.pollFirst()
        }
        undoDeque.addLast(entry)
        return entry
    }

    fun removeTopUndoIf(predicate: (TextUndoEntry) -> Boolean): TextUndoEntry? {
        val top = undoDeque.peekLast() ?: return null
        if (!predicate(top)) return null
        return undoDeque.pollLast()
    }

    fun clear() {
        undoDeque.clear()
        redoDeque.clear()
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 10
    }
}
