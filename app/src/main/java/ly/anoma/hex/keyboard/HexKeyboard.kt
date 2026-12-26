package ly.anoma.hex.keyboard

import android.Manifest
import android.app.ActivityManager
import android.content.ClipboardManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.MessageQueue
import android.os.SystemClock
import android.provider.UserDictionary
import android.view.View
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.util.concurrent.Executors
import ly.anoma.hex.R
import ly.anoma.hex.ai.TextRewriteController
import ly.anoma.hex.emoji.EmojiKitchenCatalog
import ly.anoma.hex.emoji.EmojiKitchenClient
import ly.anoma.hex.emoji.EmojiPreferences
import ly.anoma.hex.media.AndroidGifSecretStore
import ly.anoma.hex.media.GifCache
import ly.anoma.hex.productivity.ClipboardStore
import ly.anoma.hex.productivity.SnippetStore
import ly.anoma.hex.sensory.HapticEngine
import ly.anoma.hex.sensory.KeySoundEngine
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.speech.AndroidApiKeyStore
import ly.anoma.hex.speech.LearningConsolidator
import ly.anoma.hex.speech.LocalSpeech
import ly.anoma.hex.speech.MicCapture
import ly.anoma.hex.speech.ModelStore
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.PersonalPromptContext
import ly.anoma.hex.speech.RewriteResult
import ly.anoma.hex.speech.SpeechMemoryPolicy
import ly.anoma.hex.speech.SpeechModel
import ly.anoma.hex.speech.SpeechModelRouter
import ly.anoma.hex.speech.SpeechOptions
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.speech.SpokenText
import ly.anoma.hex.speech.toNoticeString
import ly.anoma.hex.typing.EmojiFrequencyStore
import ly.anoma.hex.typing.EmojiLexicon
import ly.anoma.hex.typing.EmojiPredictor
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.PersonalWords
import ly.anoma.hex.typing.SpatialDecoder
import ly.anoma.hex.typing.TypingModel
import ly.anoma.hex.typing.TypingPreferences

/** The input method: the editor's lifecycle, the views and dictation. Typing lives in [KeyboardEngine]. */
class HexKeyboard : InputMethodService() {
    private var view: KeyboardView? = null
    private lateinit var capture: MicCapture
    internal val preferences by lazy { SpeechPreferences(this) }
    internal var nextEnglish: Boolean? = null
    /** The options the dictation in flight started with: its language decides mid-sentence case. */
    private var dictating: SpeechOptions? = null
    internal val feedback by lazy { TypingPreferences(this) }
    internal val layoutLanguage get() = feedback.layout ?: preferences.spoken.layout ?: Spoken.English
    // Android's personal dictionary and emoji lexicon are read off the main thread.
    private val words = Executors.newSingleThreadExecutor { Thread(it, "Hex personal words") }
    internal val learned by lazy { LearnedModel.shared(this) }
    internal val gifCache by lazy { GifCache() }
    internal val emojiPrefs by lazy { EmojiPreferences(this) }
    internal val sensoryPrefs by lazy { SensoryPreferences(this) }
    private val hapticEngineLazy = lazy { HapticEngine(this) }
    internal val hapticEngine: HapticEngine get() = hapticEngineLazy.value
    private val keySoundEngineLazy = lazy { KeySoundEngine(this) }
    internal val keySoundEngine: KeySoundEngine get() = keySoundEngineLazy.value
    internal val kitchenClient by lazy { EmojiKitchenClient() }
    private val clipboardStoreLazy = lazy { ClipboardStore.shared(this) }
    internal val clipboardStore: ClipboardStore get() = clipboardStoreLazy.value
    internal val snippetStore by lazy { SnippetStore.shared(this) }
    internal val textRewriteController by lazy { TextRewriteController(this) }
    @Volatile internal var loadedEmojiLexicon: EmojiLexicon? = null
        private set
    @Volatile internal var loadedKitchenCatalog: EmojiKitchenCatalog? = null
        private set
    @Volatile private var emojiPredictor: EmojiPredictor? = null
    internal data class LastDictation(
        val sessionId: Long,
        val rawAsr: String,
        val formattedLocal: String,
        val aiText: String?,
        val options: SpeechOptions?,
        val insertedText: String,
    )

    internal data class PendingDictation(
        val result: RewriteResult,
        val options: SpeechOptions?,
        val packageName: String,
        val fieldId: Int,
        val sessionSeq: Long = 0L,
        val savedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    )

    private var clipboardManager: ClipboardManager? = null
    private var lastObservedClipSignature: String? = null
    private var inputSessionSeq = 0L
    private var editorInputSessionSeq: Long = 0L
    internal var editorIncognito = false
        private set
    internal val isClipboardRestricted: Boolean
        get() = engine.secure || editorIncognito || engine.isSensitiveEditor
    private var currentEditorPackage = ""
    private var currentEditorFieldId = 0
    private var currentEditorHintText = ""
    private var currentEditorLabel = ""
    private var currentEditorFieldName = ""
    private var currentEditorInputType = 0
    private var currentEditorImeOptions = 0
    private var currentEditorActionId = 0
    internal var pendingDictation: PendingDictation? = null
        private set
    internal var lastDictation: LastDictation? = null
        private set
    private var prewarmScheduled = false
    private var editorActive = false
    private val prewarmIdleHandler = MessageQueue.IdleHandler {
        prewarmScheduled = false
        if (isInputViewShown) prewarmSpeech()
        false
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dictionaryChanged = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = engine.personalWordsChanged()
    }
    internal val engine: KeyboardEngine by lazy {
        KeyboardEngine(
            target = InputConnectionTarget(this),
            feedback = feedback,
            layoutLanguage = { layoutLanguage },
            loadDecoder = { SpatialDecoder(TypingModel.asset(assets, it)) },
            readPersonal = { PersonalWords.read(contentResolver, it) },
            background = words,
            main = mainHandler,
            learned = learned,
            emojiPredictor = { emojiPredictor },
            snippetStore = snippetStore,
            onTextActivity = {
                when (textRewriteController.state) {
                    is TextRewriteController.UiState.Working -> textRewriteController.cancel()
                    is TextRewriteController.UiState.ReadyUndo -> textRewriteController.clearUndo()
                    else -> Unit
                }
                if (lastDictation != null) {
                    lastDictation = null
                    view?.post { view?.refreshStrip() }
                }
            },
            secondaryLanguage = {
                TypingPreferences.resolveSecondaryLanguage(layoutLanguage.layoutCode, feedback.secondaryLanguage)
            },
            autoExpandSnippets = { feedback.autoExpandSnippets },
            clipboardText = {
                if (isClipboardRestricted) null else clipboardStore.recents().firstOrNull()?.text
            },
        )
    }
    private val typingChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == TypingPreferences.SUGGEST_SWEAR_WORDS) mainHandler.post { engine.swearWordsChanged() }
        if (key == TypingPreferences.SECONDARY_LANGUAGE) {
            mainHandler.post { engine.configureTyping(keepWord = true) }
            view?.post { view?.refreshSpace() }
        }
        if (key == TypingPreferences.SHOW_KEY_HINTS) view?.post { view?.refreshKeyHints() }
        if (key == TypingPreferences.LEARNED_CLEARED_AT) words.execute { learned.clear() }
        if (key == TypingPreferences.QUICK_DATA_CHANGED_AT) view?.post { view?.refreshClipboard() }
        if (key in ThemeSettings.KEYS) view?.post { refreshTheme() }
    }
    private val emojiPrefsChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in EmojiPreferences.KEYS) view?.post { view?.refreshEmojiPrefs() }
    }
    private val sensoryPrefsChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in SensoryPreferences.KEYS) view?.post { refreshSensory() }
    }
    private val primaryClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isClipboardRestricted) return@OnPrimaryClipChangedListener
        observePrimaryClipDeduped()
    }
    private fun observePrimaryClipDeduped() {
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull() ?: return
        val sig = runCatching {
            val desc = clip.description
            val ts = desc?.timestamp ?: 0L
            val first = if (clip.itemCount > 0) clip.getItemAt(0)?.text?.toString().orEmpty() else ""
            "$ts:${first.hashCode()}:${first.length}"
        }.getOrNull()
        if (sig != null && sig == lastObservedClipSignature) return
        lastObservedClipSignature = sig
        try {
            clipboardStore.observePrimaryClip(clip, this)
        } catch (_: RuntimeException) {
        }
    }
    internal val previewAllowed get() = !engine.secure

    override fun onCreate() {
        setTheme(R.style.HexIme)
        super.onCreate()
        purgeShareFilesAsync(expiredOnly = false)
        getSharedPreferences("typing", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(typingChanged)
        getSharedPreferences(EmojiPreferences.PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(emojiPrefsChanged)
        applicationContext.getSharedPreferences(SensoryPreferences.PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(sensoryPrefsChanged)
        clipboardManager = getSystemService(ClipboardManager::class.java)?.also { mgr ->
            runCatching { mgr.addPrimaryClipChangedListener(primaryClipListener) }
        }
        contentResolver.registerContentObserver(UserDictionary.Words.CONTENT_URI, true, dictionaryChanged)
        capture = MicCapture(
            recognizer = LocalSpeech(applicationContext),
            update = { phase, note -> view?.status(phase, note ?: idleHint()) },
            meter = { view?.setLevel(it) },
            insert = { text -> commitSpeech(RewriteResult(text)) },
            rewriter = OpenCodeGoRewriter.shared(applicationContext),
            onResult = ::commitSpeech,
            isCommonWord = engine::isCommonWord,
            onWarmupCloud = {
                if (preferences.aiRewrite && preferences.hasApiKey()) {
                    OpenCodeGoRewriter.shared(applicationContext).warmUpConnection()
                }
            },
            vadAutoStopMs = { preferences.vadAutoStopSec * 1000L },
            onNearLimit = { view?.showRecordingWarning(getString(R.string.keyboard_dictation_near_limit)) },
        )
        words.execute {
            runCatching { ModelStore.refresh(applicationContext) }
            runCatching { TypingModel.asset(assets, layoutLanguage.layoutCode) }
            runCatching {
                val lexicon = assets.open("emoji/emoji_kw.tsv").use(EmojiLexicon::load)
                loadedEmojiLexicon = lexicon
                val store = EmojiFrequencyStore(File(noBackupFilesDir, "emoji_freq.tsv"))
                emojiPredictor = EmojiPredictor(lexicon, store)
            }
            runCatching {
                loadedKitchenCatalog = assets.open("emoji/kitchen_index.tsv").use(EmojiKitchenCatalog::load)
            }
        }
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        view?.let {
            it.cancelGestures()
            it.destroy()
        }
        return KeyboardView(this, this).also {
            view = it
            engine.surface = it
            chrome(it.look)
        }
    }

    internal fun updateChrome(look: KeyboardLook) = chrome(look)

    /** The navigation bar under the keys follows the theme, so a picture or a flat colour runs to the screen's edge. */
    private fun chrome(look: KeyboardLook) {
        val w = window?.window ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            w.navigationBarColor = look.navigationBar
        }
        applyNavigationBarAppearance(w.insetsController, look.lightGlyphs)
    }

    /** Settings changed the theme: update colours/blur in place when geometry stays the same. */
    private fun refreshTheme() {
        val shown = view ?: return
        val nextSignature = feedback.theme.signature
        if (shown.themeSignature == nextSignature) return
        val nextLook = KeyboardLook.load(this, feedback.theme)
        if (shown.canApplyInPlace(nextLook)) {
            shown.applyLookInPlace(nextLook, nextSignature)
            chrome(shown.look)
            return
        }
        shown.cancelGestures()
        shown.reset()
        shown.destroy()
        setInputView(onCreateInputView())
        engine.configureTyping(keepWord = true)
        view?.status(capture.phase, idleHint())
    }

    private fun refreshSensory() {
        val shown = view ?: return
        if (shown.canApplySensoryInPlace(sensoryPrefs)) {
            shown.applySensoryInPlace()
            return
        }
        shown.cancelGestures()
        shown.reset()
        shown.destroy()
        setInputView(onCreateInputView())
        engine.configureTyping(keepWord = true)
        view?.status(capture.phase, idleHint())
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorActive = true
        inputSessionSeq++
        val nextPackage = attribute.packageName.orEmpty()
        val nextFieldId = attribute.fieldId
        val nextHintText = attribute.hintText?.toString().orEmpty()
        val nextLabel = attribute.label?.toString().orEmpty()
        val nextFieldName = attribute.fieldName.orEmpty()
        val nextInputType = attribute.inputType
        val nextImeOptions = attribute.imeOptions
        val nextActionId = attribute.actionId
        val packageChanged = nextPackage != currentEditorPackage
        if (!restarting ||
            packageChanged ||
            nextFieldId != currentEditorFieldId ||
            nextHintText != currentEditorHintText ||
            nextLabel != currentEditorLabel ||
            nextFieldName != currentEditorFieldName ||
            nextInputType != currentEditorInputType ||
            nextImeOptions != currentEditorImeOptions ||
            nextActionId != currentEditorActionId
        ) {
            editorInputSessionSeq++
            pendingDictation = null
        }
        currentEditorPackage = nextPackage
        currentEditorFieldId = nextFieldId
        currentEditorHintText = nextHintText
        currentEditorLabel = nextLabel
        currentEditorFieldName = nextFieldName
        currentEditorInputType = nextInputType
        currentEditorImeOptions = nextImeOptions
        currentEditorActionId = nextActionId
        editorIncognito = (attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        lastDictation = null
        nextEnglish = null
        capture.cancel() // Even a different field in the same app must not receive an old result.
        view?.closeAiBar()
        textRewriteController.onEditorChanged()
        engine.startInput(attribute)
        if (isClipboardRestricted || packageChanged) pendingDictation = null
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        editorActive = true
        val nextPackage = info.packageName.orEmpty()
        val nextFieldId = info.fieldId
        val nextHintText = info.hintText?.toString().orEmpty()
        val nextLabel = info.label?.toString().orEmpty()
        val nextFieldName = info.fieldName.orEmpty()
        val nextInputType = info.inputType
        val nextImeOptions = info.imeOptions
        val nextActionId = info.actionId
        val packageChanged = nextPackage != currentEditorPackage
        if (packageChanged ||
            nextFieldId != currentEditorFieldId ||
            nextHintText != currentEditorHintText ||
            nextLabel != currentEditorLabel ||
            nextFieldName != currentEditorFieldName ||
            nextInputType != currentEditorInputType ||
            nextImeOptions != currentEditorImeOptions ||
            nextActionId != currentEditorActionId
        ) {
            editorInputSessionSeq++
            pendingDictation = null
        }
        if (packageChanged) {
            pendingDictation = null
        }
        currentEditorPackage = nextPackage
        currentEditorFieldId = nextFieldId
        currentEditorHintText = nextHintText
        currentEditorLabel = nextLabel
        currentEditorFieldName = nextFieldName
        currentEditorInputType = nextInputType
        currentEditorImeOptions = nextImeOptions
        currentEditorActionId = nextActionId
        editorIncognito = (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        refreshTheme()
        refreshSensory()
        if (isClipboardRestricted) pendingDictation = null else observePrimaryClipDeduped()
        view?.refreshClipboard()
        view?.cancelGestures()
        engine.configureTyping()
        view?.status(capture.phase, idleHint())
        view?.flashSpaceLanguage()
        schedulePrewarmIdle()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        engine.updateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd)
    }

    internal fun prewarmSpeech() {
        if (!shouldPrewarmSpeech()) return
        capture.prewarm()
    }

    private fun schedulePrewarmIdle() {
        if (prewarmScheduled) return
        prewarmScheduled = true
        Looper.myQueue().addIdleHandler(prewarmIdleHandler)
    }

    private fun cancelPrewarmIdle() {
        if (!prewarmScheduled) return
        prewarmScheduled = false
        Looper.myQueue().removeIdleHandler(prewarmIdleHandler)
    }

    private fun shouldPrewarmSpeech(): Boolean {
        val model = resolvePrewarmModelOrNull(
            preferences.speechModel,
            ModelStore.isInstalledCachedOrNull(SpeechModel.WhisperSmall),
            ModelStore.isInstalledCachedOrNull(SpeechModel.Orukeet),
            ModelStore.isInstalledCachedOrNull(SpeechModel.CohereNano),
        ) ?: return false
        val am = getSystemService(ActivityManager::class.java) ?: return (model != SpeechModel.Orukeet && model != SpeechModel.CohereNano)
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return SpeechMemoryPolicy.canPrewarm(model, info.availMem, info.lowMemory)
    }

    internal fun personalPromptContext(allowStyle: Boolean = preferences.aiShareEditorContext): PersonalPromptContext {
        val lang = layoutLanguage.layoutCode
        return PersonalPromptContext(
            vocabulary = if (preferences.customVocabulary) preferences.vocabularyTerms else emptyList(),
            learnedTerms = learned.topPersonalTerms(lang, 40),
            aliases = learned.asrAliasMap(),
            styleProfile = if (allowStyle) learned.styleProfile() else "",
        )
    }

    internal fun pendingDictationForRescue(): PendingDictation? {
        val p = pendingDictation ?: return null
        if (isClipboardRestricted) {
            pendingDictation = null
            return null
        }
        if (SystemClock.elapsedRealtime() - p.savedAtElapsedMs > PENDING_DICTATION_TTL_MS) {
            pendingDictation = null
            return null
        }
        val matchesTarget = if (p.fieldId == 0) {
            p.packageName == currentEditorPackage && p.sessionSeq == editorInputSessionSeq
        } else {
            p.packageName == currentEditorPackage && p.fieldId == currentEditorFieldId && p.sessionSeq == editorInputSessionSeq
        }
        if (!matchesTarget) {
            pendingDictation = null
            return null
        }
        return p
    }

    internal fun rescuePendingDictation() {
        val p = pendingDictationForRescue() ?: return
        if (currentInputConnection == null || isClipboardRestricted || !isInputViewShown) return
        pendingDictation = null
        commitSpeechInternal(p.result, p.options, allowRescue = false)
    }

    internal fun dismissPendingDictation() {
        pendingDictation = null
        view?.refreshStrip()
    }

    internal fun activeLastDictation(): LastDictation? {
        val d = lastDictation ?: return null
        if (engine.secure || d.sessionId != inputSessionSeq) return null
        return d
    }

    internal fun dismissLastDictation() {
        lastDictation = null
        view?.refreshStrip()
    }

    internal fun clearLastDictation() = dismissLastDictation()

    internal fun replaceLastDictation(newText: String): Boolean {
        val d = activeLastDictation() ?: return false
        val old = d.insertedText
        if (old.isEmpty() || newText.isEmpty()) return false
        val replaced = engine.replaceLastDictation(old, newText)
        if (replaced) {
            lastDictation = d.copy(insertedText = newText)
            view?.refreshStrip()
        }
        return replaced
    }

    internal fun undoLastDictation(): Boolean {
        val d = activeLastDictation() ?: return false
        val old = d.insertedText
        if (old.isEmpty()) return false
        val deleted = engine.undoLastDictation(old)
        lastDictation = null
        view?.refreshStrip()
        return deleted
    }

    internal fun nextIme() {
        capture.cancel()
        if (!switchToNextInputMethod(false)) getSystemService(InputMethodManager::class.java).showInputMethodPicker()
    }

    private fun idleHint() = getString(
        when {
            engine.secure -> R.string.keyboard_hint_password
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                R.string.keyboard_hint_microphone
            else -> R.string.keyboard_hint_hold
        },
    )

    internal fun beginSpeech(): Boolean {
        if (engine.secure || currentInputConnection == null || capture.phase != SpeechPhase.Idle ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            view?.status(capture.phase, idleHint())
            return false
        }
        engine.clearForDictation()
        val ctx = engine.dictationContext()
        val personalCtx = personalPromptContext(allowStyle = ctx.allowCloudRewrite && preferences.aiShareEditorContext)
        dictating = preferences.options(
            nextEnglish = nextEnglish,
            allowCloudRewrite = ctx.allowCloudRewrite,
            editorContext = ctx.editorContext,
            localBeforeCursor = ctx.localBeforeCursor,
            fieldHint = ctx.fieldHint,
            fieldLabel = ctx.fieldLabel,
            aliases = personalCtx.aliases,
            learnedTerms = personalCtx.learnedTerms,
            styleProfile = personalCtx.styleProfile,
        ).also(capture::start)
        nextEnglish = null
        return true
    }

    internal fun toggleSpeech() = when (capture.phase) {
        SpeechPhase.Idle -> { beginSpeech(); Unit }
        SpeechPhase.Opening, SpeechPhase.Listening -> finishSpeech()
        SpeechPhase.Transcribing, SpeechPhase.Structuring -> Unit
    }

    internal fun finishSpeech() {
        if (capture.phase == SpeechPhase.Listening || capture.phase == SpeechPhase.Opening) capture.finish()
    }

    internal fun cancelSpeech() = capture.cancel()

    private fun commitSpeech(result: RewriteResult) = commitSpeechInternal(result, dictating, allowRescue = true)

    private fun commitSpeechInternal(result: RewriteResult, options: SpeechOptions?, allowRescue: Boolean) {
        val text = result.text ?: return
        if (currentInputConnection == null || !isInputViewShown) {
            if (allowRescue && !isClipboardRestricted) {
                pendingDictation = PendingDictation(
                    result = result,
                    options = options,
                    packageName = currentEditorPackage,
                    fieldId = currentEditorFieldId,
                    sessionSeq = editorInputSessionSeq,
                    savedAtElapsedMs = SystemClock.elapsedRealtime(),
                )
            }
            return
        }
        if (engine.secure) return
        val lang = if (options?.translate == true) "en" else options?.spoken?.code
        val insertedExact = engine.insertDictation(
            text = text,
            language = lang,
            aiUsedContext = result.aiUsedContext,
            rawAsr = result.rawAsr,
            asrModelId = result.asrModel?.id,
            aiUsedBeforeCursor = result.aiUsedBeforeCursor,
        )
        if (insertedExact.isEmpty()) return
        val rawAsr = result.rawAsr?.trim().orEmpty().ifEmpty { text }
        val formattedLocal = if (options != null && rawAsr.isNotEmpty()) {
            SpokenText.format(rawAsr, options, alreadySpelled = true).ifEmpty { text }
        } else {
            text
        }
        lastDictation = LastDictation(
            sessionId = inputSessionSeq,
            rawAsr = rawAsr,
            formattedLocal = formattedLocal,
            aiText = if (options?.aiRewrite == true && result.fallbackReason == null) text else null,
            options = options,
            insertedText = insertedExact,
        )
        view?.dictationDone()
        view?.refreshStrip()
        result.fallbackReason.toNoticeString(this)?.let { view?.showNotice(it) }
    }

    private fun leaveEditor() {
        if (!editorActive) return
        editorActive = false
        cancelPrewarmIdle()
        textRewriteController.onEditorChanged()
        lastDictation = null
        view?.reset()
        view?.cancelGestures()
        engine.leave()
        learned.scheduleFlush()
        if (preferences.aiConsolidation && preferences.hasApiKey() && capture.phase == SpeechPhase.Idle) {
            LearningConsolidator.maybeAutoConsolidate(
                learned = learned,
                preferences = preferences,
                rewriter = OpenCodeGoRewriter.shared(applicationContext),
                isCommonWord = engine::isCommonWord,
                allowCloudRewrite = engine.allowCloudRewrite,
            )
        }
        nextEnglish = null
        capture.cancel()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        leaveEditor()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        leaveEditor()
        super.onFinishInput()
    }

    internal fun executeBackground(work: () -> Unit) {
        if (!words.isShutdown) {
            runCatching { words.execute(work) }
        }
    }

    internal fun purgeShareFilesAsync(expiredOnly: Boolean = true) {
        val dir = cacheDir
        executeBackground {
            if (expiredOnly) GifCache.purgeExpiredShareFiles(dir) else GifCache.purgeShareFiles(dir)
        }
    }

    override fun onWindowShown() {
        super.onWindowShown()
        view?.look?.let(::chrome)
    }

    override fun onWindowHidden() {
        pendingDictation = null
        leaveEditor()
        learned.scheduleFlush()
        if (clipboardStoreLazy.isInitialized()) {
            val store = clipboardStoreLazy.value
            executeBackground { store.flushBlocking(250L) }
        }
        gifCache.clearMemory()
        kitchenClient.clearMemory()
        AndroidApiKeyStore.invalidateCachedPlaintext()
        AndroidGifSecretStore.invalidateCachedPlaintext()
        purgeShareFilesAsync()
        super.onWindowHidden()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            pendingDictation = null
            capture.trimMemory()
            gifCache.clearMemory()
            kitchenClient.clearMemory()
            KeyboardLook.clearBitmapCache()
            AndroidApiKeyStore.invalidateCachedPlaintext()
            AndroidGifSecretStore.invalidateCachedPlaintext()
        }
    }

    override fun onDestroy() {
        cancelPrewarmIdle()
        learned.scheduleFlush()
        val clipboardToFlush = if (clipboardStoreLazy.isInitialized()) clipboardStoreLazy.value else null
        getSharedPreferences("typing", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(typingChanged)
        getSharedPreferences(EmojiPreferences.PREFS_NAME, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(emojiPrefsChanged)
        applicationContext.getSharedPreferences(SensoryPreferences.PREFS_NAME, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(sensoryPrefsChanged)
        runCatching { clipboardManager?.removePrimaryClipChangedListener(primaryClipListener) }
        clipboardManager = null
        contentResolver.unregisterContentObserver(dictionaryChanged)
        words.shutdownNow()
        view?.cancelGestures()
        view?.destroy()
        view = null
        engine.surface = null
        capture.close()
        if (keySoundEngineLazy.isInitialized()) keySoundEngineLazy.value.release()
        textRewriteController.onEditorChanged()
        textRewriteController.setOnStateChanged {}
        gifCache.clearMemory()
        kitchenClient.clearMemory()
        val dir = cacheDir
        Thread({
            clipboardToFlush?.flushBlocking(250L)
            GifCache.purgeShareFiles(dir)
        }, "Hex destroy cleanup").apply { isDaemon = true }.start()
        AndroidApiKeyStore.invalidateCachedPlaintext()
        AndroidGifSecretStore.invalidateCachedPlaintext()
        super.onDestroy()
    }

    internal companion object {
        private const val PENDING_DICTATION_TTL_MS = 60_000L

        internal fun navBarAppearanceFlags(lightGlyphs: Boolean): Int =
            if (lightGlyphs) 0 else WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS

        internal fun applyNavigationBarAppearance(
            controller: WindowInsetsController?,
            lightGlyphs: Boolean,
        ): Boolean {
            val c = controller ?: return false
            c.setSystemBarsAppearance(
                navBarAppearanceFlags(lightGlyphs),
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
            return true
        }

        internal fun resolvePrewarmModelOrNull(
            selected: SpeechModel?,
            whisperSmallInstalled: Boolean?,
            orukeetInstalled: Boolean?,
            cohereNanoInstalled: Boolean?,
        ): SpeechModel? {
            if (whisperSmallInstalled == null || orukeetInstalled == null || cohereNanoInstalled == null) {
                return null
            }
            return SpeechModelRouter.defaultSelected(
                selected,
                whisperSmallInstalled,
                orukeetInstalled,
                cohereNanoInstalled,
            )
        }
    }
}
