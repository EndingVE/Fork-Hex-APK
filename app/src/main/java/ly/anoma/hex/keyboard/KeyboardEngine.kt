package ly.anoma.hex.keyboard

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import java.util.concurrent.Executor
import ly.anoma.hex.speech.AiEditorContext
import ly.anoma.hex.speech.EditorContextClassifier
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.speech.SpokenText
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

/** What the engine shows: the keys' page and the strip's slots. */
internal interface KeyboardSurface {
    fun showPage(page: KeyboardPage)
    /** The strip, in the typing model's order: what was typed first when it shows, then the fix or the
     * likeliest word, then the rest. Next words after a space are [Suggestion.Kind.Next]. */
    fun suggestions(slots: List<Suggestion>)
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
) {
    private companion object {
        /** The fix and the decoder's readings wait for this pause in typing: working them out costs a
         * search (2 ms median, 16 ms p95 per letter on the API 31 emulator), which shouldn't delay keys. */
        const val CHIP_PAUSE_MS = 100L
    }
    private var pendingChip: Runnable? = null
    var surface: KeyboardSurface? = null
        set(value) { field = value; lastPage = null }
    private val models = HashMap<String, SpatialDecoder>()
    private val flowDecoders = HashMap<String, FlowDecoder>()
    private var word: TypingWord? = null
    private var editor: EditorInfo? = null
    private var ordinaryField = false
    private var emailField = false
    private var noPersonalizedLearning = false
    private var sensitiveEditor = false
    private var prefix = ""
    private var expectedCaret = -1
    private data class Undo(val language: String, val original: String, val replacement: String)
    private var undo: Undo? = null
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
    private val canLearn get() = !secure && !noPersonalizedLearning && feedback.learnFromTyping
    private val canLearnPersonal get() = canLearn && !sensitiveEditor
    val allowCloudRewrite get() = !secure && !noPersonalizedLearning && !sensitiveEditor
    val flowAllowed get() = ordinaryField && !symbols && pad == null && feedback.glideTyping && !secure

    fun startInput(attribute: EditorInfo) {
        // A boundary in the previous field is still a finished token when focus moves away.
        if (canLearnPersonal) learnBoundaryToken(target.before(96).orEmpty())
        editor = attribute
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
        pad = Pad.of(attribute.inputType)
        symbols = pad != null
        more = false; shift.reset()
        selStart = attribute.initialSelStart; selEnd = attribute.initialSelEnd
        refreshCaps(force = true)
    }

    fun updateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int) {
        selStart = newSelStart; selEnd = newSelEnd
        if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
            if (expectedCaret >= 0 && (newSelStart != expectedCaret || newSelEnd != expectedCaret)) {
                // Editors may coalesce selection notifications. Compare the actual surrounding text
                // before invalidating our own in-flight commit, not a stale intermediate offset.
                val suffix = undo?.let { it.replacement + " " } ?: word?.token?.takeIf { it.isNotEmpty() }?.let { prefix + it }
                if (newSelStart != newSelEnd || suffix == null || !endsWith(suffix) ||
                    oldSelStart == expectedCaret) { resetTyping(); surface?.suggestions(emptyList()) }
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
        if (!feedback.autoCapitalize) return false
        val mask = (editor?.inputType ?: 0) and
            (InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        return !secure && mask != 0 && target.capsMode(mask) != 0
    }
    private fun refreshCaps(force: Boolean = false) {
        val was = shift.uppercase
        shift.auto(capsWanted())
        if (force || was != shift.uppercase) showPlane()
    }
    private fun showPlane() {
        val page = KeyboardPage(layoutLanguage(), symbols, more, shift.uppercase, shift.locked, EnterKey.from(editor),
            FieldKind.of(editor?.inputType ?: 0), pad)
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
    fun mode() { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); symbols = !symbols; more = false; shift.forgetTap(); showPlane() }
    /** Back to the letters page from wherever (the emoji panel's and the symbol pad's ABC). */
    fun letters() {
        if (pad == null && !symbols) return
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList())
        pad = null; symbols = false; more = false; shift.forgetTap(); showPlane()
    }
    /** A pad's own switches: the phone pad's symbols and back, the symbol page's 1234 key. */
    fun pad(next: Pad) { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); pad = next; symbols = true; more = false; showPlane() }
    /** The symbol pad's !?#: back to the symbol page. */
    fun symbolsPage() { resetTyping(); pad = null; symbols = true; more = false; showPlane() }
    private fun resetTyping() {
        cancelChip(); word?.reset(); undo = null; flowState = null; expectedCaret = -1; prefix = ""
    }
    private fun clearSpaces() { spaceAnchor = null; pickedAnchor = null; heldAnchor = null }
    private fun cancelChip() { pendingChip?.let { main?.removeCallbacks(it) }; pendingChip = null }
    fun configureTyping(keepWord: Boolean = false) {
        val language = layoutLanguage().layoutCode
        val active = word
        val around = snapshot()
        if (ordinaryField && keepWord && active != null && active.decoder.model.language == language && active.spatial == feedback.spatial &&
            active.token.isNotEmpty() && endsWith(around.before, prefix + active.token)) {
            showPlane(); showSuggestions(active, around.before, around.after); return
        }
        resetTyping()
        word = if (ordinaryField) {
            try {
                TypingWord(models.getOrPut(language) { loadDecoder(language).also(::loadPersonal) }, feedback.spatial, learned)
                    .also { it.suggestSwearWords = feedback.suggestSwearWords }
            } catch (_: java.io.IOException) { null } // The editor can still type if its assets cannot be read.
        } else null
        showPlane()
        if (!showPersonalSuggestions(around.before)) showSuggestions(word, around.before, around.after)
    }

    private data class Around(val before: String, val after: String)
    private fun snapshot() = if (secure) Around("", "") else Around(target.before(96).orEmpty(), target.after(1).orEmpty())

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
        if (secure || lm == null) return "" to emptyList()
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
        surface?.suggestions(hits.map { Suggestion(it, Suggestion.Kind.Word) })
        return true
    }

    // The strip while a word is typed: completions at once, then, after a pause, the model's whole
    // strip with what space will put in. A fix you turned down twice shows as a plain word.
    private fun showSuggestions(w: TypingWord?, beforeText: String? = null, afterText: String? = null) {
        cancelChip()
        val curBefore = beforeText ?: before()
        val curAfter = afterText ?: after()
        if (w != null && w.token.isNotEmpty()) {
            val personal = personalHits(curBefore).second
            val extra = personal.firstOrNull()
            val baseSlots = w.strip(autocorrect = false)
            val merged = if (extra == null) baseSlots else (baseSlots.take(2) + Suggestion(extra, Suggestion.Kind.Word)).take(3)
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
                    surface?.suggestions(withPersonal)
                }
            }.also { main?.postDelayed(it, CHIP_PAUSE_MS) }
            return
        }
        if (showPersonalSuggestions(curBefore)) return
        val b = if (w != null && !symbols && selStart == selEnd) curBefore else null
        showPredictions(if (b != null && TypingWord.boundary(b.lastOrNull())) b else null, curAfter)
    }
    /** Next words for the text before the cursor, capitalised as shift would be. */
    private fun showPredictions(before: String?, after: String? = null) {
        if (before != null && showPersonalSuggestions(before)) return
        val w = word
        surface?.suggestions(if (w != null && before != null && !symbols && canEndWord(after ?: after()))
            w.predictions(before, capitalize = capsWanted()).map { Suggestion(it, Suggestion.Kind.Next) } else emptyList())
    }
    private fun before() = if (secure) "" else target.before(96).orEmpty()
    private fun after() = if (secure) "" else target.after(1).orEmpty()
    private fun endsWith(beforeText: String, suffix: String) = !secure && beforeText.endsWith(suffix)
    private fun endsWith(suffix: String) = !secure && target.before(suffix.length) == suffix
    private fun canEndWord(afterText: String?) = !secure && (afterText?.firstOrNull()?.let {
        !it.isLetterOrDigit() && it !in "'_/@#"
    } ?: true)
    private fun canEndWord() = canEndWord(after())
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
        if (near.isEmpty() || symbols || shift.locked || !feedback.autocorrect || !target.connected) return hit
        return w.likelierKey(before(), hit, near, keys)
    }
    /** Shift as the keys show it: letters type capitals while it is on or held. */
    val uppercase get() = shift.uppercase

    fun letter(text: String, x: Double, y: Double, grid: KeyGrid, explicit: Boolean = false) {
        if (!target.connected) return
        val around = snapshot()
        val w = word
        if (w == null || symbols || !text.single().isLetter()) { type(text); return }
        undo = null
        var b = around.before
        if (w.token.isEmpty()) {
            b = takeHeldSpace(b)
            prefix = b.takeLast(40); w.reset(b)
            if (!w.startsWord(b) || !canEndWord(around.after)) { type(text); return }
        }
        clearSpaces()
        if (w.token.length >= TypingWord.MAX_LENGTH) { type(text); return }
        val start = if (expectedCaret >= 0) expectedCaret else minOf(selStart, selEnd)
        expectedCaret = if (start >= 0) start + text.length else -1
        if (target.commit(text)) {
            if (explicit) w.explicit(text) else w.letter(text, x, y, grid)
            showSuggestions(w, b + text, around.after)
        } else resetTyping()
        inputDone()
    }
    // A space a pick held goes in before the next word starts; returns the text before the cursor.
    private fun takeHeldSpace(beforeText: String): String {
        if (heldAnchor == null || heldAnchor != beforeText) return beforeText
        heldAnchor = null
        if (!target.commit(" ")) return beforeText
        if (expectedCaret >= 0) expectedCaret++
        return "$beforeText "
    }
    private fun replace(old: String, new: String, beforeText: String): Boolean {
        if (secure || !target.connected) return false
        // With a non-empty selection deleteSurroundingText would remove text outside the selection.
        if (target.selected()?.isNotEmpty() == true || (old.isNotEmpty() && !endsWith(beforeText, old))) return false
        target.beginBatch()
        return try {
            (old.isEmpty() || target.deleteBefore(old.length)) && target.commit(new)
        } finally { target.endBatch() }
    }
    private fun replace(old: String, new: String) = replace(old, new, before())

    /** Glide/Flow gesture completed on the letters plane: decode, auto-space, insert best, offer alternatives. */
    fun flow(points: List<KeyPoint>, grid: KeyGrid?) {
        if (!flowAllowed || grid == null || !target.connected || points.size < 2) return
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
        target.beginBatch()
        val committed = try { target.commit(commitText) } finally { target.endBatch() }
        if (!committed) return
        flowState = FlowState(best, leadingSpace, cands.map { it.text })
        if (canLearn) learned?.recordWord(lang, best, prevText)
        surface?.suggestions(cands.map { Suggestion(it.text, Suggestion.Kind.Word) })
        inputDone()
    }

    /** A strip slot was tapped. What was typed, a fix or a word goes in with its space, unless the text
     * after the cursor already starts with a space or closing mark: then the space waits for the next
     * key that starts a word. A space right after a picked word is swallowed (it still counts towards
     * double-space), and a closing mark takes its place. */
    fun pickSuggestion(text: String) {
        val around = snapshot()
        var b = around.before
        val fs = flowState
        if (fs != null && !symbols && canEndWord(around.after) && endsWith(b, fs.word)) {
            if (replace(fs.word, text, b)) {
                flowState = fs.copy(word = text)
                val lang = word?.decoder?.model?.language ?: layoutLanguage().layoutCode
                if (canLearn) {
                    val prevText = TypingWord.previousWord(b.dropLast(fs.word.length)).takeIf { it.isNotEmpty() }
                    learned?.recordWord(lang, text, prevText, weight = 2)
                }
                val slots = listOf(Suggestion(text, Suggestion.Kind.Word)) +
                    fs.alternatives.filter { !it.equals(text, ignoreCase = true) }.take(2).map { Suggestion(it, Suggestion.Kind.Word) }
                surface?.suggestions(slots)
                inputDone()
            }
            return
        }
        val lm = learned
        val (tail, personal) = personalHits(b)
        if (lm != null && text in personal) {
            val committed = when {
                '@' in tail && '@' !in text -> {
                    val oldDomain = tail.substringAfter('@')
                    if (replace(oldDomain, text, b)) {
                        val email = tail.substringBefore('@') + "@" + text
                        if (canLearnPersonal) lm.recordEmail(email)
                        true
                    } else false
                }
                else -> if (replace(tail, text, b)) {
                    if (canLearnPersonal) {
                        if ('@' in text) lm.recordEmail(text) else lm.recordPersonalToken(text, sessionId)
                    }
                    true
                } else false
            }
            if (committed) { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()); inputDone() }
            return
        }
        val w = word ?: return
        if (symbols || !canEndWord(around.after)) return
        val old = w.token
        if (old.isNotEmpty() && !endsWith(b, prefix + old)) { resetTyping(); surface?.suggestions(emptyList()); return }
        if (old.isEmpty() && !w.startsWord(b)) return
        val holds = SpaceRules.separates(around.after)
        clearSpaces()
        val insertion = if (holds) text else "$text "
        if (replace(old, insertion, b)) {
            if (canLearn) {
                val prevText = TypingWord.previousWord(b.dropLast(old.length)).takeIf { it.isNotEmpty() }
                val lang = w.decoder.model.language
                if (old.isNotEmpty() && text == old) learned?.recordLiteralAcceptance(lang, text, prevText)
                else learned?.recordWord(lang, text, prevText)
            }
            resetTyping()
            b = b.dropLast(old.length) + insertion
            if (holds) heldAnchor = b else pickedAnchor = b
            showPredictions(b, around.after)
            inputDone()
        }
    }

    /** The space bar, tapped at [point] in [grid]'s coordinates (null off the letters page). */
    fun space(point: KeyPoint? = null, grid: KeyGrid? = null) {
        if (!target.connected) return
        val now = clock()
        val around = snapshot()
        val b = around.before
        when {
            heldAnchor != null && heldAnchor == b -> { clearSpaces(); showPredictions(b, around.after); return }
            pickedAnchor != null && pickedAnchor == b -> { clearSpaces(); spaceAnchor = b; spaceAt = now; showPredictions(b, around.after); return }
            word != null && spaceAnchor == b && now - spaceAt <= SpaceRules.DOUBLE_SPACE_MS && SpaceRules.periodFits(b) -> {
                clearSpaces()
                if (replace(" ", ". ", b)) { val nb = b.dropLast(1) + ". "; resetTyping(); showPredictions(nb, around.after); inputDone(); return }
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
                resetTyping(); afterSpace(now, nb, around.after); return
            }
            if (feedback.autocorrect && old.isNotEmpty() && endsWith(b, prefix + old)) {
                val fix = w.finish(' ', point, grid)
                if (fix != null && !feedback.blocked(lang, fix.original, fix.replacement) && replace(fix.original, fix.replacement + " ", b)) {
                    cancelChip()
                    if (canLearn) {
                        val prevText = TypingWord.previousWord(b.dropLast(fix.original.length)).takeIf { it.isNotEmpty() }
                        learned?.recordWord(lang, fix.replacement, prevText)
                    }
                    undo = Undo(lang, fix.original, fix.replacement)
                    if (expectedCaret >= 0) expectedCaret += fix.replacement.length + 1 - fix.original.length
                    val nb = b.dropLast(fix.original.length) + fix.replacement + " "
                    w.reset(); afterSpace(now, nb, around.after); return
                }
            }
            if (canLearn && old.isNotEmpty()) {
                val prevText = TypingWord.previousWord(b.dropLast(old.length)).takeIf { it.isNotEmpty() }
                learned?.recordWord(lang, old, prevText)
            }
        }
        target.commit(" "); resetTyping(); afterSpace(now, b + " ", around.after)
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
        showPredictions(beforeText, afterText); inputDone()
    }

    fun type(value: String) {
        if (!target.connected) return
        if (value == " ") { space(); return }
        val around = snapshot()
        val initial = around.before
        val mark = value.length == 1 && TypingWord.endsWord(value[0])
        if (mark && value[0] in SpaceRules.CLAUSE_MARKS && pickedAnchor != null && pickedAnchor == initial && initial.endsWith(" ")) {
            clearSpaces()
            if (replace(" ", value, initial)) {
                val nb = initial.dropLast(1) + value
                resetTyping(); showPredictions(nb, around.after); inputDone(); return
            }
        }
        val text = if (value.any { it in SpaceRules.JOINERS || it.isWhitespace() }) initial else takeHeldSpace(initial)
        clearSpaces()
        val w = word
        if (mark) learnBoundaryToken(text)
        if (mark && w != null && !symbols && canEndWord(around.after)) {
            val swap = w.textReplacement(text)
            if (swap != null && replace(swap.original, swap.replacement + value, text)) {
                resetTyping(); showPredictions(text.dropLast(swap.original.length) + swap.replacement + value, around.after); inputDone(); return
            }
            if (feedback.autocorrect && w.token.isNotEmpty() && endsWith(text, prefix + w.token)) {
                val fix = w.finish(value[0])
                if (fix != null && !feedback.blocked(w.decoder.model.language, fix.original, fix.replacement) &&
                    replace(fix.original, fix.replacement + value, text)) {
                    if (canLearn) {
                        val prevText = TypingWord.previousWord(text.dropLast(fix.original.length)).takeIf { it.isNotEmpty() }
                        learned?.recordWord(w.decoder.model.language, fix.replacement, prevText)
                    }
                    undo = Undo(w.decoder.model.language, fix.original, fix.replacement)
                    resetTyping(); showPredictions(text.dropLast(fix.original.length) + fix.replacement + value, around.after); inputDone(); return
                }
            }
            if (canLearn && w.token.isNotEmpty()) {
                val prevText = TypingWord.previousWord(text.dropLast(w.token.length)).takeIf { it.isNotEmpty() }
                learned?.recordWord(w.decoder.model.language, w.token, prevText)
            }
        }
        resetTyping(); target.commit(value)
        val afterCommit = text + value
        if (!showPersonalSuggestions(afterCommit)) showPredictions(if (w != null) afterCommit else null, around.after)
        inputDone()
    }
    fun delete() {
        if (!target.connected) return
        val around = snapshot()
        var b = around.before
        if (heldAnchor != null && heldAnchor == b) { clearSpaces(); surface?.suggestions(emptyList()); return }
        clearSpaces()
        val fs = flowState
        flowState = null
        if (fs != null) {
            val full = (if (fs.leadingSpace) " " else "") + fs.word
            if (endsWith(b, full) && target.deleteBefore(full.length)) {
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
                val prevText = TypingWord.previousWord(b.dropLast(typed.length)).takeIf { it.isNotEmpty() }
                learned?.recordLiteralAcceptance(last.language, typed, prevText)
            }
            prefix = b.dropLast(typed.length).takeLast(40); word?.restored(typed, prefix)
            if (expectedCaret >= 0) expectedCaret += last.original.length - last.replacement.length - 1
            surface?.suggestions(listOf(Suggestion(typed, Suggestion.Kind.Typed))); return
        }
        val w = word
        val track = w != null && w.token.isNotEmpty() && endsWith(b, prefix + w.token)
        val selected = (selStart >= 0 && selEnd >= 0 && selStart != selEnd) ||
            (!secure && target.selected()?.isNotEmpty() == true)
        if (selected) { target.commit(""); resetTyping() }
        else {
            val cluster = if (track || secure) 1 else DeleteSlide.lastCharacter(b.takeLast(32))
            val deleted = if (cluster > 1) target.deleteBefore(cluster) else target.deleteCodePointsBefore(1)
            if (!deleted) target.sendKey(KeyEvent.KEYCODE_DEL) else b = b.dropLast(cluster)
            if (track) { w!!.pop(); if (expectedCaret >= 0) expectedCaret-- } else resetTyping()
        }
        if (w != null && w.token.isNotEmpty()) showSuggestions(w, b, around.after)
        else if (!showPersonalSuggestions(b)) surface?.suggestions(emptyList())
    }
    fun enter() {
        val b = before()
        learnBoundaryToken(b)
        // A text replacement that ends the text goes in before the line break or the editor's action.
        word?.takeIf { canEndWord() }?.textReplacement(b)?.let { replace(it.original, it.replacement) }
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList())
        val info = editor
        if (info?.actionLabel != null && (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0 &&
            target.performEditorAction(info.actionId)) return
        if (!target.defaultEditorAction()) {
            if (editor?.inputType == InputType.TYPE_NULL) target.sendKey(KeyEvent.KEYCODE_ENTER)
            else type("\n")
        }
    }

    /** A space-bar slide starts moving the cursor: the word in progress stays as typed. */
    fun cursorSlide(): CursorSlide {
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList())
        return CursorSlide(target, minOf(selStart, selEnd), maxOf(selStart, selEnd), readable = !secure)
    }

    /** A slide left from delete: null where it can't run (a password field, a selection, no known cursor). */
    fun deleteSlide(): DeleteSlide? {
        if (secure || selStart < 0 || selStart != selEnd || !target.connected) return null
        resetTyping(); clearSpaces(); surface?.suggestions(emptyList())
        return DeleteSlide(target, selStart, target.before(2000).orEmpty())
    }
    /** The delete slide lifted with words selected: they go. */
    fun deleteSelection() {
        if (!target.connected) return
        target.commit(""); resetTyping(); surface?.suggestions(emptyList())
    }

    /** Dictation starts: the word in progress is left as typed. */
    fun clearForDictation() { resetTyping(); clearSpaces(); surface?.suggestions(emptyList()) }

    /** The editor or the keyboard went away: learn the token it ended on, then forget the word. */
    fun leave() {
        if (canLearnPersonal) learnBoundaryToken(target.before(96).orEmpty())
        resetTyping(); clearSpaces(); word = null; surface?.suggestions(emptyList())
    }

    /** Dictated text with only the separators missing at the cursor; mid-sentence its first word loses
     * the capital Whisper gave it ([SpokenText.continuing], [language] as dictated or "en" translated). */
    fun insertDictation(text: String, language: String?) {
        if (!target.connected) return
        val before = if (secure) null else target.before(64)
        // The keyboard's own word list for that language, when loaded, knows far more ordinary words than
        // the speech side's short list: a word it has in lowercase and the books rarely capitalise
        // loses Whisper's capital; a name keeps it (iOS asks UITextChecker the same).
        val model = models[if (language == "no") "nb" else language]?.model
        val shaped = if (model == null) SpokenText.continuing(text, before, language)
            else SpokenText.continuing(text, before, language) { model.index(it) >= 0 && (model.capitals?.percent(it) ?: -1) < 50 }
        val result = insertion(shaped, before?.lastOrNull(), target.after(1)?.firstOrNull())
        if (result.isNotEmpty()) target.commit(result)
    }
}
