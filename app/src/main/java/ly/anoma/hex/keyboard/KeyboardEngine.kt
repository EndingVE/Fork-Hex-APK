package ly.anoma.hex.keyboard

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import ly.anoma.hex.ai.ExtractedTarget
import ly.anoma.hex.ai.TargetAnchor
import ly.anoma.hex.ai.TextRewriteController
import ly.anoma.hex.ai.TextTargetExtractor
import ly.anoma.hex.productivity.SnippetMatch
import ly.anoma.hex.productivity.SnippetStore
import ly.anoma.hex.speech.AiEditorContext
import ly.anoma.hex.speech.EditorContextClassifier
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.speech.SpokenText
import ly.anoma.hex.typing.EmojiPrediction
import ly.anoma.hex.typing.EmojiPredictor
import ly.anoma.hex.typing.FlowDecoder
import ly.anoma.hex.typing.KeyGrid
import ly.anoma.hex.typing.KeyPoint
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.PersonalWords
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.Suggestion
import ly.anoma.hex.typing.TypingConfig
import ly.anoma.hex.typing.TypingModel
import ly.anoma.hex.typing.TypingWord

internal data class DictationContext(
    val allowCloudRewrite: Boolean,
    val editorContext: AiEditorContext,
    val localBeforeCursor: String?,
    val fieldHint: String?,
    val fieldLabel: String?,
)

internal data class UndoChip(
    val kind: UndoKind,
    val wordCount: Int = 0,
)

/** What the engine shows: the keys' page and the strip's slots. */
internal interface KeyboardSurface {
    fun showPage(page: KeyboardPage)
    /** The strip, in the typing model's order: what was typed first when it shows, then the fix or the
     * likeliest word, then the rest. Next words after a space are [Suggestion.Kind.Next]. */
    fun suggestions(slots: List<Suggestion>)
    fun emojiPrediction(prediction: EmojiPrediction?) {}
    fun undoChip(chip: UndoChip?) {}
}

/** Keys in, text out: the current word, autocorrection and its undo, spaces, shift and the key pages.
 * It talks to the editor only through [KeyboardTextTarget] and to the views through [KeyboardSurface]. */
internal class KeyboardEngine(
    private val target: KeyboardTextTarget,
    private val feedback: TypingConfig,
    private val layoutLanguage: () -> Spoken,
    private val loadDecoder: (String) -> SpatialDecoder,
    /** Reads Android's personal dictionary for a model; runs on [background]. */
    private val readPersonal: ((TypingModel) -> PersonalWords)? = null,
    private val background: Executor = Executor { it.run() },
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    private val main: Handler? = null,
    private val learned: LearnedModel? = null,
    private val emojiPredictor: () -> EmojiPredictor? = { null },
    private val snippetStore: SnippetStore? = null,
    private val onTextActivity: (() -> Unit)? = null,
    private val secondaryLanguage: () -> String? = { null },
    private val autoExpandSnippets: () -> Boolean = { true },
    private val clipboardText: () -> String? = { null },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) {
    internal companion object {
        /** The fix and the decoder's readings wait for this pause in typing: working them out costs a
         * search (2 ms median, 16 ms p95 per letter on the API 31 emulator), which shouldn't delay keys. */
        const val CHIP_PAUSE_MS = 100L
        const val SNAPSHOT_DEBOUNCE_MS = 350L
        val WHITESPACE_REGEX = Regex("\\s+")
        const val OPENING_MARKS = "¿¡«—–\u201C\u2018\"(["
        const val DELETE_SLIDE_TAIL_LEN = 32
        val KNOWN_ABBREVIATIONS = listOf("p. ej.", "e.g.", "i.e.", "sra.", "etc.", "dr.", "sr.", "vs.")

        internal sealed interface AutofillHintsRead {
            data object Absent : AutofillHintsRead
            data class Present(val hints: Array<String>) : AutofillHintsRead
            data object Unreadable : AutofillHintsRead
        }

        internal fun readAutofillHints(attribute: EditorInfo): AutofillHintsRead {
            val extras = attribute.extras ?: return AutofillHintsRead.Absent
            return try {
                val hints = extras.getStringArray("autofillHints")
                if (hints == null) AutofillHintsRead.Absent else AutofillHintsRead.Present(hints)
            } catch (_: RuntimeException) {
                AutofillHintsRead.Unreadable
            }
        }
    }
    private data class DeleteSlideAnchor(val selStartAfterDelete: Int, val beforeTail: String)
    private var pendingChip: Runnable? = null
    private var pendingSnapshot: Runnable? = null
    private var ownMutationDepth = 0
    private var activeDeleteSlide: DeleteSlide? = null
    private var activeDeleteBefore: String = ""
    private val deleteSlideAnchors = ArrayList<Pair<TextUndoEntry, DeleteSlideAnchor>>()
    private var personalSuggestionTexts: Set<String> = emptySet()
    internal val undoStack = TextUndoStack()
    private var undoChipState: UndoChip? = null
    private var snippetUndoArmed = false
    private var lastEmojiPrediction: EmojiPrediction? = null
    private val editObserver = learned?.let { EditObserver(it, clock) { lang, tok -> isCommonWord(lang, tok) } }
    var surface: KeyboardSurface? = null
        set(value) { field = value; lastPage = null }
    private var searchTarget: KeyboardTextTarget? = null
    private val activeTarget: KeyboardTextTarget get() = searchTarget ?: target
    private val isSecureActive get() = secure && searchTarget == null
    private val models = ConcurrentHashMap<String, SpatialDecoder>()
    private val flowDecoders = HashMap<String, FlowDecoder>()
    private var word: TypingWord? = null
    private var editor: EditorInfo? = null
    private var contentMimeTypes: List<String> = emptyList()
    private var ordinaryField = false
    private var emailField = false
    private var noPersonalizedLearning = false
    private var sensitiveEditor = false
    private var prefix = ""
    private var expectedCaret = -1
    private data class Undo(val language: String, val original: String, val replacement: String, val trailing: String = " ")
    private var undo: Undo? = null
    private var activeSnippet: SnippetMatch? = null
    private data class FlowState(
        val word: String,
        val leadingSpace: Boolean,
        val candidates: List<FlowDecoder.Candidate>,
    )
    private var flowState: FlowState? = null
    private var lastFlowWinningLanguage: String? = null
    private val shift = ShiftState()
    private var symbols = false
    private var more = false
    // A number, phone or date field's pad, or the number pad the symbol page's 1234 key opens.
    private var pad: Pad? = null
    private var selStart = -1
    private var selEnd = -1
    // Spaces, each remembered with the text before the cursor it left, so anything else in between
    // (another key, a tap in the text) cancels it: a space for double-space, a picked suggestion's
    // own space, and a space a pick held because the text after the cursor already separates it.
    private var spaceAnchor: String? = null
    private var spaceAt = 0L
    private var pickedAnchor: String? = null
    private var autoSpaceAnchor: String? = null
    private var heldAnchor: String? = null
    private var sessionCounter = 0
    private var sessionId = "0"
    private var lastPage: KeyboardPage? = null
    var secure = true
        private set
    var editorContext: AiEditorContext = AiEditorContext.General
        private set
    private val canLearn get() = searchTarget == null && !secure && !noPersonalizedLearning && !sensitiveEditor && feedback.learnFromTyping
    val canLearnPersonal get() = canLearn
    val isIncognito get() = noPersonalizedLearning
    val isSensitiveEditor get() = sensitiveEditor
    val allowCloudRewrite: Boolean
        get() {
            if (secure || noPersonalizedLearning || sensitiveEditor) return false
            val info = editor ?: return true
            val kind = info.inputType and InputType.TYPE_MASK_CLASS
            val variation = info.inputType and InputType.TYPE_MASK_VARIATION
            if (kind == InputType.TYPE_CLASS_NUMBER || kind == InputType.TYPE_CLASS_PHONE) return false
            if (kind == InputType.TYPE_CLASS_TEXT && variation in setOf(
                    InputType.TYPE_TEXT_VARIATION_URI,
                    InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                )
            ) {
                return false
            }
            return true
        }
    val allowNetworkMedia get() = !secure && !noPersonalizedLearning && !sensitiveEditor
    val activeBilingualPair: Pair<String, String>?
        get() {
            val w = word ?: return null
            val sec = w.secondaryDecoder?.model?.language ?: return null
            val pri = w.decoder.model.language
            return if (sec != pri) pri to sec else null
        }
    val pendingUndoChip: UndoChip? get() = undoChipState
    val acceptedImageMimeTypes: List<String>
        get() = contentMimeTypes.map { it.lowercase(Locale.ROOT) }.filter {
            it == "image/webp" || it == "image/gif" || it == "image/*" || it == "*/*"
        }
    val flowAllowed get() = searchTarget == null && ordinaryField && !symbols && pad == null && feedback.glideTyping && !secure

    fun startInput(attribute: EditorInfo, autofillHints: Array<String>? = null) {
        if (canLearnPersonal) editObserver?.onExternalClearOrLeave()
        cancelPendingSnapshot()
        editObserver?.reset()
        activeDeleteSlide = null
        secure = true
        searchTarget = null
        editor = attribute
        contentMimeTypes = attribute.contentMimeTypes?.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
        val kind = attribute.inputType and InputType.TYPE_MASK_CLASS
        val variation = attribute.inputType and InputType.TYPE_MASK_VARIATION
        secure = when (kind) {
            InputType.TYPE_CLASS_TEXT -> variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        noPersonalizedLearning = (attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        val hintsRead = if (autofillHints != null) {
            AutofillHintsRead.Present(autofillHints)
        } else {
            readAutofillHints(attribute)
        }
        sensitiveEditor = LearnedModel.isSensitiveEditor(attribute) || when (hintsRead) {
            AutofillHintsRead.Absent -> false
            AutofillHintsRead.Unreadable -> true
            is AutofillHintsRead.Present -> LearnedModel.hasSensitiveAutofillHints(hintsRead.hints)
        }
        editorContext = EditorContextClassifier.classify(attribute)
        emailField = kind == InputType.TYPE_CLASS_TEXT && !secure &&
            variation in setOf(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
        // NO_PERSONALIZED_LEARNING stops recording only. Dictionary typing, autocorrect and reading
        // data already pinned or learned on this device stay available in the field.
        ordinaryField = kind == InputType.TYPE_CLASS_TEXT && !secure &&
            variation !in setOf(InputType.TYPE_TEXT_VARIATION_URI, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_FILTER) &&
            attribute.inputType and (InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE) == 0
        sessionCounter++
        sessionId = sessionCounter.toString()
        undoStack.clear()
        deleteSlideAnchors.clear()
        setUndoChip(null)
        resetTyping(); word = null; clearSpaces()
        surface?.emojiPrediction(null)
        pad = Pad.of(attribute.inputType)
        symbols = pad != null
        more = false; shift.reset()
        selStart = attribute.initialSelStart; selEnd = attribute.initialSelEnd
        refreshCaps(force = true)
    }

    fun dictationContext(maxBeforeChars: Int = 360): DictationContext {
        if (secure) {
            return DictationContext(
                allowCloudRewrite = false,
                editorContext = editorContext,
                localBeforeCursor = null,
                fieldHint = null,
                fieldLabel = null,
            )
        }
        val cloudAllowed = allowCloudRewrite
        val localBefore = if (!noPersonalizedLearning && !sensitiveEditor) target.before(maxBeforeChars) else null
        val hint = if (cloudAllowed) editor?.hintText?.toString() else null
        val label = if (cloudAllowed) editor?.label?.toString() else null
        return DictationContext(
            allowCloudRewrite = cloudAllowed,
            editorContext = editorContext,
            localBeforeCursor = localBefore,
            fieldHint = hint,
            fieldLabel = label,
        )
    }

    fun isCommonWord(language: String?, word: String): Boolean {
        val code = if (language == "no") "nb" else language
        val lower = word.lowercase(Locale.ROOT)
        val model = models[code]?.model ?: return SpokenText.commonWord(lower, code)
        return model.index(lower) >= 0 || model.known(lower)
    }

    fun setSearchTarget(buffer: KeyboardTextTarget) {
        if (searchTarget === buffer) return
        resetTyping(); clearSpaces()
        searchTarget = buffer
        pad = null; symbols = false; more = false; shift.reset()
        selStart = 0; selEnd = 0
        word = null
        surface?.suggestions(emptyList())
        surface?.emojiPrediction(null)
        showPlane()
    }

    fun clearSearchTarget(reconfigure: Boolean = true) {
        if (searchTarget == null) return
        resetTyping(); clearSpaces()
        searchTarget = null
        pad = Pad.of(editor?.inputType ?: 0)
        symbols = pad != null
        more = false
        selStart = -1; selEnd = -1
        surface?.suggestions(emptyList())
        surface?.emojiPrediction(null)
        if (reconfigure) {
            refreshCaps(force = true)
            configureTyping()
        }
    }

    fun updateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int) {
        selStart = newSelStart; selEnd = newSelEnd
        if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
            if (searchTarget != null) return
            val matchesExpectedCaret = expectedCaret >= 0 && newSelStart == expectedCaret && newSelEnd == expectedCaret
            if (matchesExpectedCaret) {
                expectedCaret = -1
            } else if (expectedCaret >= 0) {
                // Editors may coalesce selection notifications. Compare the actual surrounding text
                // before invalidating our own in-flight commit, not a stale intermediate offset.
                val suffix = undo?.let { it.replacement + it.trailing } ?: word?.token?.takeIf { it.isNotEmpty() }?.let { prefix + it }
                if (newSelStart != newSelEnd || suffix == null || !endsWith(suffix) ||
                    oldSelStart == expectedCaret) { resetTyping(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null) }
            }
            if (ownMutationDepth == 0 && !matchesExpectedCaret) {
                onTextActivity?.invoke()
                if (oldSelStart > 0 && newSelStart == 0 && newSelEnd == 0) {
                    if (!isSecureActive && activeTarget.connected &&
                        activeTarget.before(1).isNullOrEmpty() && activeTarget.after(1).isNullOrEmpty()) {
                        if (canLearnPersonal) editObserver?.onExternalClearOrLeave()
                    }
                    cancelPendingSnapshot()
                } else if (ordinaryField && !isSecureActive && newSelStart == newSelEnd && newSelStart >= 0 && activeTarget.connected) {
                    reattachWordAroundCursor(newSelStart)
                }
                if (canLearnPersonal && main != null && !(oldSelStart > 0 && newSelStart == 0 && newSelEnd == 0)) {
                    cancelPendingSnapshot()
                    pendingSnapshot = Runnable {
                        pendingSnapshot = null
                        if (!isSecureActive && activeTarget.connected) {
                            editObserver?.onPassiveSnapshot(
                                activeTarget.before(240).orEmpty(),
                                activeTarget.after(64).orEmpty(),
                            )
                        }
                    }.also { main.postDelayed(it, SNAPSHOT_DEBOUNCE_MS) }
                }
            }
            refreshCaps()
        }
    }

    private fun reattachWordAroundCursor(cursorPos: Int) {
        if (flowState != null) return
        val w = word ?: return
        if (symbols || pad != null) return
        val b = activeTarget.before(96).orEmpty()
        val a = activeTarget.after(32).orEmpty()
        if (a.firstOrNull()?.let { it.isLetter() || it == '\'' || it == '\u2019' } == true) return
        val tok = TypingWord.currentToken(b) ?: return
        if (tok.length !in 2..TypingWord.MAX_LENGTH) return
        val beforeWord = b.dropLast(tok.length)
        prefix = beforeWord.takeLast(40)
        w.restored(tok, beforeWord)
        expectedCaret = cursorPos
        showSuggestions(w, b, a)
        updateEmojiPrediction(b, afterSpace = false)
    }

    /** Suggest swear words changed: the current word's suggestions follow at once. */
    fun swearWordsChanged() {
        word?.let {
            it.suggestSwearWords = feedback.suggestSwearWords
            showSuggestions(it)
        }
    }

    /** Android's personal dictionary changed: every loaded language reads it again, off the main thread. */
    fun personalWordsChanged() { for (decoder in models.values) loadPersonal(decoder) }
    private fun loadPersonal(decoder: SpatialDecoder) {
        val read = readPersonal ?: return
        background.execute { decoder.personal = read(decoder.model) }
    }

    private fun endsWithAbbreviation(raw: String): Boolean {
        val trimmed = raw.trimEnd { it.isWhitespace() || it in OPENING_MARKS }
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        return KNOWN_ABBREVIATIONS.any { abbr ->
            if (!lower.endsWith(abbr)) return@any false
            val idx = lower.length - abbr.length
            idx == 0 || !lower[idx - 1].isLetterOrDigit()
        }
    }

    private fun startsSentenceAfterOpener(raw: String): Boolean {
        val withoutOpeners = raw.trimEnd { it in OPENING_MARKS }
        if (withoutOpeners.length == raw.length) return false
        if (endsWithAbbreviation(withoutOpeners)) return false
        val trimmed = withoutOpeners.trimEnd { it.isWhitespace() && it != '\n' }
        return trimmed.isEmpty() || trimmed.last() in ".!?\n"
    }

    /** Whether the field asks for a capital here (with Auto-capitalisation on), or caps lock is on: what shift would show. */
    private fun capsWanted(): Boolean {
        if (shift.locked) return true
        if (searchTarget != null || !feedback.autoCapitalize) return false
        val mask = (editor?.inputType ?: 0) and
            (InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        if (secure || mask == 0) return false
        if ((mask and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0) {
            return activeTarget.capsMode(mask) != 0
        }
        if ((mask and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0 && (mask and InputType.TYPE_TEXT_FLAG_CAP_WORDS) == 0) {
            val b = activeTarget.before(DELETE_SLIDE_TAIL_LEN).orEmpty()
            if (endsWithAbbreviation(b)) return false
            if (activeTarget.capsMode(mask) != 0) return true
            return startsSentenceAfterOpener(b)
        }
        return activeTarget.capsMode(mask) != 0
    }
    private fun refreshCaps(force: Boolean = false) {
        val was = shift.uppercase
        shift.auto(capsWanted())
        if (force || was != shift.uppercase) showPlane()
    }
    private fun showPlane() {
        val enter = if (searchTarget != null) EnterKey(null, EditorInfo.IME_ACTION_SEARCH) else EnterKey.from(editor)
        val kind = if (searchTarget != null) FieldKind.Text else FieldKind.of(editor?.inputType ?: 0)
        val page = KeyboardPage(layoutLanguage(), symbols, more, shift.uppercase, shift.locked, enter, kind, pad)
        if (page == lastPage) return
        lastPage = page
        surface?.showPage(page)
    }
    /** Shift went down: it acts at once, so a held shift and a letter type a capital. */
    fun shiftDown() {
        if (symbols) return
        shift.down(clock()); showPlane()
    }
    /** Shift lifted; on the symbol pages its key switches between them, on lifting.
     * On the letters page with selected text, cycles lowercase -> Title Case -> UPPERCASE -> lowercase. */
    fun shiftUp() {
        if (symbols) { more = !more; showPlane(); return }
        if (!isSecureActive && activeTarget.connected) {
            val selected = activeTarget.selected()
            if (!selected.isNullOrEmpty() && selected.any(Char::isLetter)) {
                val locale = Locale.forLanguageTag(layoutLanguage().layoutCode)
                val next = cycleCase(selected, locale)
                if (next != selected) {
                    val lo = if (selStart >= 0 && selEnd >= 0) minOf(selStart, selEnd) else -1
                    val applied = withOwnMutation {
                        activeTarget.beginBatch()
                        try {
                            val ok = activeTarget.commit(next)
                            if (ok && lo >= 0) {
                                activeTarget.setSelection(lo, lo + next.length)
                            }
                            ok
                        } finally {
                            activeTarget.endBatch()
                        }
                    }
                    if (applied && lo >= 0) {
                        selStart = lo
                        selEnd = lo + next.length
                    }
                }
                shift.reset()
                showPlane()
                return
            }
        }
        val was = shift.uppercase
        shift.up()
        if (was != shift.uppercase) showPlane()
    }

    internal fun cycleCase(text: String, locale: Locale): String {
        val lower = text.lowercase(locale)
        val upper = text.uppercase(locale)
        val title = toTitleCase(text, locale)
        return when {
            text == lower && title != lower -> title
            text == upper -> lower
            text == title && upper != title -> upper
            else -> lower
        }
    }

    private fun toTitleCase(text: String, locale: Locale): String {
        val out = StringBuilder(text.length)
        var capitalizeNext = true
        for (ch in text) {
            if (ch.isLetter()) {
                if (capitalizeNext) {
                    out.append(ch.toString().uppercase(locale))
                    capitalizeNext = false
                } else {
                    out.append(ch.toString().lowercase(locale))
                }
            } else {
                out.append(ch)
                if (ch.isWhitespace() || ch in "-_/(") capitalizeNext = true
            }
        }
        return out.toString()
    }
    fun mode() { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null); symbols = !symbols; more = false; shift.forgetTap(); showPlane() }
    /** Back to the letters page from wherever (the emoji panel's and the symbol pad's ABC). */
    fun letters() {
        if (pad == null && !symbols) return
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null)
        pad = null; symbols = false; more = false; shift.forgetTap(); showPlane()
    }
    /** A pad's own switches: the phone pad's symbols and back, the symbol page's 1234 key. */
    fun pad(next: Pad) { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null); pad = next; symbols = true; more = false; showPlane() }
    /** The symbol pad's !?#: back to the symbol page. */
    fun symbolsPage() { resetTyping(); surface?.emojiPrediction(null); pad = null; symbols = true; more = false; showPlane() }
    private fun resetTyping() {
        cancelChip(); word?.reset(); undo = null; snippetUndoArmed = false; activeSnippet = null; flowState = null; lastFlowWinningLanguage = null; personalSuggestionTexts = emptySet(); expectedCaret = -1; prefix = ""
    }
    private fun clearSpaces() { spaceAnchor = null; pickedAnchor = null; autoSpaceAnchor = null; heldAnchor = null }
    private fun setUndoChip(chip: UndoChip?) {
        if (undoChipState == chip) return
        undoChipState = chip
        surface?.undoChip(chip)
    }
    fun clearUndoChip() = setUndoChip(null)
    private fun cancelChip() { pendingChip?.let { main?.removeCallbacks(it) }; pendingChip = null }
    private fun cancelPendingSnapshot() { pendingSnapshot?.let { main?.removeCallbacks(it) }; pendingSnapshot = null }
    private inline fun <T> withOwnMutation(block: () -> T): T {
        ownMutationDepth++
        return try { block() } finally { ownMutationDepth-- }
    }
    fun configureTyping(keepWord: Boolean = false) {
        if (searchTarget != null) {
            resetTyping(); word = null; showPlane(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null); return
        }
        val language = layoutLanguage().layoutCode
        val secLang = secondaryLanguage()?.takeIf { it != language }
        val active = word
        val around = snapshot()
        if (ordinaryField && keepWord && active != null && active.decoder.model.language == language &&
            active.secondaryDecoder?.model?.language == secLang && active.spatial == feedback.spatial &&
            active.token.isNotEmpty() && endsWith(around.before, prefix + active.token)) {
            showPlane(); showSuggestions(active, around.before, around.after); updateEmojiPrediction(around.before, false); return
        }
        resetTyping()
        word = if (ordinaryField) {
            try {
                val primaryDecoder = models.getOrPut(language) { loadDecoder(language).also(::loadPersonal) }
                val secondaryDecoder = secLang?.let { code ->
                    runCatching { models.getOrPut(code) { loadDecoder(code).also(::loadPersonal) } }.getOrNull()
                }
                TypingWord(primaryDecoder, feedback.spatial, learned, secondaryDecoder)
                    .also { it.suggestSwearWords = feedback.suggestSwearWords }
            } catch (_: java.io.IOException) { null } // The editor can still type if its assets cannot be read.
        } else null
        showPlane()
        surface?.emojiPrediction(null)
        if (!showSnippetSuggestion(around.before) && !showPersonalSuggestions(around.before)) showSuggestions(word, around.before, around.after)
    }

    private data class Around(val before: String, val after: String)
    private fun snapshot() = if (isSecureActive) Around("", "") else Around(activeTarget.before(96).orEmpty(), activeTarget.after(1).orEmpty())

    /** The active non-whitespace tail, including the digits and email punctuation form fields use. */
    private fun activeToken(before: String): String =
        before.takeLast(64).takeLastWhile { it.isLetterOrDigit() || it in "@._+-" }

    private fun triggerWord(before: String): String? {
        var end = before.trimEnd()
        while (end.lastOrNull() == ':') end = end.dropLast(1)
        return TypingWord.previousWord(end).takeIf { it.isNotEmpty() }
    }

    /** The token whose suffix a personal-data chip replaces, or null when none is active. Reading is
     * intentionally independent of the Learn-from-typing setting: that setting gates recording only. */
    private fun emailToken(before: String): String? {
        if (secure || learned == null) return null
        val tok = activeToken(before)
        if (emailField) return tok
        if ('@' in tok) return tok
        if (tok.length >= 2 && tok.any { it.isLetter() }) return tok
        return null
    }

    /** Personal suggestions for a text snapshot. One model query per keystroke path: after @ the
     * email query already returns both complete emails and domain endings; otherwise the personal
     * query searches pinned data, promoted tokens and matching emails. */
    private fun personalHits(before: String): Pair<String, List<String>> {
        val lm = learned
        if (searchTarget != null || secure || lm == null) return "" to emptyList()
        val tok = activeToken(before)
        val hits = when {
            tok.isNotEmpty() && (tok.length >= 2 || '@' in tok) ->
                if ('@' in tok || emailField) lm.emailSuggestions(tok, 3)
                else lm.personalTokenSuggestions(tok, null, 3)
            tok.isEmpty() && emailField -> lm.emailSuggestions("", 3)
            tok.isEmpty() -> lm.personalTokenSuggestions("", triggerWord(before), 3)
            else -> emptyList()
        }
        return tok to hits.distinct().take(3)
    }

    private fun showPersonalSuggestions(before: String): Boolean {
        val (tok, hits) = personalHits(before)
        if (hits.isEmpty()) return false
        val mayTakeStrip = emailField || symbols || pad != null || word?.token.isNullOrEmpty() || '@' in tok
        if (!mayTakeStrip) return false
        personalSuggestionTexts = hits.toSet()
        surface?.suggestions(hits.map { Suggestion(it, Suggestion.Kind.Word) })
        return true
    }

    private fun showSnippetSuggestion(beforeText: String): Boolean {
        activeSnippet = null
        if (isSecureActive || searchTarget != null) return false
        val store = snippetStore ?: return false
        val match = store.match(beforeText, learned?.quickData().orEmpty()) ?: return false
        activeSnippet = match
        personalSuggestionTexts = emptySet()
        surface?.suggestions(listOf(Suggestion(match.expansion, Suggestion.Kind.Word)))
        return true
    }

    // The strip while a word is typed: completions at once, then, after a pause, the model's whole
    // strip with what space will put in. A fix you turned down twice shows as a plain word.
    private fun showSuggestions(w: TypingWord?, beforeText: String? = null, afterText: String? = null) {
        cancelChip()
        val curBefore = beforeText ?: before()
        val curAfter = afterText ?: after()
        if (showSnippetSuggestion(curBefore)) return
        if (w != null && w.token.isNotEmpty()) {
            val personal = personalHits(curBefore).second
            val extra = personal.firstOrNull()
            val baseSlots = w.strip(autocorrect = false)
            val merged = if (extra == null) baseSlots else (baseSlots.take(2) + Suggestion(extra, Suggestion.Kind.Word)).take(3)
            personalSuggestionTexts = if (extra != null && baseSlots.take(2).none { it.text == extra }) setOf(extra) else emptySet()
            surface?.suggestions(merged)
            if (!feedback.autocorrect || !canEndWord(curAfter)) return
            val token = w.token
            pendingChip = Runnable {
                pendingChip = null
                if (word === w && w.token == token) {
                    val slots = w.strip(autocorrect = true).map {
                        if (it.kind == Suggestion.Kind.Fix && feedback.blocked(w.decoder.model.language, token, it.text))
                            Suggestion(it.text, Suggestion.Kind.Word) else it
                    }
                    val withPersonal = if (extra == null) slots else (slots.take(2) + Suggestion(extra, Suggestion.Kind.Word)).take(3)
                    personalSuggestionTexts = if (extra != null && slots.take(2).none { it.text == extra }) setOf(extra) else emptySet()
                    surface?.suggestions(withPersonal)
                }
            }.also { main?.postDelayed(it, CHIP_PAUSE_MS) }
            return
        }
        if (showPersonalSuggestions(curBefore)) return
        val b = if (w != null && !symbols && selStart == selEnd) curBefore else null
        showPredictions(if (b != null && TypingWord.boundary(b.lastOrNull())) b else null, curAfter, checkPersonal = false)
    }
    /** Next words for the text before the cursor, capitalised as shift would be. */
    private fun showPredictions(before: String?, after: String? = null, checkPersonal: Boolean = true) {
        if (before != null && showSnippetSuggestion(before)) return
        if (checkPersonal && before != null && showPersonalSuggestions(before)) return
        personalSuggestionTexts = emptySet()
        val w = word
        surface?.suggestions(if (w != null && before != null && !symbols && canEndWord(after ?: after()))
            w.predictions(before, capitalize = capsWanted()).map { Suggestion(it, Suggestion.Kind.Next) } else emptyList())
    }
    private fun before() = if (isSecureActive) "" else activeTarget.before(96).orEmpty()
    private fun after() = if (isSecureActive) "" else activeTarget.after(1).orEmpty()
    private fun endsWith(beforeText: String, suffix: String) = !isSecureActive && beforeText.endsWith(suffix)
    private fun endsWith(suffix: String) = !isSecureActive && activeTarget.before(suffix.length) == suffix
    private fun canEndWord(afterText: String?) = !isSecureActive && (afterText?.firstOrNull()?.let {
        !it.isLetterOrDigit() && it !in "'_/@#"
    } ?: true)
    private fun canEndWord() = canEndWord(after())
    private fun canPredictEmoji(): Boolean =
        searchTarget == null && !secure && !emailField && !symbols && pad == null && ordinaryField
    private fun updateEmojiPrediction(beforeText: String, afterSpace: Boolean = false) {
        val predictor = if (canPredictEmoji()) emojiPredictor() else null
        if (predictor == null) {
            surface?.emojiPrediction(null)
            return
        }
        val token = word?.token?.takeIf { it.isNotEmpty() } ?: TypingWord.currentToken(beforeText).orEmpty()
        val prev = if (afterSpace && token.isEmpty()) TypingWord.previousWord(beforeText).takeIf { it.isNotEmpty() } else null
        val lang = lastFlowWinningLanguage?.ifEmpty { null }
            ?: word?.lastWinningLanguage?.ifEmpty { null }
            ?: word?.decoder?.model?.language
            ?: layoutLanguage().layoutCode
        val prediction = if (token.isNotEmpty() || (afterSpace && prev != null)) {
            predictor.predict(token, prev, afterSpace = afterSpace, canLearn = canLearnPersonal, language = lang)
        } else {
            null
        }
        lastEmojiPrediction = prediction
        surface?.emojiPrediction(prediction)
    }
    private fun inputDone() {
        val was = shift.uppercase
        shift.typed()
        if (was != shift.uppercase) showPlane()
    }
    /** The letter a touch near a key's edge types: the key it landed on, or a neighbour within
     * TypingWord.REACH dp ([near], distances in dp) that the word list makes clearly likelier next. Only
     * while autocorrect is on in an ordinary text field on the letters page, and never with caps lock. */
    fun likelierLetter(hit: Char, near: Map<Char, Double>, keys: Collection<Char>): Char {
        val w = word ?: return hit
        if (near.isEmpty() || symbols || shift.locked || !feedback.autocorrect || !activeTarget.connected) return hit
        return w.likelierKey(before(), hit, near, keys)
    }
    /** Shift as the keys show it: letters type capitals while it is on or held. */
    val uppercase get() = shift.uppercase

    fun letter(
        text: String,
        x: Double,
        y: Double,
        grid: KeyGrid,
        explicit: Boolean = false,
        near: Map<Char, Double> = emptyMap(),
        keys: Collection<Char> = emptyList(),
    ) {
        if (!activeTarget.connected) return
        notifyTextActivity()
        val around = snapshot()
        val w = word
        if (w == null || symbols || !text.single().isLetter()) { type(text, around); return }
        val resolved = if (!explicit && near.isNotEmpty() && !shift.locked && feedback.autocorrect) {
            w.likelierKey(around.before, text.single(), near, keys).toString()
        } else {
            text
        }
        undo = null
        var b = around.before
        if (w.token.isEmpty()) {
            b = takeHeldSpace(b)
            prefix = b.takeLast(40); w.reset(b)
            if (!w.startsWord(b) || !canEndWord(around.after)) { type(resolved, around); return }
        }
        clearSpaces()
        if (w.token.length >= TypingWord.MAX_LENGTH) { type(resolved, around); return }
        val start = if (expectedCaret >= 0) expectedCaret else minOf(selStart, selEnd)
        expectedCaret = if (start >= 0) start + resolved.length else -1
        if (withOwnMutation { activeTarget.commit(resolved) }) {
            if (selStart >= 0 && selStart == selEnd) {
                selStart += resolved.length
                selEnd = selStart
            }
            if (explicit) w.explicit(resolved) else w.letter(resolved, x, y, grid)
            val afterCommit = b + resolved
            if (canLearnPersonal) editObserver?.onPassiveSnapshot(afterCommit, around.after)
            showSuggestions(w, afterCommit, around.after)
            updateEmojiPrediction(afterCommit, afterSpace = false)
        } else {
            resetTyping()
            surface?.emojiPrediction(null)
        }
        inputDone()
    }
    // A space a pick held goes in before the next word starts; returns the text before the cursor.
    private fun takeHeldSpace(beforeText: String): String {
        if (heldAnchor == null || heldAnchor != beforeText) return beforeText
        heldAnchor = null
        if (!withOwnMutation { activeTarget.commit(" ") }) return beforeText
        if (expectedCaret >= 0) expectedCaret++
        return "$beforeText "
    }
    private fun replace(old: String, new: String, beforeText: String): Boolean {
        if (isSecureActive || !activeTarget.connected) return false
        // With a non-empty selection deleteSurroundingText would remove text outside the selection.
        if (activeTarget.selected()?.isNotEmpty() == true || (old.isNotEmpty() && !endsWith(beforeText, old))) return false
        val ok = withOwnMutation {
            activeTarget.beginBatch()
            try {
                (old.isEmpty() || activeTarget.deleteBefore(old.length)) && activeTarget.commit(new)
            } finally { activeTarget.endBatch() }
        }
        if (ok && selStart >= 0 && selStart == selEnd) {
            selStart = (selStart - old.length + new.length).coerceAtLeast(0)
            selEnd = selStart
        }
        return ok
    }
    private fun replace(old: String, new: String) = replace(old, new, before())

    /** Glide/Flow gesture completed on the letters plane: decode, auto-space, insert best, offer alternatives. */
    fun flow(points: List<KeyPoint>, grid: KeyGrid?) {
        if (!flowAllowed || grid == null || !activeTarget.connected || points.size < 2) return
        notifyTextActivity()
        val w = word ?: return
        resetTyping(); clearSpaces()
        val b = takeHeldSpace(before())
        val leadingSpace = b.isNotEmpty() && !b.last().isWhitespace() && b.last() !in "([{\u201C\u2018'\"/¿¡«—–"
        val effectiveBefore = if (leadingSpace) "$b " else b
        val prevText = TypingWord.previousWord(effectiveBefore).takeIf { it.isNotEmpty() }
        val prevIdx = w.decoder.model.context(prevText.orEmpty())
        val lang = w.decoder.model.language
        val fd = flowDecoders.getOrPut(lang) { FlowDecoder(w.decoder.model, w.decoder.personal, learned, w.secondaryDecoder?.model) }
            .also {
                it.personal = w.decoder.personal
                it.learned = learned
                it.secondaryModel = w.secondaryDecoder?.model
                it.langPrior = w.langPrior
            }
        val cands = fd.decode(grid, points, prevIdx, prevText, feedback.suggestSwearWords,
            capitalize = shift.uppercase, allCaps = shift.locked, limit = 3, updateLangPrior = false)
        if (cands.isEmpty()) return
        val best = cands[0].text
        val winningLang = fd.lastWinningLanguage.ifEmpty { lang }
        val commitText = if (leadingSpace) " $best" else best
        val savedSelStart = selStart
        val savedSelEnd = selEnd
        val committed = withOwnMutation {
            activeTarget.beginBatch()
            try { activeTarget.commit(commitText) } finally { activeTarget.endBatch() }
        }
        if (!committed) return
        if (cands[0].languageMargin >= 1.0) fd.confirmLanguage(winningLang)
        if (savedSelStart >= 0 && savedSelEnd >= 0) {
            val newCaret = minOf(savedSelStart, savedSelEnd) + commitText.length
            selStart = newCaret
            selEnd = newCaret
            expectedCaret = newCaret
        }
        w.langPrior = fd.langPrior
        lastFlowWinningLanguage = winningLang
        flowState = FlowState(best, leadingSpace, cands)
        if (canLearn) learned?.recordWord(winningLang, best, prevText, sentenceStart = TypingWord.startsSentence(effectiveBefore))
        if (canLearnPersonal) {
            editObserver?.onWordCommitted(effectiveBefore + best, winningLang, sessionId)
            editObserver?.onPassiveSnapshot(b + commitText, "")
        }
        surface?.suggestions(cands.map { Suggestion(it.text, Suggestion.Kind.Word) })
        updateEmojiPrediction(b + commitText, afterSpace = false)
        inputDone()
    }

    /** A strip slot was tapped. What was typed, a fix or a word goes in with its space, unless the text
     * after the cursor already starts with a space or closing mark: then the space waits for the next
     * key that starts a word. A space right after a picked word is swallowed (it still counts towards
     * double-space), and a closing mark takes its place. */
    fun pickSuggestion(text: String) {
        if (activeTarget.connected) notifyTextActivity()
        val around = snapshot()
        var b = around.before
        val snippet = activeSnippet
        if (snippet != null && text == snippet.expansion && !isSecureActive && endsWith(b, snippet.rawTrigger)) {
            if (expandSnippet(snippet, b, around.after, appendTrailingSpace = false)) {
                inputDone()
                refreshCaps()
            }
            return
        }
        val fs = flowState
        if (fs != null && !symbols && canEndWord(around.after) && endsWith(b, fs.word)) {
            if (replace(fs.word, text, b)) {
                flowState = fs.copy(word = text)
                val pickedCandidate = fs.candidates.firstOrNull { it.text == text }
                    ?: fs.candidates.firstOrNull { it.text.equals(text, ignoreCase = true) }
                val lang = pickedCandidate?.language?.ifEmpty { null }
                    ?: lastFlowWinningLanguage?.ifEmpty { null }
                    ?: word?.lastWinningLanguage?.ifEmpty { null }
                    ?: word?.decoder?.model?.language
                    ?: layoutLanguage().layoutCode
                lastFlowWinningLanguage = lang
                word?.let { w ->
                    val prevLang = fs.candidates.firstOrNull { it.text == fs.word }?.language?.ifEmpty { null }
                    if (prevLang != null && prevLang != lang) {
                        val fd = flowDecoders[w.decoder.model.language]
                        if (fd != null) {
                            fd.secondaryModel = w.secondaryDecoder?.model
                            fd.langPrior = w.langPrior
                            fd.confirmLanguage(lang)
                            w.langPrior = fd.langPrior
                        }
                    }
                }
                if (canLearn) {
                    val beforeWord = b.dropLast(fs.word.length)
                    val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                    val sentenceStart = TypingWord.startsSentence(beforeWord)
                    if (canLearnPersonal && editObserver != null && fs.word != text) {
                        editObserver.onExplicitCorrection(lang, fs.word, text, prevText, "flow_pick", sessionId, sentenceStart)
                    } else {
                        learned?.recordWord(lang, text, prevText, weight = 2, sentenceStart = sentenceStart)
                    }
                    if (canLearnPersonal) {
                        editObserver?.onPassiveSnapshot(beforeWord + text, around.after)
                    }
                }
                val slots = listOf(Suggestion(text, Suggestion.Kind.Word)) +
                    fs.candidates.map { it.text }.filter { !it.equals(text, ignoreCase = true) }.take(2).map { Suggestion(it, Suggestion.Kind.Word) }
                surface?.suggestions(slots)
                updateEmojiPrediction(b.dropLast(fs.word.length) + text, afterSpace = false)
                inputDone()
            }
            return
        }
        val lm = learned
        val (tail, personal) = personalHits(b)
        val isPersonalPick = text in personalSuggestionTexts || emailField || '@' in tail || word?.token.isNullOrEmpty()
        if (lm != null && text in personal && isPersonalPick) {
            val committed = when {
                '@' in tail && '@' !in text -> {
                    val oldDomain = tail.substringAfter('@')
                    if (replace(oldDomain, text, b)) {
                        val email = tail.substringBefore('@') + "@" + text
                        if (canLearnPersonal) {
                            lm.recordEmail(email)
                            editObserver?.onPassiveSnapshot(b.dropLast(oldDomain.length) + text, around.after)
                        }
                        true
                    } else false
                }
                else -> if (replace(tail, text, b)) {
                    if (canLearnPersonal) {
                        if ('@' in text) lm.recordEmail(text) else lm.recordPersonalToken(text, sessionId)
                        editObserver?.onPassiveSnapshot(b.dropLast(tail.length) + text, around.after)
                    }
                    true
                } else false
            }
            if (committed) { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null); inputDone() }
            return
        }
        val w = word ?: return
        if (symbols || !canEndWord(around.after)) return
        val old = w.token
        if (old.isNotEmpty() && !endsWith(b, prefix + old)) { resetTyping(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null); return }
        if (old.isEmpty() && !w.startsWord(b)) return
        val holds = SpaceRules.separates(around.after)
        clearSpaces()
        val insertion = if (holds) text else "$text "
        if (replace(old, insertion, b)) {
            if (canLearn) {
                val beforeWord = b.dropLast(old.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                val lang = w.decoder.model.language
                val sentenceStart = TypingWord.startsSentence(beforeWord)
                if (old.isNotEmpty() && text == old) learned?.recordLiteralAcceptance(lang, text, prevText, sentenceStart = sentenceStart)
                else learned?.recordWord(lang, text, prevText, sentenceStart = sentenceStart)
            }
            resetTyping()
            b = b.dropLast(old.length) + insertion
            if (canLearnPersonal) {
                editObserver?.onWordCommitted(b.dropLast(if (holds) 0 else 1), w.decoder.model.language, sessionId)
                editObserver?.onPassiveSnapshot(b, around.after)
            }
            if (holds) heldAnchor = b else pickedAnchor = b
            showPredictions(b, around.after)
            if (holds) surface?.emojiPrediction(null) else updateEmojiPrediction(b, afterSpace = true)
            inputDone()
        }
    }

    private fun expandSnippet(
        snippet: SnippetMatch,
        beforeText: String,
        afterText: String,
        appendTrailingSpace: Boolean,
    ): Boolean {
        val clipboardBlocked = isSecureActive || noPersonalizedLearning || sensitiveEditor
        val resolved = SnippetStore.resolveExpansion(
            expansion = snippet.expansion,
            nowMs = wallClock(),
            clipboardText = if (clipboardBlocked) null else clipboardText(),
            secure = clipboardBlocked,
        )
        val hasCursor = "{cursor}" in snippet.expansion
        val trailing = if (appendTrailingSpace && !hasCursor) " " else ""
        val insertion = resolved.text + trailing
        val applied = withOwnMutation {
            activeTarget.beginBatch()
            try {
                val ok = replace(snippet.rawTrigger, insertion, beforeText)
                if (ok && hasCursor && selStart >= 0) {
                    val base = (selStart - insertion.length).coerceAtLeast(0)
                    val targetPos = base + resolved.cursorOffset
                    if (activeTarget.setSelection(targetPos, targetPos)) {
                        selStart = targetPos
                        selEnd = targetPos
                    }
                }
                ok
            } finally {
                activeTarget.endBatch()
            }
        }
        if (!applied) return false
        resetTyping()
        clearSpaces()
        undoStack.push(
            TextUndoEntry(
                kind = UndoKind.Snippet,
                original = snippet.rawTrigger,
                inserted = resolved.text,
                trailing = trailing,
                cursorOffset = if (hasCursor) resolved.cursorOffset else -1,
                createdAtMs = clock(),
            ),
        )
        snippetUndoArmed = true
        val nb = beforeText.dropLast(snippet.rawTrigger.length) + insertion
        if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, afterText)
        surface?.suggestions(emptyList())
        surface?.emojiPrediction(null)
        return true
    }

    /** The space bar, tapped at [point] in [grid]'s coordinates (null off the letters page). */
    fun space(point: KeyPoint? = null, grid: KeyGrid? = null) {
        if (!activeTarget.connected) return
        val now = clock()
        val around = snapshot()
        val b = around.before
        when {
            heldAnchor != null && heldAnchor == b -> { clearSpaces(); showPredictions(b, around.after); updateEmojiPrediction(b, afterSpace = false); return }
            pickedAnchor != null && pickedAnchor == b -> { clearSpaces(); spaceAnchor = b; spaceAt = now; showPredictions(b, around.after); updateEmojiPrediction(b, afterSpace = true); return }
            word != null && spaceAnchor == b && now - spaceAt <= SpaceRules.DOUBLE_SPACE_MS && SpaceRules.periodFits(b) -> {
                clearSpaces()
                if (replace(" ", ". ", b)) {
                    notifyTextActivity()
                    undoStack.push(
                        TextUndoEntry(
                            kind = UndoKind.DoubleSpace,
                            original = " ",
                            inserted = ". ",
                            createdAtMs = now,
                        ),
                    )
                    val nb = b.dropLast(1) + ". "
                    if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                    resetTyping(); snippetUndoArmed = true; showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); refreshCaps(); return
                }
            }
        }
        clearSpaces()
        learnBoundaryToken(b)
        val w = word
        if (w != null && !symbols && canEndWord(around.after)) {
            val old = w.token; val lang = w.decoder.model.language
            val swap = w.textReplacement(b)
            if (swap != null && replace(swap.original, swap.replacement + " ", b)) {
                notifyTextActivity()
                val nb = b.dropLast(swap.original.length) + swap.replacement + " "
                undoStack.push(
                    TextUndoEntry(
                        kind = UndoKind.Replacement,
                        original = swap.original,
                        inserted = swap.replacement,
                        trailing = " ",
                        language = lang,
                        createdAtMs = now,
                    ),
                )
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                resetTyping(); snippetUndoArmed = true; afterSpace(now, nb, around.after); return
            }
            if (!isSecureActive && searchTarget == null && autoExpandSnippets()) {
                val snippet = snippetStore?.match(b, learned?.quickData().orEmpty())
                if (snippet != null && expandSnippet(snippet, b, around.after, appendTrailingSpace = true)) {
                    notifyTextActivity()
                    val hasCursor = "{cursor}" in snippet.expansion
                    if (!hasCursor) {
                    val nb = b.dropLast(snippet.rawTrigger.length) + undoStack.peek()?.inserted.orEmpty() + " "
                    spaceAnchor = nb; spaceAt = now
                    showPredictions(nb, around.after)
                    }
                    inputDone()
                    refreshCaps()
                    return
                }
            }
            if (feedback.autocorrect && old.isNotEmpty() && endsWith(b, prefix + old)) {
                val fix = w.finish(' ', point, grid)
                val winningLang = fix?.language?.ifEmpty { lang } ?: lang
                if (fix != null && !feedback.blocked(winningLang, fix.original, fix.replacement) && replace(fix.original, fix.replacement + " ", b)) {
                    notifyTextActivity()
                    cancelChip()
                    if (canLearn) {
                        val beforeWord = b.dropLast(fix.original.length)
                        val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                        recordReplacementWords(winningLang, fix.replacement, prevText, TypingWord.startsSentence(beforeWord))
                    }
                    undo = Undo(winningLang, fix.original, fix.replacement, " ")
                    undoStack.push(
                        TextUndoEntry(
                            kind = UndoKind.Autocorrect,
                            original = fix.original,
                            inserted = fix.replacement,
                            trailing = " ",
                            language = winningLang,
                            createdAtMs = now,
                        ),
                    )
                    if (expectedCaret >= 0) expectedCaret += fix.replacement.length + 1 - fix.original.length
                    val committedWord = b.dropLast(fix.original.length) + fix.replacement
                    val nb = "$committedWord "
                    autoSpaceAnchor = nb
                    if (canLearnPersonal) {
                        editObserver?.onWordCommitted(committedWord, winningLang, sessionId)
                        editObserver?.onPassiveSnapshot(nb, around.after)
                    }
                    w.reset(); afterSpace(now, nb, around.after); return
                }
            }
            val winLang = w.lastWinningLanguage.ifEmpty { lang }
            if (canLearn && old.isNotEmpty()) {
                val beforeWord = b.dropLast(old.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                learned?.recordWord(winLang, old, prevText, sentenceStart = TypingWord.startsSentence(beforeWord))
            }
            if (canLearnPersonal && (old.isNotEmpty() || TypingWord.currentToken(b) != null)) {
                editObserver?.onWordCommitted(b, winLang, sessionId)
            }
        }
        val committed = withOwnMutation { activeTarget.commit(" ") }
        resetTyping()
        if (committed) {
            notifyTextActivity()
            if (selStart >= 0 && selStart == selEnd) {
                selStart += 1
                selEnd = selStart
            }
            val nb = b + " "
            if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
            afterSpace(now, nb, around.after)
        } else {
            surface?.suggestions(emptyList())
            surface?.emojiPrediction(null)
        }
    }
    private fun recordReplacementWords(lang: String, replacement: String, prevText: String?, sentenceStart: Boolean) {
        val lm = learned ?: return
        if (replacement.any { it.isWhitespace() }) {
            var prev = prevText
            var first = true
            for (part in replacement.split(WHITESPACE_REGEX)) {
                if (part.isNotEmpty()) {
                    lm.recordWord(lang, part, prev, sentenceStart = first && sentenceStart)
                    prev = part
                    first = false
                }
            }
        } else {
            lm.recordWord(lang, replacement, prevText, sentenceStart = sentenceStart)
        }
    }
    private fun learnBoundaryToken(beforeText: String) {
        if (!canLearnPersonal) return
        val raw = beforeText.takeLast(96).takeLastWhile { !it.isWhitespace() }
        val tok = raw.trim('(', ')', '<', '>', '[', ']', '?', '!', ',', ';', ':', '"', '\'')
        if (tok.isEmpty()) return
        if (LearnedModel.EMAIL_REGEX.matches(tok)) learned?.recordEmail(tok)
        else learned?.recordPersonalToken(tok, sessionId)
    }
    private fun afterSpace(now: Long, beforeText: String, afterText: String) {
        spaceAnchor = beforeText; spaceAt = now
        showPredictions(beforeText, afterText)
        updateEmojiPrediction(beforeText, afterSpace = true)
        inputDone()
        refreshCaps()
    }

    fun type(value: String) = type(value, null)

    private fun type(value: String, preSnapshot: Around?) {
        if (!activeTarget.connected) return
        if (value == " ") { space(); return }
        notifyTextActivity()
        val around = preSnapshot ?: snapshot()
        val initial = around.before
        val mark = value.length == 1 && TypingWord.endsWord(value[0])
        if (mark && value[0] in SpaceRules.CLAUSE_MARKS &&
            (pickedAnchor == initial || autoSpaceAnchor == initial) && initial.endsWith(" ")
        ) {
            val wasAutoSpace = autoSpaceAnchor == initial
            val savedUndo = if (wasAutoSpace) undo?.copy(trailing = value) else null
            clearSpaces()
            if (replace(" ", value, initial)) {
                val nb = initial.dropLast(1) + value
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                resetTyping()
                if (savedUndo != null) {
                    undo = savedUndo
                    undoStack.removeTopUndoIf { it.kind == UndoKind.Autocorrect && it.inserted == savedUndo.replacement }
                    undoStack.push(
                        TextUndoEntry(
                            kind = UndoKind.Autocorrect,
                            original = savedUndo.original,
                            inserted = savedUndo.replacement,
                            trailing = value,
                            language = savedUndo.language,
                            createdAtMs = clock(),
                        ),
                    )
                }
                showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); return
            }
        }
        val text = if (value.any { it in SpaceRules.JOINERS || it.isWhitespace() }) initial else takeHeldSpace(initial)
        clearSpaces()
        val w = word
        if (mark) learnBoundaryToken(text)
        if (mark && w != null && !symbols && canEndWord(around.after)) {
            val swap = w.textReplacement(text)
            if (swap != null && replace(swap.original, swap.replacement + value, text)) {
                val nb = text.dropLast(swap.original.length) + swap.replacement + value
                undoStack.push(
                    TextUndoEntry(
                        kind = UndoKind.Replacement,
                        original = swap.original,
                        inserted = swap.replacement,
                        trailing = value,
                        language = w.decoder.model.language,
                        createdAtMs = clock(),
                    ),
                )
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                resetTyping(); snippetUndoArmed = true; showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); refreshCaps(); return
            }
            if (feedback.autocorrect && w.token.isNotEmpty() && endsWith(text, prefix + w.token)) {
                val fix = w.finish(value[0])
                val winningLang = fix?.language?.ifEmpty { w.decoder.model.language } ?: w.decoder.model.language
                if (fix != null && !feedback.blocked(winningLang, fix.original, fix.replacement) &&
                    replace(fix.original, fix.replacement + value, text)) {
                    if (canLearn) {
                        val beforeWord = text.dropLast(fix.original.length)
                        val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                        recordReplacementWords(winningLang, fix.replacement, prevText, TypingWord.startsSentence(beforeWord))
                    }
                    val savedUndo = Undo(winningLang, fix.original, fix.replacement, value)
                    undoStack.push(
                        TextUndoEntry(
                            kind = UndoKind.Autocorrect,
                            original = fix.original,
                            inserted = fix.replacement,
                            trailing = value,
                            language = winningLang,
                            createdAtMs = clock(),
                        ),
                    )
                    val committedWord = text.dropLast(fix.original.length) + fix.replacement
                    val nb = committedWord + value
                    if (canLearnPersonal) {
                        editObserver?.onWordCommitted(committedWord, winningLang, sessionId)
                        editObserver?.onPassiveSnapshot(nb, around.after)
                    }
                    resetTyping()
                    undo = savedUndo
                    showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); refreshCaps(); return
                }
            }
            val winLang = w.lastWinningLanguage.ifEmpty { w.decoder.model.language }
            if (canLearn && w.token.isNotEmpty()) {
                val beforeWord = text.dropLast(w.token.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                learned?.recordWord(winLang, w.token, prevText, sentenceStart = TypingWord.startsSentence(beforeWord))
            }
            if (canLearnPersonal && (w.token.isNotEmpty() || TypingWord.currentToken(text) != null)) {
                editObserver?.onWordCommitted(text, winLang, sessionId)
            }
        }
        resetTyping()
        val committed = withOwnMutation { activeTarget.commit(value) }
        if (committed) {
            if (selStart >= 0 && selStart == selEnd) {
                selStart += value.length
                selEnd = selStart
            }
            val afterCommit = text + value
            if (canLearnPersonal) editObserver?.onPassiveSnapshot(afterCommit, around.after)
            if (!showSnippetSuggestion(afterCommit) && !showPersonalSuggestions(afterCommit)) {
                showPredictions(if (w != null) afterCommit else null, around.after)
            }
            updateEmojiPrediction(afterCommit, afterSpace = false)
        } else {
            surface?.suggestions(emptyList())
            surface?.emojiPrediction(null)
        }
        inputDone()
        val opener = value.length == 1 && value[0] in OPENING_MARKS
        if (committed && (mark || opener || '\n' in value)) refreshCaps()
    }
    fun delete() {
        if (!activeTarget.connected) return
        notifyTextActivity()
        val around = snapshot()
        var b = around.before
        surface?.emojiPrediction(null)
        if (heldAnchor != null && heldAnchor == b) { clearSpaces(); surface?.suggestions(emptyList()); return }
        clearSpaces()
        val fs = flowState
        flowState = null
        if (fs != null) {
            val full = (if (fs.leadingSpace) " " else "") + fs.word
            if (endsWith(b, full) && withOwnMutation { activeTarget.deleteBefore(full.length) }) {
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(b.dropLast(full.length), around.after)
                surface?.suggestions(emptyList())
                return
            }
        }
        val last = undo
        undo = null
        if (last != null && endsWith(b, last.replacement + last.trailing) &&
            replace(last.replacement + last.trailing, last.original, b)
        ) {
            undoStack.removeTopUndoIf { it.kind == UndoKind.Autocorrect && it.inserted == last.replacement }
            feedback.undo(last.language, last.original, last.replacement)
            val typed = last.original.substringAfterLast(' ')
            b = b.dropLast(last.replacement.length + last.trailing.length) + last.original
            if (canLearn) {
                val beforeWord = b.dropLast(typed.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                learned?.recordLiteralAcceptance(last.language, typed, prevText, sentenceStart = TypingWord.startsSentence(beforeWord))
                if (canLearnPersonal) {
                    editObserver?.onUndoRecorded(last.language, last.replacement, typed)
                    editObserver?.onPassiveSnapshot(b, around.after)
                }
            }
            prefix = b.dropLast(typed.length).takeLast(40); word?.restored(typed, prefix, undone = true)
            if (selStart >= 0 && selStart == selEnd) expectedCaret = selStart
            else if (expectedCaret >= 0) expectedCaret = (expectedCaret + last.original.length - last.replacement.length - last.trailing.length).coerceAtLeast(0)
            surface?.suggestions(listOf(Suggestion(typed, Suggestion.Kind.Typed))); return
        }
        if (snippetUndoArmed) {
            snippetUndoArmed = false
            val top = undoStack.peek()
            if (top != null &&
                (top.kind == UndoKind.Snippet || top.kind == UndoKind.DoubleSpace || top.kind == UndoKind.Replacement) &&
                applyUndoEntry(top, b, around.after)
            ) {
                undoStack.popUndo()
                refreshCaps()
                return
            }
        }
        val w = word
        val track = w != null && w.token.isNotEmpty() && endsWith(b, prefix + w.token)
        val selected = (selStart >= 0 && selEnd >= 0 && selStart != selEnd) ||
            (!isSecureActive && activeTarget.selected()?.isNotEmpty() == true)
        if (selected) {
            withOwnMutation { activeTarget.commit("") }
            if (canLearnPersonal) editObserver?.onBulkDelete()
            resetTyping()
        } else {
            val originalBefore = around.before
            val lang = w?.decoder?.model?.language ?: layoutLanguage().layoutCode
            val cluster = if (track || isSecureActive) 1 else DeleteSlide.lastCharacter(b.takeLast(32))
            val deleted = withOwnMutation {
                if (cluster > 1) activeTarget.deleteBefore(cluster) || activeTarget.deleteCodePointsBefore(1)
                else activeTarget.deleteCodePointsBefore(1)
            }
            if (!deleted) withOwnMutation { activeTarget.sendKey(KeyEvent.KEYCODE_DEL) }
            else {
                val removed = minOf(cluster, b.length)
                b = b.dropLast(removed)
                if (selStart >= 0 && selStart == selEnd) {
                    selStart = (selStart - removed).coerceAtLeast(0)
                    selEnd = selStart
                }
            }
            if (canLearnPersonal) {
                editObserver?.onDeleteStarted(originalBefore, around.after, lang, sessionId)
                editObserver?.onPassiveSnapshot(b, around.after)
            }
            if (track) { w!!.pop(); if (expectedCaret >= 0) expectedCaret-- } else resetTyping()
        }
        if (showSnippetSuggestion(b)) {
            // Snippet suggestion already surfaced in strip.
        } else if (w != null && w.token.isNotEmpty()) showSuggestions(w, b, around.after)
        else if (!showPersonalSuggestions(b)) surface?.suggestions(emptyList())
    }
    fun enter() {
        surface?.emojiPrediction(null)
        if (searchTarget != null) {
            resetTyping(); clearSpaces(); surface?.suggestions(emptyList())
            activeTarget.performEditorAction(EditorInfo.IME_ACTION_SEARCH)
            return
        }
        notifyTextActivity()
        val around = snapshot()
        val b = around.before
        learnBoundaryToken(b)
        if (canLearnPersonal && TypingWord.currentToken(b) != null) {
            editObserver?.onWordCommitted(b, word?.decoder?.model?.language ?: layoutLanguage().layoutCode, sessionId)
        }
        // A text replacement that ends the text goes in before the line break or the editor's action.
        val replaced = word?.takeIf { canEndWord() }?.textReplacement(b)?.let {
            if (replace(it.original, it.replacement)) {
                b.dropLast(it.original.length) + it.replacement
            } else {
                b
            }
        } ?: b
        if (canLearnPersonal) {
            editObserver?.onEditorAction(replaced + around.after)
        }
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList())
        val info = editor
        if (info?.actionLabel != null && (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0 &&
            target.performEditorAction(info.actionId)) return
        if (!target.defaultEditorAction()) {
            if (editor?.inputType == InputType.TYPE_NULL) target.sendKey(KeyEvent.KEYCODE_ENTER)
            else type("\n")
        }
    }

    fun pickEmoji(emoji: String) {
        if (!target.connected || emoji.isEmpty()) return
        notifyTextActivity()
        val b = if (secure) "" else target.before(64).orEmpty()
        val pred = lastEmojiPrediction
        val matchedPrefix = pred?.matchedByPrefix == true && pred.emoji == emoji
        val leadingSpace = b.isNotEmpty() && !b.last().isWhitespace()
        val insertion = if (leadingSpace || matchedPrefix) {
            if (leadingSpace) " $emoji " else "$emoji "
        } else {
            "$emoji "
        }
        resetTyping()
        clearSpaces()
        if (target.commit(insertion)) {
            val predictor = emojiPredictor()
            val learn = canLearnPersonal
            if (predictor != null) {
                background.execute { predictor.recordPick(emoji, learn) }
            }
            lastEmojiPrediction = null
            surface?.suggestions(emptyList())
            surface?.emojiPrediction(null)
            inputDone()
        }
    }

    fun commitMediaText(value: String) {
        if (!target.connected || value.isEmpty()) return
        notifyTextActivity()
        resetTyping()
        clearSpaces()
        target.commit(value)
        surface?.suggestions(emptyList())
        surface?.emojiPrediction(null)
    }

    fun commitGif(uri: Uri, mimeType: String, description: String, linkUri: Uri?): Boolean {
        if (!allowNetworkMedia || !target.connected) return false
        return target.commitContent(uri, mimeType, description, linkUri)
    }

    private fun notifyTextActivity() {
        setUndoChip(null)
        if (searchTarget == null) onTextActivity?.invoke()
    }

    private fun currentAnchor(): TargetAnchor = TargetAnchor(
        sessionId = sessionCounter.toLong(),
        packageName = editor?.packageName.orEmpty(),
        fieldId = editor?.fieldId ?: 0,
        selStart = selStart,
        selEnd = selEnd,
    )

    private fun anchorMatches(expected: TargetAnchor, live: TargetAnchor): Boolean {
        if (expected == TargetAnchor()) return true
        if (expected.sessionId != live.sessionId) return false
        if (expected.packageName != live.packageName) return false
        if (expected.fieldId != live.fieldId) return false
        if (expected.selStart >= 0 && live.selStart >= 0 && expected.selStart != live.selStart) return false
        if (expected.selEnd >= 0 && live.selEnd >= 0 && expected.selEnd != live.selEnd) return false
        return true
    }

    private fun deleteBeforeExact(text: String): Boolean {
        if (text.isEmpty()) return true
        return if (text.any(Char::isSurrogate)) {
            val cps = text.codePointCount(0, text.length)
            activeTarget.deleteCodePointsBefore(cps) || activeTarget.deleteBefore(text.length)
        } else {
            activeTarget.deleteBefore(text.length)
        }
    }

    private fun deleteAfterExact(text: String): Boolean {
        if (text.isEmpty()) return true
        return if (text.any(Char::isSurrogate)) {
            val cps = text.codePointCount(0, text.length)
            activeTarget.deleteCodePointsAfter(cps) || activeTarget.deleteAfter(text.length)
        } else {
            activeTarget.deleteAfter(text.length)
        }
    }

    fun extractAiTarget(maxChars: Int = 600): ExtractedTarget? {
        if (!allowCloudRewrite || searchTarget != null || !activeTarget.connected) return null
        val anchor = currentAnchor()
        val selected = activeTarget.selected()
        val beforeText = if (selected.isNullOrBlank()) activeTarget.before(maxChars).orEmpty() else ""
        val afterText = if (selected.isNullOrBlank()) activeTarget.after(maxChars).orEmpty() else ""
        return TextTargetExtractor.extract(
            selectedText = selected,
            beforeCursor = beforeText,
            maxChars = maxChars,
            afterCursor = afterText,
            selStart = selStart,
            selEnd = selEnd,
            anchor = anchor,
        )
    }

    fun applyAiTextReplacement(target: ExtractedTarget, replacement: String): Boolean {
        if (!allowCloudRewrite || searchTarget != null || !activeTarget.connected || replacement.isEmpty()) return false
        if (target.selectionUnreadable) return false
        if (!anchorMatches(target.anchor, currentAnchor())) return false
        val originalSpan = target.leadingWhitespace + target.text + target.trailingWhitespace
        val beforeSlice: String
        val afterSlice: String
        val matchesLiveText = if (target.isSelection) {
            beforeSlice = ""
            afterSlice = ""
            activeTarget.selected() == originalSpan
        } else {
            if (!activeTarget.selected().isNullOrEmpty()) return false
            val expectedTotal = target.deleteBeforeCount + target.deleteAfterCount
            if (expectedTotal != originalSpan.length) return false
            beforeSlice = if (target.deleteBeforeCount > 0) activeTarget.before(target.deleteBeforeCount).orEmpty() else ""
            afterSlice = if (target.deleteAfterCount > 0) activeTarget.after(target.deleteAfterCount).orEmpty() else ""
            beforeSlice.length == target.deleteBeforeCount &&
                afterSlice.length == target.deleteAfterCount &&
                (beforeSlice + afterSlice) == originalSpan
        }
        if (!matchesLiveText) return false
        val fullReplacement = target.leadingWhitespace + replacement + target.trailingWhitespace
        val savedSelStart = selStart
        val savedSelEnd = selEnd
        resetTyping()
        clearSpaces()
        var deletedBefore = false
        var deletedAfter = false
        var committed = false
        val applied = withOwnMutation {
            activeTarget.beginBatch()
            try {
                if (target.isSelection) {
                    committed = activeTarget.commit(fullReplacement)
                    committed
                } else {
                    deletedBefore = if (target.deleteBeforeCount > 0) deleteBeforeExact(beforeSlice) else true
                    if (!deletedBefore) return@withOwnMutation false
                    if (target.deleteAfterCount > 0) {
                        deletedAfter = deleteAfterExact(afterSlice)
                        if (!deletedAfter) {
                            activeTarget.commit(beforeSlice)
                            return@withOwnMutation false
                        }
                    }
                    committed = activeTarget.commit(fullReplacement)
                    if (!committed && (deletedBefore || deletedAfter)) {
                        val restored = activeTarget.commit(originalSpan)
                        if (restored && deletedAfter && savedSelStart >= 0) {
                            activeTarget.setSelection(savedSelStart, savedSelStart)
                        }
                    }
                    committed
                }
            } finally {
                activeTarget.endBatch()
            }
        }
        if (applied) {
            if (!target.isSelection && savedSelStart >= 0) {
                val base = (savedSelStart - target.deleteBeforeCount).coerceAtLeast(0)
                val newCaret = base + fullReplacement.length
                selStart = newCaret
                selEnd = newCaret
                expectedCaret = newCaret
            } else if (target.isSelection && savedSelStart >= 0 && savedSelEnd >= 0) {
                val lo = minOf(savedSelStart, savedSelEnd)
                val newCaret = lo + fullReplacement.length
                selStart = newCaret
                selEnd = newCaret
                expectedCaret = newCaret
            }
            surface?.suggestions(emptyList())
            surface?.emojiPrediction(null)
            refreshCaps()
        }
        return applied
    }

    fun undoAiTextReplacement(snapshot: TextRewriteController.UndoSnapshot): Boolean {
        if (!allowCloudRewrite || searchTarget != null || !activeTarget.connected) return false
        val fullReplaced = snapshot.leadingWhitespace + snapshot.replacedText + snapshot.trailingWhitespace
        val fullOriginal = snapshot.leadingWhitespace + snapshot.originalText + snapshot.trailingWhitespace
        val savedSelStart = selStart
        val savedSelEnd = selEnd
        var newCaret = -1
        resetTyping()
        clearSpaces()
        val selected = activeTarget.selected()
        val undone = when {
            selected == fullReplaced -> withOwnMutation {
                activeTarget.beginBatch()
                try { activeTarget.commit(fullOriginal) } finally { activeTarget.endBatch() }
            }.also { ok ->
                if (ok && savedSelStart >= 0 && savedSelEnd >= 0) {
                    newCaret = minOf(savedSelStart, savedSelEnd) + fullOriginal.length
                }
            }
            selected == snapshot.replacedText -> withOwnMutation {
                activeTarget.beginBatch()
                try { activeTarget.commit(snapshot.originalText) } finally { activeTarget.endBatch() }
            }.also { ok ->
                if (ok && savedSelStart >= 0 && savedSelEnd >= 0) {
                    newCaret = minOf(savedSelStart, savedSelEnd) + snapshot.originalText.length
                }
            }
            else -> {
                if (selected?.isNotEmpty() == true || (selStart >= 0 && selEnd >= 0 && selStart != selEnd)) {
                    false
                } else {
                    val beforeText = activeTarget.before(maxOf(fullReplaced.length, snapshot.replacedText.length) + 16).orEmpty()
                    val trimmedEnd = beforeText.trimEnd { it == ' ' || it == '\t' }
                    when {
                        beforeText.endsWith(fullReplaced) -> withOwnMutation {
                            activeTarget.beginBatch()
                            try {
                                deleteBeforeExact(fullReplaced) && activeTarget.commit(fullOriginal)
                            } finally {
                                activeTarget.endBatch()
                            }
                        }.also { ok ->
                            if (ok && savedSelStart >= 0) {
                                newCaret = (savedSelStart - fullReplaced.length).coerceAtLeast(0) + fullOriginal.length
                            }
                        }
                        snapshot.trailingWhitespace.isEmpty() && trimmedEnd.endsWith(snapshot.replacedText) -> {
                            val trailing = beforeText.substring(trimmedEnd.length)
                            val oldStr = snapshot.replacedText + trailing
                            val newStr = snapshot.originalText + trailing
                            withOwnMutation {
                                activeTarget.beginBatch()
                                try {
                                    deleteBeforeExact(oldStr) && activeTarget.commit(newStr)
                                } finally {
                                    activeTarget.endBatch()
                                }
                            }.also { ok ->
                                if (ok && savedSelStart >= 0) {
                                    newCaret = (savedSelStart - oldStr.length).coerceAtLeast(0) + newStr.length
                                }
                            }
                        }
                        else -> false
                    }
                }
            }
        }
        if (undone) {
            if (newCaret >= 0) {
                selStart = newCaret
                selEnd = newCaret
                expectedCaret = newCaret
            }
            surface?.suggestions(emptyList())
            surface?.emojiPrediction(null)
            refreshCaps()
        }
        return undone
    }

    fun moveCursor(dx: Int, dy: Int, selecting: Boolean) {
        if (!activeTarget.connected || (dx == 0 && dy == 0)) return
        resetTyping()
        clearSpaces()
        if (dy == 0 && dx != 0 && !isSecureActive && selStart >= 0 && selEnd >= 0) {
            val anchor = selStart
            val focus = selEnd
            val targetPos = if (dx < 0) {
                val before = activeTarget.before(maxOf(256, -dx * 8)).orEmpty()
                val ends = DeleteSlide.clusterEnds(before)
                val starts = if (ends.isEmpty()) IntArray(0) else intArrayOf(0) + ends.copyOfRange(0, ends.size - 1)
                val steps = minOf(-dx, starts.size)
                val delta = if (steps > 0) before.length - starts[starts.size - steps] else 0
                (focus - delta).coerceAtLeast(0)
            } else {
                val after = activeTarget.after(maxOf(256, dx * 8)).orEmpty()
                val ends = DeleteSlide.clusterEnds(after)
                val steps = minOf(dx, ends.size)
                val delta = if (steps > 0) ends[steps - 1] else 0
                focus + delta
            }
            val newStart = if (selecting) anchor else targetPos
            val newEnd = targetPos
            val moved = withOwnMutation { activeTarget.setSelection(newStart, newEnd) }
            if (moved) {
                selStart = newStart
                selEnd = newEnd
                return
            }
        }
        val meta = if (selecting) KeyEvent.META_SHIFT_ON else 0
        withOwnMutation {
            activeTarget.beginBatch()
            try {
                if (dx > 0) repeat(dx) { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_DPAD_RIGHT, meta) }
                else if (dx < 0) repeat(-dx) { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_DPAD_LEFT, meta) }
                if (dy > 0) repeat(dy) { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN, meta) }
                else if (dy < 0) repeat(-dy) { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_DPAD_UP, meta) }
            } finally {
                activeTarget.endBatch()
            }
        }
    }

    fun editSelectAll() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        withOwnMutation { activeTarget.performContextMenuAction(android.R.id.selectAll) }
    }

    fun editCut() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        withOwnMutation { activeTarget.performContextMenuAction(android.R.id.cut) }
    }

    fun editCopy() {
        if (!activeTarget.connected) return
        activeTarget.performContextMenuAction(android.R.id.copy)
    }

    fun editPaste() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        withOwnMutation { activeTarget.performContextMenuAction(android.R.id.paste) }
    }

    fun editHome(selecting: Boolean = false) {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        if (!isSecureActive && selStart >= 0 && selEnd >= 0) {
            val before = activeTarget.before(2000).orEmpty()
            val lastNl = before.lastIndexOf('\n')
            val distToStart = if (lastNl >= 0) before.length - lastNl - 1 else before.length
            val lineStart = (minOf(selStart, selEnd) - distToStart).coerceAtLeast(0)
            val newStart = if (selecting) selStart else lineStart
            val newEnd = lineStart
            if (withOwnMutation { activeTarget.setSelection(newStart, newEnd) }) {
                selStart = newStart
                selEnd = newEnd
                return
            }
        }
        val meta = if (selecting) KeyEvent.META_SHIFT_ON else 0
        withOwnMutation { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_MOVE_HOME, meta) }
    }

    fun editEnd(selecting: Boolean = false) {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        if (!isSecureActive && selStart >= 0 && selEnd >= 0) {
            val after = activeTarget.after(2000).orEmpty()
            val firstNl = after.indexOf('\n')
            val distToEnd = if (firstNl >= 0) firstNl else after.length
            val lineEnd = maxOf(selStart, selEnd) + distToEnd
            val newStart = if (selecting) selStart else lineEnd
            val newEnd = lineEnd
            if (withOwnMutation { activeTarget.setSelection(newStart, newEnd) }) {
                selStart = newStart
                selEnd = newEnd
                return
            }
        }
        val meta = if (selecting) KeyEvent.META_SHIFT_ON else 0
        withOwnMutation { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_MOVE_END, meta) }
    }

    fun editUndo() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        val entry = undoStack.peek()
        if (entry != null) {
            val around = snapshot()
            if (applyUndoEntry(entry, around.before, around.after)) {
                undoStack.popUndo()
                if (undoChipState?.kind == entry.kind) setUndoChip(null)
                return
            }
        }
        withOwnMutation {
            if (!activeTarget.performContextMenuAction(android.R.id.undo)) {
                activeTarget.sendKeyEvent(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
            }
        }
    }

    fun editRedo() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        val entry = undoStack.peekRedo()
        if (entry != null) {
            val around = snapshot()
            if (applyRedoEntry(entry, around.before, around.after)) {
                undoStack.popRedo()
                return
            }
        }
        withOwnMutation {
            if (!activeTarget.performContextMenuAction(android.R.id.redo)) {
                activeTarget.sendKeyEvent(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
            }
        }
    }

    /** Undoes the latest local stack entry (used by the strip undo chip). */
    fun undoLast(): Boolean {
        if (!activeTarget.connected) return false
        val entry = undoStack.peek() ?: return false
        val around = snapshot()
        if (!applyUndoEntry(entry, around.before, around.after)) {
            if (undoChipState?.kind == entry.kind) setUndoChip(null)
            return false
        }
        undoStack.popUndo()
        setUndoChip(null)
        return true
    }

    private fun findDeleteSlideAnchor(entry: TextUndoEntry): DeleteSlideAnchor? =
        deleteSlideAnchors.lastOrNull { it.first === entry }?.second

    private fun saveDeleteSlideAnchor(entry: TextUndoEntry, anchor: DeleteSlideAnchor) {
        if (deleteSlideAnchors.size >= 20) deleteSlideAnchors.removeAt(0)
        deleteSlideAnchors.add(entry to anchor)
    }

    private fun applyUndoEntry(entry: TextUndoEntry, beforeText: String, afterText: String): Boolean {
        if (isSecureActive) return false
        return when (entry.kind) {
            UndoKind.DeleteSlide -> {
                if (entry.original.isEmpty()) return false
                val anchor = findDeleteSlideAnchor(entry)
                if (anchor != null) {
                    if (anchor.selStartAfterDelete >= 0 && selStart >= 0 && selStart != anchor.selStartAfterDelete) return false
                    if (anchor.beforeTail.isNotEmpty() && !activeTarget.before(anchor.beforeTail.length).orEmpty().endsWith(anchor.beforeTail)) return false
                    if (anchor.beforeTail.isEmpty() && anchor.selStartAfterDelete == 0 && activeTarget.before(1).orEmpty().isNotEmpty()) return false
                }
                val savedSelStart = selStart
                val savedSelEnd = selEnd
                val ok = withOwnMutation { activeTarget.commit(entry.original) }
                if (ok) {
                    val base = if (savedSelStart >= 0 && savedSelEnd >= 0) minOf(savedSelStart, savedSelEnd) else savedSelStart
                    if (base >= 0) {
                        val newCaret = base + entry.original.length
                        selStart = newCaret
                        selEnd = newCaret
                        expectedCaret = newCaret
                    }
                }
                ok
            }
            UndoKind.Autocorrect, UndoKind.Replacement, UndoKind.DoubleSpace -> {
                val targetStr = entry.inserted + entry.trailing
                if (beforeText.endsWith(targetStr) && replace(targetStr, entry.original, beforeText)) {
                    if (entry.kind == UndoKind.Autocorrect) {
                        feedback.undo(entry.language, entry.original, entry.inserted)
                    }
                    true
                } else {
                    false
                }
            }
            UndoKind.Snippet -> {
                if (entry.cursorOffset in 0 until entry.inserted.length) {
                    val leftExpected = entry.inserted.substring(0, entry.cursorOffset)
                    val rightExpected = entry.inserted.substring(entry.cursorOffset) + entry.trailing
                    val fullBefore = activeTarget.before(leftExpected.length + 1).orEmpty()
                    val fullAfter = activeTarget.after(rightExpected.length + 1).orEmpty()
                    if (fullBefore.endsWith(leftExpected) && fullAfter.startsWith(rightExpected)) {
                        return withOwnMutation {
                            activeTarget.beginBatch()
                            try {
                                deleteBeforeExact(leftExpected) &&
                                    deleteAfterExact(rightExpected) &&
                                    activeTarget.commit(entry.original)
                            } finally {
                                activeTarget.endBatch()
                            }
                        }
                    }
                }
                val targetStr = entry.inserted + entry.trailing
                if (beforeText.endsWith(targetStr)) {
                    withOwnMutation {
                        activeTarget.beginBatch()
                        try {
                            deleteBeforeExact(targetStr) && activeTarget.commit(entry.original)
                        } finally {
                            activeTarget.endBatch()
                        }
                    }
                } else {
                    false
                }
            }
            UndoKind.Dictation -> {
                if (activeTarget.selected()?.isNotEmpty() == true || (selStart >= 0 && selEnd >= 0 && selStart != selEnd)) {
                    return false
                }
                val fullBefore = activeTarget.before(entry.inserted.length + 4).orEmpty()
                if (entry.inserted.isNotEmpty() && fullBefore.endsWith(entry.inserted)) {
                    val savedSelStart = selStart
                    val savedSelEnd = selEnd
                    val ok = withOwnMutation { deleteBeforeExact(entry.inserted) }
                    val base = if (savedSelStart >= 0 && savedSelEnd >= 0) minOf(savedSelStart, savedSelEnd) else savedSelStart
                    if (ok && base >= 0) {
                        val newCaret = (base - entry.inserted.length).coerceAtLeast(0)
                        selStart = newCaret
                        selEnd = newCaret
                        expectedCaret = newCaret
                    }
                    ok
                } else {
                    false
                }
            }
        }
    }

    private fun applyRedoEntry(entry: TextUndoEntry, beforeText: String, afterText: String): Boolean {
        if (isSecureActive) return false
        return when (entry.kind) {
            UndoKind.DeleteSlide -> {
                if (entry.original.isEmpty()) return false
                val fullBefore = activeTarget.before(entry.original.length + 4).orEmpty()
                if (fullBefore.endsWith(entry.original)) {
                    withOwnMutation { deleteBeforeExact(entry.original) }
                } else {
                    false
                }
            }
            UndoKind.Autocorrect, UndoKind.Replacement, UndoKind.DoubleSpace -> {
                if (beforeText.endsWith(entry.original)) {
                    replace(entry.original, entry.inserted + entry.trailing, beforeText)
                } else {
                    false
                }
            }
            UndoKind.Snippet -> {
                if (beforeText.endsWith(entry.original)) {
                    val insertion = entry.inserted + entry.trailing
                    val ok = replace(entry.original, insertion, beforeText)
                    if (ok && entry.cursorOffset in 0 until entry.inserted.length && selStart >= 0) {
                        val base = (selStart - insertion.length).coerceAtLeast(0)
                        val pos = base + entry.cursorOffset
                        if (activeTarget.setSelection(pos, pos)) {
                            selStart = pos
                            selEnd = pos
                        }
                    }
                    ok
                } else {
                    false
                }
            }
            UndoKind.Dictation -> {
                if (entry.inserted.isNotEmpty()) {
                    withOwnMutation { activeTarget.commit(entry.inserted) }
                } else {
                    false
                }
            }
        }
    }

    fun editBackspace() {
        delete()
    }

    /** A space-bar slide starts moving the cursor: the word in progress stays as typed. */
    fun cursorSlide(): CursorSlide {
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null)
        return CursorSlide(activeTarget, minOf(selStart, selEnd), maxOf(selStart, selEnd), readable = !isSecureActive)
    }

    /** A slide left from delete: null where it can't run (a password field, a selection, no known cursor). */
    fun deleteSlide(): DeleteSlide? {
        if (isSecureActive || selStart < 0 || selStart != selEnd || !activeTarget.connected) return null
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null)
        val beforeSnap = activeTarget.before(2000).orEmpty()
        activeDeleteBefore = beforeSnap
        return DeleteSlide(activeTarget, selStart, beforeSnap).also { activeDeleteSlide = it }
    }
    /** The delete slide lifted with words selected: they go, pushed onto [undoStack] with a strip chip. */
    fun deleteSelection() {
        if (!activeTarget.connected) return
        val slide = activeDeleteSlide
        val wordsDeleted = slide?.words ?: 2
        val deletedText = if (!isSecureActive) {
            activeTarget.selected()?.takeIf { it.isNotEmpty() }
                ?: run {
                    val lengths = DeleteSlide.wordLengths(activeDeleteBefore)
                    val len = lengths.getOrNull(wordsDeleted - 1) ?: 0
                    if (len > 0) activeDeleteBefore.takeLast(len) else ""
                }
        } else {
            ""
        }
        activeDeleteSlide = null
        activeDeleteBefore = ""
        val hadSelection = selStart >= 0 && selEnd >= 0 && selStart != selEnd
        val selBeforeCommit = if (selStart >= 0 && selEnd >= 0) minOf(selStart, selEnd) else selStart
        val selEndBeforeCommit = selEnd
        val committed = withOwnMutation { activeTarget.commit("") }
        if (committed) {
            notifyTextActivity()
        }
        if (committed && deletedText.isNotEmpty() && !isSecureActive) {
            val selChangedDuringCommit = selStart != selBeforeCommit || selEnd != selEndBeforeCommit
            val selAfterDelete = when {
                selChangedDuringCommit && selStart >= 0 && selStart == selEnd -> selStart
                hadSelection && selBeforeCommit >= 0 -> selBeforeCommit
                selBeforeCommit >= 0 -> (selBeforeCommit - deletedText.length).coerceAtLeast(0)
                else -> selStart
            }
            if (selAfterDelete >= 0) {
                selStart = selAfterDelete
                selEnd = selAfterDelete
            }
            val beforeTail = activeTarget.before(DELETE_SLIDE_TAIL_LEN).orEmpty()
            val entry = TextUndoEntry(
                kind = UndoKind.DeleteSlide,
                original = deletedText,
                inserted = "",
                wordCount = wordsDeleted.coerceAtLeast(1),
                createdAtMs = clock(),
            )
            saveDeleteSlideAnchor(entry, DeleteSlideAnchor(selAfterDelete, beforeTail))
            undoStack.push(entry)
            setUndoChip(UndoChip(UndoKind.DeleteSlide, wordsDeleted.coerceAtLeast(1)))
        }
        if (canLearnPersonal && wordsDeleted >= 2) editObserver?.onBulkDelete()
        resetTyping(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null)
    }

    /** Dictation starts: the word in progress is left as typed. */
    fun clearForDictation() { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null) }

    /** The editor or the keyboard went away: learn the token it ended on, then forget the word. */
    fun leave() {
        cancelPendingSnapshot()
        activeDeleteSlide = null
        activeDeleteBefore = ""
        deleteSlideAnchors.clear()
        setUndoChip(null)
        if (canLearnPersonal) {
            val fullBefore = target.before(240).orEmpty()
            val fullAfter = target.after(64).orEmpty()
            if (fullBefore.isNotEmpty() || fullAfter.isNotEmpty()) {
                editObserver?.onPassiveSnapshot(fullBefore, fullAfter)
            }
            editObserver?.onExternalClearOrLeave()
            learnBoundaryToken(fullBefore)
        }
        editObserver?.reset()
        searchTarget = null
        resetTyping(); clearSpaces(); word = null; surface?.suggestions(emptyList()); surface?.emojiPrediction(null)
    }

    /** Dictated text with only the separators missing at the cursor; mid-sentence its first word loses
     * the capital Whisper gave it ([SpokenText.continuing], [language] as dictated or "en" translated).
     * Returns the exact committed string (including leading/trailing separators), or `""` if nothing was committed. */
    fun insertDictation(
        text: String,
        language: String?,
        aiUsedContext: Boolean = false,
        rawAsr: String? = null,
        asrModelId: String? = null,
        aiUsedBeforeCursor: Boolean = aiUsedContext,
    ): String {
        if (!target.connected) return ""
        surface?.emojiPrediction(null)
        val fullBefore = if (secure) null else target.before(240)
        val before = fullBefore?.takeLast(64)
        val after = if (secure) null else target.after(1)
        val shaped = if (aiUsedBeforeCursor) {
            text
        } else {
            // The keyboard's own word list for that language, when loaded, knows far more ordinary words than
            // the speech side's short list: a word it has in lowercase and the books rarely capitalise
            // loses Whisper's capital; a name keeps it (iOS asks UITextChecker the same).
            val model = models[if (language == "no") "nb" else language]?.model
            if (model == null) SpokenText.continuing(text, before, language)
            else SpokenText.continuing(text, before, language) { model.index(it) >= 0 && (model.capitals?.percent(it) ?: -1) < 50 }
        }
        val result = insertion(shaped, before?.lastOrNull(), after?.firstOrNull())
        val savedSelStart = selStart
        val savedSelEnd = selEnd
        if (result.isNotEmpty() && withOwnMutation { target.commit(result) }) {
            if (savedSelStart >= 0 && savedSelEnd >= 0) {
                val newCaret = minOf(savedSelStart, savedSelEnd) + result.length
                selStart = newCaret
                selEnd = newCaret
                expectedCaret = newCaret
            }
            val lang = if (language == "no") "nb" else (language ?: layoutLanguage().layoutCode)
            undoStack.push(
                TextUndoEntry(
                    kind = UndoKind.Dictation,
                    original = "",
                    inserted = result,
                    language = lang,
                    createdAtMs = clock(),
                ),
            )
            if (canLearnPersonal) {
                val anchor = fullBefore.orEmpty()
                val committed = result.trim()
                if (committed.isNotEmpty()) {
                    editObserver?.onDictationInserted(
                        anchorBefore = anchor,
                        hexOutput = committed,
                        rawAsr = rawAsr?.trim().orEmpty().ifEmpty { committed },
                        asrModelId = asrModelId.orEmpty(),
                        language = lang,
                        sessionId = sessionId,
                    )
                }
                editObserver?.onPassiveSnapshot(anchor + result, after.orEmpty())
            }
            return result
        }
        return ""
    }

    internal fun replaceLastDictation(oldText: String, newText: String): Boolean {
        if (isSecureActive || !activeTarget.connected || oldText.isEmpty() || newText.isEmpty()) return false
        if (activeTarget.selected()?.isNotEmpty() == true || (selStart >= 0 && selEnd >= 0 && selStart != selEnd)) {
            return false
        }
        val beforeText = activeTarget.before(oldText.length + 4).orEmpty()
        if (!beforeText.endsWith(oldText)) return false
        val savedSelStart = selStart
        resetTyping()
        clearSpaces()
        val replaced = withOwnMutation {
            activeTarget.beginBatch()
            try {
                deleteBeforeExact(oldText) && activeTarget.commit(newText)
            } finally {
                activeTarget.endBatch()
            }
        }
        if (replaced) {
            if (savedSelStart >= 0) {
                val base = (savedSelStart - oldText.length).coerceAtLeast(0)
                val newCaret = base + newText.length
                selStart = newCaret
                selEnd = newCaret
                expectedCaret = newCaret
            }
            val top = undoStack.removeTopUndoIf { it.kind == UndoKind.Dictation && it.inserted == oldText }
            if (top != null) {
                undoStack.push(top.copy(inserted = newText))
            }
        }
        return replaced
    }

    internal fun undoLastDictation(oldText: String): Boolean {
        if (isSecureActive || !activeTarget.connected || oldText.isEmpty()) return false
        if (activeTarget.selected()?.isNotEmpty() == true || (selStart >= 0 && selEnd >= 0 && selStart != selEnd)) {
            return false
        }
        val top = undoStack.peek()
        if (top != null && top.kind == UndoKind.Dictation && top.inserted == oldText) {
            return undoLast()
        }
        val beforeText = activeTarget.before(oldText.length + 4).orEmpty()
        if (!beforeText.endsWith(oldText)) return false
        val savedSelStart = selStart
        resetTyping()
        clearSpaces()
        val deleted = withOwnMutation { deleteBeforeExact(oldText) }
        if (deleted && savedSelStart >= 0) {
            val newCaret = (savedSelStart - oldText.length).coerceAtLeast(0)
            selStart = newCaret
            selEnd = newCaret
            expectedCaret = newCaret
        }
        return deleted
    }
}
