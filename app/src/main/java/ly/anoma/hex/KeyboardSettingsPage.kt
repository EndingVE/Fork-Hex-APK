package ly.anoma.hex

import androidx.annotation.StringRes
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.emoji.EmojiPack
import ly.anoma.hex.emoji.displayLabel
import ly.anoma.hex.keyboard.KeyboardHeight
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.media.GifPreferences
import ly.anoma.hex.sensory.HapticIntensity
import ly.anoma.hex.sensory.KeyFont
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.sensory.SoundProfile
import ly.anoma.hex.speech.DictationLanguage
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.speech.Spoken
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingPreferences

internal val SECONDARY_LANGUAGE_OPTIONS = listOf(
    TypingPreferences.SECONDARY_AUTO,
    "en",
    "es",
    TypingPreferences.SECONDARY_NONE,
)

internal fun normalizeSecondaryLanguage(preference: String?): String = when (preference?.trim()?.lowercase()) {
    "en" -> "en"
    "es" -> "es"
    TypingPreferences.SECONDARY_NONE -> TypingPreferences.SECONDARY_NONE
    else -> TypingPreferences.SECONDARY_AUTO
}

@StringRes
internal fun secondaryLanguageLabelRes(code: String): Int = when (normalizeSecondaryLanguage(code)) {
    "en" -> R.string.keyboard_secondary_lang_en
    "es" -> R.string.keyboard_secondary_lang_es
    TypingPreferences.SECONDARY_NONE -> R.string.keyboard_secondary_lang_none
    else -> R.string.keyboard_secondary_lang_auto
}

internal fun resolveSecondaryLanguageCode(primaryCode: String, preference: String): String? =
    TypingPreferences.resolveSecondaryLanguage(primaryCode, normalizeSecondaryLanguage(preference))

@Composable
internal fun KeyboardPage(
    context: Context,
    page: Page,
    speech: SpeechPreferences,
    typing: TypingPreferences,
    sensoryPrefs: SensoryPreferences,
    automatic: DictationLanguage,
    selectedLayout: Spoken?,
    secondaryLanguage: String,
    autoExpandSnippets: Boolean,
    showKeyHints: Boolean,
    hasAiKey: Boolean,
    themeChoice: KeyboardTheme,
    themeRevision: Int,
    keyboardHeight: Int,
    accentColor: Color,
    emojiPack: EmojiPack,
    emojiCols: Int,
    emojiSizeSp: Float,
    hapticIntensity: HapticIntensity,
    soundProfile: SoundProfile,
    keyFont: KeyFont,
    numberRowEnabled: Boolean,
    oneHandedMode: OneHandedMode,
    autoCapitalize: Boolean,
    autocorrect: Boolean,
    glideTyping: Boolean,
    learnFromTyping: Boolean,
    swearWords: Boolean,
    popups: Boolean,
    haptics: Boolean,
    quickModel: LearnedModel,
    quickLoaded: Boolean,
    quickOpen: Boolean,
    onQuickOpenToggle: () -> Unit,
    quickEntries: List<LearnedModel.QuickData>,
    onQuickEntriesChange: (List<LearnedModel.QuickData>) -> Unit,
    quickLabel: String,
    onQuickLabelChange: (String) -> Unit,
    quickValue: String,
    onQuickValueChange: (String) -> Unit,
    speechRevision: Int,
    typingRevision: Int,
    gifPreferences: GifPreferences,
    gifOpen: Boolean,
    onGifOpenToggle: () -> Unit,
    hasCustomKlipyKey: Boolean,
    hasCustomGiphyKey: Boolean,
    hasEffectiveKlipyKey: Boolean,
    hasEffectiveGiphyKey: Boolean,
    klipyKeyDraft: String,
    onKlipyKeyDraftChange: (String) -> Unit,
    giphyKeyDraft: String,
    onGiphyKeyDraftChange: (String) -> Unit,
    practice: String,
    onPracticeChange: (String) -> Unit,
    open: (Page) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val numberRowSummary = stringResource(R.string.flagship_summary_number_row)
    val emojiSummary = stringResource(
        R.string.flagship_summary_emoji_cols,
        emojiPack.displayLabel(context),
        pluralStringResource(R.plurals.flagship_cols_pill, emojiCols, emojiCols),
        emojiSizeSp.toInt(),
    )
    val sensorySummary = formatSensorySummary(
        haptic = hapticIntensity,
        sound = soundProfile,
        keyFont = keyFont,
        numberRow = numberRowEnabled,
        oneHanded = oneHandedMode,
        numberRowLabel = numberRowSummary,
        hapticLabel = stringResource(hapticIntensity.labelRes()),
        soundLabel = stringResource(soundProfile.labelRes()),
        keyFontLabel = stringResource(keyFont.labelRes()),
        oneHandedLabel = stringResource(oneHandedMode.labelRes()),
    )

    Card {
        Entry(
            stringResource(R.string.page_layout),
            if (selectedLayout == null) stringResource(R.string.keyboard_layout_follows_dictation, automatic.label) else null,
            selectedLayout?.label ?: stringResource(R.string.common_automatic),
            { open(Page.Layout) },
        )
        Rule()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.keyboard_secondary_lang_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.keyboard_secondary_lang_detail), size = 13, muted = true)
            }
            val normalizedSecondary = normalizeSecondaryLanguage(secondaryLanguage)
            PillSelectorRow(
                options = SECONDARY_LANGUAGE_OPTIONS,
                selected = normalizedSecondary,
                labelOf = { stringResource(secondaryLanguageLabelRes(it)) },
                fontSize = 12,
                onSelect = { typing.secondaryLanguage = it },
            )
            val primaryCode = (selectedLayout?.code ?: automatic.code)
            val resolvedCode = resolveSecondaryLanguageCode(primaryCode, normalizedSecondary)
            val resolvedHint = if (resolvedCode != null) {
                val resolvedName = Spoken.matching(resolvedCode)?.label ?: resolvedCode.uppercase()
                stringResource(R.string.keyboard_secondary_lang_active_hint, resolvedName)
            } else if (normalizedSecondary == TypingPreferences.SECONDARY_AUTO) {
                stringResource(R.string.keyboard_secondary_lang_inactive_hint)
            } else {
                null
            }
            if (resolvedHint != null) {
                Label(resolvedHint, size = 12, muted = true, lines = 2)
            }
        }
        Rule()
        Entry(stringResource(R.string.page_theme), null, stringResource(themeChoice.titleRes()), { open(Page.Theme) })
        Rule()
        Entry(stringResource(R.string.flagship_entry_emojis_title), emojiSummary) { open(Page.Emojis) }
        Rule()
        Entry(stringResource(R.string.flagship_entry_sensory_title), sensorySummary) { open(Page.Sensory) }
        Rule()
        Toggle(
            stringResource(R.string.settings_auto_capitalisation),
            stringResource(R.string.settings_auto_capitalisation_detail),
            autoCapitalize,
        ) { typing.autoCapitalize = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_autocorrect),
            stringResource(R.string.keyboard_autocorrect_detail),
            autocorrect,
        ) { typing.autocorrect = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_glide_typing),
            stringResource(R.string.keyboard_glide_typing_detail),
            glideTyping,
        ) { typing.glideTyping = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_learn_from_typing),
            stringResource(R.string.keyboard_learn_from_typing_detail),
            learnFromTyping,
        ) { typing.learnFromTyping = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_swear_words),
            stringResource(R.string.keyboard_swear_words_detail),
            swearWords,
        ) { typing.suggestSwearWords = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_popups_title),
            stringResource(R.string.keyboard_popups_detail),
            popups,
        ) { typing.popups = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_show_key_hints_title),
            stringResource(R.string.keyboard_show_key_hints_detail),
            showKeyHints,
        ) { typing.showKeyHints = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_auto_expand_snippets_title),
            stringResource(R.string.keyboard_auto_expand_snippets_detail),
            autoExpandSnippets,
        ) { typing.autoExpandSnippets = it }
        Rule()
        Toggle(
            stringResource(R.string.keyboard_haptics_title),
            stringResource(R.string.keyboard_haptics_detail),
            haptics && hapticIntensity != HapticIntensity.Off,
        ) { enabled ->
            val (nextEnabled, nextIntensity) = reconcileHapticToggle(enabled, sensoryPrefs.hapticIntensity)
            typing.haptics = nextEnabled
            if (nextIntensity != sensoryPrefs.hapticIntensity) {
                sensoryPrefs.hapticIntensity = nextIntensity
            }
        }
    }

    Card {
        Entry(
            title = stringResource(R.string.keyboard_ai_assistant_title),
            note = stringResource(R.string.keyboard_ai_assistant_detail),
            value = "${stringResource(if (hasAiKey) R.string.common_ready else R.string.keyboard_ai_status_key_missing)}  ›",
            action = { open(Page.AiStructuring) },
        )
    }

    Card {
        Entry(
            stringResource(R.string.keyboard_quick_data_title),
            stringResource(R.string.keyboard_quick_data_detail),
            quickEntries.size.toString(),
            action = onQuickOpenToggle,
        )
        if (quickOpen) {
            val presets = listOf(
                stringResource(R.string.keyboard_quick_data_preset_id),
                stringResource(R.string.keyboard_quick_data_preset_email),
                stringResource(R.string.keyboard_quick_data_preset_account),
                stringResource(R.string.keyboard_quick_data_preset_phone),
            )
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (quickEntries.isEmpty()) Label(stringResource(R.string.keyboard_quick_data_empty), size = 13, muted = true)
                quickEntries.forEach { item ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Label(item.label, size = 13, muted = true)
                            Label(item.value, size = 14, lines = 1)
                        }
                        Box(
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(role = Role.Button) {
                                    quickModel.removeQuickData(item.value)
                                    quickModel.flushAsync()
                                    typing.quickDataChangedAt = System.currentTimeMillis()
                                    onQuickEntriesChange(quickModel.quickData())
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                stringResource(R.string.common_delete),
                                size = 13,
                                weight = FontWeight.Medium,
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (preset in presets) {
                        val selected = quickLabel == preset
                        Box(
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colorResource(if (selected) R.color.ink else R.color.modifier))
                                .selectable(selected = selected, role = Role.RadioButton) { onQuickLabelChange(preset) }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                preset,
                                size = 12,
                                inverted = selected,
                                weight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.width(112.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Label(stringResource(R.string.keyboard_quick_data_label_hint), size = 11, muted = true)
                        Box(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                .background(colorResource(R.color.modifier))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            BasicTextField(
                                quickLabel,
                                { onQuickLabelChange(it.take(40)) },
                                singleLine = true,
                                textStyle = TextStyle(color = colorResource(R.color.ink), fontFamily = inter, fontSize = 14.sp),
                                cursorBrush = SolidColor(colorResource(R.color.ink)),
                                modifier = Modifier.fillMaxWidth(),
                                decorationBox = { field ->
                                    Box {
                                        if (quickLabel.isEmpty()) {
                                            Label(stringResource(R.string.keyboard_quick_data_label_hint), size = 14, muted = true)
                                        }
                                        field()
                                    }
                                },
                            )
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Label(stringResource(R.string.common_value), size = 11, muted = true)
                        Box(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                .background(colorResource(R.color.modifier))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            BasicTextField(
                                quickValue,
                                { onQuickValueChange(it.take(160)) },
                                singleLine = true,
                                textStyle = TextStyle(color = colorResource(R.color.ink), fontFamily = inter, fontSize = 14.sp),
                                cursorBrush = SolidColor(colorResource(R.color.ink)),
                                modifier = Modifier.fillMaxWidth(),
                                decorationBox = { field ->
                                    Box {
                                        if (quickValue.isEmpty()) {
                                            Label(stringResource(R.string.common_value), size = 14, muted = true)
                                        }
                                        field()
                                    }
                                },
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ActionButton(
                        text = stringResource(R.string.common_add),
                        modifier = Modifier,
                        primary = true,
                        enabled = quickValue.isNotBlank(),
                        height = 48.dp,
                        fontSize = 14,
                        horizontalPadding = 16.dp,
                    ) {
                        quickModel.putQuickData(quickLabel, quickValue)
                        quickModel.flushAsync()
                        typing.quickDataChangedAt = System.currentTimeMillis()
                        onQuickEntriesChange(quickModel.quickData())
                        onQuickValueChange("")
                    }
                }
            }
        }
    }

    SnippetsExpandableCard(context)
    ClipboardExpandableCard(context)

    val counts = remember(page, quickLoaded, speechRevision, typingRevision) {
        val rules = quickModel.asrAliases().size + quickModel.typingCorrections().size
        val pending = quickModel.pendingConsolidationCount(speech.lastConsolidatedEventTs)
        rules to pending
    }
    val learningSummary = if (counts.first > 0 || counts.second > 0) {
        val rulesLabel = pluralStringResource(R.plurals.keyboard_learning_rules_count, counts.first, counts.first)
        val pendingLabel = pluralStringResource(R.plurals.keyboard_learning_pending_count, counts.second, counts.second)
        stringResource(R.string.keyboard_learning_summary_pair, rulesLabel, pendingLabel)
    } else {
        stringResource(R.string.keyboard_learning_summary_default)
    }
    Card {
        Entry(stringResource(R.string.page_learning), learningSummary, "›") { open(Page.Learning) }
    }

    val klipyStatus = gifKeyStatus(hasCustomKlipyKey, hasEffectiveKlipyKey)
    val giphyStatus = gifKeyStatus(hasCustomGiphyKey, hasEffectiveGiphyKey)
    val latestKlipyDraft by rememberUpdatedState(klipyKeyDraft)
    val latestGiphyDraft by rememberUpdatedState(giphyKeyDraft)
    var klipySaving by remember { mutableStateOf(false) }
    var klipySaveFailed by remember { mutableStateOf(false) }
    var giphySaving by remember { mutableStateOf(false) }
    var giphySaveFailed by remember { mutableStateOf(false) }
    Card {
        Entry(
            stringResource(R.string.keyboard_gif_search_title),
            stringResource(R.string.keyboard_gif_search_summary, klipyStatus, giphyStatus),
            if (gifOpen) "▴" else "▾",
            action = onGifOpenToggle,
        )
        if (gifOpen) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GifProviderKeyEditor(
                    title = stringResource(R.string.keyboard_gif_klipy_title),
                    status = klipyStatus,
                    hasCustom = hasCustomKlipyKey,
                    draft = klipyKeyDraft,
                    saving = klipySaving,
                    saveFailed = klipySaveFailed,
                    onDraftChange = {
                        klipySaveFailed = false
                        onKlipyKeyDraftChange(it.replace("\n", "").replace("\r", ""))
                    },
                    placeholder = stringResource(
                        if (hasCustomKlipyKey) R.string.keyboard_gif_klipy_hint_replace
                        else R.string.keyboard_gif_klipy_hint_optional,
                    ),
                    onSave = {
                        val draft = klipyKeyDraft
                        klipySaving = true
                        klipySaveFailed = false
                        scope.launch {
                            try {
                                val saved = withContext(Dispatchers.IO) { gifPreferences.saveCustomKlipyKey(draft) }
                                if (saved) {
                                    if (latestKlipyDraft == draft) onKlipyKeyDraftChange("")
                                } else {
                                    klipySaveFailed = true
                                }
                            } finally {
                                klipySaving = false
                            }
                        }
                    },
                    onClear = {
                        val draftBeforeClear = klipyKeyDraft
                        klipySaving = true
                        klipySaveFailed = false
                        scope.launch {
                            try {
                                val cleared = withContext(Dispatchers.IO) { gifPreferences.saveCustomKlipyKey(null) }
                                if (cleared) {
                                    if (latestKlipyDraft == draftBeforeClear) onKlipyKeyDraftChange("")
                                } else {
                                    klipySaveFailed = true
                                }
                            } finally {
                                klipySaving = false
                            }
                        }
                    },
                )
                Rule()
                GifProviderKeyEditor(
                    title = stringResource(R.string.keyboard_gif_giphy_title),
                    status = giphyStatus,
                    hasCustom = hasCustomGiphyKey,
                    draft = giphyKeyDraft,
                    saving = giphySaving,
                    saveFailed = giphySaveFailed,
                    onDraftChange = {
                        giphySaveFailed = false
                        onGiphyKeyDraftChange(it.replace("\n", "").replace("\r", ""))
                    },
                    placeholder = stringResource(
                        if (hasCustomGiphyKey) R.string.keyboard_gif_giphy_hint_replace
                        else R.string.keyboard_gif_giphy_hint_optional,
                    ),
                    onSave = {
                        val draft = giphyKeyDraft
                        giphySaving = true
                        giphySaveFailed = false
                        scope.launch {
                            try {
                                val saved = withContext(Dispatchers.IO) { gifPreferences.saveCustomGiphyKey(draft) }
                                if (saved) {
                                    if (latestGiphyDraft == draft) onGiphyKeyDraftChange("")
                                } else {
                                    giphySaveFailed = true
                                }
                            } finally {
                                giphySaving = false
                            }
                        }
                    },
                    onClear = {
                        val draftBeforeClear = giphyKeyDraft
                        giphySaving = true
                        giphySaveFailed = false
                        scope.launch {
                            try {
                                val cleared = withContext(Dispatchers.IO) { gifPreferences.saveCustomGiphyKey(null) }
                                if (cleared) {
                                    if (latestGiphyDraft == draftBeforeClear) onGiphyKeyDraftChange("")
                                } else {
                                    giphySaveFailed = true
                                }
                            } finally {
                                giphySaving = false
                            }
                        }
                    },
                )
                Label(
                    stringResource(R.string.keyboard_gif_privacy_note),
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
        BasicTextField(
            value = practice,
            onValueChange = onPracticeChange,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 16.sp),
            cursorBrush = SolidColor(ink),
            decorationBox = { field ->
                Box {
                    if (practice.isEmpty()) Label(stringResource(R.string.keyboard_practice_hint), muted = true)
                    field()
                }
            },
        )
    }
}

@Composable
private fun gifKeyStatus(hasCustom: Boolean, hasEffective: Boolean): String = stringResource(
    when {
        hasCustom -> R.string.keyboard_gif_key_custom
        hasEffective -> R.string.keyboard_gif_key_builtin
        else -> R.string.keyboard_gif_key_none
    },
)

@Composable
private fun GifProviderKeyEditor(
    title: String,
    status: String,
    hasCustom: Boolean,
    draft: String,
    saving: Boolean,
    saveFailed: Boolean,
    onDraftChange: (String) -> Unit,
    placeholder: String,
    onSave: () -> Unit,
    onClear: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Label(title, modifier = Modifier.weight(1f), size = 14, weight = FontWeight.Medium)
            Label(status, size = 12, muted = true)
        }
        InputBox(
            value = draft,
            onValueChange = onDraftChange,
            placeholder = placeholder,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
            ),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val canSave = !saving && draft.isNotBlank()
            val canClear = !saving && (hasCustom || draft.isNotEmpty())
            ActionButton(
                stringResource(R.string.common_save),
                modifier = Modifier.weight(1f),
                primary = true,
                enabled = canSave,
                height = 48.dp,
                fontSize = 14,
                onClick = onSave,
            )
            ActionButton(
                stringResource(R.string.common_clear),
                modifier = Modifier.weight(1f),
                enabled = canClear,
                height = 48.dp,
                fontSize = 14,
                onClick = onClear,
            )
        }
        if (saveFailed) {
            Label(
                stringResource(R.string.keyboard_gif_key_save_failed),
                size = 13,
                muted = true,
                lines = 2,
            )
        }
    }
}

/** Settings › Keyboard › Keyboard height: a thin, accent-coloured slider over 80–130 % and a Reset to 100 %. */
@Composable
private fun HeightCard(height: Int, accent: Color, change: (Int) -> Unit) {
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
                label = stringResource(R.string.settings_keyboard_height),
                steps = (levels.size - 2).coerceAtLeast(0),
            )
            val atDefault = displayHeight == KeyboardHeight.DEFAULT
            ActionButton(stringResource(R.string.settings_keyboard_height_reset), enabled = !atDefault) {
                commitHeight(KeyboardHeight.DEFAULT)
            }
        }
    }
}
