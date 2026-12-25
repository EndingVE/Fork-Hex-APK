package ly.anoma.hex

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.emoji.EmojiPreferences
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.keyboard.ThemeImage
import ly.anoma.hex.keyboard.ThemePalette
import ly.anoma.hex.keyboard.ThemeSettings
import ly.anoma.hex.media.GifPreferences
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.speech.DictationLanguage
import ly.anoma.hex.speech.ModelStore
import ly.anoma.hex.speech.SpeechModel
import ly.anoma.hex.speech.SpeechModelRouter
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingPreferences

internal const val DRAFT_DEBOUNCE_MS = 300L
internal const val DRAG_THROTTLE_MS = 90L

internal class DraftFlushFlag(var dirty: Boolean = false)

internal enum class Page(@StringRes val titleRes: Int) {
    Home(R.string.page_home),
    Dictation(R.string.page_dictation),
    Keyboard(R.string.page_keyboard),
    Privacy(R.string.page_privacy),
    Experiments(R.string.page_experiments),
    Language(R.string.page_language),
    Layout(R.string.page_layout),
    Models(R.string.page_models),
    Theme(R.string.page_theme),
    Emojis(R.string.page_emojis),
    Sensory(R.string.page_sensory),
    Learning(R.string.page_learning),
    AiStructuring(R.string.page_ai_structuring),
    AiPresets(R.string.page_ai_presets),
    Policy(R.string.page_policy),
    Licences(R.string.page_licences);

    val parent get() = when (this) {
        Language, Models, AiStructuring, AiPresets -> Dictation
        Layout, Theme, Emojis, Sensory, Learning -> Keyboard
        Policy, Licences -> Privacy
        else -> Home
    }
}

@Composable
internal fun HexSettings(
    setup: Setup,
    speech: SpeechPreferences,
    typing: TypingPreferences,
    modelStates: Map<SpeechModel, ModelStore.State>,
    downloadModel: (SpeechModel) -> Unit,
    cancelDownload: (SpeechModel) -> Unit,
    deleteModel: (SpeechModel) -> Unit,
    phase: SpeechPhase,
    transcript: String,
    notice: String?,
    dictate: () -> Unit,
    cancel: () -> Unit,
    setupPage: (Int) -> Unit,
    systemSettings: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var aiReturnPage by rememberSaveable { mutableStateOf(Page.Dictation) }
    var practice by remember { mutableStateOf("") }
    val context = LocalContext.current

    // The activity and the IME write the same preferences.
    // Segment listeners by store/key so unrelated sections never recompose together.
    var speechRevision by remember { mutableIntStateOf(0) }
    var typingRevision by remember { mutableIntStateOf(0) }
    var themeRevision by remember { mutableIntStateOf(0) }
    var gifRevision by remember { mutableIntStateOf(0) }
    var emojiRevision by remember { mutableIntStateOf(0) }
    var sensoryRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val speechPrefs = context.getSharedPreferences("speech", Context.MODE_PRIVATE)
        val typingPrefs = context.getSharedPreferences("typing", Context.MODE_PRIVATE)
        val gifPrefs = context.applicationContext.getSharedPreferences("gif_prefs", Context.MODE_PRIVATE)
        val emojiPrefsStore = context.getSharedPreferences(EmojiPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val sensoryPrefsStore = context.applicationContext.getSharedPreferences(SensoryPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val speechListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> speechRevision++ }
        val typingListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when {
                key == null -> {
                    themeRevision++
                    typingRevision++
                }
                key in ThemeSettings.KEYS -> themeRevision++
                else -> typingRevision++
            }
        }
        val gifListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> gifRevision++ }
        val emojiListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> emojiRevision++ }
        val sensoryListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> sensoryRevision++ }
        speechPrefs.registerOnSharedPreferenceChangeListener(speechListener)
        typingPrefs.registerOnSharedPreferenceChangeListener(typingListener)
        gifPrefs.registerOnSharedPreferenceChangeListener(gifListener)
        emojiPrefsStore.registerOnSharedPreferenceChangeListener(emojiListener)
        sensoryPrefsStore.registerOnSharedPreferenceChangeListener(sensoryListener)
        onDispose {
            speechPrefs.unregisterOnSharedPreferenceChangeListener(speechListener)
            typingPrefs.unregisterOnSharedPreferenceChangeListener(typingListener)
            gifPrefs.unregisterOnSharedPreferenceChangeListener(gifListener)
            emojiPrefsStore.unregisterOnSharedPreferenceChangeListener(emojiListener)
            sensoryPrefsStore.unregisterOnSharedPreferenceChangeListener(sensoryListener)
        }
    }

    val automatic = remember(speechRevision, typingRevision, LocalConfiguration.current) { speech.spoken }
    val activeModel = remember(speechRevision, modelStates) {
        SpeechModelRouter.defaultSelected(
            speech.speechModel,
            modelStates[SpeechModel.WhisperSmall] == ModelStore.State.Ready,
            modelStates[SpeechModel.Orukeet] == ModelStore.State.Ready,
            modelStates[SpeechModel.CohereNano] == ModelStore.State.Ready,
        )
    }
    var confirmDeleteModel by remember(page) { mutableStateOf<SpeechModel?>(null) }
    val selectedLanguage = remember(speechRevision) { speech.language }
    val bilingualDictation = remember(speechRevision) { speech.bilingualDictation }
    val vadAutoStopSec = remember(speechRevision) { speech.vadAutoStopSec }
    val selectedLayout = remember(typingRevision) { typing.layout }
    val translate = remember(speechRevision) { speech.translation }
    val lowercase = remember(speechRevision) { speech.lowercase }
    val endWithPeriod = remember(speechRevision) { speech.endWithPeriod }
    val formatLists = remember(speechRevision) { speech.formatLists }
    val spokenPunctuation = remember(speechRevision) { speech.spokenPunctuation }
    val customVocabulary = remember(speechRevision) { speech.customVocabulary }

    var vocabularyDraft by remember { mutableStateOf(speech.vocabularyTerms.joinToString("\n")) }
    val vocabularyFlush = remember { DraftFlushFlag() }
    val latestVocabularyDraft by rememberUpdatedState(vocabularyDraft)
    fun flushVocabularyDraft() {
        if (vocabularyFlush.dirty) {
            speech.vocabularyTerms = latestVocabularyDraft.split('\n')
            vocabularyFlush.dirty = false
        }
    }
    LaunchedEffect(vocabularyDraft) {
        if (!vocabularyFlush.dirty) return@LaunchedEffect
        delay(DRAFT_DEBOUNCE_MS)
        flushVocabularyDraft()
    }

    val aiRewrite = remember(speechRevision) { speech.aiRewrite }
    val aiShareEditorContext = remember(speechRevision) { speech.aiShareEditorContext }
    val aiPreviewMode = remember(speechRevision) { speech.aiPreviewMode }
    val aiPreset = remember(speechRevision) { speech.aiPreset }
    val aiModel = remember(speechRevision) { speech.aiModel }
    val aiCachedModels = remember(speechRevision) { speech.aiCachedModels }
    val aiConsolidation = remember(speechRevision) { speech.aiConsolidation }
    val hasAiKey = remember(speechRevision) { speech.hasApiKey() }
    val aiKeyPreview = remember(speechRevision) { speech.apiKeyPreview() }
    var aiKeyDraft by remember { mutableStateOf("") }
    var aiCustomModelDraft by remember { mutableStateOf("") }
    var aiInstructionsDraft by remember { mutableStateOf(speech.aiInstructions) }
    val aiInstructionsFlush = remember { DraftFlushFlag() }
    val latestAiInstructionsDraft by rememberUpdatedState(aiInstructionsDraft)
    fun flushAiInstructionsDraft() {
        if (aiInstructionsFlush.dirty) {
            speech.aiInstructions = latestAiInstructionsDraft
            aiInstructionsFlush.dirty = false
        }
    }
    LaunchedEffect(aiInstructionsDraft) {
        if (!aiInstructionsFlush.dirty) return@LaunchedEffect
        delay(DRAFT_DEBOUNCE_MS)
        flushAiInstructionsDraft()
    }
    DisposableEffect(Unit) {
        onDispose {
            flushVocabularyDraft()
            flushAiInstructionsDraft()
        }
    }
    var aiTesting by remember { mutableStateOf(false) }
    var aiTestStatus by remember { mutableStateOf<String?>(null) }

    val autoCapitalize = remember(typingRevision) { typing.autoCapitalize }
    val autocorrect = remember(typingRevision) { typing.autocorrect }
    val swearWords = remember(typingRevision) { typing.suggestSwearWords }
    val spatial = remember(typingRevision) { typing.spatial }
    val glideTyping = remember(typingRevision) { typing.glideTyping }
    val learnFromTyping = remember(typingRevision) { typing.learnFromTyping }
    val secondaryLanguage = remember(typingRevision) { typing.secondaryLanguage }
    val autoExpandSnippets = remember(typingRevision) { typing.autoExpandSnippets }
    val showKeyHints = remember(typingRevision) { typing.showKeyHints }
    val popups = remember(typingRevision) { typing.popups }
    val haptics = remember(typingRevision) { typing.haptics }

    val quickModel = remember { LearnedModel.shared(context) }
    var quickLoaded by remember { mutableStateOf(false) }
    var quickOpen by rememberSaveable { mutableStateOf(false) }
    var quickEntries by remember { mutableStateOf(emptyList<LearnedModel.QuickData>()) }
    val defaultQuickLabel = stringResource(R.string.keyboard_quick_data_preset_id)
    var quickLabel by rememberSaveable { mutableStateOf(defaultQuickLabel) }
    var quickValue by rememberSaveable { mutableStateOf("") }

    val gifPreferences = remember(context) { GifPreferences(context) }
    val emojiPrefs = remember(context) { EmojiPreferences(context) }
    val sensoryPrefs = remember(context) { SensoryPreferences(context) }
    val emojiPack = remember(emojiRevision) { emojiPrefs.selectedPack }
    val emojiCols = remember(emojiRevision) { emojiPrefs.gridColumns }
    val emojiSizeSp = remember(emojiRevision) { emojiPrefs.emojiSizeSp }
    val emojiKitchen = remember(emojiRevision) { emojiPrefs.kitchenEnabled }
    val hapticIntensity = remember(sensoryRevision) { sensoryPrefs.hapticIntensity }
    val soundProfile = remember(sensoryRevision) { sensoryPrefs.soundProfile }
    val soundVolume = remember(sensoryRevision) { sensoryPrefs.soundVolume }
    val liquidGlassEnabled = remember(sensoryRevision) { sensoryPrefs.liquidGlassEnabled }
    val keySpringEnabled = remember(sensoryRevision) { sensoryPrefs.keySpringEnabled }
    val keyFont = remember(sensoryRevision) { sensoryPrefs.keyFont }
    val numberRowEnabled = remember(sensoryRevision) { sensoryPrefs.numberRowEnabled }
    val oneHandedMode = remember(sensoryRevision) { sensoryPrefs.oneHandedMode }

    var gifOpen by rememberSaveable { mutableStateOf(false) }
    val hasCustomKlipyKey = remember(gifRevision) { gifPreferences.hasCustomKlipyKey() }
    val hasCustomGiphyKey = remember(gifRevision) { gifPreferences.hasCustomGiphyKey() }
    val hasEffectiveKlipyKey = remember(hasCustomKlipyKey) {
        hasCustomKlipyKey || BuildConfig.KLIPY_API_KEY.isNotBlank()
    }
    val hasEffectiveGiphyKey = remember(hasCustomGiphyKey) {
        hasCustomGiphyKey || BuildConfig.GIPHY_API_KEY.isNotBlank()
    }
    var klipyKeyDraft by remember { mutableStateOf("") }
    var giphyKeyDraft by remember { mutableStateOf("") }

    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { quickModel.loadSync() }
        quickEntries = quickModel.quickData()
        quickLoaded = true
    }

    val darkSystemTheme = isSystemInDarkTheme()
    val themeChoice = remember(themeRevision) { typing.theme.theme }
    val themeOpacity = remember(themeRevision) { typing.theme.opacity }
    val themeImage = remember(themeRevision) { typing.theme.image }
    val highContrast = remember(themeRevision) { typing.theme.highContrast }
    val keyboardHeight = remember(themeRevision) { typing.theme.height }
    val blurRadiusDp = remember(themeRevision) { typing.theme.blurRadiusDp }
    val accentColor = remember(themeRevision, darkSystemTheme) {
        Color(resolveThemePalette(context, typing.theme, darkSystemTheme)?.accent ?: ThemePalette.ACCENT)
    }
    var pictureFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // The system's photo picker: it needs no permission, and hands over only the picture that was chosen.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) { ThemeImage.import(context, uri, typing.theme) }
                pictureFailed = !saved
                if (saved) typing.theme.theme = KeyboardTheme.Transparent
            }
        }
    }

    fun backTarget(): Page = if (page == Page.AiStructuring) aiReturnPage else page.parent
    fun open(next: Page) {
        if (phase != SpeechPhase.Idle) cancel()
        if (next == Page.AiStructuring && (page == Page.Keyboard || page == Page.Dictation)) {
            aiReturnPage = page
        }
        page = next
    }
    BackHandler(page != Page.Home) { open(backTarget()) }

    Box(
        Modifier.fillMaxSize().background(colorResource(R.color.page)).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        key(page) {
            Column(
                Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column {
                    Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (page == Page.Home) {
                            Image(
                                painterResource(R.drawable.hex_mark),
                                null,
                                Modifier.size(27.dp),
                                colorFilter = ColorFilter.tint(colorResource(R.color.ink)),
                            )
                        } else {
                            Box(
                                Modifier.size(48.dp).clickable(role = Role.Button) { open(backTarget()) },
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Image(
                                    painterResource(R.drawable.ic_back),
                                    stringResource(R.string.common_back),
                                    Modifier.size(24.dp),
                                    colorFilter = ColorFilter.tint(colorResource(R.color.ink)),
                                )
                            }
                        }
                        if (page == Page.Home) Spacer(Modifier.width(10.dp))
                        Label(
                            stringResource(page.titleRes),
                            modifier = Modifier.semantics { heading() },
                            size = 26,
                            weight = FontWeight.SemiBold,
                        )
                    }
                    if (page == Page.Home) {
                        val steps = listOf(setup.mic, setup.chosen).count { !it }
                        val status = when (steps) {
                            0 -> stringResource(R.string.common_ready)
                            1 -> stringResource(R.string.home_setup_pending_one, steps)
                            else -> stringResource(R.string.home_setup_pending_other, steps)
                        }
                        Row(
                            (if (steps > 0) Modifier.clickable(role = Role.Button) { setupPage(1) } else Modifier)
                                .heightIn(min = if (steps > 0) 48.dp else 26.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (steps == 0) {
                                Image(
                                    painterResource(R.drawable.ic_check),
                                    null,
                                    Modifier.size(16.dp),
                                    colorFilter = ColorFilter.tint(colorResource(R.color.quiet)),
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                            Label(status, muted = true, size = 14)
                            if (steps > 0) Label("  ›", modifier = Modifier.clearAndSetSemantics {}, muted = true)
                        }
                    }
                }
                when (page) {
                    Page.Home -> SettingsHomePage(
                        phase = phase,
                        transcript = transcript,
                        notice = notice,
                        dictate = dictate,
                        cancel = cancel,
                        open = ::open,
                        setupPage = setupPage,
                        systemSettings = systemSettings,
                    )
                    Page.Dictation -> DictationPage(
                        speech = speech,
                        automatic = automatic,
                        activeModel = activeModel,
                        modelStates = modelStates,
                        selectedLanguage = selectedLanguage,
                        bilingualDictation = bilingualDictation,
                        vadAutoStopSec = vadAutoStopSec,
                        translate = translate,
                        lowercase = lowercase,
                        endWithPeriod = endWithPeriod,
                        formatLists = formatLists,
                        spokenPunctuation = spokenPunctuation,
                        customVocabulary = customVocabulary,
                        vocabularyDraft = vocabularyDraft,
                        onVocabularyDraftChange = {
                            vocabularyFlush.dirty = true
                            vocabularyDraft = it
                        },
                        flushVocabularyDraft = ::flushVocabularyDraft,
                        aiRewrite = aiRewrite,
                        aiPreset = aiPreset,
                        aiModel = aiModel,
                        hasAiKey = hasAiKey,
                        open = ::open,
                    )
                    Page.Keyboard -> KeyboardPage(
                        context = context,
                        page = page,
                        speech = speech,
                        typing = typing,
                        sensoryPrefs = sensoryPrefs,
                        automatic = automatic,
                        selectedLayout = selectedLayout,
                        secondaryLanguage = secondaryLanguage,
                        autoExpandSnippets = autoExpandSnippets,
                        showKeyHints = showKeyHints,
                        hasAiKey = hasAiKey,
                        themeChoice = themeChoice,
                        themeRevision = themeRevision,
                        keyboardHeight = keyboardHeight,
                        accentColor = accentColor,
                        emojiPack = emojiPack,
                        emojiCols = emojiCols,
                        emojiSizeSp = emojiSizeSp,
                        hapticIntensity = hapticIntensity,
                        soundProfile = soundProfile,
                        keyFont = keyFont,
                        numberRowEnabled = numberRowEnabled,
                        oneHandedMode = oneHandedMode,
                        autoCapitalize = autoCapitalize,
                        autocorrect = autocorrect,
                        glideTyping = glideTyping,
                        learnFromTyping = learnFromTyping,
                        swearWords = swearWords,
                        popups = popups,
                        haptics = haptics,
                        quickModel = quickModel,
                        quickLoaded = quickLoaded,
                        quickOpen = quickOpen,
                        onQuickOpenToggle = { quickOpen = !quickOpen },
                        quickEntries = quickEntries,
                        onQuickEntriesChange = { quickEntries = it },
                        quickLabel = quickLabel,
                        onQuickLabelChange = { quickLabel = it },
                        quickValue = quickValue,
                        onQuickValueChange = { quickValue = it },
                        speechRevision = speechRevision,
                        typingRevision = typingRevision,
                        gifPreferences = gifPreferences,
                        gifOpen = gifOpen,
                        onGifOpenToggle = { gifOpen = !gifOpen },
                        hasCustomKlipyKey = hasCustomKlipyKey,
                        hasCustomGiphyKey = hasCustomGiphyKey,
                        hasEffectiveKlipyKey = hasEffectiveKlipyKey,
                        hasEffectiveGiphyKey = hasEffectiveGiphyKey,
                        klipyKeyDraft = klipyKeyDraft,
                        onKlipyKeyDraftChange = { klipyKeyDraft = it },
                        giphyKeyDraft = giphyKeyDraft,
                        onGiphyKeyDraftChange = { giphyKeyDraft = it },
                        practice = practice,
                        onPracticeChange = { practice = it },
                        open = ::open,
                    )
                    Page.Privacy -> PrivacyPage(
                        aiRewrite = aiRewrite,
                        hasAiKey = hasAiKey,
                        aiShareEditorContext = aiShareEditorContext,
                        open = ::open,
                    )
                    Page.Experiments -> ExperimentsPage(
                        typing = typing,
                        autocorrect = autocorrect,
                        spatial = spatial,
                    )
                    Page.Theme -> ThemePage(
                        context = context,
                        typing = typing,
                        themeChoice = themeChoice,
                        themeOpacity = themeOpacity,
                        themeImage = themeImage,
                        highContrast = highContrast,
                        blurRadiusDp = blurRadiusDp,
                        darkSystemTheme = darkSystemTheme,
                        themeRevision = themeRevision,
                        keyFont = keyFont,
                        numberRowEnabled = numberRowEnabled,
                        pictureFailed = pictureFailed,
                        onPictureFailedChange = { pictureFailed = it },
                        picker = picker,
                    )
                    Page.Models -> DictationModelsPage(
                        speech = speech,
                        activeModel = activeModel,
                        modelStates = modelStates,
                        confirmDeleteModel = confirmDeleteModel,
                        onConfirmDeleteModelChange = { confirmDeleteModel = it },
                        downloadModel = downloadModel,
                        cancelDownload = cancelDownload,
                        deleteModel = deleteModel,
                    )
                    Page.Emojis -> EmojisPage(
                        emojiPrefs = emojiPrefs,
                        selectedPack = emojiPack,
                        gridColumns = emojiCols,
                        emojiSizeSp = emojiSizeSp,
                        kitchenEnabled = emojiKitchen,
                        accentColor = accentColor,
                    )
                    Page.Sensory -> SensoryPage(
                        sensoryPrefs = sensoryPrefs,
                        typing = typing,
                        hapticsEnabled = haptics,
                        hapticIntensity = hapticIntensity,
                        soundProfile = soundProfile,
                        soundVolume = soundVolume,
                        liquidGlassEnabled = liquidGlassEnabled,
                        keySpringEnabled = keySpringEnabled,
                        keyFont = keyFont,
                        numberRowEnabled = numberRowEnabled,
                        oneHandedMode = oneHandedMode,
                    )
                    Page.Learning -> LearningPage(
                        learned = quickModel,
                        speech = speech,
                        typing = typing,
                        learnFromTyping = learnFromTyping,
                        aiConsolidation = aiConsolidation,
                        hasAiKey = hasAiKey,
                    )
                    Page.AiStructuring -> AiStructuringPage(
                        context = context,
                        speech = speech,
                        aiRewrite = aiRewrite,
                        aiShareEditorContext = aiShareEditorContext,
                        aiPreviewMode = aiPreviewMode,
                        aiPreset = aiPreset,
                        aiModel = aiModel,
                        aiCachedModels = aiCachedModels,
                        hasAiKey = hasAiKey,
                        aiKeyPreview = aiKeyPreview,
                        aiKeyDraft = aiKeyDraft,
                        onAiKeyDraftChange = { aiKeyDraft = it },
                        aiCustomModelDraft = aiCustomModelDraft,
                        onAiCustomModelDraftChange = { aiCustomModelDraft = it },
                        aiInstructionsDraft = aiInstructionsDraft,
                        onAiInstructionsDraftChange = {
                            aiInstructionsFlush.dirty = true
                            aiInstructionsDraft = it
                        },
                        flushAiInstructionsDraft = ::flushAiInstructionsDraft,
                        aiTesting = aiTesting,
                        onAiTestingChange = { aiTesting = it },
                        aiTestStatus = aiTestStatus,
                        onAiTestStatusChange = { aiTestStatus = it },
                    )
                    Page.AiPresets -> AiPresetsPage(
                        speech = speech,
                        aiPreset = aiPreset,
                        onDone = { open(Page.Dictation) },
                    )
                    Page.Language -> ChoiceListPage(
                        choices = (listOf(null) + DictationLanguage.entries).map { lang ->
                            Triple(lang?.label, lang == selectedLanguage) { speech.language = lang }
                        },
                        automaticDetail = stringResource(R.string.dictation_language_automatic_detail),
                        onPicked = { open(page.parent) },
                    )
                    Page.Layout -> ChoiceListPage(
                        choices = (listOf(null) + Spoken.entries).map { layout ->
                            Triple(layout?.label, layout == selectedLayout) { typing.layout = layout }
                        },
                        automaticDetail = stringResource(R.string.dictation_layout_automatic_detail),
                        onPicked = { open(page.parent) },
                    )
                    Page.Policy -> AssetTextPage(context = context, asset = "privacy-policy.txt")
                    Page.Licences -> AssetTextPage(context = context, asset = "licenses/credits.txt")
                }
            }
        }
    }
}

@Composable
private fun SettingsHomePage(
    phase: SpeechPhase,
    transcript: String,
    notice: String?,
    dictate: () -> Unit,
    cancel: () -> Unit,
    open: (Page) -> Unit,
    setupPage: (Int) -> Unit,
    systemSettings: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colorResource(R.color.ink))
            .height(52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.weight(1f).fillMaxHeight().clickable(
                phase != SpeechPhase.Transcribing && phase != SpeechPhase.Structuring,
                role = Role.Button,
            ) { dictate() },
            contentAlignment = Alignment.Center,
        ) {
            Label(
                when (phase) {
                    SpeechPhase.Idle -> stringResource(R.string.home_dictate)
                    SpeechPhase.Transcribing -> stringResource(R.string.home_transcribing)
                    SpeechPhase.Structuring -> stringResource(R.string.home_structuring)
                    else -> stringResource(R.string.home_finish_dictation)
                },
                inverted = true,
                weight = FontWeight.SemiBold,
            )
        }
        if (phase != SpeechPhase.Idle) {
            Box(
                Modifier.fillMaxHeight().width(68.dp).clickable(role = Role.Button) { cancel() },
                contentAlignment = Alignment.Center,
            ) {
                Label(stringResource(R.string.common_cancel), inverted = true, size = 14)
            }
        }
    }
    if (transcript.isNotEmpty()) {
        Card { SelectionContainer { Label(transcript, modifier = Modifier.padding(16.dp), lines = Int.MAX_VALUE) } }
    }
    if (notice != null) Label(notice, muted = true, size = 14)
    Card {
        listOf(Page.Dictation, Page.Keyboard, Page.Privacy, Page.Experiments).forEachIndexed { i, dest ->
            if (i != 0) Rule()
            Entry(stringResource(dest.titleRes), action = { open(dest) })
        }
    }
    Card {
        Entry(stringResource(R.string.home_keyboard_settings), value = "↗", action = systemSettings)
        Rule()
        Entry(stringResource(R.string.home_run_setup_again), action = { setupPage(0) })
    }
}
