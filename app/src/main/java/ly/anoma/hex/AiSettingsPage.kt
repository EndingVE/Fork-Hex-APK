package ly.anoma.hex

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.speech.AiConfig
import ly.anoma.hex.speech.AiPreset
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.SpeechPreferences

@StringRes
internal fun AiPreset.labelRes(): Int = when (this) {
    AiPreset.Auto -> R.string.ai_preset_auto_label
    AiPreset.Structured -> R.string.ai_preset_structured_label
    AiPreset.Checklist -> R.string.ai_preset_checklist_label
    AiPreset.Message -> R.string.ai_preset_message_label
    AiPreset.Email -> R.string.ai_preset_email_label
    AiPreset.Prompt -> R.string.ai_preset_prompt_label
}

@StringRes
internal fun AiPreset.summaryRes(): Int = when (this) {
    AiPreset.Auto -> R.string.ai_preset_auto_summary
    AiPreset.Structured -> R.string.ai_preset_structured_summary
    AiPreset.Checklist -> R.string.ai_preset_checklist_summary
    AiPreset.Message -> R.string.ai_preset_message_summary
    AiPreset.Email -> R.string.ai_preset_email_summary
    AiPreset.Prompt -> R.string.ai_preset_prompt_summary
}

@Composable
internal fun AiStructuringPage(
    context: Context,
    speech: SpeechPreferences,
    aiRewrite: Boolean,
    aiShareEditorContext: Boolean,
    aiPreset: AiPreset,
    aiModel: String,
    aiCachedModels: List<String>,
    hasAiKey: Boolean,
    aiKeyPreview: String?,
    aiKeyDraft: String,
    onAiKeyDraftChange: (String) -> Unit,
    aiCustomModelDraft: String,
    onAiCustomModelDraftChange: (String) -> Unit,
    aiInstructionsDraft: String,
    onAiInstructionsDraftChange: (String) -> Unit,
    flushAiInstructionsDraft: () -> Unit,
    aiTesting: Boolean,
    onAiTestingChange: (Boolean) -> Unit,
    aiTestStatus: String?,
    onAiTestStatusChange: (String?) -> Unit,
) {
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose { flushAiInstructionsDraft() }
    }
    Card {
        Toggle(
            stringResource(R.string.page_ai_structuring),
            stringResource(if (hasAiKey) R.string.ai_toggle_detail_ready else R.string.ai_toggle_detail_missing_key),
            on = aiRewrite && hasAiKey,
            enabled = hasAiKey,
        ) { enabled ->
            speech.aiRewrite = enabled
            if (enabled) OpenCodeGoRewriter.shared(context).resetCircuit()
        }
        Rule()
        Toggle(
            stringResource(R.string.ai_share_context_title),
            stringResource(R.string.ai_share_context_detail),
            on = aiShareEditorContext,
            enabled = aiRewrite && hasAiKey,
        ) { speech.aiShareEditorContext = it }
    }
    Card {
        Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 6.dp)) {
            Label(stringResource(R.string.ai_preset_header), weight = FontWeight.Medium)
            Label(stringResource(R.string.ai_preset_header_detail), size = 13, muted = true)
        }
        AiPreset.entries.forEachIndexed { i, preset ->
            if (i != 0) Rule()
            Entry(
                stringResource(preset.labelRes()),
                stringResource(preset.summaryRes()),
                if (preset == aiPreset) "✓" else "",
            ) {
                speech.aiPreset = preset
            }
        }
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column {
                Label(stringResource(R.string.ai_custom_instructions_title), weight = FontWeight.Medium)
                Label(
                    stringResource(R.string.ai_custom_instructions_detail, AiConfig.MAX_CUSTOM_INSTRUCTIONS),
                    size = 13,
                    muted = true,
                )
            }
            InputBox(
                value = aiInstructionsDraft,
                onValueChange = { input ->
                    onAiInstructionsDraftChange(input.take(AiConfig.MAX_CUSTOM_INSTRUCTIONS))
                },
                placeholder = stringResource(R.string.ai_custom_instructions_hint),
                maxLines = 3,
            )
        }
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.ai_api_key_title), weight = FontWeight.Medium)
                Label(
                    if (hasAiKey) {
                        stringResource(R.string.ai_api_key_saved, aiKeyPreview ?: "••••")
                    } else {
                        stringResource(R.string.ai_api_key_empty)
                    },
                    size = 13,
                    muted = true,
                )
            }
            InputBox(
                value = aiKeyDraft,
                onValueChange = { onAiKeyDraftChange(it.replace("\n", "").replace("\r", "")) },
                placeholder = stringResource(
                    if (hasAiKey) R.string.ai_api_key_hint_replace else R.string.ai_api_key_hint_paste,
                ),
                singleLine = true,
                fontSize = 15,
                visualTransformation = PasswordVisualTransformation(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val canSave = aiKeyDraft.isNotBlank()
                val canClear = hasAiKey || aiKeyDraft.isNotEmpty()
                ActionButton(
                    stringResource(R.string.common_save),
                    modifier = Modifier.weight(1f),
                    primary = true,
                    enabled = canSave,
                ) {
                    speech.saveApiKey(aiKeyDraft)
                    OpenCodeGoRewriter.shared(context).resetCircuit()
                    onAiKeyDraftChange("")
                    onAiTestStatusChange(null)
                }
                ActionButton(
                    stringResource(R.string.common_clear),
                    modifier = Modifier.weight(1f),
                    enabled = canClear,
                ) {
                    speech.saveApiKey(null)
                    OpenCodeGoRewriter.shared(context).resetCircuit()
                    onAiKeyDraftChange("")
                    onAiTestStatusChange(null)
                }
            }
        }
    }
    Card {
        val models = remember(aiCachedModels, aiModel) {
            (AiConfig.CURATED_MODELS + aiCachedModels + listOf(aiModel)).distinct()
        }
        Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 6.dp)) {
            Label(stringResource(R.string.ai_model_title), weight = FontWeight.Medium)
            Label(stringResource(R.string.ai_model_detail), size = 13, muted = true)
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
                onValueChange = { onAiCustomModelDraftChange(it.replace("\n", "").replace("\r", "")) },
                placeholder = stringResource(R.string.ai_custom_model_hint),
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            val canUse = aiCustomModelDraft.isNotBlank()
            ActionButton(
                text = stringResource(R.string.common_use),
                modifier = Modifier,
                primary = true,
                enabled = canUse,
                height = 40.dp,
                fontSize = 14,
                horizontalPadding = 14.dp,
            ) {
                speech.aiModel = aiCustomModelDraft
                onAiCustomModelDraftChange("")
            }
        }
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val canTest = !aiTesting && (hasAiKey || aiKeyDraft.isNotBlank())
            val testingLabel = stringResource(R.string.ai_testing)
            ActionButton(
                text = stringResource(if (aiTesting) R.string.ai_testing else R.string.ai_test_connection),
                primary = true,
                enabled = canTest,
            ) {
                onAiTestingChange(true)
                onAiTestStatusChange(testingLabel)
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
                            onAiTestStatusChange(
                                context.getString(R.string.ai_test_connected, result.latencyMs, result.model),
                            )
                        }
                        is OpenCodeGoRewriter.ConnectionTestResult.Failure -> {
                            onAiTestStatusChange(result.message)
                        }
                    }
                    onAiTestingChange(false)
                }
            }
            aiTestStatus?.let { status ->
                Label(status, size = 13, muted = true, lines = 3)
            }
        }
    }
    Label(
        stringResource(
            if (aiShareEditorContext) R.string.ai_privacy_note_with_context
            else R.string.ai_privacy_note_without_context,
        ),
        size = 13,
        muted = true,
        lines = 6,
    )
}

@Composable
internal fun AiPresetsPage(
    speech: SpeechPreferences,
    aiPreset: AiPreset,
    onDone: () -> Unit,
) {
    Card {
        AiPreset.entries.forEachIndexed { i, preset ->
            if (i != 0) Rule()
            Entry(
                stringResource(preset.labelRes()),
                stringResource(preset.summaryRes()),
                if (preset == aiPreset) "✓" else "",
            ) {
                speech.aiPreset = preset
                onDone()
            }
        }
    }
}
