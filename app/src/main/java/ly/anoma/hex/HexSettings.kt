package ly.anoma.hex

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.SolidColor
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.keyboard.HexColor
import ly.anoma.hex.keyboard.KeyboardHeight
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.keyboard.ThemeImage
import ly.anoma.hex.keyboard.ThemeOpacity
import ly.anoma.hex.keyboard.ThemePalette
import ly.anoma.hex.keyboard.ThemeSettings
import ly.anoma.hex.speech.*
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingPreferences

private enum class Page(val title: String) {
    Home("Hex"), Dictation("Dictation"), Keyboard("Keyboard"), Privacy("Privacy"), Experiments("Experiments"),
    Language("Dictation language"), Layout("Keyboard layout"), Styles("Style"), Models("Speech models"), Theme("Theme"),
    AiStructuring("AI structuring"), AiPresets("AI preset"), Policy("Privacy policy"), Licences("Open-source licences");
    val parent get() = when (this) {
        Language, Styles, Models, AiStructuring, AiPresets -> Dictation
        Layout, Theme -> Keyboard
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
    // Observe them even while trying the keyboard inside this page.
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val stores = listOf("speech", "typing").map { context.getSharedPreferences(it, Context.MODE_PRIVATE) }
        val changed = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        stores.forEach { it.registerOnSharedPreferenceChangeListener(changed) }
        onDispose { stores.forEach { it.unregisterOnSharedPreferenceChangeListener(changed) } }
    }
    val automatic = remember(revision, LocalConfiguration.current) { speech.spoken }
    val activeModel = remember(revision, modelStates) { speech.effectiveSpeechModel(context) }
    var confirmDeleteModel by remember(page) { mutableStateOf<SpeechModel?>(null) }
    val selectedLanguage = remember(revision) { speech.language }
    val selectedLayout = remember(revision) { typing.layout }
    val style = remember(revision) { speech.style }
    val translate = remember(revision) { speech.translation }
    val clean = remember(revision) { speech.clean }
    val lowercase = remember(revision) { speech.lowercase }
    val endWithPeriod = remember(revision) { speech.endWithPeriod }
    val formatLists = remember(revision) { speech.formatLists }
    val spokenPunctuation = remember(revision) { speech.spokenPunctuation }
    val customVocabulary = remember(revision) { speech.customVocabulary }
    var vocabularyDraft by remember { mutableStateOf(speech.vocabularyTerms.joinToString("\n")) }
    val aiRewrite = remember(revision) { speech.aiRewrite }
    val aiPreset = remember(revision) { speech.aiPreset }
    val aiModel = remember(revision) { speech.aiModel }
    val aiCachedModels = remember(revision) { speech.aiCachedModels }
    val hasAiKey = remember(revision) { speech.hasApiKey() }
    val aiKeyPreview = remember(revision) { speech.apiKeyPreview() }
    var aiKeyDraft by remember { mutableStateOf("") }
    var aiCustomModelDraft by remember { mutableStateOf("") }
    var aiInstructionsDraft by remember { mutableStateOf(speech.aiInstructions) }
    var aiTesting by remember { mutableStateOf(false) }
    var aiTestStatus by remember { mutableStateOf<String?>(null) }
    val autoCapitalize = remember(revision) { typing.autoCapitalize }
    val autocorrect = remember(revision) { typing.autocorrect }
    val swearWords = remember(revision) { typing.suggestSwearWords }
    val spatial = remember(revision) { typing.spatial }
    val glideTyping = remember(revision) { typing.glideTyping }
    val learnFromTyping = remember(revision) { typing.learnFromTyping }
    val popups = remember(revision) { typing.popups }
    val haptics = remember(revision) { typing.haptics }
    var confirmClearLearned by remember { mutableStateOf(false) }
    var clearedNotice by remember { mutableStateOf(false) }
    val quickModel = remember { LearnedModel.shared(context) }
    var quickOpen by rememberSaveable { mutableStateOf(false) }
    var quickEntries by remember { mutableStateOf(emptyList<LearnedModel.QuickData>()) }
    var quickLabel by rememberSaveable { mutableStateOf("Cédula") }
    var quickValue by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { quickModel.loadSync() }
        quickEntries = quickModel.quickData()
    }
    val themeChoice = remember(revision) { typing.theme.theme }
    val themeOpacity = remember(revision) { typing.theme.opacity }
    val themeImage = remember(revision) { typing.theme.image }
    val highContrast = remember(revision) { typing.theme.highContrast }
    val keyboardHeight = remember(revision) { typing.theme.height }
    val accentColor = remember(revision) { Color(typing.theme.palette()?.accent ?: ThemePalette.ACCENT) }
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
                            Entry("Style", value = style.name, action = { open(Page.Styles) })
                            Rule(); Toggle(stringResource(R.string.dictation_lowercase), stringResource(R.string.dictation_lowercase_detail),
                                lowercase) { speech.lowercase = it }
                            Rule(); Toggle(stringResource(R.string.dictation_format_lists), stringResource(R.string.dictation_format_lists_detail),
                                formatLists) { speech.formatLists = it }
                            Rule(); Toggle(stringResource(R.string.dictation_spoken_punctuation), stringResource(R.string.dictation_spoken_punctuation_detail),
                                spokenPunctuation) { speech.spokenPunctuation = it }
                            Rule(); Toggle(stringResource(R.string.dictation_end_with_period), stringResource(R.string.dictation_end_with_period_detail),
                                endWithPeriod) { speech.endWithPeriod = it }
                            Rule(); Entry("Dictation language", if (selectedLanguage == null) automatic.label else null,
                                selectedLanguage?.label ?: "Automatic", { open(Page.Language) })
                        }
                        Card {
                            Toggle("Translate what I say", "Dictate in Spanish, write in English", translate) { speech.translation = it }
                            Rule(); Toggle("Clean up what I say", "Drop hesitations and spoken corrections", clean) { speech.clean = it }
                            Rule(); Toggle(stringResource(R.string.dictation_vocabulary), stringResource(R.string.dictation_vocabulary_detail),
                                customVocabulary) { speech.customVocabulary = it }
                            if (customVocabulary) {
                                val ink = colorResource(R.color.ink)
                                BasicTextField(value = vocabularyDraft, onValueChange = {
                                    vocabularyDraft = it; speech.vocabularyTerms = it.split('\n')
                                }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 14.dp),
                                    textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 16.sp),
                                    cursorBrush = SolidColor(ink), decorationBox = { field ->
                                        Box { if (vocabularyDraft.isEmpty()) Label(stringResource(R.string.dictation_vocabulary_hint), muted = true); field() }
                                    })
                            }
                        }
                        Card {
                            val loadingEntry = modelStates.entries.firstOrNull { it.value is ModelStore.State.Loading }
                            val detail = when (val loading = loadingEntry?.value) {
                                is ModelStore.State.Loading -> "Downloading ${loadingEntry.key.label} · ${loading.percent}%"
                                else -> "${activeModel.label} · ${activeModel.sizeLabel}"
                            }
                            Entry("Speech model", detail, "›") { open(Page.Models) }
                        }
                        Card {
                            Entry(
                                "AI structuring",
                                when {
                                    aiRewrite && hasAiKey && style == Style.Verbatim -> "Paused (Verbatim) · $aiModel"
                                    aiRewrite && hasAiKey -> "${aiPreset.label} · $aiModel"
                                    else -> "Improve message structure with OpenCode Go"
                                },
                                if (aiRewrite && hasAiKey) "On  ›" else "›",
                                { open(Page.AiStructuring) }
                            )
                            Rule()
                            Entry("AI preset", aiPreset.summary, aiPreset.label, { open(Page.AiPresets) })
                        }
                    }
                    Page.Keyboard -> {
                        Card {
                            Entry("Keyboard layout", if (selectedLayout == null) "Follows dictation · " + automatic.label else null,
                                selectedLayout?.label ?: "Automatic", { open(Page.Layout) })
                            Rule(); Entry("Theme", null, themeChoice.title, { open(Page.Theme) })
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
                        Card {
                            if (!confirmClearLearned) {
                                Entry(
                                    "Clear learned data",
                                    if (clearedNotice) "Learned words and emails cleared" else "Remove learned words, phrases and email addresses",
                                    if (clearedNotice) "✓" else "",
                                    action = { confirmClearLearned = true; clearedNotice = false }
                                )
                            } else {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Label("Clear all learned words and emails?", weight = FontWeight.Medium)
                                    Label("This removes your on-device typing history and cannot be undone.", size = 13, muted = true, lines = 2)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Box(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                            .background(colorResource(R.color.modifier))
                                            .clickable(role = Role.Button) { confirmClearLearned = false },
                                            contentAlignment = Alignment.Center) { Label("Cancel", size = 15) }
                                        Box(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                            .background(colorResource(R.color.ink))
                                            .clickable(role = Role.Button) {
                                                quickModel.clear()
                                                typing.learnedClearedAt = System.currentTimeMillis()
                                                confirmClearLearned = false
                                                clearedNotice = true
                                            },
                                            contentAlignment = Alignment.Center) { Label("Clear", size = 15, inverted = true, weight = FontWeight.Medium) }
                                    }
                                }
                            }
                        }
                        ThemePreview(typing.theme, revision, keyboardHeight / 100f)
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
                                if (aiRewrite && hasAiKey) "Speech stays on this device" else "Everything stays on this device",
                                if (aiRewrite && hasAiKey) "Audio never leaves your phone. Optional AI structuring sends only dictated text and a generic field category (like chat or email, never app names, surrounding text, or sensitive/password fields) to opencode.ai." else "Voice and typed text are never uploaded"
                            )
                            Rule(); Entry("Typing history", "Learned words and emails stay on this device only, never include passwords, and can be turned off or cleared in Keyboard settings", value = "")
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
                        ThemePreview(typing.theme, revision)
                        Card {
                            KeyboardTheme.entries.forEachIndexed { i, choice ->
                                if (i != 0) Rule()
                                Entry(choice.title, if (choice == KeyboardTheme.Classic) "Keys in boxes, light or dark with the system" else null,
                                    if (choice == themeChoice) "✓" else "", { typing.theme.theme = choice })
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
                                                .clickable(role = Role.RadioButton) { typing.theme.opacity = level },
                                                contentAlignment = Alignment.Center) { Label("$level %", size = 14, inverted = on) }
                                        }
                                    }
                                }
                            }
                        }
                        if (themeChoice != KeyboardTheme.Classic) {
                            Card {
                                Toggle("High contrast", "Pure white or black resting letters and icons", highContrast) {
                                    typing.theme.highContrast = it
                                }
                            }
                            ThemeColorCard(typing.theme, themeChoice, themeOpacity, themeImage != null, highContrast, revision)
                            Label("These themes light the key you touch instead of showing a pop-up.", muted = true, size = 13, lines = 3)
                        }
                    }
                    Page.Styles -> Card {
                        Style.entries.forEachIndexed { i, it ->
                            if (i != 0) Rule()
                            Entry(it.name, value = if (it == style) "✓" else "", action = { speech.style = it; open(Page.Dictation) })
                        }
                    }
                    Page.Models -> {
                        val ink = colorResource(R.color.ink)
                        val track = colorResource(R.color.modifier)
                        listOf(SpeechModel.Orukeet, SpeechModel.WhisperSmall, SpeechModel.WhisperTiny).forEach { candidate ->
                            val state = modelStates[candidate]
                                ?: if (candidate.downloadable) ModelStore.State.Available else ModelStore.State.Ready
                            val isActive = candidate == activeModel
                            val note = when (candidate) {
                                SpeechModel.Orukeet ->
                                    "Highest accuracy & speed · 25 languages · 671 MB (~1.4 GB RAM). Translation & Norwegian fall back to Whisper."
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
                                            Box(
                                                Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp))
                                                    .background(ink)
                                                    .clickable(role = Role.Button) { downloadModel(candidate) },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Label(
                                                    if (state == ModelStore.State.Retry) "Retry download"
                                                    else "Download (${candidate.sizeLabel})",
                                                    size = 15,
                                                    inverted = true,
                                                    weight = FontWeight.Medium,
                                                )
                                            }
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
                                            Box(
                                                Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp))
                                                    .background(track)
                                                    .clickable(role = Role.Button) { cancelDownload(candidate) },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Label("Cancel download", size = 15)
                                            }
                                        }
                                        ModelStore.State.Ready -> {
                                            if (confirmDeleteModel == candidate) {
                                                Label("Delete ${candidate.label} (${candidate.sizeLabel})?", weight = FontWeight.Medium)
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Box(
                                                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                            .background(track)
                                                            .clickable(role = Role.Button) { confirmDeleteModel = null },
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Label("Cancel", size = 15)
                                                    }
                                                    Box(
                                                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                            .background(ink)
                                                            .clickable(role = Role.Button) {
                                                                confirmDeleteModel = null
                                                                scope.launch {
                                                                    withContext(Dispatchers.IO) { deleteModel(candidate) }
                                                                }
                                                            },
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Label("Delete", size = 15, inverted = true, weight = FontWeight.Medium)
                                                    }
                                                }
                                            } else {
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Box(
                                                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                            .background(if (isActive) track else ink)
                                                            .clickable(enabled = !isActive, role = Role.Button) {
                                                                speech.speechModel = candidate
                                                                scope.launch(Dispatchers.IO) {
                                                                    if (candidate == SpeechModel.Orukeet) Whisper.release()
                                                                    else OrukeetEngine.release()
                                                                }
                                                            },
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Label(
                                                            if (isActive) "✓ In use" else "Use",
                                                            size = 15,
                                                            inverted = !isActive,
                                                            muted = isActive,
                                                            weight = FontWeight.Medium,
                                                        )
                                                    }
                                                    if (candidate.downloadable) {
                                                        Box(
                                                            Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                                                .background(track)
                                                                .clickable(role = Role.Button) { confirmDeleteModel = candidate },
                                                            contentAlignment = Alignment.Center,
                                                        ) {
                                                            Label("Delete", size = 15)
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
                            "All speech models run locally on this device. When Orukeet is selected, Spanish-to-English translation and Norwegian automatically use Whisper.",
                            size = 13,
                            muted = true,
                            lines = 4,
                        )
                    }
                    Page.AiStructuring -> {
                        val ink = colorResource(R.color.ink)
                        val track = colorResource(R.color.modifier)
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
                                Box(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(track).padding(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    if (aiInstructionsDraft.isEmpty()) Label("e.g. concise Spanish, direct tone", size = 14, muted = true)
                                    BasicTextField(
                                        value = aiInstructionsDraft,
                                        onValueChange = { input ->
                                            val capped = input.take(AiConfig.MAX_CUSTOM_INSTRUCTIONS)
                                            aiInstructionsDraft = capped
                                            speech.aiInstructions = capped
                                        },
                                        maxLines = 3,
                                        textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 14.sp),
                                        cursorBrush = SolidColor(ink),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                        Card {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column {
                                    Label("OpenCode Go API key", weight = FontWeight.Medium)
                                    Label(if (hasAiKey) "Saved encrypted (${aiKeyPreview ?: "••••"})" else "Stored encrypted on this device", size = 13, muted = true)
                                }
                                Box(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(track).padding(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    if (aiKeyDraft.isEmpty()) Label(if (hasAiKey) "Enter new API key to replace" else "Paste API key…", size = 14, muted = true)
                                    BasicTextField(
                                        value = aiKeyDraft,
                                        onValueChange = { aiKeyDraft = it.replace("\n", "").replace("\r", "") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 15.sp),
                                        cursorBrush = SolidColor(ink),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val canSave = aiKeyDraft.isNotBlank()
                                    val canClear = hasAiKey || aiKeyDraft.isNotEmpty()
                                    Box(
                                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                            .background(colorResource(if (canSave) R.color.ink else R.color.modifier))
                                            .clickable(enabled = canSave, role = Role.Button) {
                                                speech.saveApiKey(aiKeyDraft)
                                                OpenCodeGoRewriter.shared(context).resetCircuit()
                                                aiKeyDraft = ""
                                                aiTestStatus = null
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) { Label("Save", size = 15, inverted = canSave, muted = !canSave, weight = FontWeight.Medium) }
                                    Box(
                                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                                            .background(track)
                                            .clickable(enabled = canClear, role = Role.Button) {
                                                speech.saveApiKey(null)
                                                OpenCodeGoRewriter.shared(context).resetCircuit()
                                                aiKeyDraft = ""
                                                aiTestStatus = null
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) { Label("Clear", size = 15, muted = !canClear) }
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
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(track).padding(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    if (aiCustomModelDraft.isEmpty()) Label("Custom model ID…", size = 14, muted = true)
                                    BasicTextField(
                                        value = aiCustomModelDraft,
                                        onValueChange = { aiCustomModelDraft = it.replace("\n", "").replace("\r", "") },
                                        singleLine = true,
                                        textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 14.sp),
                                        cursorBrush = SolidColor(ink),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                val canUse = aiCustomModelDraft.isNotBlank()
                                Box(
                                    Modifier.height(40.dp).clip(RoundedCornerShape(10.dp))
                                        .background(colorResource(if (canUse) R.color.ink else R.color.modifier))
                                        .clickable(enabled = canUse, role = Role.Button) {
                                            speech.aiModel = aiCustomModelDraft
                                            aiCustomModelDraft = ""
                                        }
                                        .padding(horizontal = 14.dp),
                                    contentAlignment = Alignment.Center,
                                ) { Label("Use", size = 14, inverted = canUse, muted = !canUse, weight = FontWeight.Medium) }
                            }
                        }
                        Card {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                val canTest = !aiTesting && (hasAiKey || aiKeyDraft.isNotBlank())
                                Box(
                                    Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp))
                                        .background(colorResource(if (canTest) R.color.ink else R.color.modifier))
                                        .clickable(enabled = canTest, role = Role.Button) {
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
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Label(
                                        if (aiTesting) "Testing…" else "Test connection",
                                        size = 15,
                                        inverted = canTest,
                                        muted = !canTest,
                                        weight = FontWeight.Medium,
                                    )
                                }
                                aiTestStatus?.let { status ->
                                    Label(status, size = 13, muted = true, lines = 3)
                                }
                            }
                        }
                        Label(
                            "Only dictated text and a generic field category (like chat or email, never app names, surrounding text, or sensitive/password fields) are sent to opencode.ai over HTTPS when enabled. Audio, passwords, incognito fields, and Verbatim dictations stay on this device.",
                            size = 13,
                            muted = true,
                            lines = 5,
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

@Composable private fun Label(text: String, size: Int = 16, weight: FontWeight = FontWeight.Normal,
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

/** The chosen theme in miniature: its background (and picture), a few keys, and one of them pressed. */
@Composable private fun ThemePreview(settings: ThemeSettings, revision: Int, scale: Float = 1f) {
    val palette = remember(revision) { settings.palette() }
    val imagePath = remember(revision) { if (settings.theme == KeyboardTheme.Transparent) settings.image else null }
    val picture by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, imagePath) {
        val path = imagePath
        value = if (path == null) null else withContext(Dispatchers.IO) {
            PreviewBitmaps.get(path)?.asImageBitmap()
        }
    }
    val background = Color(palette?.background ?: colorResource(R.color.keyboard).toArgb())
    val rest = Color(palette?.letter ?: colorResource(R.color.ink).toArgb())
    val active = Color(palette?.active ?: colorResource(R.color.ink).toArgb())
    val accent = Color(palette?.accent ?: colorResource(R.color.ink).toArgb())
    Box(Modifier.fillMaxWidth().height((116 * scale).dp).clip(RoundedCornerShape(14.dp)).background(Color.Black)) {
        picture?.let { Image(it, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
        Box(Modifier.matchParentSize().background(background))
        Column(Modifier.fillMaxSize().padding(vertical = 12.dp), verticalArrangement = Arrangement.SpaceEvenly,
            horizontalAlignment = Alignment.CenterHorizontally) {
            for (row in listOf("Q W E R T Y U", "A S D F G H J")) Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                for (key in row.split(' ')) {
                    val pressed = key == "H"
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        BasicText(key, style = TextStyle(fontFamily = inter, fontSize = (20 * Math.sqrt(scale.toDouble())).sp, color = if (pressed) active else rest))
                        Spacer(Modifier.height(2.dp).width(14.dp).background(if (pressed) accent else Color.Transparent))
                    }
                }
            }
        }
    }
}
@Composable private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colorResource(R.color.sheet)), content = content)
}
@Composable private fun Rule() {
    Spacer(Modifier.fillMaxWidth().padding(start = 16.dp).height(1.dp).background(colorResource(R.color.rule)))
}
@Composable private fun RowScope.RowTitle(title: String, note: String?) {
    Column(Modifier.weight(1f)) {
        Label(title, weight = FontWeight.Medium)
        if (note != null) Label(note, size = 13, muted = true, lines = 4)
    }
}
@Composable private fun Entry(title: String, note: String? = null, value: String = "›", action: (() -> Unit)? = null) {
    val click = if (action != null) Modifier.clickable(role = Role.Button, onClick = action) else Modifier
    Row(Modifier.fillMaxWidth().then(click).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RowTitle(title, note)
        if (action != null && value.isNotEmpty()) Label(value, muted = true, size = if (value == "›") 22 else 15)
    }
}
@Composable private fun Toggle(title: String, note: String, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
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
    val value = stringResource(R.string.settings_keyboard_height_value, height)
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
                fraction = (height - levels.first()).toFloat() / (levels.last() - levels.first()),
                accent = accent,
                track = track,
                ring = thumbRing,
                description = value,
                onFraction = { f ->
                    val raw = levels.first() + f * (levels.last() - levels.first())
                    val level = KeyboardHeight.nearest(Math.round(raw))
                    if (level != height) change(level)
                }
            )
            val atDefault = height == KeyboardHeight.DEFAULT
            Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp)).background(track)
                .clickable(enabled = !atDefault, role = Role.Button) { change(KeyboardHeight.DEFAULT) },
                contentAlignment = Alignment.Center) {
                Label(stringResource(R.string.settings_keyboard_height_reset), size = 15, muted = atDefault)
            }
        }
    }
}

@Composable private fun ThinLevelSlider(fraction: Float, accent: Color, track: Color, ring: Color, description: String, onFraction: (Float) -> Unit) {
    val currentOnFraction by rememberUpdatedState(onFraction)
    Canvas(
        Modifier.fillMaxWidth().height(32.dp)
            .semantics { stateDescription = description }
            .pointerInput(Unit) {
                detectTapGestures { pos -> currentOnFraction((pos.x / size.width).coerceIn(0f, 1f)) }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    currentOnFraction((change.position.x / size.width).coerceIn(0f, 1f))
                }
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
    revision: Int
) {
    var target by rememberSaveable { mutableStateOf(ColorTarget.Accent) }
    val basePalette = remember(theme, opacity, hasImage, settings.imageLuma) {
        ThemePalette.of(theme, opacity, hasImage, settings.imageLuma)
    } ?: return
    val customGlyph = remember(revision, theme) { settings.glyphColor(theme) }
    val customAccent = remember(revision, theme) { settings.accentColor(theme) }
    val activeColorInt = when (target) {
        ColorTarget.Glyph -> customGlyph ?: basePalette.letter
        ColorTarget.Accent -> customAccent ?: basePalette.accent
    }

    var hsv by remember(theme, target) { mutableStateOf(HexColor.toHsv(activeColorInt)) }
    var hexDraft by remember(theme, target) { mutableStateOf(HexColor.format(activeColorInt)) }

    // Keep HSV & text field in sync when Reset or external change updates the stored color.
    LaunchedEffect(activeColorInt) {
        val formatted = HexColor.format(activeColorInt)
        if (HexColor.parse(hexDraft) != activeColorInt) {
            hexDraft = formatted
            hsv = HexColor.toHsv(activeColorInt)
        }
    }

    fun applyColor(colorInt: Int, updateHsv: Boolean = true) {
        if (updateHsv) hsv = HexColor.toHsv(colorInt)
        hexDraft = HexColor.format(colorInt)
        when (target) {
            ColorTarget.Glyph -> settings.setGlyphColor(theme, colorInt)
            ColorTarget.Accent -> settings.setAccentColor(theme, colorInt)
        }
    }

    val track = colorResource(R.color.modifier)
    val ink = colorResource(R.color.ink)
    val effectivePalette = remember(revision, theme, opacity, hasImage, highContrast) { settings.palette() ?: basePalette }
    val lowContrastColor = when {
        target == ColorTarget.Glyph && highContrast -> null
        else -> activeColorInt.takeIf { ThemePalette.isLowContrast(it, theme, opacity, hasImage, settings.imageLuma) }
    }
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
                    val swatch = when (option) {
                        ColorTarget.Glyph -> customGlyph ?: basePalette.letter
                        ColorTarget.Accent -> customAccent ?: basePalette.accent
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
                            val s = (pos.x / size.width).coerceIn(0f, 1f)
                            val v = 1f - (pos.y / size.height).coerceIn(0f, 1f)
                            hsv = floatArrayOf(hsv[0], s, v)
                            applyColor(HexColor.fromHsv(hsv[0], s, v), updateHsv = false)
                        }
                    }
                    .pointerInput(target, theme) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            val s = (change.position.x / size.width).coerceIn(0f, 1f)
                            val v = 1f - (change.position.y / size.height).coerceIn(0f, 1f)
                            hsv = floatArrayOf(hsv[0], s, v)
                            applyColor(HexColor.fromHsv(hsv[0], s, v), updateHsv = false)
                        }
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
                            val h = (pos.x / size.width).coerceIn(0f, 1f) * 360f
                            hsv = floatArrayOf(h, hsv[1], hsv[2])
                            applyColor(HexColor.fromHsv(h, hsv[1], hsv[2]), updateHsv = false)
                        }
                    }
                    .pointerInput(target, theme) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            val h = (change.position.x / size.width).coerceIn(0f, 1f) * 360f
                            hsv = floatArrayOf(h, hsv[1], hsv[2])
                            applyColor(HexColor.fromHsv(h, hsv[1], hsv[2]), updateHsv = false)
                        }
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
                Box(Modifier.size(24.dp).clip(CircleShape).background(Color(activeColorInt))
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
                    val selected = (swatch and 0x00FFFFFF) == (activeColorInt and 0x00FFFFFF)
                    Box(
                        Modifier.size(26.dp).clip(CircleShape).background(Color(swatch))
                            .border(if (selected) 2.dp else 1.dp, if (selected) ink else colorResource(R.color.rule), CircleShape)
                            .clickable(role = Role.Button) { applyColor(swatch, updateHsv = true) }
                    )
                }
            }

            // Live single-row keyboard preview with an active key
            Box(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(10.dp))
                    .background(Color(if (theme == KeyboardTheme.Transparent && !hasImage) 0xFF1C1C1E.toInt() else effectivePalette.background or 0xFF000000.toInt())),
                contentAlignment = Alignment.Center
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (k in listOf("A", "S", "D", "F", "G", "H", "J")) {
                        val active = k == "H"
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            BasicText(
                                k,
                                style = TextStyle(
                                    fontFamily = inter,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Light,
                                    color = Color(if (active) effectivePalette.active else effectivePalette.letter)
                                )
                            )
                            Spacer(Modifier.height(2.dp).width(14.dp).background(if (active) Color(effectivePalette.accent) else Color.Transparent))
                        }
                    }
                }
            }

            if (lowContrastColor != null) {
                val ratio = ThemePalette.contrastRatio(lowContrastColor, theme, opacity, hasImage, settings.imageLuma)
                Label("Low contrast (${String.format("%.1f", ratio)}:1) — may be hard to read", size = 13, muted = true, lines = 2)
            }

            Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp)).background(track)
                .clickable(enabled = hasCustom, role = Role.Button) { settings.resetColors(theme) },
                contentAlignment = Alignment.Center) {
                Label("Reset colours", size = 15, muted = !hasCustom)
            }
        }
    }
}
