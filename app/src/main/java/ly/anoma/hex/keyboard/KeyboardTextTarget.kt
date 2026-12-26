package ly.anoma.hex.keyboard

import android.content.ClipDescription
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo

/** Everything the keyboard engine may read from or do to the editor. The IME passes its live
 * InputConnection; a test can pass a fake. Each call reaches the field focused at that moment. */
internal interface KeyboardTextTarget {
    val connected: Boolean
    fun before(length: Int): String?
    fun after(length: Int): String?
    fun selected(): String?
    fun capsMode(mask: Int): Int
    fun commit(text: String): Boolean
    fun commitContent(uri: Uri, mimeType: String, description: String, linkUri: Uri?): Boolean = false
    fun deleteBefore(length: Int): Boolean
    fun deleteAfter(length: Int): Boolean = false
    fun deleteCodePointsBefore(count: Int): Boolean
    fun deleteCodePointsAfter(count: Int): Boolean = false
    fun setComposingRegion(start: Int, end: Int): Boolean = false
    fun setComposingText(text: String, newCursorPosition: Int = 1): Boolean = false
    fun finishComposingText(): Boolean = false
    fun beginBatch()
    fun endBatch()
    fun setSelection(start: Int, end: Int): Boolean
    fun performEditorAction(id: Int): Boolean
    fun defaultEditorAction(): Boolean
    fun sendKey(code: Int)
    fun sendKeyEvent(keyCode: Int, metaState: Int = 0): Boolean {
        if (metaState == 0) {
            sendKey(keyCode)
            return true
        }
        return false
    }
    fun performContextMenuAction(id: Int): Boolean = false
}

/** The current editor's InputConnection, looked up on every call: it changes with each field. */
internal class InputConnectionTarget(private val ime: InputMethodService) : KeyboardTextTarget {
    private val ic get() = ime.currentInputConnection
    override val connected get() = ic != null
    override fun before(length: Int) = ic?.getTextBeforeCursor(length, 0)?.toString()
    override fun after(length: Int) = ic?.getTextAfterCursor(length, 0)?.toString()
    override fun selected() = ic?.getSelectedText(0)?.toString()
    override fun capsMode(mask: Int) = ic?.getCursorCapsMode(mask) ?: 0
    override fun commit(text: String) = ic?.commitText(text, 1) ?: false
    override fun commitContent(uri: Uri, mimeType: String, description: String, linkUri: Uri?): Boolean = runCatching {
        val info = InputContentInfo(uri, ClipDescription(description, arrayOf(mimeType)), linkUri)
        ic?.commitContent(info, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null) ?: false
    }.getOrDefault(false)
    override fun deleteBefore(length: Int) = ic?.deleteSurroundingText(length, 0) ?: false
    override fun deleteAfter(length: Int) = ic?.deleteSurroundingText(0, length) ?: false
    override fun deleteCodePointsBefore(count: Int) = ic?.deleteSurroundingTextInCodePoints(count, 0) ?: false
    override fun deleteCodePointsAfter(count: Int) = ic?.deleteSurroundingTextInCodePoints(0, count) ?: false
    override fun setComposingRegion(start: Int, end: Int) = ic?.setComposingRegion(start, end) ?: false
    override fun setComposingText(text: String, newCursorPosition: Int) = ic?.setComposingText(text, newCursorPosition) ?: false
    override fun finishComposingText() = ic?.finishComposingText() ?: false
    override fun beginBatch() { ic?.beginBatchEdit() }
    override fun endBatch() { ic?.endBatchEdit() }
    override fun setSelection(start: Int, end: Int) = ic?.setSelection(start, end) ?: false
    override fun performEditorAction(id: Int) = ic?.performEditorAction(id) ?: false
    override fun defaultEditorAction() = ime.sendDefaultEditorAction(true)
    override fun sendKey(code: Int) = ime.sendDownUpKeyEvents(code)
    override fun sendKeyEvent(keyCode: Int, metaState: Int): Boolean {
        val conn = ic ?: return false
        if (metaState == 0) {
            ime.sendDownUpKeyEvents(keyCode)
            return true
        }
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState)
        return conn.sendKeyEvent(down) && conn.sendKeyEvent(up)
    }
    override fun performContextMenuAction(id: Int): Boolean = ic?.performContextMenuAction(id) ?: false
}
