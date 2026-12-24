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

/** What the engine shows: the keys' page and the strip's slots. */
internal interface KeyboardSurface {
    fun showPage(page: KeyboardPage)
    /** The strip, in the typing model's order: what was typed first when it shows, then the fix or the
     * likeliest word, then the rest. Next words after a space are [Suggestion.Kind.Next]. */
    fun suggestions(slots: List<Suggestion>)
    fun emojiPrediction(prediction: EmojiPrediction?) {}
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
) {
    private companion object {
        /** The fix and the decoder's readings wait for this pause in typing: working them out costs a
         * search (2 ms median, 16 ms p95 per letter on the API 31 emulator), which shouldn't delay keys. */
        const val CHIP_PAUSE_MS = 100L
        const val SNAPSHOT_DEBOUNCE_MS = 350L
        val WHITESPACE_REGEX = Regex("\\s+")
    }
    private var pendingChip: Runnable? = null
    private var pendingSnapshot: Runnable? = null
    private var ownMutating = false
    private var activeDeleteSlide: DeleteSlide? = null
    private var personalSuggestionTexts: Set<String> = emptySet()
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
    private data class Undo(val language: String, val original: String, val replacement: String)
    private var undo: Undo? = null
    private var activeSnippet: SnippetMatch? = null
    private data class FlowState(val word: String, val leadingSpace: Boolean, val alternatives: List<String>)
    private var flowState: FlowState? = null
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
    val allowCloudRewrite get() = !secure && !noPersonalizedLearning && !sensitiveEditor
    val allowNetworkMedia get() = !secure && !noPersonalizedLearning && !sensitiveEditor
    val acceptedImageMimeTypes: List<String>
        get() = contentMimeTypes.map { it.lowercase(Locale.ROOT) }.filter {
            it == "image/webp" || it == "image/gif" || it == "image/*" || it == "*/*"
        }
    val flowAllowed get() = searchTarget == null && ordinaryField && !symbols && pad == null && feedback.glideTyping && !secure

    fun startInput(attribute: EditorInfo) {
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
        sensitiveEditor = LearnedModel.isSensitiveEditor(attribute)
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
        val model = models[code]?.model ?: return false
        val lower = word.lowercase(Locale.ROOT)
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
            if (expectedCaret >= 0 && (newSelStart != expectedCaret || newSelEnd != expectedCaret)) {
                // Editors may coalesce selection notifications. Compare the actual surrounding text
                // before invalidating our own in-flight commit, not a stale intermediate offset.
                val suffix = undo?.let { it.replacement + " " } ?: word?.token?.takeIf { it.isNotEmpty() }?.let { prefix + it }
                if (newSelStart != newSelEnd || suffix == null || !endsWith(suffix) ||
                    oldSelStart == expectedCaret) { resetTyping(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null) }
            }
            if (!ownMutating) {
                onTextActivity?.invoke()
                if (oldSelStart > 0 && newSelStart == 0 && newSelEnd == 0) {
                    if (!isSecureActive && activeTarget.connected &&
                        activeTarget.before(1).isNullOrEmpty() && activeTarget.after(1).isNullOrEmpty()) {
                        if (canLearnPersonal) editObserver?.onExternalClearOrLeave()
                    }
                    cancelPendingSnapshot()
                } else if (canLearnPersonal && main != null) {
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

    /** Whether the field asks for a capital here (with Auto-capitalisation on), or caps lock is on: what shift would show. */
    private fun capsWanted(): Boolean {
        if (shift.locked) return true
        if (searchTarget != null || !feedback.autoCapitalize) return false
        val mask = (editor?.inputType ?: 0) and
            (InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        return !secure && mask != 0 && activeTarget.capsMode(mask) != 0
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
    /** Shift lifted; on the symbol pages its key switches between them, on lifting. */
    fun shiftUp() {
        if (symbols) { more = !more; showPlane(); return }
        val was = shift.uppercase
        shift.up()
        if (was != shift.uppercase) showPlane()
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
        cancelChip(); word?.reset(); undo = null; activeSnippet = null; flowState = null; personalSuggestionTexts = emptySet(); expectedCaret = -1; prefix = ""
    }
    private fun clearSpaces() { spaceAnchor = null; pickedAnchor = null; heldAnchor = null }
    private fun cancelChip() { pendingChip?.let { main?.removeCallbacks(it) }; pendingChip = null }
    private fun cancelPendingSnapshot() { pendingSnapshot?.let { main?.removeCallbacks(it) }; pendingSnapshot = null }
    private inline fun <T> withOwnMutation(block: () -> T): T {
        ownMutating = true
        return try { block() } finally { ownMutating = false }
    }
    fun configureTyping(keepWord: Boolean = false) {
        if (searchTarget != null) {
            resetTyping(); word = null; showPlane(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null); return
        }
        val language = layoutLanguage().layoutCode
        val active = word
        val around = snapshot()
        if (ordinaryField && keepWord && active != null && active.decoder.model.language == language && active.spatial == feedback.spatial &&
            active.token.isNotEmpty() && endsWith(around.before, prefix + active.token)) {
            showPlane(); showSuggestions(active, around.before, around.after); updateEmojiPrediction(around.before, false); return
        }
        resetTyping()
        word = if (ordinaryField) {
            try {
                TypingWord(models.getOrPut(language) { loadDecoder(language).also(::loadPersonal) }, feedback.spatial, learned)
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
        val prediction = if (token.isNotEmpty() || (afterSpace && prev != null)) {
            predictor.predict(token, prev, afterSpace = afterSpace, canLearn = canLearnPersonal)
        } else {
            null
        }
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
        return withOwnMutation {
            activeTarget.beginBatch()
            try {
                (old.isEmpty() || activeTarget.deleteBefore(old.length)) && activeTarget.commit(new)
            } finally { activeTarget.endBatch() }
        }
    }
    private fun replace(old: String, new: String) = replace(old, new, before())

    /** Glide/Flow gesture completed on the letters plane: decode, auto-space, insert best, offer alternatives. */
    fun flow(points: List<KeyPoint>, grid: KeyGrid?) {
        if (!flowAllowed || grid == null || !activeTarget.connected || points.size < 2) return
        notifyTextActivity()
        val w = word ?: return
        resetTyping(); clearSpaces()
        val b = takeHeldSpace(before())
        val leadingSpace = b.isNotEmpty() && !b.last().isWhitespace() && b.last() !in "([{\u201C\u2018'\"/"
        val effectiveBefore = if (leadingSpace) "$b " else b
        val prevText = TypingWord.previousWord(effectiveBefore).takeIf { it.isNotEmpty() }
        val prevIdx = w.decoder.model.context(prevText.orEmpty())
        val lang = w.decoder.model.language
        val fd = flowDecoders.getOrPut(lang) { FlowDecoder(w.decoder.model, w.decoder.personal, learned) }
            .also { it.personal = w.decoder.personal; it.learned = learned }
        val cands = fd.decode(grid, points, prevIdx, prevText, feedback.suggestSwearWords,
            capitalize = capsWanted(), allCaps = shift.locked, limit = 3)
        if (cands.isEmpty()) return
        val best = cands[0].text
        val commitText = if (leadingSpace) " $best" else best
        val committed = withOwnMutation {
            activeTarget.beginBatch()
            try { activeTarget.commit(commitText) } finally { activeTarget.endBatch() }
        }
        if (!committed) return
        flowState = FlowState(best, leadingSpace, cands.map { it.text })
        if (canLearn) learned?.recordWord(lang, best, prevText, sentenceStart = TypingWord.startsSentence(effectiveBefore))
        if (canLearnPersonal) {
            editObserver?.onWordCommitted(effectiveBefore + best, lang, sessionId)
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
            if (replace(snippet.rawTrigger, snippet.expansion, b)) {
                resetTyping()
                clearSpaces()
                val nb = b.dropLast(snippet.rawTrigger.length) + snippet.expansion
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                surface?.suggestions(emptyList())
                surface?.emojiPrediction(null)
                inputDone()
                refreshCaps()
            }
            return
        }
        val fs = flowState
        if (fs != null && !symbols && canEndWord(around.after) && endsWith(b, fs.word)) {
            if (replace(fs.word, text, b)) {
                flowState = fs.copy(word = text)
                val lang = word?.decoder?.model?.language ?: layoutLanguage().layoutCode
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
                    fs.alternatives.filter { !it.equals(text, ignoreCase = true) }.take(2).map { Suggestion(it, Suggestion.Kind.Word) }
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
                    val nb = b.dropLast(1) + ". "
                    if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                    resetTyping(); showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); refreshCaps(); return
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
                val nb = b.dropLast(swap.original.length) + swap.replacement + " "
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                resetTyping(); afterSpace(now, nb, around.after); return
            }
            if (feedback.autocorrect && old.isNotEmpty() && endsWith(b, prefix + old)) {
                val fix = w.finish(' ', point, grid)
                if (fix != null && !feedback.blocked(lang, fix.original, fix.replacement) && replace(fix.original, fix.replacement + " ", b)) {
                    cancelChip()
                    if (canLearn) {
                        val beforeWord = b.dropLast(fix.original.length)
                        val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                        recordReplacementWords(lang, fix.replacement, prevText, TypingWord.startsSentence(beforeWord))
                    }
                    undo = Undo(lang, fix.original, fix.replacement)
                    if (expectedCaret >= 0) expectedCaret += fix.replacement.length + 1 - fix.original.length
                    val committedWord = b.dropLast(fix.original.length) + fix.replacement
                    val nb = "$committedWord "
                    if (canLearnPersonal) {
                        editObserver?.onWordCommitted(committedWord, lang, sessionId)
                        editObserver?.onPassiveSnapshot(nb, around.after)
                    }
                    w.reset(); afterSpace(now, nb, around.after); return
                }
            }
            if (canLearn && old.isNotEmpty()) {
                val beforeWord = b.dropLast(old.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                learned?.recordWord(lang, old, prevText, sentenceStart = TypingWord.startsSentence(beforeWord))
            }
            if (canLearnPersonal && (old.isNotEmpty() || TypingWord.currentToken(b) != null)) {
                editObserver?.onWordCommitted(b, lang, sessionId)
            }
        }
        val committed = withOwnMutation { activeTarget.commit(" ") }
        resetTyping()
        if (committed) {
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
        if (mark && value[0] in SpaceRules.CLAUSE_MARKS && pickedAnchor != null && pickedAnchor == initial && initial.endsWith(" ")) {
            clearSpaces()
            if (replace(" ", value, initial)) {
                val nb = initial.dropLast(1) + value
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                resetTyping(); showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); return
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
                if (canLearnPersonal) editObserver?.onPassiveSnapshot(nb, around.after)
                resetTyping(); showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); refreshCaps(); return
            }
            if (feedback.autocorrect && w.token.isNotEmpty() && endsWith(text, prefix + w.token)) {
                val fix = w.finish(value[0])
                if (fix != null && !feedback.blocked(w.decoder.model.language, fix.original, fix.replacement) &&
                    replace(fix.original, fix.replacement + value, text)) {
                    if (canLearn) {
                        val beforeWord = text.dropLast(fix.original.length)
                        val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                        recordReplacementWords(w.decoder.model.language, fix.replacement, prevText, TypingWord.startsSentence(beforeWord))
                    }
                    undo = Undo(w.decoder.model.language, fix.original, fix.replacement)
                    val committedWord = text.dropLast(fix.original.length) + fix.replacement
                    val nb = committedWord + value
                    if (canLearnPersonal) {
                        editObserver?.onWordCommitted(committedWord, w.decoder.model.language, sessionId)
                        editObserver?.onPassiveSnapshot(nb, around.after)
                    }
                    resetTyping(); showPredictions(nb, around.after); surface?.emojiPrediction(null); inputDone(); refreshCaps(); return
                }
            }
            if (canLearn && w.token.isNotEmpty()) {
                val beforeWord = text.dropLast(w.token.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                learned?.recordWord(w.decoder.model.language, w.token, prevText, sentenceStart = TypingWord.startsSentence(beforeWord))
            }
            if (canLearnPersonal && (w.token.isNotEmpty() || TypingWord.currentToken(text) != null)) {
                editObserver?.onWordCommitted(text, w.decoder.model.language, sessionId)
            }
        }
        resetTyping()
        val committed = withOwnMutation { activeTarget.commit(value) }
        if (committed) {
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
        if (committed && (mark || '\n' in value)) refreshCaps()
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
        if (last != null && endsWith(b, last.replacement + " ") && replace(last.replacement + " ", last.original, b)) {
            feedback.undo(last.language, last.original, last.replacement)
            val typed = last.original.substringAfterLast(' ')
            b = b.dropLast(last.replacement.length + 1) + last.original
            if (canLearn) {
                val beforeWord = b.dropLast(typed.length)
                val prevText = TypingWord.previousWord(beforeWord).takeIf { it.isNotEmpty() }
                learned?.recordLiteralAcceptance(last.language, typed, prevText, sentenceStart = TypingWord.startsSentence(beforeWord))
                if (canLearnPersonal) {
                    editObserver?.onUndoRecorded(last.language, last.replacement, typed)
                    editObserver?.onPassiveSnapshot(b, around.after)
                }
            }
            prefix = b.dropLast(typed.length).takeLast(40); word?.restored(typed, prefix)
            if (expectedCaret >= 0) expectedCaret += last.original.length - last.replacement.length - 1
            surface?.suggestions(listOf(Suggestion(typed, Suggestion.Kind.Typed))); return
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
                if (cluster > 1) activeTarget.deleteBefore(cluster) else activeTarget.deleteCodePointsBefore(1)
            }
            if (!deleted) withOwnMutation { activeTarget.sendKey(KeyEvent.KEYCODE_DEL) } else b = b.dropLast(cluster)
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
        val leadingSpace = b.isNotEmpty() && !b.last().isWhitespace()
        val insertion = if (leadingSpace) " $emoji " else "$emoji "
        resetTyping()
        clearSpaces()
        if (target.commit(insertion)) {
            val predictor = emojiPredictor()
            val learn = canLearnPersonal
            if (predictor != null) {
                background.execute { predictor.recordPick(emoji, learn) }
            }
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
        if (searchTarget == null) onTextActivity?.invoke()
    }

    fun extractAiTarget(maxChars: Int = 600): ExtractedTarget? {
        if (!allowCloudRewrite || searchTarget != null || !activeTarget.connected) return null
        val selected = activeTarget.selected()
        val beforeText = if (selected.isNullOrBlank()) activeTarget.before(maxChars).orEmpty() else ""
        return TextTargetExtractor.extract(selected, beforeText, maxChars)
    }

    fun applyAiTextReplacement(target: ExtractedTarget, replacement: String): Boolean {
        if (!allowCloudRewrite || searchTarget != null || !activeTarget.connected || replacement.isEmpty()) return false
        val originalSpan = target.leadingWhitespace + target.text + target.trailingWhitespace
        val matchesLiveText = if (target.isSelection) {
            activeTarget.selected() == originalSpan
        } else {
            activeTarget.selected().isNullOrEmpty() &&
                target.deleteBeforeCount == originalSpan.length &&
                activeTarget.before(target.deleteBeforeCount) == originalSpan
        }
        if (!matchesLiveText) return false
        val fullReplacement = target.leadingWhitespace + replacement + target.trailingWhitespace
        resetTyping()
        clearSpaces()
        val applied = withOwnMutation {
            activeTarget.beginBatch()
            try {
                if (target.isSelection) {
                    activeTarget.commit(fullReplacement)
                } else {
                    (target.deleteBeforeCount <= 0 || activeTarget.deleteBefore(target.deleteBeforeCount)) &&
                        activeTarget.commit(fullReplacement)
                }
            } finally {
                activeTarget.endBatch()
            }
        }
        if (applied) {
            surface?.suggestions(emptyList())
            surface?.emojiPrediction(null)
            refreshCaps()
        }
        return applied
    }

    fun undoAiTextReplacement(snapshot: TextRewriteController.UndoSnapshot): Boolean {
        if (!allowCloudRewrite || searchTarget != null || !activeTarget.connected) return false
        resetTyping()
        clearSpaces()
        val selected = activeTarget.selected()
        val undone = if (selected == snapshot.replacedText) {
            withOwnMutation {
                activeTarget.beginBatch()
                try {
                    activeTarget.commit(snapshot.originalText)
                } finally {
                    activeTarget.endBatch()
                }
            }
        } else {
            val beforeText = activeTarget.before(snapshot.replacedText.length + 16).orEmpty()
            val trimmedEnd = beforeText.trimEnd { it == ' ' || it == '\t' }
            when {
                beforeText.endsWith(snapshot.replacedText) -> {
                    replace(snapshot.replacedText, snapshot.originalText, beforeText)
                }
                trimmedEnd.endsWith(snapshot.replacedText) -> {
                    val trailing = beforeText.substring(trimmedEnd.length)
                    replace(snapshot.replacedText + trailing, snapshot.originalText + trailing, beforeText)
                }
                else -> false
            }
        }
        if (undone) {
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

    fun editHome() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        withOwnMutation { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_MOVE_HOME) }
    }

    fun editEnd() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        withOwnMutation { activeTarget.sendKeyEvent(KeyEvent.KEYCODE_MOVE_END) }
    }

    fun editUndo() {
        if (!activeTarget.connected) return
        resetTyping()
        clearSpaces()
        withOwnMutation {
            if (!activeTarget.performContextMenuAction(android.R.id.undo)) {
                activeTarget.sendKeyEvent(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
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
        return DeleteSlide(activeTarget, selStart, activeTarget.before(2000).orEmpty()).also { activeDeleteSlide = it }
    }
    /** The delete slide lifted with words selected: they go. */
    fun deleteSelection() {
        if (!activeTarget.connected) return
        val wordsDeleted = activeDeleteSlide?.words ?: 2
        activeDeleteSlide = null
        withOwnMutation { activeTarget.commit("") }
        if (canLearnPersonal && wordsDeleted >= 2) editObserver?.onBulkDelete()
        resetTyping(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null)
    }

    /** Dictation starts: the word in progress is left as typed. */
    fun clearForDictation() { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); surface?.emojiPrediction(null) }

    /** The editor or the keyboard went away: learn the token it ended on, then forget the word. */
    fun leave() {
        cancelPendingSnapshot()
        activeDeleteSlide = null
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
     * the capital Whisper gave it ([SpokenText.continuing], [language] as dictated or "en" translated). */
    fun insertDictation(
        text: String,
        language: String?,
        aiUsedContext: Boolean = false,
        rawAsr: String? = null,
        asrModelId: String? = null,
    ) {
        if (!target.connected) return
        surface?.emojiPrediction(null)
        val fullBefore = if (secure) null else target.before(240)
        val before = fullBefore?.takeLast(64)
        val after = if (secure) null else target.after(1)
        val shaped = if (aiUsedContext) {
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
        if (result.isNotEmpty() && withOwnMutation { target.commit(result) } && canLearnPersonal) {
            val lang = if (language == "no") "nb" else (language ?: layoutLanguage().layoutCode)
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
    }
}
