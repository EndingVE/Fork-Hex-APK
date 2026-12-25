package ly.anoma.hex

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ly.anoma.hex.speech.AiPreset
import ly.anoma.hex.speech.CohereEngine
import ly.anoma.hex.speech.DictationLanguage
import ly.anoma.hex.speech.ModelStore
import ly.anoma.hex.speech.OrukeetEngine
import ly.anoma.hex.speech.SpeechModel
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.speech.Whisper

internal val VAD_AUTO_STOP_OPTIONS = listOf(0, 2, 3, 4)

internal fun normalizeVadAutoStopSec(sec: Int): Int =
    if (sec in SpeechPreferences.VALID_VAD_AUTO_STOP_SECS) sec else 0

internal fun formatVadAutoStopLabel(sec: Int, offLabel: String): String {
    val clean = normalizeVadAutoStopSec(sec)
    return if (clean == 0) offLabel else "$clean s"
}

@Composable
internal fun DictationPage(
    speech: SpeechPreferences,
    automatic: DictationLanguage,
    activeModel: SpeechModel,
    modelStates: Map<SpeechModel, ModelStore.State>,
    selectedLanguage: DictationLanguage?,
    bilingualDictation: Boolean,
    vadAutoStopSec: Int,
    translate: Boolean,
    lowercase: Boolean,
    endWithPeriod: Boolean,
    formatLists: Boolean,
    spokenPunctuation: Boolean,
    customVocabulary: Boolean,
    vocabularyDraft: String,
    onVocabularyDraftChange: (String) -> Unit,
    flushVocabularyDraft: () -> Unit,
    aiRewrite: Boolean,
    aiPreset: AiPreset,
    aiModel: String,
    hasAiKey: Boolean,
    open: (Page) -> Unit,
) {
    Card {
        val presetLabel = stringResource(aiPreset.labelRes())
        val aiDetail = when {
            aiRewrite && hasAiKey -> stringResource(R.string.dictation_ai_detail_active, presetLabel, aiModel)
            hasAiKey -> stringResource(R.string.dictation_ai_detail_off, aiModel)
            else -> stringResource(R.string.dictation_ai_detail_empty)
        }
        Entry(
            stringResource(R.string.page_ai_structuring),
            aiDetail,
            if (aiRewrite && hasAiKey) "${stringResource(R.string.common_on)}  ›" else "›",
        ) { open(Page.AiStructuring) }
        if (aiRewrite && hasAiKey) {
            Rule()
            Entry(
                stringResource(R.string.page_ai_presets),
                stringResource(aiPreset.summaryRes()),
                "$presetLabel  ›",
            ) { open(Page.AiPresets) }
        }
        Rule()
        Entry(
            stringResource(R.string.page_language),
            if (selectedLanguage == null) automatic.label else null,
            selectedLanguage?.label ?: stringResource(R.string.common_automatic),
        ) { open(Page.Language) }
        val loadingEntry = modelStates.entries.firstOrNull { it.value is ModelStore.State.Loading }
        val modelDetail = when (val loading = loadingEntry?.value) {
            is ModelStore.State.Loading ->
                stringResource(R.string.dictation_model_downloading, loadingEntry.key.label, loading.percent)
            else -> "${activeModel.label} · ${activeModel.sizeLabel}"
        }
        Rule()
        Entry(stringResource(R.string.dictation_model_title), modelDetail, "›") { open(Page.Models) }
    }
    Card {
        Toggle(
            stringResource(R.string.dictation_format_lists),
            stringResource(R.string.dictation_format_lists_detail),
            formatLists,
        ) { speech.formatLists = it }
        Rule()
        Toggle(
            stringResource(R.string.dictation_spoken_punctuation),
            stringResource(R.string.dictation_spoken_punctuation_detail),
            spokenPunctuation,
        ) { speech.spokenPunctuation = it }
        Rule()
        Toggle(
            stringResource(R.string.dictation_end_with_period),
            stringResource(R.string.dictation_end_with_period_detail),
            endWithPeriod,
        ) { speech.endWithPeriod = it }
        Rule()
        Toggle(
            stringResource(R.string.dictation_lowercase),
            stringResource(R.string.dictation_lowercase_detail),
            lowercase,
        ) { speech.lowercase = it }
    }
    Card {
        Toggle(
            stringResource(R.string.dictation_translate),
            stringResource(R.string.dictation_translate_detail),
            translate,
        ) { speech.translation = it }
        Rule()
        Toggle(
            stringResource(R.string.dictation_bilingual_title),
            stringResource(R.string.dictation_bilingual_detail),
            bilingualDictation,
        ) { speech.bilingualDictation = it }
        Rule()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.dictation_vad_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.dictation_vad_detail), size = 13, muted = true)
            }
            val offLabel = stringResource(R.string.dictation_vad_off)
            PillSelectorRow(
                options = VAD_AUTO_STOP_OPTIONS,
                selected = normalizeVadAutoStopSec(vadAutoStopSec),
                labelOf = { sec ->
                    if (sec == 0) offLabel else stringResource(R.string.dictation_vad_seconds, sec)
                },
                onSelect = { speech.vadAutoStopSec = it },
            )
        }
        Rule()
        Toggle(
            stringResource(R.string.dictation_vocabulary),
            stringResource(R.string.dictation_vocabulary_detail),
            customVocabulary,
        ) { speech.customVocabulary = it }
        if (customVocabulary) {
            DisposableEffect(Unit) {
                onDispose { flushVocabularyDraft() }
            }
            val ink = colorResource(R.color.ink)
            BasicTextField(
                value = vocabularyDraft,
                onValueChange = onVocabularyDraftChange,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 14.dp),
                textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 16.sp),
                cursorBrush = SolidColor(ink),
                decorationBox = { field ->
                    Box {
                        if (vocabularyDraft.isEmpty()) Label(stringResource(R.string.dictation_vocabulary_hint), muted = true)
                        field()
                    }
                },
            )
        }
    }
}

@Composable
internal fun DictationModelsPage(
    speech: SpeechPreferences,
    activeModel: SpeechModel,
    modelStates: Map<SpeechModel, ModelStore.State>,
    confirmDeleteModel: SpeechModel?,
    onConfirmDeleteModelChange: (SpeechModel?) -> Unit,
    downloadModel: (SpeechModel) -> Unit,
    cancelDownload: (SpeechModel) -> Unit,
    deleteModel: (SpeechModel) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ink = colorResource(R.color.ink)
    val track = colorResource(R.color.modifier)

    listOf(SpeechModel.Orukeet, SpeechModel.CohereNano, SpeechModel.WhisperSmall, SpeechModel.WhisperTiny).forEach { candidate ->
        val state = modelStates[candidate]
            ?: if (candidate.downloadable) ModelStore.State.Available else ModelStore.State.Ready
        val isActive = candidate == activeModel
        val note = stringResource(
            when (candidate) {
                SpeechModel.Orukeet -> R.string.model_note_orukeet
                SpeechModel.CohereNano -> R.string.model_note_cohere
                SpeechModel.WhisperSmall -> R.string.model_note_whisper_small
                SpeechModel.WhisperTiny -> R.string.model_note_whisper_tiny
            },
        )
        val statusText = when {
            isActive -> stringResource(R.string.common_in_use)
            state is ModelStore.State.Loading -> "${state.percent}%"
            state == ModelStore.State.Ready ->
                stringResource(if (candidate.downloadable) R.string.common_ready else R.string.model_status_bundled)
            else -> candidate.sizeLabel
        }
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Label(candidate.label, modifier = Modifier.weight(1f), weight = FontWeight.Medium)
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
                            Label(stringResource(R.string.model_download_interrupted), size = 13, muted = true, lines = 2)
                        }
                        ActionButton(
                            text = if (state == ModelStore.State.Retry) {
                                stringResource(R.string.model_retry_button)
                            } else {
                                stringResource(R.string.model_download_button, candidate.sizeLabel)
                            },
                            primary = true,
                        ) { downloadModel(candidate) }
                    }
                    is ModelStore.State.Loading -> {
                        Box(
                            Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(track),
                        ) {
                            Box(
                                Modifier.fillMaxHeight()
                                    .fillMaxWidth(state.percent.coerceIn(0, 100) / 100f)
                                    .background(ink),
                            )
                        }
                        ActionButton(stringResource(R.string.model_cancel_download)) { cancelDownload(candidate) }
                    }
                    ModelStore.State.Ready -> {
                        if (confirmDeleteModel == candidate) {
                            Label(
                                stringResource(R.string.model_confirm_delete, candidate.label, candidate.sizeLabel),
                                weight = FontWeight.Medium,
                            )
                            ConfirmButtons(
                                confirmLabel = stringResource(R.string.common_delete),
                                onCancel = { onConfirmDeleteModelChange(null) },
                                onConfirm = {
                                    onConfirmDeleteModelChange(null)
                                    deleteModel(candidate)
                                },
                            )
                        } else {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ActionButton(
                                    text = stringResource(if (isActive) R.string.model_in_use_check else R.string.common_use),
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
                                    ActionButton(stringResource(R.string.common_delete), modifier = Modifier.weight(1f)) {
                                        onConfirmDeleteModelChange(candidate)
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
        stringResource(R.string.model_footer_note),
        size = 13,
        muted = true,
        lines = 4,
    )
}
