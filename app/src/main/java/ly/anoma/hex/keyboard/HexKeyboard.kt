package ly.anoma.hex.keyboard

import android.Manifest
import android.app.ActivityManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.MessageQueue
import android.provider.UserDictionary
import android.view.View
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.util.concurrent.Executors
import ly.anoma.hex.R
import ly.anoma.hex.media.GifCache
import ly.anoma.hex.speech.AndroidApiKeyStore
import ly.anoma.hex.speech.LearningConsolidator
import ly.anoma.hex.speech.LocalSpeech
import ly.anoma.hex.speech.MicCapture
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.RewriteResult
import ly.anoma.hex.speech.SpeechModel
import ly.anoma.hex.speech.SpeechOptions
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.speech.Spoken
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
    @Volatile internal var loadedEmojiLexicon: EmojiLexicon? = null
        private set
    @Volatile private var emojiPredictor: EmojiPredictor? = null
    private var prewarmScheduled = false
    private var editorActive = false
    private val prewarmIdleHandler = MessageQueue.IdleHandler {
        prewarmScheduled = false
        if (isInputViewShown) prewarmSpeech()
        false
    }
    private val dictionaryChanged = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = engine.personalWordsChanged()
    }
    internal val engine by lazy {
        KeyboardEngine(
            target = InputConnectionTarget(this),
            feedback = feedback,
            layoutLanguage = { layoutLanguage },
            loadDecoder = { SpatialDecoder(TypingModel.asset(assets, it)) },
            readPersonal = { PersonalWords.read(contentResolver, it) },
            background = words,
            main = Handler(Looper.getMainLooper()),
            learned = learned,
            emojiPredictor = { emojiPredictor },
        )
    }
    private val typingChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == TypingPreferences.SUGGEST_SWEAR_WORDS) engine.swearWordsChanged()
        if (key == TypingPreferences.LEARNED_CLEARED_AT) words.execute { learned.clear() }
        if (key in ThemeSettings.KEYS) view?.post { refreshTheme() }
    }
    internal val previewAllowed get() = !engine.secure

    override fun onCreate() {
        setTheme(R.style.HexIme)
        super.onCreate()
        GifCache.purgeShareFiles(cacheDir)
        getSharedPreferences("typing", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(typingChanged)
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
        )
        words.execute {
            runCatching { TypingModel.asset(assets, layoutLanguage.layoutCode) }
            runCatching {
                val lexicon = assets.open("emoji/emoji_kw.tsv").use(EmojiLexicon::load)
                loadedEmojiLexicon = lexicon
                val store = EmojiFrequencyStore(File(noBackupFilesDir, "emoji_freq.tsv"))
                emojiPredictor = EmojiPredictor(lexicon, store)
            }
        }
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View = KeyboardView(this, this).also {
        view = it
        engine.surface = it
        chrome(it.look)
    }

    internal fun updateChrome(look: KeyboardLook) = chrome(look)

    /** The navigation bar under the keys follows the theme, so a picture or a flat colour runs to the screen's edge. */
    private fun chrome(look: KeyboardLook) {
        val w = window?.window ?: return
        w.navigationBarColor = look.navigationBar
        w.insetsController?.setSystemBarsAppearance(
            if (look.lightGlyphs) 0 else WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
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
        shown.destroy()
        setInputView(onCreateInputView())
        engine.configureTyping(keepWord = true)
        view?.status(capture.phase, idleHint())
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorActive = true
        nextEnglish = null
        capture.cancel() // Even a different field in the same app must not receive an old result.
        engine.startInput(attribute)
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        editorActive = true
        refreshTheme()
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
        val model = preferences.effectiveSpeechModel(applicationContext)
        if (model != SpeechModel.Orukeet && model != SpeechModel.CohereNano) return true
        val am = getSystemService(ActivityManager::class.java) ?: return false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val minAvail = if (model == SpeechModel.Orukeet) {
            ORUKEET_PREWARM_MIN_AVAIL_BYTES
        } else {
            COHERE_NANO_PREWARM_MIN_AVAIL_BYTES
        }
        return !info.lowMemory && info.availMem >= minAvail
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
        dictating = preferences.options(
            nextEnglish = nextEnglish,
            allowCloudRewrite = ctx.allowCloudRewrite,
            editorContext = ctx.editorContext,
            localBeforeCursor = ctx.localBeforeCursor,
            fieldHint = ctx.fieldHint,
            fieldLabel = ctx.fieldLabel,
            aliases = learned.asrAliasMap(),
            learnedTerms = learned.asrCanonicalTerms(),
            styleProfile = learned.styleProfile(),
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

    private fun commitSpeech(result: RewriteResult) {
        if (currentInputConnection == null || engine.secure || !isInputViewShown) return
        val text = result.text ?: return
        val options = dictating
        engine.insertDictation(
            text = text,
            language = if (options?.translate == true) "en" else options?.spoken?.code,
            aiUsedContext = result.aiUsedContext,
            rawAsr = result.rawAsr,
            asrModelId = result.asrModel?.id,
        )
        view?.dictationDone()
        result.fallbackReason.toNoticeString(this)?.let { view?.showNotice(it) }
    }

    private fun leaveEditor() {
        if (!editorActive) return
        editorActive = false
        cancelPrewarmIdle()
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

    override fun onWindowHidden() {
        leaveEditor()
        gifCache.clearMemory()
        GifCache.purgeShareFiles(cacheDir)
        super.onWindowHidden()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            capture.trimMemory()
            gifCache.clearMemory()
            KeyboardLook.clearBitmapCache()
            AndroidApiKeyStore.invalidateCachedPlaintext()
        }
    }

    override fun onDestroy() {
        cancelPrewarmIdle()
        learned.flushAsync()
        getSharedPreferences("typing", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(typingChanged)
        contentResolver.unregisterContentObserver(dictionaryChanged)
        words.shutdownNow()
        view?.cancelGestures()
        view?.destroy()
        view = null
        engine.surface = null
        capture.close()
        gifCache.clearMemory()
        GifCache.purgeShareFiles(cacheDir)
        AndroidApiKeyStore.invalidateCachedPlaintext()
        super.onDestroy()
    }

    private companion object {
        const val ORUKEET_PREWARM_MIN_AVAIL_BYTES = 1_536L * 1024 * 1024
        const val COHERE_NANO_PREWARM_MIN_AVAIL_BYTES = 1_000L * 1024 * 1024
    }
}
