package ly.anoma.hex

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.keyboard.FlatChrome
import ly.anoma.hex.keyboard.HexColor
import ly.anoma.hex.keyboard.KeyStyle
import ly.anoma.hex.keyboard.KeyboardHeight
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.keyboard.ThemeImage
import ly.anoma.hex.keyboard.ThemeOpacity
import ly.anoma.hex.keyboard.ThemePalette
import ly.anoma.hex.keyboard.ThemeSettings
import ly.anoma.hex.keyboard.contrast
import ly.anoma.hex.emoji.EmojiPreferences
import ly.anoma.hex.media.GifPreferences
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.sensory.SoundProfile
import ly.anoma.hex.speech.*
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingPreferences

private const val DRAFT_DEBOUNCE_MS = 300L
private const val DRAG_THROTTLE_MS = 90L

private class DraftFlushFlag(var dirty: Boolean = false)

private enum class Page(val title: String) {
    Home("Hex"), Dictation("Dictation"), Keyboard("Keyboard"), Privacy("Privacy"), Experiments("Experiments"),
    Language("Dictation language"), Layout("Keyboard layout"), Models("Speech models"), Theme("Theme"),
    Emojis("Emojis & Packs"), Sensory("Sensory & Layout"),
    Learning("Learning"), AiStructuring("AI structuring"), AiPresets("AI preset"),
    Policy("Privacy policy"), Licences("Open-source licences");
    val parent get() = when (this) {
        Language, Models, AiStructuring, AiPresets -> Dictation
        Layout, Theme, Emojis, Sensory, Learning -> Keyboard
        Policy, Licences -> Privacy
        else -> Home
    }
}

@Composable
internal fun HexSettings(setup: Setup, speech: SpeechPreferences, typing: TypingPreferences,
                         modelStates: Map<SpeechModel, ModelStore.State>,
                         downloadModel: (SpeechModel) -> Unit,
                         cancelDownload: (SpeechModel) -> Unit,
                         deleteModel: (SpeechModel) -> Unit,
                         phase: SpeechPhase, transcript: String,
                         notice: String?, dictate: () -> Unit, cancel: () -> Unit, setupPage: (Int) -> Unit,
                         systemSettings: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.Home) }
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
    val activeModel = remember(speechRevision, modelStates) { speech.effectiveSpeechModel(context) }
    var confirmDeleteModel by remember(page) { mutableStateOf<SpeechModel?>(null) }
    val selectedLanguage = remember(speechRevision) { speech.language }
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
    val popups = remember(typingRevision) { typing.popups }
    val haptics = remember(typingRevision) { typing.haptics }
    val quickModel = remember { LearnedModel.shared(context) }
    var quickLoaded by remember { mutableStateOf(false) }
    var quickOpen by rememberSaveable { mutableStateOf(false) }
    var quickEntries by remember { mutableStateOf(emptyList<LearnedModel.QuickData>()) }
    var quickLabel by rememberSaveable { mutableStateOf("Cédula") }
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
    val customKlipyKey = remember(gifRevision) { gifPreferences.customKlipyKey }
    val customGiphyKey = remember(gifRevision) { gifPreferences.customGiphyKey }
    val effectiveKlipyKey = remember(gifRevision) { gifPreferences.effectiveKlipyKey }
    val effectiveGiphyKey = remember(gifRevision) { gifPreferences.effectiveGiphyKey }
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
        if (uri != null) scope.launch {
            val saved = withContext(Dispatchers.IO) { ThemeImage.import(context, uri, typing.theme) }
            pictureFailed = !saved
            if (saved) typing.theme.theme = KeyboardTheme.Transparent
        }
    }
    fun open(next: Page) { if (phase != SpeechPhase.Idle) cancel(); page = next }
    BackHandler(page != Page.Home) { open(page.parent) }

    Box(Modifier.fillMaxSize().background(colorResource(R.color.page)).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter) {
        key(page) {
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column {
                    Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (page == Page.Home) Image(painterResource(R.drawable.hex_mark), null, Modifier.size(27.dp),
                            colorFilter = ColorFilter.tint(colorResource(R.color.ink)))
                        else Box(Modifier.size(44.dp).clickable(role = Role.Button) { open(page.parent) },
                            contentAlignment = Alignment.CenterStart) {
                            Image(painterResource(R.drawable.ic_back), "Back", Modifier.size(24.dp),
                                colorFilter = ColorFilter.tint(colorResource(R.color.ink)))
                        }
                        if (page == Page.Home) Spacer(Modifier.width(10.dp))
                        Label(page.title, size = 26, weight = FontWeight.SemiBold, mod = Modifier.semantics { heading() })
                    }
                    if (page == Page.Home) {
                        val steps = listOf(setup.mic, setup.chosen).count { !it }
                        val status = if (steps == 0) "Ready" else "Finish setup · $steps " + if (steps == 1) "step" else "steps"
                        Row((if (steps > 0) Modifier.clickable(role = Role.Button) { setupPage(1) } else Modifier)
                            .heightIn(min = if (steps > 0) 44.dp else 26.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (steps == 0) Image(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp),
                                colorFilter = ColorFilter.tint(colorResource(R.color.quiet)))
                            Spacer(Modifier.width(4.dp)); Label(status, muted = true, size = 14)
                            if (steps > 0) Label("  ›", muted = true)
                        }
                    }
                }
                when (page) {
                    Page.Home -> {
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colorResource(R.color.ink))
                            .height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f).fillMaxHeight().clickable(phase != SpeechPhase.Transcribing && phase != SpeechPhase.Structuring, role = Role.Button) { dictate() },
                                contentAlignment = Alignment.Center) {
                                Label(when (phase) {
                                    SpeechPhase.Idle -> "Dictate"
                                    SpeechPhase.Transcribing -> "Transcribing…"
                                    SpeechPhase.Structuring -> "Structuring…"
                                    else -> "Finish dictation"
                                }, inverted = true, weight = FontWeight.SemiBold)
                            }
                            if (phase != SpeechPhase.Idle) Box(Modifier.fillMaxHeight().width(68.dp).clickable(role = Role.Button) { cancel() },
                                contentAlignment = Alignment.Center) { Label("Cancel", inverted = true, size = 14) }
                        }
                        if (transcript.isNotEmpty()) Card { SelectionContainer { Label(transcript, mod = Modifier.padding(16.dp), lines = Int.MAX_VALUE) } }
                        if (notice != null) Label(notice, muted = true, size = 14)
                        Card {
                            listOf(Page.Dictation, Page.Keyboard, Page.Privacy, Page.Experiments).forEachIndexed { i, dest ->
                                if (i != 0) Rule()
                                Entry(dest.title, action = { open(dest) })
                            }
                        }
                        Card {
                            Entry("Keyboard settings", value = "↗", action = systemSettings)
                            Rule(); Entry("Run setup again", action = { setupPage(0) })
                        }
                    }
                    Page.Dictation -> {
                        Card {
                            val aiDetail = when {
                                aiRewrite && hasAiKey -> "${aiPreset.label} · $aiModel"
                                hasAiKey -> "Off · $aiModel"
                                else -> "Structure finished dictations with OpenCode Go"
                            }
                            Entry("AI structuring", aiDetail, if (aiRewrite && hasAiKey) "On  ›" else "›") { open(Page.AiStructuring) }
                            if (aiRewrite && hasAiKey) {
                                Rule(); Entry("AI preset", aiPreset.summary, "${aiPreset.label}  ›") { open(Page.AiPresets) }
                            }
                            Rule(); Entry("Dictation language", if (selectedLanguage == null) automatic.label else null,
                                selectedLanguage?.label ?: "Automatic") { open(Page.Language) }
                            val loadingEntry = modelStates.entries.firstOrNull { it.value is ModelStore.State.Loading }
                            val modelDetail = when (val loading = loadingEntry?.value) {
                                is ModelStore.State.Loading -> "Downloading ${loadingEntry.key.label} · ${loading.percent}%"
                                else -> "${activeModel.label} · ${activeModel.sizeLabel}"
                            }
                            Rule(); Entry("Speech model", modelDetail, "›") { open(Page.Models) }
                        }
                        Card {
                            Toggle(stringResource(R.string.dictation_format_lists), stringResource(R.string.dictation_format_lists_detail),
                                formatLists) { speech.formatLists = it }
                            Rule(); Toggle(stringResource(R.string.dictation_spoken_punctuation), stringResource(R.string.dictation_spoken_punctuation_detail),
                                spokenPunctuation) { speech.spokenPunctuation = it }
                            Rule(); Toggle(stringResource(R.string.dictation_end_with_period), stringResource(R.string.dictation_end_with_period_detail),
                                endWithPeriod) { speech.endWithPeriod = it }
                            Rule(); Toggle(stringResource(R.string.dictation_lowercase), stringResource(R.string.dictation_lowercase_detail),
                                lowercase) { speech.lowercase = it }
                        }
                        Card {
                            Toggle("Translate what I say", "Dictate in Spanish, write in English", translate) { speech.translation = it }
                            Rule(); Toggle(stringResource(R.string.dictation_vocabulary), stringResource(R.string.dictation_vocabulary_detail),
                                customVocabulary) { speech.customVocabulary = it }
                            if (customVocabulary) {
                                DisposableEffect(Unit) {
                                    onDispose { flushVocabularyDraft() }
                                }
                                val ink = colorResource(R.color.ink)
                                BasicTextField(value = vocabularyDraft, onValueChange = {
                                    vocabularyFlush.dirty = true
                                    vocabularyDraft = it
                                }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 14.dp),
                                    textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 16.sp),
                                    cursorBrush = SolidColor(ink), decorationBox = { field ->
                                        Box { if (vocabularyDraft.isEmpty()) Label(stringResource(R.string.dictation_vocabulary_hint), muted = true); field() }
                                    })
                            }
                        }
                    }
                    Page.Keyboard -> {
                        val numberRowSummary = stringResource(R.string.flagship_summary_number_row)
                        Card {
                            Entry("Keyboard layout", if (selectedLayout == null) "Follows dictation · " + automatic.label else null,
                                selectedLayout?.label ?: "Automatic", { open(Page.Layout) })
                            Rule(); Entry("Theme", null, themeChoice.title, { open(Page.Theme) })
                            Rule(); Entry(
                                stringResource(R.string.flagship_entry_emojis_title),
                                formatEmojiSummary(emojiPack, emojiCols, emojiSizeSp),
                            ) { open(Page.Emojis) }
                            Rule(); Entry(
                                stringResource(R.string.flagship_entry_sensory_title),
                                formatSensorySummary(hapticIntensity, soundProfile, keyFont, numberRowEnabled, oneHandedMode, numberRowSummary),
                            ) { open(Page.Sensory) }
                            Rule(); Toggle(stringResource(R.string.settings_auto_capitalisation), stringResource(R.string.settings_auto_capitalisation_detail),
                                autoCapitalize) { typing.autoCapitalize = it }
                            Rule(); Toggle("Autocorrect", "Fix typos when you press space", autocorrect) { typing.autocorrect = it }
                            Rule(); Toggle("Glide typing", "Slide across letters to type", glideTyping) { typing.glideTyping = it }
                            Rule(); Toggle("Learn from typing", "Improve word and email suggestions on this device", learnFromTyping) { typing.learnFromTyping = it }
                            Rule(); Toggle("Suggest swear words", "Slurs are never suggested", swearWords) { typing.suggestSwearWords = it }
                            Rule(); Toggle("Key pop-ups", "Show the letter above your finger", popups) { typing.popups = it }
                            Rule(); Toggle("Haptics", "A light tap when you press a key", haptics) { typing.haptics = it }
                        }
                        Card {
                            Entry("Quick data · Datos rápidos", "Pinned cédula, correo, cuenta or teléfono suggestions",
                                quickEntries.size.toString(), action = { quickOpen = !quickOpen })
                            if (quickOpen) {
                                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (quickEntries.isEmpty()) Label("Nothing pinned yet", size = 13, muted = true)
                                    quickEntries.forEach { item ->
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Label(item.label, size = 13, muted = true)
                                                Label(item.value, size = 14, lines = 1)
                                            }
                                            Label("Delete", size = 13, weight = FontWeight.Medium,
                                                mod = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) {
                                                    quickModel.removeQuickData(item.value)
                                                    quickModel.flushAsync()
                                                    typing.quickDataChangedAt = System.currentTimeMillis()
                                                    quickEntries = quickModel.quickData()
                                                }.padding(horizontal = 8.dp, vertical = 6.dp))
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        for (preset in listOf("Cédula", "Correo", "Cuenta", "Teléfono")) {
                                            val selected = quickLabel == preset
                                            Label(preset, size = 12, inverted = selected, weight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                                mod = Modifier.clip(RoundedCornerShape(8.dp))
                                                    .background(colorResource(if (selected) R.color.ink else R.color.modifier))
                                                    .clickable(role = Role.Button) { quickLabel = preset }
                                                    .padding(horizontal = 8.dp, vertical = 5.dp))
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colorResource(R.color.modifier)).padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        BasicTextField(quickLabel, { quickLabel = it.take(40) }, singleLine = true,
                                            textStyle = TextStyle(color = colorResource(R.color.ink), fontFamily = inter, fontSize = 14.sp),
                                            cursorBrush = SolidColor(colorResource(R.color.ink)), modifier = Modifier.width(92.dp))
                                        Spacer(Modifier.width(10.dp))
                                        BasicTextField(quickValue, { quickValue = it.take(160) }, singleLine = true,
                                            textStyle = TextStyle(color = colorResource(R.color.ink), fontFamily = inter, fontSize = 14.sp),
                                            cursorBrush = SolidColor(colorResource(R.color.ink)), modifier = Modifier.weight(1f))
                                    }
                                    Label("Value", size = 11, muted = true)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        Label("Add", size = 14, inverted = true, weight = FontWeight.Medium,
                                            mod = Modifier.clip(RoundedCornerShape(9.dp)).background(colorResource(R.color.ink))
                                                .clickable(enabled = quickValue.isNotBlank(), role = Role.Button) {
                                                    quickModel.putQuickData(quickLabel, quickValue)
                                                    quickModel.flushAsync()
                                                    typing.quickDataChangedAt = System.currentTimeMillis()
                                                    quickEntries = quickModel.quickData()
                                                    quickValue = ""
                                                }.padding(horizontal = 14.dp, vertical = 7.dp))
                                    }
                                }
                            }
                        }
                        SnippetsExpandableCard(context)
                        ClipboardExpandableCard(context)
                        val learningSummary = remember(page, quickLoaded, speechRevision, typingRevision) {
                            val rules = quickModel.asrAliases().size + quickModel.typingCorrections().size
                            val pending = quickModel.pendingConsolidationCount(speech.lastConsolidatedEventTs)
                            if (rules > 0 || pending > 0) "$rules rules · $pending pending" else "On-device rules & style"
                        }
                        Card {
                            Entry("Learning", learningSummary, "›") { open(Page.Learning) }
                        }
                        val klipyStatus = gifKeyStatus(customKlipyKey, effectiveKlipyKey)
                        val giphyStatus = gifKeyStatus(customGiphyKey, effectiveGiphyKey)
                        Card {
                            Entry(
                                "GIF search (KLIPY / GIPHY)",
                                "KLIPY: $klipyStatus · GIPHY: $giphyStatus",
                                if (gifOpen) "▴" else "▾",
                                action = { gifOpen = !gifOpen },
                            )
                            if (gifOpen) {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    GifProviderKeyEditor(
                                        title = "KLIPY API key",
                                        status = klipyStatus,
                                        hasCustom = customKlipyKey != null,
                                        draft = klipyKeyDraft,
                                        onDraftChange = { klipyKeyDraft = it.replace("\n", "").replace("\r", "") },
                                        placeholder = if (customKlipyKey != null) "Enter new KLIPY key to replace" else "Optional KLIPY API key…",
                                        onSave = {
                                            gifPreferences.customKlipyKey = klipyKeyDraft
                                            klipyKeyDraft = ""
                                        },
                                        onClear = {
                                            gifPreferences.customKlipyKey = null
                                            klipyKeyDraft = ""
                                        },
                                    )
                                    Rule()
                                    GifProviderKeyEditor(
                                        title = "GIPHY API key",
                                        status = giphyStatus,
                                        hasCustom = customGiphyKey != null,
                                        draft = giphyKeyDraft,
                                        onDraftChange = { giphyKeyDraft = it.replace("\n", "").replace("\r", "") },
                                        placeholder = if (customGiphyKey != null) "Enter new GIPHY key to replace" else "Optional GIPHY API key…",
                                        onSave = {
                                            gifPreferences.customGiphyKey = giphyKeyDraft
                                            giphyKeyDraft = ""
                                        },
                                        onClear = {
                                            gifPreferences.customGiphyKey = null
                                            giphyKeyDraft = ""
                                        },
                                    )
                                    Label(
                                        "Thumbnails stay in RAM only and are never saved to disk. GIF search is disabled in password and incognito fields.",
                                        size = 12,
                                        muted = true,
                                        lines = 3,
                                    )
                                }
                            }
                        }
                        ThemePreview(typing.theme, themeRevision, keyboardHeight / 100f)
                        HeightCard(keyboardHeight, accentColor) { typing.theme.height = it }
                        val ink = colorResource(R.color.ink)
                        Card {
                            BasicTextField(value = practice, onValueChange = { practice = it }, maxLines = 4,
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 16.sp),
                                cursorBrush = SolidColor(ink), decorationBox = { field ->
                                    Box { if (practice.isEmpty()) Label("Test keyboard…", muted = true); field() }
                                })
                        }
                    }
                    Page.Privacy -> {
                        Card {
                            Entry(
                                if (aiRewrite && hasAiKey) "Speech stays on this device" else "Voice and typing stay on this device",
                                when {
                                    aiRewrite && hasAiKey && aiShareEditorContext ->
                                        "Audio stays on this device. AI structuring sends dictated text, up to 360 redacted characters before the cursor (cards, tokens, and OTPs removed), and safe field labels to opencode.ai — never app names, passwords, or incognito fields."
                                    aiRewrite && hasAiKey ->
                                        "Audio never leaves your phone. Optional AI structuring sends only dictated text and a generic field category (like chat or email — never app names, surrounding text, passwords, or incognito fields) to opencode.ai."
                                    else -> "Voice audio and typed text are never uploaded"
                                },
                                value = "",
                            )
                            Rule(); Entry("Typing history", "Learned words, emails, ASR aliases, and style profile stay on this device only, never include passwords, and can be turned off or cleared in Keyboard › Learning", value = "")
                            Rule(); Entry(
                                "GIF search",
                                "Requests run on demand only when opening or searching the GIF tab (KLIPY or GIPHY fallback). Thumbnails stay in RAM, temporary share files are purged after use, and GIF search is blocked in passwords, sensitive fields, and incognito mode.",
                                value = "",
                            )
                        }
                        Card {
                            Entry("Privacy policy", action = { open(Page.Policy) })
                            Rule(); Entry("Open-source licences", action = { open(Page.Licences) })
                        }
                    }
                    Page.Experiments -> Card {
                        Toggle("Spatial autocorrect", if (autocorrect) "Use where taps land to fix typos" else "Turn on Autocorrect in Keyboard",
                            spatial, enabled = autocorrect) { typing.spatial = it }
                    }
                    Page.Theme -> {
                        ThemePreview(typing.theme, themeRevision)
                        val carouselState = rememberLazyListState()
                        LaunchedEffect(Unit) {
                            val index = KeyboardTheme.entries.indexOf(themeChoice).coerceAtLeast(0)
                            if (index > 0) carouselState.scrollToItem(index)
                        }
                        LazyRow(
                            state = carouselState,
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(KeyboardTheme.entries, key = { it.id }) { choice ->
                                ThemeCarouselCard(
                                    settings = typing.theme,
                                    choice = choice,
                                    selected = choice == themeChoice,
                                    opacity = themeOpacity,
                                    hasImage = themeImage != null,
                                    imagePath = themeImage,
                                    highContrast = highContrast,
                                    darkTheme = darkSystemTheme,
                                    revision = themeRevision,
                                    onSelect = { typing.theme.theme = choice },
                                )
                            }
                        }
                        if (themeChoice == KeyboardTheme.Classic) {
                            Card {
                                Entry(
                                    "Classic",
                                    "Keys in boxes, light or dark automatically with the system",
                                    value = "",
                                )
                            }
                        }
                        if (themeChoice == KeyboardTheme.Transparent) {
                            Card {
                                Entry("Background image", if (themeImage != null) "Kept in this app only" else "None yet: a neutral background",
                                    "Choose", { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                                if (themeImage != null) {
                                    Rule(); Entry("Remove image", value = "", action = { ThemeImage.remove(context, typing.theme); pictureFailed = false })
                                }
                            }
                            if (pictureFailed) Label("That picture could not be read. Try another.", muted = true, size = 14)
                            Card {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Column { Label("Layer opacity", weight = FontWeight.Medium); Label("How much dark layer covers the picture", size = 13, muted = true) }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ThemeOpacity.LEVELS.forEach { level ->
                                            val on = level == themeOpacity
                                            Box(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                .background(colorResource(if (on) R.color.ink else R.color.modifier))
                                                .selectable(selected = on, role = Role.RadioButton) { typing.theme.opacity = level },
                                                contentAlignment = Alignment.Center) { Label("$level %", size = 14, inverted = on) }
                                        }
                                    }
                                }
                            }
                        }
                        if (themeChoice != KeyboardTheme.Classic) {
                            val customKeyStyle = remember(themeRevision, themeChoice) { typing.theme.keyStyle(themeChoice) }
                            val defaultKeyStyle = remember(themeChoice, themeOpacity, themeImage, darkSystemTheme) {
                                resolveBasePalette(context, typing.theme, themeChoice, themeOpacity, themeImage != null, darkSystemTheme)?.keyStyle
                                    ?: KeyStyle.FlatMinimal
                            }
                            val effectiveKeyStyle = customKeyStyle ?: defaultKeyStyle
                            Card {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Column(Modifier.weight(1f)) {
                                            Label("Key style", weight = FontWeight.Medium)
                                            Label(
                                                if (customKeyStyle == null) "Default · ${defaultKeyStyle.label}" else "Custom · ${customKeyStyle.label}",
                                                size = 13,
                                                muted = true,
                                            )
                                        }
                                        if (customKeyStyle != null) {
                                            Label(
                                                "Reset",
                                                size = 13,
                                                weight = FontWeight.Medium,
                                                mod = Modifier.clip(RoundedCornerShape(8.dp))
                                                    .clickable(role = Role.Button) { typing.theme.setKeyStyle(themeChoice, null) }
                                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        KeyStyle.entries.forEach { option ->
                                            val on = option == effectiveKeyStyle
                                            Box(
                                                Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                    .background(colorResource(if (on) R.color.ink else R.color.modifier))
                                                    .selectable(selected = on, role = Role.RadioButton) {
                                                        typing.theme.setKeyStyle(
                                                            themeChoice,
                                                            if (option == defaultKeyStyle) null else option,
                                                        )
                                                    },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Label(option.label, size = 13, inverted = on, weight = if (on) FontWeight.Medium else FontWeight.Normal)
                                            }
                                        }
                                    }
                                }
                            }
                            if (themeChoice == KeyboardTheme.FrostedGlass || themeChoice == KeyboardTheme.Transparent) {
                                Card {
                                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Column {
                                            Label("Background blur", weight = FontWeight.Medium)
                                            Label("Frost intensity behind translucent surfaces", size = 13, muted = true)
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            ThemeSettings.BLUR_LEVELS.forEach { level ->
                                                val on = level == blurRadiusDp
                                                Box(
                                                    Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                        .background(colorResource(if (on) R.color.ink else R.color.modifier))
                                                        .selectable(selected = on, role = Role.RadioButton) {
                                                            typing.theme.blurRadiusDp = level
                                                        },
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Label(
                                                        if (level == 0) "0 dp" else "$level dp",
                                                        size = 14,
                                                        inverted = on,
                                                        weight = if (on) FontWeight.Medium else FontWeight.Normal,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Card {
                                Toggle("High contrast", "Pure white or black resting letters and icons", highContrast) {
                                    typing.theme.highContrast = it
                                }
                            }
                            ThemeColorCard(typing.theme, themeChoice, themeOpacity, themeImage != null, highContrast, themeRevision, darkSystemTheme)
                            if (effectiveKeyStyle == KeyStyle.FlatMinimal) {
                                Label("Flat keys light the letter you touch instead of showing a pop-up.", muted = true, size = 13, lines = 3)
                            }
                        }
                    }
                    Page.Models -> {
                        val ink = colorResource(R.color.ink)
                        val track = colorResource(R.color.modifier)
                        listOf(SpeechModel.Orukeet, SpeechModel.CohereNano, SpeechModel.WhisperSmall, SpeechModel.WhisperTiny).forEach { candidate ->
                            val state = modelStates[candidate]
                                ?: if (candidate.downloadable) ModelStore.State.Available else ModelStore.State.Ready
                            val isActive = candidate == activeModel
                            val note = when (candidate) {
                                SpeechModel.Orukeet ->
                                    "Highest accuracy & speed · 25 languages · 671 MB (~1.4 GB RAM). Translation & Norwegian fall back to Whisper."
                                SpeechModel.CohereNano ->
                                    "Experimental · 14 languages · 386 MB (~520 MB RAM) · clean dictation. Translation & Norwegian fall back to Whisper."
                                SpeechModel.WhisperSmall ->
                                    "Balanced accuracy · 4 languages + Spanish-to-English translation · 190 MB (~344 MB RAM)."
                                SpeechModel.WhisperTiny ->
                                    "Built-in offline fallback · 32 MB · lowest RAM."
                            }
                            val statusText = when {
                                isActive -> "In use"
                                state is ModelStore.State.Loading -> "${state.percent}%"
                                state == ModelStore.State.Ready -> if (candidate.downloadable) "Ready" else "Bundled"
                                else -> candidate.sizeLabel
                            }
                            Card {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Label(candidate.label, weight = FontWeight.Medium, mod = Modifier.weight(1f))
                                        if (isActive) {
                                            Box(
                                                Modifier.clip(RoundedCornerShape(50)).background(ink)
                                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Label(statusText, size = 12, inverted = true, weight = FontWeight.Medium)
                                            }
                                        } else {
                                            Label(statusText, size = 13, muted = true)
                                        }
                                    }
                                    Label(note, size = 13, muted = true, lines = 4)

                                    when (state) {
                                        ModelStore.State.Available, ModelStore.State.Retry -> {
                                            if (state == ModelStore.State.Retry) {
                                                Label("Download interrupted or low storage.", size = 13, muted = true, lines = 2)
                                            }
                                            ActionButton(
                                                text = if (state == ModelStore.State.Retry) "Retry download" else "Download (${candidate.sizeLabel})",
                                                primary = true,
                                            ) { downloadModel(candidate) }
                                        }
                                        is ModelStore.State.Loading -> {
                                            Box(
                                                Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                                                    .background(track),
                                            ) {
                                                Box(
                                                    Modifier.fillMaxHeight()
                                                        .fillMaxWidth(state.percent.coerceIn(0, 100) / 100f)
                                                        .background(ink),
                                                )
                                            }
                                            ActionButton("Cancel download") { cancelDownload(candidate) }
                                        }
                                        ModelStore.State.Ready -> {
                                            if (confirmDeleteModel == candidate) {
                                                Label("Delete ${candidate.label} (${candidate.sizeLabel})?", weight = FontWeight.Medium)
                                                ConfirmButtons(
                                                    confirmLabel = "Delete",
                                                    onCancel = { confirmDeleteModel = null },
                                                    onConfirm = {
                                                        confirmDeleteModel = null
                                                        scope.launch { withContext(Dispatchers.IO) { deleteModel(candidate) } }
                                                    },
                                                )
                                            } else {
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    ActionButton(
                                                        text = if (isActive) "✓ In use" else "Use",
                                                        modifier = Modifier.weight(1f),
                                                        primary = true,
                                                        enabled = !isActive,
                                                    ) {
                                                        speech.speechModel = candidate
                                                        scope.launch(Dispatchers.IO) {
                                                            if (candidate != SpeechModel.Orukeet) OrukeetEngine.release()
                                                            if (candidate != SpeechModel.CohereNano) CohereEngine.release()
                                                            if (candidate != SpeechModel.WhisperSmall && candidate != SpeechModel.WhisperTiny) Whisper.release()
                                                        }
                                                    }
                                                    if (candidate.downloadable) {
                                                        ActionButton("Delete", modifier = Modifier.weight(1f)) {
                                                            confirmDeleteModel = candidate
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Label(
                            "All speech models run locally on this device. When Orukeet or Cohere Transcribe 2 Nano is selected, Spanish-to-English translation and Norwegian automatically use Whisper.",
                            size = 13,
                            muted = true,
                            lines = 4,
                        )
                    }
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
                    Page.AiStructuring -> {
                        DisposableEffect(Unit) {
                            onDispose { flushAiInstructionsDraft() }
                        }
                        Card {
                            Toggle(
                                "AI structuring",
                                if (hasAiKey) "Structure finished dictations via OpenCode Go" else "Save an OpenCode Go API key below first",
                                on = aiRewrite && hasAiKey,
                                enabled = hasAiKey,
                            ) { enabled ->
                                speech.aiRewrite = enabled
                                if (enabled) OpenCodeGoRewriter.shared(context).resetCircuit()
                            }
                            Rule()
                            Toggle(
                                "Share surrounding text",
                                "Off by default. Sends up to 360 redacted characters before the cursor (cards, tokens, and OTPs removed) and non-sensitive field labels — never app names, passwords, or incognito fields.",
                                on = aiShareEditorContext,
                                enabled = aiRewrite && hasAiKey,
                            ) { speech.aiShareEditorContext = it }
                        }
                        Card {
                            Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 6.dp)) {
                                Label("Preset", weight = FontWeight.Medium)
                                Label("Choose how finished dictations are structured", size = 13, muted = true)
                            }
                            AiPreset.entries.forEachIndexed { i, preset ->
                                if (i != 0) Rule()
                                Entry(preset.label, preset.summary, if (preset == aiPreset) "✓" else "") {
                                    speech.aiPreset = preset
                                }
                            }
                        }
                        Card {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column {
                                    Label("Custom instructions (optional)", weight = FontWeight.Medium)
                                    Label("Max ${AiConfig.MAX_CUSTOM_INSTRUCTIONS} characters", size = 13, muted = true)
                                }
                                InputBox(
                                    value = aiInstructionsDraft,
                                    onValueChange = { input ->
                                        aiInstructionsFlush.dirty = true
                                        aiInstructionsDraft = input.take(AiConfig.MAX_CUSTOM_INSTRUCTIONS)
                                    },
                                    placeholder = "e.g. concise Spanish, direct tone",
                                    maxLines = 3,
                                )
                            }
                        }
                        Card {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column {
                                    Label("OpenCode Go API key", weight = FontWeight.Medium)
                                    Label(if (hasAiKey) "Saved encrypted (${aiKeyPreview ?: "••••"})" else "Stored encrypted on this device", size = 13, muted = true)
                                }
                                InputBox(
                                    value = aiKeyDraft,
                                    onValueChange = { aiKeyDraft = it.replace("\n", "").replace("\r", "") },
                                    placeholder = if (hasAiKey) "Enter new API key to replace" else "Paste API key…",
                                    singleLine = true,
                                    fontSize = 15,
                                    visualTransformation = PasswordVisualTransformation(),
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val canSave = aiKeyDraft.isNotBlank()
                                    val canClear = hasAiKey || aiKeyDraft.isNotEmpty()
                                    ActionButton("Save", modifier = Modifier.weight(1f), primary = true, enabled = canSave) {
                                        speech.saveApiKey(aiKeyDraft)
                                        OpenCodeGoRewriter.shared(context).resetCircuit()
                                        aiKeyDraft = ""
                                        aiTestStatus = null
                                    }
                                    ActionButton("Clear", modifier = Modifier.weight(1f), enabled = canClear) {
                                        speech.saveApiKey(null)
                                        OpenCodeGoRewriter.shared(context).resetCircuit()
                                        aiKeyDraft = ""
                                        aiTestStatus = null
                                    }
                                }
                            }
                        }
                        Card {
                            val models = remember(aiCachedModels, aiModel) {
                                (AiConfig.CURATED_MODELS + aiCachedModels + listOf(aiModel)).distinct()
                            }
                            Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 6.dp)) {
                                Label("Model", weight = FontWeight.Medium)
                                Label("OpenCode Go (/chat/completions)", size = 13, muted = true)
                            }
                            models.forEach { candidate ->
                                Rule()
                                Entry(candidate, null, if (candidate == aiModel) "✓" else "") {
                                    speech.aiModel = candidate
                                }
                            }
                            Rule()
                            Row(
                                Modifier.fillMaxWidth().padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                InputBox(
                                    value = aiCustomModelDraft,
                                    onValueChange = { aiCustomModelDraft = it.replace("\n", "").replace("\r", "") },
                                    placeholder = "Custom model ID…",
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                )
                                val canUse = aiCustomModelDraft.isNotBlank()
                                ActionButton(
                                    text = "Use",
                                    modifier = Modifier,
                                    primary = true,
                                    enabled = canUse,
                                    height = 40.dp,
                                    fontSize = 14,
                                    horizontalPadding = 14.dp,
                                ) {
                                    speech.aiModel = aiCustomModelDraft
                                    aiCustomModelDraft = ""
                                }
                            }
                        }
                        Card {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                val canTest = !aiTesting && (hasAiKey || aiKeyDraft.isNotBlank())
                                ActionButton(
                                    text = if (aiTesting) "Testing…" else "Test connection",
                                    primary = true,
                                    enabled = canTest,
                                ) {
                                    aiTesting = true
                                    aiTestStatus = "Testing…"
                                    val draftSnap = aiKeyDraft.trim()
                                    val modelSnap = aiModel
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            val key = draftSnap.ifEmpty { speech.readApiKey().orEmpty() }
                                            OpenCodeGoRewriter.shared(context).testConnection(key, modelSnap)
                                        }
                                        when (result) {
                                            is OpenCodeGoRewriter.ConnectionTestResult.Ok -> {
                                                speech.aiCachedModels = result.models
                                                aiTestStatus = "Connected · ${result.latencyMs} ms · ${result.model}"
                                            }
                                            is OpenCodeGoRewriter.ConnectionTestResult.Failure -> {
                                                aiTestStatus = result.message
                                            }
                                        }
                                        aiTesting = false
                                    }
                                }
                                aiTestStatus?.let { status ->
                                    Label(status, size = 13, muted = true, lines = 3)
                                }
                            }
                        }
                        Label(
                            if (aiShareEditorContext) {
                                "Sends dictated text, up to 360 redacted characters before the cursor (cards, tokens, and OTPs removed), and non-sensitive field labels to opencode.ai over HTTPS when enabled. App names, audio, passwords, and incognito fields never leave this device."
                            } else {
                                "Only dictated text and a generic field category (like chat or email — never app names, surrounding text, passwords, or sensitive/incognito fields) are sent to opencode.ai over HTTPS when enabled. Audio, passwords, and incognito fields stay on this device."
                            },
                            size = 13,
                            muted = true,
                            lines = 6,
                        )
                    }
                    Page.AiPresets -> Card {
                        AiPreset.entries.forEachIndexed { i, preset ->
                            if (i != 0) Rule()
                            Entry(preset.label, preset.summary, if (preset == aiPreset) "✓" else "") {
                                speech.aiPreset = preset
                                open(Page.Dictation)
                            }
                        }
                    }
                    Page.Language, Page.Layout -> Card {
                        val layout = page == Page.Layout
                        // Layouts and dictation languages are separate lists that happen to match today.
                        val choices: List<Triple<String?, Boolean, () -> Unit>> =
                            if (layout) (listOf(null) + Spoken.entries).map { Triple(it?.label, it == selectedLayout, { typing.layout = it }) }
                            else (listOf(null) + DictationLanguage.entries).map { Triple(it?.label, it == selectedLanguage, { speech.language = it }) }
                        choices.forEachIndexed { i, (label, chosen, pick) ->
                            if (i != 0) Rule()
                            Entry(label ?: "Automatic", if (label != null) null else if (layout) "Follow dictation language" else stringResource(R.string.dictation_language_automatic_detail),
                                if (chosen) "✓" else "", { pick(); open(page.parent) })
                        }
                    }
                    Page.Policy, Page.Licences -> {
                        val asset = if (page == Page.Policy) "privacy-policy.txt" else "licenses/credits.txt"
                        val text by produceState("", asset) {
                            value = withContext(Dispatchers.IO) { context.assets.open(asset).bufferedReader().use { it.readText() } }
                        }
                        SelectionContainer { Label(text.trim(), size = 14, lines = Int.MAX_VALUE) }
                    }
                }
            }
        }
    }
}

@Composable internal fun Label(text: String, size: Int = 16, weight: FontWeight = FontWeight.Normal,
                              muted: Boolean = false, inverted: Boolean = false, lines: Int = 1, mod: Modifier = Modifier) {
    BasicText(text, mod, style = TextStyle(fontFamily = inter, fontWeight = weight, fontSize = size.sp,
        lineHeight = (size + 5).sp, color = colorResource(if (inverted) R.color.page else if (muted) R.color.quiet else R.color.ink)),
        maxLines = lines, overflow = TextOverflow.Ellipsis)
}
private object PreviewBitmaps {
    private val cache = android.util.LruCache<String, android.graphics.Bitmap>(2)
    fun get(path: String): android.graphics.Bitmap? = synchronized(cache) {
        cache.get(path) ?: BitmapFactory.decodeFile(path)?.also { cache.put(path, it) }
    }
}

private fun gifKeyStatus(customKey: String?, effectiveKey: String?): String = when {
    customKey != null -> "Custom key saved"
    effectiveKey != null -> "Built-in"
    else -> "Not configured"
}

private fun resolveMaterialYouPalette(context: Context, darkTheme: Boolean): ThemePalette {
    val fallback = ThemePalette.of(KeyboardTheme.MaterialYou, ThemeOpacity.DEFAULT, false, 0f)!!
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return fallback
    return runCatching {
        fun sys(resId: Int) = context.getColor(resId)
        if (darkTheme) {
            ThemePalette.dynamic(
                background = sys(android.R.color.system_neutral1_900),
                keyFill = sys(android.R.color.system_neutral2_800),
                letter = sys(android.R.color.system_neutral1_100),
                active = sys(android.R.color.system_neutral1_0),
                quiet = sys(android.R.color.system_neutral2_200),
                accent = sys(android.R.color.system_accent1_200),
                panel = sys(android.R.color.system_neutral1_800),
                panelEdge = sys(android.R.color.system_neutral2_700),
                panelInk = sys(android.R.color.system_neutral1_100),
                highlight = 0x33FFFFFF,
                lightGlyphs = true,
                keyStyle = KeyStyle.Pill,
                keyModifier = sys(android.R.color.system_neutral2_700),
                keyPressed = sys(android.R.color.system_neutral1_700),
            )
        } else {
            ThemePalette.dynamic(
                background = sys(android.R.color.system_neutral1_50),
                keyFill = sys(android.R.color.system_neutral1_0),
                letter = sys(android.R.color.system_neutral1_900),
                active = 0xFF000000.toInt(),
                quiet = sys(android.R.color.system_neutral2_700),
                accent = sys(android.R.color.system_accent1_600),
                panel = sys(android.R.color.system_neutral1_100),
                panelEdge = sys(android.R.color.system_neutral2_200),
                panelInk = sys(android.R.color.system_neutral1_900),
                highlight = 0x1F000000,
                lightGlyphs = false,
                keyStyle = KeyStyle.Pill,
                keyModifier = sys(android.R.color.system_neutral2_100),
                keyPressed = sys(android.R.color.system_neutral2_200),
            )
        }
    }.getOrElse { fallback }
}

private fun resolveBasePalette(
    context: Context,
    settings: ThemeSettings,
    theme: KeyboardTheme,
    opacity: Int,
    hasImage: Boolean,
    darkTheme: Boolean,
): ThemePalette? = when (theme) {
    KeyboardTheme.Classic -> null
    KeyboardTheme.MaterialYou -> resolveMaterialYouPalette(context, darkTheme)
    else -> ThemePalette.of(theme, opacity, hasImage, settings.imageLuma)
}

private fun resolvePaletteForTheme(
    context: Context,
    settings: ThemeSettings,
    theme: KeyboardTheme,
    opacity: Int,
    hasImage: Boolean,
    highContrast: Boolean,
    darkTheme: Boolean,
    blurOverride: Int? = null,
): ThemePalette? {
    val base = resolveBasePalette(context, settings, theme, opacity, hasImage, darkTheme) ?: return null
    val pure = if (base.lightGlyphs) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    val letter = if (highContrast) pure else settings.glyphColor(theme) ?: base.letter
    val active = if (highContrast) pure else base.active
    val accent = settings.accentColor(theme) ?: base.accent
    val style = settings.keyStyle(theme) ?: base.keyStyle
    val blur = blurOverride ?: base.blurRadiusDp
    return base.copy(letter = letter, active = active, accent = accent, keyStyle = style, blurRadiusDp = blur)
}

private fun resolveThemePalette(context: Context, settings: ThemeSettings, darkTheme: Boolean): ThemePalette? {
    val theme = settings.theme
    return resolvePaletteForTheme(
        context = context,
        settings = settings,
        theme = theme,
        opacity = settings.opacity,
        hasImage = settings.image != null,
        highContrast = settings.highContrast,
        darkTheme = darkTheme,
        blurOverride = settings.blurRadiusDp,
    )
}

/** The chosen theme in miniature: its background (and picture), key style, blur frost, and pressed key. */
@Composable private fun ThemePreview(settings: ThemeSettings, revision: Int, scale: Float = 1f) {
    val context = LocalContext.current
    val darkTheme = isSystemInDarkTheme()
    val palette = remember(revision, darkTheme) { resolveThemePalette(context, settings, darkTheme) }
    val imagePath = remember(revision) { if (settings.theme == KeyboardTheme.Transparent) settings.image else null }
    val picture by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, imagePath) {
        val path = imagePath
        value = if (path == null) null else withContext(Dispatchers.IO) {
            PreviewBitmaps.get(path)?.asImageBitmap()
        }
    }
    val classicBg = colorResource(R.color.keyboard)
    val classicKey = colorResource(R.color.key)
    val classicPressed = colorResource(R.color.pressed)
    val classicInk = colorResource(R.color.ink)

    val blurDp = palette?.blurRadiusDp ?: 0
    val keyStyle = palette?.keyStyle ?: KeyStyle.SoftKeycap
    val background = if (palette != null) Color(palette.background) else classicBg
    val rest = if (palette != null) Color(palette.letter) else classicInk
    val active = if (palette != null) Color(palette.active) else classicInk
    val accent = if (palette != null) Color(palette.accent) else classicInk
    val lightGlyphs = palette?.lightGlyphs ?: false
    val keyFill = when {
        palette == null -> classicKey
        palette.keyFill != null -> Color(palette.keyFill)
        lightGlyphs -> Color.White.copy(alpha = 0.14f)
        else -> Color.Black.copy(alpha = 0.08f)
    }
    val pressedFill = when {
        palette == null -> classicPressed
        palette.keyPressed != null -> Color(palette.keyPressed)
        lightGlyphs -> Color.White.copy(alpha = 0.24f)
        else -> Color.Black.copy(alpha = 0.16f)
    }
    val glassBorder = Color(palette?.panelEdge ?: if (lightGlyphs) 0x44FFFFFF else 0x26000000)

    Box(Modifier.fillMaxWidth().height((116 * scale).dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF101216))) {
        if (picture != null) {
            Image(
                picture!!,
                null,
                Modifier.matchParentSize().let {
                    if (blurDp > 0) it.blur((blurDp / 2f).coerceAtLeast(1f).dp) else it
                },
                contentScale = ContentScale.Crop,
            )
        } else if (blurDp > 0 && palette != null) {
            Box(
                Modifier.matchParentSize().background(
                    Brush.linearGradient(listOf(Color(0xFF282E3A), Color(0xFF171A21), Color(0xFF222733)))
                )
            )
        }
        Box(Modifier.matchParentSize().background(background))
        if (blurDp > 0 && palette != null) {
            val frostAlpha = (blurDp / 24f).coerceIn(0f, 1f) * 0.10f
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(listOf(Color.White.copy(alpha = frostAlpha), Color.Transparent))
                )
            )
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = (10 * scale).dp),
            verticalArrangement = Arrangement.SpaceEvenly,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val fontSize = (18 * Math.sqrt(scale.toDouble())).sp
            val keyHeight = (36 * scale).dp
            for (row in listOf("Q W E R T Y U", "A S D F G H J")) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (key in row.split(' ')) {
                        val pressed = key == "H"
                        PreviewKeyCap(
                            label = key,
                            pressed = pressed,
                            keyStyle = keyStyle,
                            keyFill = keyFill,
                            pressedFill = pressedFill,
                            glassBorder = glassBorder,
                            restColor = rest,
                            activeColor = active,
                            accentColor = accent,
                            blurDp = blurDp,
                            lightGlyphs = lightGlyphs,
                            fontSize = fontSize,
                            modifier = Modifier.weight(1f).height(keyHeight),
                        )
                    }
                }
            }
        }
    }
}

@Composable private fun PreviewKeyCap(
    label: String,
    pressed: Boolean,
    keyStyle: KeyStyle,
    keyFill: Color,
    pressedFill: Color,
    glassBorder: Color,
    restColor: Color,
    activeColor: Color,
    accentColor: Color,
    blurDp: Int,
    lightGlyphs: Boolean,
    fontSize: androidx.compose.ui.unit.TextUnit,
    modifier: Modifier = Modifier,
) {
    when (keyStyle) {
        KeyStyle.FlatMinimal -> {
            Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                BasicText(label, style = TextStyle(fontFamily = inter, fontSize = fontSize, color = if (pressed) activeColor else restColor))
                Spacer(Modifier.height(2.dp).width(14.dp).background(if (pressed) accentColor else Color.Transparent))
            }
        }
        KeyStyle.SoftKeycap, KeyStyle.Pill -> {
            val shape = if (keyStyle == KeyStyle.Pill) RoundedCornerShape(50) else RoundedCornerShape(8.dp)
            Box(
                modifier.clip(shape).background(if (pressed) pressedFill else keyFill),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(label, style = TextStyle(fontFamily = inter, fontSize = fontSize, color = if (pressed) activeColor else restColor))
                if (pressed) {
                    Spacer(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp)
                            .height(2.dp).width(14.dp).clip(RoundedCornerShape(1.dp)).background(accentColor)
                    )
                }
            }
        }
        KeyStyle.OutlinedGlass -> {
            val shape = RoundedCornerShape(8.dp)
            val frostOverlay = if (blurDp > 0) {
                val strength = (blurDp / 24f).coerceIn(0f, 1f)
                Color.White.copy(alpha = if (lightGlyphs) strength * 0.08f else strength * 0.16f)
            } else {
                Color.Transparent
            }
            Box(
                modifier.clip(shape)
                    .background(if (pressed) pressedFill else keyFill)
                    .background(frostOverlay)
                    .border(1.dp, if (pressed) accentColor else glassBorder, shape),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(label, style = TextStyle(fontFamily = inter, fontSize = fontSize, color = if (pressed) activeColor else restColor))
            }
        }
    }
}

@Composable private fun ThemeCarouselCard(
    settings: ThemeSettings,
    choice: KeyboardTheme,
    selected: Boolean,
    opacity: Int,
    hasImage: Boolean,
    imagePath: String?,
    highContrast: Boolean,
    darkTheme: Boolean,
    revision: Int,
    onSelect: () -> Unit,
) {
    val context = LocalContext.current
    val palette = remember(revision, choice, opacity, hasImage, highContrast, darkTheme) {
        resolvePaletteForTheme(
            context = context,
            settings = settings,
            theme = choice,
            opacity = opacity,
            hasImage = hasImage,
            highContrast = highContrast,
            darkTheme = darkTheme,
            blurOverride = if (choice == settings.theme) settings.blurRadiusDp else null,
        )
    }
    val picture by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, choice, imagePath) {
        val path = if (choice == KeyboardTheme.Transparent) imagePath else null
        value = if (path == null) null else withContext(Dispatchers.IO) {
            PreviewBitmaps.get(path)?.asImageBitmap()
        }
    }
    val keyStyle = palette?.keyStyle ?: KeyStyle.SoftKeycap
    val blurDp = palette?.blurRadiusDp ?: 0
    val lightGlyphs = palette?.lightGlyphs ?: false
    val bgColor = if (palette != null) Color(palette.background) else colorResource(R.color.keyboard)
    val accentColor = if (palette != null) Color(palette.accent) else colorResource(R.color.ink)
    val glyphColor = if (palette != null) Color(palette.letter) else colorResource(R.color.ink)
    val keyFill = when {
        palette == null -> colorResource(R.color.key)
        palette.keyFill != null -> Color(palette.keyFill)
        lightGlyphs -> Color.White.copy(alpha = 0.16f)
        else -> Color.Black.copy(alpha = 0.09f)
    }
    val glassBorder = Color(palette?.panelEdge ?: if (lightGlyphs) 0x44FFFFFF else 0x28000000)
    val cardShape = RoundedCornerShape(14.dp)

    Column(
        Modifier.width(120.dp)
            .clip(cardShape)
            .background(colorResource(R.color.sheet))
            .border(if (selected) 2.dp else 1.dp, colorResource(if (selected) R.color.ink else R.color.rule), cardShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
    ) {
        Box(
            Modifier.fillMaxWidth().padding(6.dp).height(64.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (choice == KeyboardTheme.Transparent && picture == null) Color(0xFF1C1C1E) else bgColor),
        ) {
            if (picture != null) {
                Image(
                    picture!!,
                    null,
                    Modifier.matchParentSize().let {
                        if (blurDp > 0) it.blur((blurDp / 3f).coerceAtLeast(1f).dp) else it
                    },
                    contentScale = ContentScale.Crop,
                )
                Box(Modifier.matchParentSize().background(bgColor))
            } else if (blurDp > 0 && palette != null) {
                val frostAlpha = (blurDp / 24f).coerceIn(0f, 1f) * 0.10f
                Box(
                    Modifier.matchParentSize().background(
                        Brush.verticalGradient(listOf(Color.White.copy(alpha = frostAlpha), Color.Transparent))
                    )
                )
            }
            Column(
                Modifier.fillMaxSize().padding(horizontal = 7.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                for (rowIdx in 0..1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (colIdx in 0..4) {
                            val isAccentKey = rowIdx == 1 && colIdx == 3
                            when (keyStyle) {
                                KeyStyle.FlatMinimal -> {
                                    Box(Modifier.weight(1f).height(14.dp), contentAlignment = Alignment.Center) {
                                        Box(
                                            Modifier.width(9.dp).height(if (isAccentKey) 3.dp else 2.dp)
                                                .clip(RoundedCornerShape(1.dp))
                                                .background(if (isAccentKey) accentColor else glyphColor.copy(alpha = 0.72f))
                                        )
                                    }
                                }
                                KeyStyle.SoftKeycap, KeyStyle.Pill -> {
                                    val shape = if (keyStyle == KeyStyle.Pill) RoundedCornerShape(50) else RoundedCornerShape(3.dp)
                                    Box(
                                        Modifier.weight(1f).height(14.dp).clip(shape)
                                            .background(if (isAccentKey) accentColor.copy(alpha = 0.35f) else keyFill)
                                    )
                                }
                                KeyStyle.OutlinedGlass -> {
                                    val shape = RoundedCornerShape(3.dp)
                                    Box(
                                        Modifier.weight(1f).height(14.dp).clip(shape)
                                            .background(keyFill)
                                            .border(0.75.dp, if (isAccentKey) accentColor else glassBorder, shape)
                                    )
                                }
                            }
                        }
                    }
                }
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .width(34.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(accentColor)
                )
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 9.dp).padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Label(choice.title, size = 12, weight = FontWeight.Medium, lines = 1)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Label(
                    if (choice == KeyboardTheme.Classic) "System" else keyStyle.label,
                    size = 11,
                    muted = true,
                    lines = 1,
                    mod = Modifier.weight(1f),
                )
                if (selected) {
                    Image(
                        painterResource(R.drawable.ic_check),
                        "Selected",
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colorResource(R.color.ink)),
                    )
                }
            }
        }
    }
}

@Composable internal fun ActionButton(
    text: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    primary: Boolean = false,
    enabled: Boolean = true,
    height: Dp = 44.dp,
    fontSize: Int = 15,
    horizontalPadding: Dp = 0.dp,
    onClick: () -> Unit,
) {
    val activePrimary = primary && enabled
    Box(
        modifier.height(height).clip(RoundedCornerShape(10.dp))
            .background(colorResource(if (activePrimary) R.color.ink else R.color.modifier))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .let { if (horizontalPadding > 0.dp) it.padding(horizontal = horizontalPadding) else it },
        contentAlignment = Alignment.Center,
    ) {
        Label(
            text = text,
            size = fontSize,
            inverted = activePrimary,
            muted = !enabled,
            weight = if (primary) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable internal fun ConfirmButtons(
    confirmLabel: String,
    cancelLabel: String = "Cancel",
    enabled: Boolean = true,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton(cancelLabel, modifier = Modifier.weight(1f), enabled = enabled, onClick = onCancel)
        ActionButton(confirmLabel, modifier = Modifier.weight(1f), primary = true, enabled = enabled, onClick = onConfirm)
    }
}

@Composable internal fun InputBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    fontSize: Int = 14,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val ink = colorResource(R.color.ink)
    Box(
        modifier.clip(RoundedCornerShape(10.dp))
            .background(colorResource(R.color.modifier))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (value.isEmpty()) Label(placeholder, size = fontSize.coerceAtMost(14), muted = true)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            maxLines = maxLines,
            visualTransformation = visualTransformation,
            textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = fontSize.sp),
            cursorBrush = SolidColor(ink),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private enum class LearningTab { Aliases, Typing, History }

@Composable private fun LearningPage(
    learned: LearnedModel,
    speech: SpeechPreferences,
    typing: TypingPreferences,
    learnFromTyping: Boolean,
    aiConsolidation: Boolean,
    hasAiKey: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var learningRevision by remember { mutableIntStateOf(0) }
    var styleDraft by remember { mutableStateOf(learned.styleProfile()) }
    var styleSyncedRevision by remember { mutableIntStateOf(-1) }
    val styleFlush = remember { DraftFlushFlag() }
    val latestStyleDraft by rememberUpdatedState(styleDraft)
    var consolidating by remember { mutableStateOf(false) }
    var consolidationStatus by remember { mutableStateOf<String?>(null) }
    var selectedTab by rememberSaveable { mutableStateOf(LearningTab.Aliases) }
    var showAll by remember(selectedTab) { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var clearedNotice by remember { mutableStateOf(false) }

    fun flushStyleDraft() {
        if (styleFlush.dirty) {
            learned.setStyleProfile(latestStyleDraft)
            learned.flushAsync()
            styleFlush.dirty = false
        }
    }

    LaunchedEffect(learned) {
        withContext(Dispatchers.IO) { learned.loadSync() }
        learningRevision++
    }

    DisposableEffect(lifecycleOwner, learned) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    withContext(Dispatchers.IO) { learned.loadSync(force = false) }
                    learningRevision++
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(learningRevision) {
        if (!styleFlush.dirty && styleSyncedRevision != learningRevision) {
            styleSyncedRevision = learningRevision
            val diskStyle = learned.styleProfile()
            if (styleDraft != diskStyle) styleDraft = diskStyle
        }
    }

    LaunchedEffect(styleDraft) {
        if (!styleFlush.dirty) return@LaunchedEffect
        delay(DRAFT_DEBOUNCE_MS)
        flushStyleDraft()
    }

    DisposableEffect(Unit) {
        onDispose { flushStyleDraft() }
    }

    val aliases = remember(learningRevision) { learned.asrAliases() }
    val typingPairs = remember(learningRevision) { learned.typingCorrections() }
    val history = remember(learningRevision) { learned.recentCorrections(limit = 500) }

    Card {
        Toggle(
            "Learn from typing",
            "Improve word, email and correction suggestions on this device",
            learnFromTyping,
        ) { typing.learnFromTyping = it }
        Rule()
        Toggle(
            "AI consolidation",
            if (hasAiKey) "Distill ASR aliases and style from recent corrections" else "Save an OpenCode Go API key in Dictation › AI structuring first",
            aiConsolidation && hasAiKey,
            enabled = hasAiKey,
        ) { speech.aiConsolidation = it }
        Rule()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(
                text = if (consolidating) "Consolidating…" else "Consolidate now",
                primary = true,
                enabled = !consolidating && hasAiKey,
            ) {
                flushStyleDraft()
                consolidating = true
                consolidationStatus = "Consolidating…"
                scope.launch {
                    val status = withContext(Dispatchers.IO) {
                        LearningConsolidator.consolidateLearnedModel(
                            learned = learned,
                            preferences = speech,
                            rewriter = OpenCodeGoRewriter.shared(context),
                            force = true,
                        )
                    }
                    consolidationStatus = when (status) {
                        is ConsolidationStatus.Ok -> {
                            styleFlush.dirty = false
                            styleDraft = learned.styleProfile()
                            learningRevision++
                            if (status.rulesApplied == 1) "Consolidated 1 rule" else "Consolidated ${status.rulesApplied} rules"
                        }
                        is ConsolidationStatus.Skipped -> status.reason
                        is ConsolidationStatus.Error -> status.message
                    }
                    consolidating = false
                }
            }
            consolidationStatus?.let { status ->
                Label(status, size = 13, muted = true, lines = 3)
            }
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Label("Style profile", weight = FontWeight.Medium)
                    Label("Applied to AI dictation structuring (max 320 chars)", size = 13, muted = true)
                }
                if (styleDraft.isNotEmpty()) {
                    Label(
                        "Clear",
                        size = 13,
                        weight = FontWeight.Medium,
                        mod = Modifier.clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) {
                                styleFlush.dirty = false
                                styleDraft = ""
                                learned.setStyleProfile("")
                                learned.flushAsync()
                                learningRevision++
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            InputBox(
                value = styleDraft,
                onValueChange = { input ->
                    styleFlush.dirty = true
                    styleDraft = input.take(320)
                },
                placeholder = "e.g. Concise Spanish, lowercase greetings, no exclamation marks…",
                maxLines = 4,
            )
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LearningTab.entries.forEach { tab ->
                    val selected = tab == selectedTab
                    val label = when (tab) {
                        LearningTab.Aliases -> "ASR aliases (${aliases.size})"
                        LearningTab.Typing -> "Typing pairs (${typingPairs.size})"
                        LearningTab.History -> "History (${history.size})"
                    }
                    Box(
                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                            .background(colorResource(if (selected) R.color.ink else R.color.modifier))
                            .selectable(selected = selected, role = Role.Tab) { selectedTab = tab }
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Label(label, size = 12, inverted = selected, weight = if (selected) FontWeight.Medium else FontWeight.Normal)
                    }
                }
            }

            val totalCount = when (selectedTab) {
                LearningTab.Aliases -> aliases.size
                LearningTab.Typing -> typingPairs.size
                LearningTab.History -> history.size
            }
            val visibleLimit = if (showAll) totalCount else 40

            if (totalCount == 0) {
                val emptyText = when (selectedTab) {
                    LearningTab.Aliases -> "No ASR aliases learned yet"
                    LearningTab.Typing -> "No typing pairs learned yet"
                    LearningTab.History -> "No correction history recorded yet"
                }
                Label(emptyText, size = 13, muted = true)
            } else {
                when (selectedTab) {
                    LearningTab.Aliases -> aliases.take(visibleLimit).forEachIndexed { idx, item ->
                        if (idx != 0) Rule()
                        LearningRuleRow("${item.from} → ${item.to}", "${item.count}×") {
                            learned.removeAsrAlias(item.from)
                            learned.flushAsync()
                            learningRevision++
                        }
                    }
                    LearningTab.Typing -> typingPairs.take(visibleLimit).forEachIndexed { idx, item ->
                        if (idx != 0) Rule()
                        LearningRuleRow("${item.from} → ${item.to}", "${item.language} · ${item.count}×") {
                            learned.removeTypingCorrection(item.language, item.from)
                            learned.flushAsync()
                            learningRevision++
                        }
                    }
                    LearningTab.History -> history.take(visibleLimit).forEachIndexed { idx, item ->
                        if (idx != 0) Rule()
                        val meta = listOfNotNull(
                            item.source.takeIf(String::isNotEmpty),
                            item.language.takeIf(String::isNotEmpty),
                            item.asrModel.takeIf(String::isNotEmpty),
                        ).joinToString(" · ")
                        LearningRuleRow("${item.from} → ${item.to}", meta) {
                            learned.removeCorrectionEvent(item.timestamp)
                            learned.flushAsync()
                            learningRevision++
                        }
                    }
                }
                if (totalCount > 40) {
                    ActionButton(
                        text = if (showAll) "Show less" else "Show all ($totalCount)",
                        height = 40.dp,
                        fontSize = 14,
                    ) { showAll = !showAll }
                }
            }
        }
    }

    Card {
        if (!confirmClear) {
            Entry(
                "Clear all learning data",
                if (clearedNotice) "All learned rules, aliases and style cleared" else "Remove learned words, aliases, style profile and correction history",
                if (clearedNotice) "✓" else "",
                action = { confirmClear = true; clearedNotice = false },
            )
        } else {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Label("Clear all learning data?", weight = FontWeight.Medium)
                Label("This removes your on-device words, emails, ASR aliases, style profile, and correction history.", size = 13, muted = true, lines = 3)
                ConfirmButtons(
                    confirmLabel = if (clearing) "Clearing…" else "Clear",
                    enabled = !clearing,
                    onCancel = { confirmClear = false },
                    onConfirm = {
                        clearing = true
                        scope.launch {
                            withContext(Dispatchers.IO) { learned.clear() }
                            typing.learnedClearedAt = System.currentTimeMillis()
                            speech.lastConsolidatedEventTs = 0L
                            speech.lastConsolidatedAt = 0L
                            styleFlush.dirty = false
                            styleDraft = ""
                            consolidationStatus = null
                            confirmClear = false
                            clearedNotice = true
                            clearing = false
                            learningRevision++
                        }
                    },
                )
            }
        }
    }
}

@Composable private fun LearningRuleRow(title: String, meta: String, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Label(title, size = 14, lines = 2)
            if (meta.isNotEmpty()) Label(meta, size = 12, muted = true, lines = 1)
        }
        Box(
            Modifier.defaultMinSize(minHeight = 36.dp).clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onDelete)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Label("Delete", size = 13, weight = FontWeight.Medium)
        }
    }
}

@Composable private fun GifProviderKeyEditor(
    title: String,
    status: String,
    hasCustom: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    placeholder: String,
    onSave: () -> Unit,
    onClear: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Label(title, size = 14, weight = FontWeight.Medium, mod = Modifier.weight(1f))
            Label(status, size = 12, muted = true)
        }
        InputBox(
            value = draft,
            onValueChange = onDraftChange,
            placeholder = placeholder,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val canSave = draft.isNotBlank()
            val canClear = hasCustom || draft.isNotEmpty()
            ActionButton("Save", modifier = Modifier.weight(1f), primary = true, enabled = canSave, height = 40.dp, fontSize = 14, onClick = onSave)
            ActionButton("Clear", modifier = Modifier.weight(1f), enabled = canClear, height = 40.dp, fontSize = 14, onClick = onClear)
        }
    }
}
@Composable internal fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colorResource(R.color.sheet)), content = content)
}
@Composable internal fun Rule() {
    Spacer(Modifier.fillMaxWidth().padding(start = 16.dp).height(1.dp).background(colorResource(R.color.rule)))
}
@Composable private fun RowScope.RowTitle(title: String, note: String?) {
    Column(Modifier.weight(1f)) {
        Label(title, weight = FontWeight.Medium)
        if (note != null) Label(note, size = 13, muted = true, lines = 6)
    }
}
@Composable internal fun Entry(title: String, note: String? = null, value: String = "›", action: (() -> Unit)? = null) {
    val click = if (action != null) Modifier.clickable(role = Role.Button, onClick = action) else Modifier
    Row(Modifier.fillMaxWidth().then(click).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RowTitle(title, note)
        if (action != null && value.isNotEmpty()) Label(value, muted = true, size = if (value == "›") 22 else 15)
    }
}
@Composable internal fun Toggle(title: String, note: String, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = change)
        .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RowTitle(title, note)
        Box(Modifier.size(38.dp, 23.dp).background(colorResource(if (on) R.color.ink else R.color.modifier), RoundedCornerShape(50))
            .padding(3.dp), contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart) {
            Spacer(Modifier.size(17.dp).background(colorResource(if (on) R.color.page else R.color.key), RoundedCornerShape(50)))
        }
    }
}
/** Settings › Keyboard › Keyboard height: a thin, accent-coloured slider over 80–130 % and a Reset to 100 %. */
@Composable private fun HeightCard(height: Int, accent: Color, change: (Int) -> Unit) {
    val track = colorResource(R.color.modifier)
    val thumbRing = colorResource(R.color.sheet)
    val levels = KeyboardHeight.LEVELS
    val span = (levels.last() - levels.first()).toFloat()
    val persistedFraction = (height - levels.first()) / span
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(persistedFraction) }
    var lastWriteMs by remember { mutableLongStateOf(0L) }
    var lastWrittenHeight by remember(height) { mutableIntStateOf(height) }
    LaunchedEffect(persistedFraction, dragging) {
        if (!dragging) dragFraction = persistedFraction
    }
    fun levelFor(f: Float): Int = KeyboardHeight.nearest(Math.round(levels.first() + f.coerceIn(0f, 1f) * span))
    val displayFraction = if (dragging) dragFraction else persistedFraction
    val displayHeight = if (dragging) levelFor(displayFraction) else height
    val value = stringResource(R.string.settings_keyboard_height_value, displayHeight)
    val currentChange by rememberUpdatedState(change)

    fun commitHeight(level: Int) {
        if (level != lastWrittenHeight) {
            lastWrittenHeight = level
            currentChange(level)
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Label(stringResource(R.string.settings_keyboard_height), weight = FontWeight.Medium)
                    Label(stringResource(R.string.settings_keyboard_height_detail), size = 13, muted = true, lines = 2)
                }
                Label(value, muted = true, size = 15)
            }
            ThinLevelSlider(
                fraction = displayFraction,
                accent = accent,
                track = track,
                ring = thumbRing,
                description = value,
                onTapFraction = { f ->
                    dragging = false
                    dragFraction = f
                    commitHeight(levelFor(f))
                },
                onDragStartFraction = { f ->
                    dragging = true
                    dragFraction = f
                },
                onDragFraction = { f ->
                    dragFraction = f
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastWriteMs >= DRAG_THROTTLE_MS) {
                        lastWriteMs = now
                        commitHeight(levelFor(f))
                    }
                },
                onDragFinish = {
                    val finalLevel = levelFor(dragFraction)
                    dragging = false
                    commitHeight(finalLevel)
                },
            )
            val atDefault = displayHeight == KeyboardHeight.DEFAULT
            ActionButton(stringResource(R.string.settings_keyboard_height_reset), enabled = !atDefault) {
                commitHeight(KeyboardHeight.DEFAULT)
            }
        }
    }
}

@Composable private fun ThinLevelSlider(
    fraction: Float,
    accent: Color,
    track: Color,
    ring: Color,
    description: String,
    onTapFraction: (Float) -> Unit,
    onDragStartFraction: (Float) -> Unit,
    onDragFraction: (Float) -> Unit,
    onDragFinish: () -> Unit,
) {
    val currentOnTap by rememberUpdatedState(onTapFraction)
    val currentOnDragStart by rememberUpdatedState(onDragStartFraction)
    val currentOnDrag by rememberUpdatedState(onDragFraction)
    val currentOnDragFinish by rememberUpdatedState(onDragFinish)
    Canvas(
        Modifier.fillMaxWidth().height(32.dp)
            .semantics { stateDescription = description }
            .pointerInput(Unit) {
                detectTapGestures { pos -> currentOnTap((pos.x / size.width).coerceIn(0f, 1f)) }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { pos -> currentOnDragStart((pos.x / size.width).coerceIn(0f, 1f)) },
                    onDragEnd = { currentOnDragFinish() },
                    onDragCancel = { currentOnDragFinish() },
                    onDrag = { change, _ ->
                        change.consume()
                        currentOnDrag((change.position.x / size.width).coerceIn(0f, 1f))
                    },
                )
            }
    ) {
        val r = 8.dp.toPx()
        val usable = (size.width - 2 * r).coerceAtLeast(1f)
        val cy = size.height / 2f
        val barH = 3.dp.toPx()
        val cx = r + fraction.coerceIn(0f, 1f) * usable
        drawRoundRect(track, Offset(r, cy - barH / 2f), Size(usable, barH), CornerRadius(barH / 2f, barH / 2f))
        drawRoundRect(accent, Offset(r, cy - barH / 2f), Size((cx - r).coerceAtLeast(0f), barH), CornerRadius(barH / 2f, barH / 2f))
        drawCircle(ring, r + 1.5.dp.toPx(), Offset(cx, cy))
        drawCircle(accent, r, Offset(cx, cy))
    }
}

private enum class ColorTarget(val label: String) {
    Glyph("Letters & icons"),
    Accent("Accent")
}

private val SWATCHES = listOf(
    0xFFFFFFFF.toInt(), 0xFF8A8A8A.toInt(), 0xFF5A5A5A.toInt(), 0xFF000000.toInt(),
    0xFFE5322D.toInt(), 0xFFFF9500.toInt(), 0xFF34C759.toInt(), 0xFF38BDF8.toInt(),
    0xFFA78BFA.toInt(), 0xFFF472B6.toInt()
)

/** Per-theme custom colour card: target tabs, 2D saturation/value box, hue slider, #RRGGBB input, swatches, live row preview and WCAG warning. */
@Composable private fun ThemeColorCard(
    settings: ThemeSettings,
    theme: KeyboardTheme,
    opacity: Int,
    hasImage: Boolean,
    highContrast: Boolean,
    revision: Int,
    darkTheme: Boolean,
) {
    val context = LocalContext.current
    var target by rememberSaveable { mutableStateOf(ColorTarget.Accent) }
    val basePalette = remember(theme, opacity, hasImage, settings.imageLuma, darkTheme) {
        resolveBasePalette(context, settings, theme, opacity, hasImage, darkTheme)
    } ?: return
    val customGlyph = remember(revision, theme) { settings.glyphColor(theme) }
    val customAccent = remember(revision, theme) { settings.accentColor(theme) }
    val activeColorInt = when (target) {
        ColorTarget.Glyph -> customGlyph ?: basePalette.letter
        ColorTarget.Accent -> customAccent ?: basePalette.accent
    }

    var hsv by remember(theme, target) { mutableStateOf(HexColor.toHsv(activeColorInt)) }
    var hexDraft by remember(theme, target) { mutableStateOf(HexColor.format(activeColorInt)) }
    var isDragging by remember(theme, target) { mutableStateOf(false) }
    var lastWriteMs by remember(theme, target) { mutableLongStateOf(0L) }
    var lastWrittenColor by remember(theme, target) { mutableIntStateOf(activeColorInt) }

    // Keep HSV & text field in sync when Reset or external change updates the stored color.
    LaunchedEffect(activeColorInt, isDragging) {
        if (!isDragging) {
            lastWrittenColor = activeColorInt
            val formatted = HexColor.format(activeColorInt)
            if (HexColor.parse(hexDraft) != activeColorInt) {
                hexDraft = formatted
                hsv = HexColor.toHsv(activeColorInt)
            }
        }
    }

    fun writeColorToPrefs(colorInt: Int) {
        if (colorInt != lastWrittenColor) {
            lastWrittenColor = colorInt
            when (target) {
                ColorTarget.Glyph -> settings.setGlyphColor(theme, colorInt)
                ColorTarget.Accent -> settings.setAccentColor(theme, colorInt)
            }
        }
    }

    fun applyColor(colorInt: Int, updateHsv: Boolean = true) {
        if (updateHsv) hsv = HexColor.toHsv(colorInt)
        hexDraft = HexColor.format(colorInt)
        writeColorToPrefs(colorInt)
    }

    fun updateDragColor(h: Float, s: Float, v: Float) {
        hsv = floatArrayOf(h, s, v)
        val colorInt = HexColor.fromHsv(h, s, v)
        hexDraft = HexColor.format(colorInt)
        val now = SystemClock.elapsedRealtime()
        if (now - lastWriteMs >= DRAG_THROTTLE_MS) {
            lastWriteMs = now
            writeColorToPrefs(colorInt)
        }
    }

    fun finishDragColor() {
        val colorInt = HexColor.fromHsv(hsv[0], hsv[1], hsv[2])
        hexDraft = HexColor.format(colorInt)
        writeColorToPrefs(colorInt)
        isDragging = false
    }

    val track = colorResource(R.color.modifier)
    val ink = colorResource(R.color.ink)
    val storedEffectivePalette = remember(revision, theme, opacity, hasImage, highContrast, darkTheme) {
        resolvePaletteForTheme(context, settings, theme, opacity, hasImage, highContrast, darkTheme) ?: basePalette
    }
    val liveColorInt = HexColor.fromHsv(hsv[0], hsv[1], hsv[2])
    val livePalette = when {
        target == ColorTarget.Accent -> storedEffectivePalette.copy(accent = liveColorInt)
        !highContrast -> storedEffectivePalette.copy(letter = liveColorInt)
        else -> storedEffectivePalette
    }
    val contrastRatio = if (theme == KeyboardTheme.MaterialYou) {
        contrast(liveColorInt, basePalette.keyFill ?: basePalette.background)
    } else {
        ThemePalette.contrastRatio(liveColorInt, theme, opacity, hasImage, settings.imageLuma)
    }
    val lowContrast = !(target == ColorTarget.Glyph && highContrast) && contrastRatio < FlatChrome.MIN_CONTRAST_RATIO
    val hasCustom = customGlyph != null || customAccent != null

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column {
                Label("Custom colours", weight = FontWeight.Medium)
                Label("Saved per theme · ${theme.title}", size = 13, muted = true)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ColorTarget.entries.forEach { option ->
                    val selected = option == target
                    val swatch = when {
                        selected -> liveColorInt
                        option == ColorTarget.Glyph -> customGlyph ?: basePalette.letter
                        else -> customAccent ?: basePalette.accent
                    }
                    Row(
                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                            .background(colorResource(if (selected) R.color.ink else R.color.modifier))
                            .clickable(role = Role.RadioButton) { target = option }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(Modifier.size(16.dp).clip(CircleShape).background(Color(swatch))
                            .border(1.dp, colorResource(if (selected) R.color.page else R.color.rule), CircleShape))
                        Column(Modifier.weight(1f)) {
                            Label(option.label, size = 13, weight = FontWeight.Medium, inverted = selected)
                        }
                    }
                }
            }

            // 2D Saturation / Value box
            val hueColor = remember(hsv[0]) { Color(HexColor.fromHsv(hsv[0], 1f, 1f)) }
            Canvas(
                Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(12.dp))
                    .pointerInput(target, theme) {
                        detectTapGestures { pos ->
                            isDragging = false
                            val s = (pos.x / size.width).coerceIn(0f, 1f)
                            val v = 1f - (pos.y / size.height).coerceIn(0f, 1f)
                            hsv = floatArrayOf(hsv[0], s, v)
                            applyColor(HexColor.fromHsv(hsv[0], s, v), updateHsv = false)
                        }
                    }
                    .pointerInput(target, theme) {
                        detectDragGestures(
                            onDragStart = { pos ->
                                isDragging = true
                                val s = (pos.x / size.width).coerceIn(0f, 1f)
                                val v = 1f - (pos.y / size.height).coerceIn(0f, 1f)
                                updateDragColor(hsv[0], s, v)
                            },
                            onDragEnd = { finishDragColor() },
                            onDragCancel = { finishDragColor() },
                            onDrag = { change, _ ->
                                change.consume()
                                val s = (change.position.x / size.width).coerceIn(0f, 1f)
                                val v = 1f - (change.position.y / size.height).coerceIn(0f, 1f)
                                updateDragColor(hsv[0], s, v)
                            },
                        )
                    }
            ) {
                drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                val px = (hsv[1].coerceIn(0f, 1f)) * size.width
                val py = (1f - hsv[2].coerceIn(0f, 1f)) * size.height
                drawCircle(Color.Black.copy(alpha = 0.45f), 9.dp.toPx(), Offset(px, py), style = Stroke(2.5.dp.toPx()))
                drawCircle(Color.White, 8.dp.toPx(), Offset(px, py), style = Stroke(2.dp.toPx()))
            }

            // Hue slider
            val hueColors = remember {
                listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)
            }
            Canvas(
                Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(11.dp))
                    .pointerInput(target, theme) {
                        detectTapGestures { pos ->
                            isDragging = false
                            val h = (pos.x / size.width).coerceIn(0f, 1f) * 360f
                            hsv = floatArrayOf(h, hsv[1], hsv[2])
                            applyColor(HexColor.fromHsv(h, hsv[1], hsv[2]), updateHsv = false)
                        }
                    }
                    .pointerInput(target, theme) {
                        detectDragGestures(
                            onDragStart = { pos ->
                                isDragging = true
                                val h = (pos.x / size.width).coerceIn(0f, 1f) * 360f
                                updateDragColor(h, hsv[1], hsv[2])
                            },
                            onDragEnd = { finishDragColor() },
                            onDragCancel = { finishDragColor() },
                            onDrag = { change, _ ->
                                change.consume()
                                val h = (change.position.x / size.width).coerceIn(0f, 1f) * 360f
                                updateDragColor(h, hsv[1], hsv[2])
                            },
                        )
                    }
            ) {
                drawRect(Brush.horizontalGradient(hueColors))
                val hx = (hsv[0].coerceIn(0f, 360f) / 360f) * size.width
                drawCircle(Color.White, 9.dp.toPx(), Offset(hx, size.height / 2f), style = Stroke(2.5.dp.toPx()))
            }

            // #RRGGBB field + current swatch
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(track).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(Modifier.size(24.dp).clip(CircleShape).background(Color(liveColorInt))
                    .border(1.dp, colorResource(R.color.rule), CircleShape))
                BasicTextField(
                    value = hexDraft,
                    onValueChange = { input ->
                        val cleaned = input.take(7).uppercase()
                        hexDraft = cleaned
                        HexColor.parse(cleaned)?.let { parsed -> applyColor(parsed, updateHsv = true) }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    cursorBrush = SolidColor(ink),
                    modifier = Modifier.weight(1f)
                )
                Label(if ((target == ColorTarget.Glyph && customGlyph == null) || (target == ColorTarget.Accent && customAccent == null)) "Default" else "Custom", size = 12, muted = true)
            }

            // Suggested swatches
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SWATCHES.forEach { swatch ->
                    val selected = (swatch and 0x00FFFFFF) == (liveColorInt and 0x00FFFFFF)
                    Box(
                        Modifier.size(26.dp).clip(CircleShape).background(Color(swatch))
                            .border(if (selected) 2.dp else 1.dp, if (selected) ink else colorResource(R.color.rule), CircleShape)
                            .clickable(role = Role.Button) { applyColor(swatch, updateHsv = true) }
                    )
                }
            }

            // Live single-row keyboard preview with an active key
            val rowBg = Color(if (theme == KeyboardTheme.Transparent && !hasImage) 0xFF1C1C1E.toInt() else livePalette.background or 0xFF000000.toInt())
            val rowKeyFill = Color(livePalette.keyFill ?: if (livePalette.lightGlyphs) 0x22FFFFFF else 0x14000000)
            val rowPressedFill = Color(livePalette.keyPressed ?: if (livePalette.lightGlyphs) 0x3DFFFFFF else 0x26000000)
            val rowGlassBorder = Color(livePalette.panelEdge)
            Box(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(10.dp)).background(rowBg).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (k in listOf("A", "S", "D", "F", "G", "H", "J")) {
                        val active = k == "H"
                        PreviewKeyCap(
                            label = k,
                            pressed = active,
                            keyStyle = livePalette.keyStyle,
                            keyFill = rowKeyFill,
                            pressedFill = rowPressedFill,
                            glassBorder = rowGlassBorder,
                            restColor = Color(livePalette.letter),
                            activeColor = Color(livePalette.active),
                            accentColor = Color(livePalette.accent),
                            blurDp = 0,
                            lightGlyphs = livePalette.lightGlyphs,
                            fontSize = 17.sp,
                            modifier = Modifier.weight(1f).height(34.dp),
                        )
                    }
                }
            }

            if (lowContrast) {
                Label("Low contrast (${String.format("%.1f", contrastRatio)}:1) — may be hard to read", size = 13, muted = true, lines = 2)
            }

            ActionButton("Reset colours", enabled = hasCustom) { settings.resetColors(theme) }
        }
    }
}
