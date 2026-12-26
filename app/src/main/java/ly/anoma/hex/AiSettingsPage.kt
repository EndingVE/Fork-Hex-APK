package ly.anoma.hex

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.speech.AiConfig
import ly.anoma.hex.speech.AiPreset
import ly.anoma.hex.speech.CompletionOutcome
import ly.anoma.hex.speech.FallbackReason
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.RewriteCancel
import ly.anoma.hex.speech.RewritePolicy
import ly.anoma.hex.speech.SpeechPreferences

internal val AI_PREVIEW_MODE_OPTIONS = listOf("smart", "always", "direct")

internal fun normalizeAiPreviewMode(mode: String?): String =
    mode?.trim()?.lowercase()?.takeIf { it in SpeechPreferences.VALID_AI_PREVIEW_MODES }
        ?: SpeechPreferences.DEFAULT_AI_PREVIEW_MODE

@StringRes
internal fun aiPreviewModeLabelRes(mode: String): Int = when (normalizeAiPreviewMode(mode)) {
    "always" -> R.string.ai_preview_mode_always
    "direct" -> R.string.ai_preview_mode_direct
    else -> R.string.ai_preview_mode_smart
}

@StringRes
internal fun aiPreviewModeSummaryRes(mode: String): Int = when (normalizeAiPreviewMode(mode)) {
    "always" -> R.string.ai_preview_mode_always_summary
    "direct" -> R.string.ai_preview_mode_direct_summary
    else -> R.string.ai_preview_mode_smart_summary
}

@StringRes
internal fun FallbackReason.errorLabelRes(): Int = when (this) {
    FallbackReason.MissingKey -> R.string.ai_err_missing_key
    FallbackReason.KeystoreLocked -> R.string.ai_bar_err_keystore_locked
    FallbackReason.KeystoreInvalidated -> R.string.ai_bar_err_keystore_invalidated
    FallbackReason.AuthRejected -> R.string.ai_err_auth_rejected
    FallbackReason.Forbidden -> R.string.ai_err_forbidden
    FallbackReason.ModelNotFound -> R.string.ai_err_model_not_found
    FallbackReason.RateLimited -> R.string.ai_err_rate_limited
    FallbackReason.Timeout -> R.string.ai_err_timeout
    FallbackReason.ServerError -> R.string.ai_err_server_error
    FallbackReason.NetworkError -> R.string.ai_err_network_error
    FallbackReason.InvalidResponse -> R.string.ai_err_invalid_response
    FallbackReason.Cancelled -> R.string.ai_err_cancelled
}

internal fun formatRewriteFailureDetail(reasonLabel: String, message: String, status: Int): String {
    val clean = message.trim()
    return when {
        clean.isNotEmpty() && !clean.equals(reasonLabel, ignoreCase = true) -> "$reasonLabel · $clean"
        status > 0 -> "$reasonLabel ($status)"
        else -> reasonLabel
    }
}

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
    aiPreviewMode: String,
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
    val defaultSandboxSample = stringResource(R.string.ai_sandbox_default_sample)
    var sandboxDraft by rememberSaveable { mutableStateOf(defaultSandboxSample) }
    var sandboxBusy by remember { mutableStateOf(false) }
    var sandboxOutput by remember { mutableStateOf<String?>(null) }
    var sandboxError by remember { mutableStateOf<String?>(null) }
    var aiKeySaving by remember { mutableStateOf(false) }
    var aiKeySaveFailed by remember { mutableStateOf(false) }
    val latestAiKeyDraft by rememberUpdatedState(aiKeyDraft)
    var testJob by remember { mutableStateOf<Job?>(null) }
    var sandboxCancel by remember { mutableStateOf<RewriteCancel?>(null) }
    var activeTestCancel by remember { mutableStateOf<RewriteCancel?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            flushAiInstructionsDraft()
            val pendingTest = activeTestCancel
            activeTestCancel = null
            if (pendingTest != null) {
                pendingTest.cancel()
                onAiTestingChange(false)
            }
            testJob?.cancel()
            sandboxCancel?.cancel()
        }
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
        val normalizedMode = normalizeAiPreviewMode(aiPreviewMode)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.ai_preview_mode_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.ai_preview_mode_detail), size = 13, muted = true)
            }
            PillSelectorRow(
                options = AI_PREVIEW_MODE_OPTIONS,
                selected = normalizedMode,
                labelOf = { stringResource(aiPreviewModeLabelRes(it)) },
                onSelect = { speech.aiPreviewMode = it },
            )
            Label(stringResource(aiPreviewModeSummaryRes(normalizedMode)), size = 12, muted = true, lines = 2)
        }
    }
    Card {
        Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 6.dp)) {
            Label(stringResource(R.string.ai_preset_header), weight = FontWeight.Medium)
            Label(stringResource(R.string.ai_preset_header_detail), size = 13, muted = true)
        }
        AiPreset.entries.forEachIndexed { i, preset ->
            if (i != 0) Rule()
            SelectableEntry(
                title = stringResource(preset.labelRes()),
                selected = preset == aiPreset,
                note = stringResource(preset.summaryRes()),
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
                    pluralStringResource(R.plurals.ai_custom_instructions_detail, AiConfig.MAX_CUSTOM_INSTRUCTIONS, AiConfig.MAX_CUSTOM_INSTRUCTIONS),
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
                modifier = Modifier.fillMaxWidth(),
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
                onValueChange = {
                    aiKeySaveFailed = false
                    onAiKeyDraftChange(it.replace("\n", "").replace("\r", ""))
                },
                placeholder = stringResource(
                    if (hasAiKey) R.string.ai_api_key_hint_replace else R.string.ai_api_key_hint_paste,
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                fontSize = 15,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val canSave = !aiKeySaving && aiKeyDraft.isNotBlank()
                val canClear = !aiKeySaving && (hasAiKey || aiKeyDraft.isNotEmpty())
                ActionButton(
                    stringResource(R.string.common_save),
                    modifier = Modifier.weight(1f),
                    primary = true,
                    enabled = canSave,
                ) {
                    val draft = aiKeyDraft
                    aiKeySaving = true
                    aiKeySaveFailed = false
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) { speech.saveApiKey(draft) }
                        if (saved) {
                            OpenCodeGoRewriter.shared(context).resetCircuit()
                            if (latestAiKeyDraft == draft) onAiKeyDraftChange("")
                            onAiTestStatusChange(null)
                            aiKeySaveFailed = false
                        } else {
                            aiKeySaveFailed = true
                        }
                        aiKeySaving = false
                    }
                }
                ActionButton(
                    stringResource(R.string.common_clear),
                    modifier = Modifier.weight(1f),
                    enabled = canClear,
                ) {
                    val draftBeforeClear = aiKeyDraft
                    aiKeySaving = true
                    aiKeySaveFailed = false
                    scope.launch {
                        val cleared = withContext(Dispatchers.IO) { speech.saveApiKey(null) }
                        if (cleared) {
                            OpenCodeGoRewriter.shared(context).resetCircuit()
                            if (latestAiKeyDraft == draftBeforeClear) onAiKeyDraftChange("")
                            onAiTestStatusChange(null)
                            aiKeySaveFailed = false
                        } else {
                            aiKeySaveFailed = true
                        }
                        aiKeySaving = false
                    }
                }
            }
            if (aiKeySaveFailed) {
                Label(
                    stringResource(R.string.ai_api_key_save_failed),
                    size = 13,
                    muted = true,
                    lines = 2,
                )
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
            SelectableEntry(
                title = candidate,
                selected = candidate == aiModel,
            ) {
                if (candidate != speech.aiModel) {
                    speech.aiModel = candidate
                    OpenCodeGoRewriter.shared(context).resetCircuit()
                }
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
                height = 48.dp,
                fontSize = 14,
                horizontalPadding = 14.dp,
            ) {
                val nextModel = aiCustomModelDraft.trim()
                if (nextModel.isNotEmpty() && nextModel != speech.aiModel) {
                    speech.aiModel = nextModel
                    OpenCodeGoRewriter.shared(context).resetCircuit()
                }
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
                val isSavedKey = draftSnap.isEmpty()
                val modelSnap = aiModel
                activeTestCancel?.cancel()
                val testCancel = RewriteCancel()
                activeTestCancel = testCancel
                testJob?.cancel()
                testJob = scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val key = draftSnap.ifEmpty { speech.readApiKey().orEmpty() }
                            OpenCodeGoRewriter.shared(context).testConnection(
                                key,
                                modelSnap,
                                isSavedKey = isSavedKey,
                                cancel = testCancel,
                            )
                        }
                        if (!isActive || testCancel.cancelled || activeTestCancel !== testCancel) return@launch
                        when (result) {
                            is OpenCodeGoRewriter.ConnectionTestResult.Ok -> {
                                if (isSavedKey) {
                                    speech.aiCachedModels = result.models
                                }
                                onAiTestStatusChange(
                                    context.getString(R.string.ai_test_connected, result.latencyMs, result.model),
                                )
                            }
                            is OpenCodeGoRewriter.ConnectionTestResult.Failure -> {
                                onAiTestStatusChange(result.message)
                            }
                        }
                    } finally {
                        if (activeTestCancel === testCancel) {
                            activeTestCancel = null
                            onAiTestingChange(false)
                        }
                    }
                }
            }
            aiTestStatus?.let { status ->
                Label(status, size = 13, muted = true, lines = 3)
            }
        }
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.ai_sandbox_title), weight = FontWeight.Medium)
                Label(
                    stringResource(
                        if (hasAiKey) R.string.ai_sandbox_detail else R.string.ai_sandbox_missing_key,
                    ),
                    size = 13,
                    muted = true,
                )
            }
            InputBox(
                value = sandboxDraft,
                onValueChange = { sandboxDraft = it.take(600) },
                placeholder = stringResource(R.string.ai_sandbox_placeholder),
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )
            val canRunSandbox = !sandboxBusy && hasAiKey && sandboxDraft.isNotBlank()
            ActionButton(
                text = stringResource(if (sandboxBusy) R.string.ai_sandbox_running else R.string.ai_sandbox_button),
                primary = true,
                enabled = canRunSandbox,
            ) {
                flushAiInstructionsDraft()
                val sample = sandboxDraft.trim()
                val modelSnap = aiModel
                val optionsSnap = speech.options(
                    nextEnglish = null,
                    allowCloudRewrite = true,
                ).copy(
                    aiRewrite = true,
                    aiModel = modelSnap,
                    aiPreset = aiPreset,
                    aiInstructions = aiInstructionsDraft.trim().take(AiConfig.MAX_CUSTOM_INSTRUCTIONS),
                    shareEditorContext = false,
                    cloudBeforeCursor = null,
                    fieldHint = null,
                    fieldLabel = null,
                    styleProfile = "",
                )
                sandboxBusy = true
                sandboxOutput = null
                sandboxError = null
                sandboxCancel?.cancel()
                val cancelHolder = RewriteCancel()
                sandboxCancel = cancelHolder
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        OpenCodeGoRewriter.shared(context).completeText(
                            systemPrompt = RewritePolicy.systemPrompt(optionsSnap),
                            userPrompt = RewritePolicy.userPrompt(sample, optionsSnap),
                            model = modelSnap,
                            maxTokens = RewritePolicy.dynamicMaxTokens(sample),
                            temperature = 0.15,
                            budgetMs = maxOf(AiConfig.TOTAL_BUDGET_MS, 15_000L),
                            readMs = AiConfig.TEST_READ_TIMEOUT_MS,
                            firstTokenMs = AiConfig.TEST_READ_TIMEOUT_MS.toLong(),
                            stream = true,
                            cancel = cancelHolder,
                        )
                    }
                    if (!isActive || cancelHolder.cancelled) return@launch
                    when (outcome) {
                        is CompletionOutcome.Ok -> {
                            sandboxOutput = RewritePolicy.sanitizeOutput(outcome.text, originalTranscript = sample)
                        }
                        is CompletionOutcome.Failed -> {
                            val reasonLabel = context.getString(outcome.reason.errorLabelRes())
                            val detail = formatRewriteFailureDetail(reasonLabel, outcome.message, outcome.status)
                            sandboxError = context.getString(R.string.ai_sandbox_error_prefix, detail)
                        }
                    }
                    sandboxBusy = false
                }
            }
            sandboxOutput?.let { output ->
                Box(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colorResource(R.color.modifier))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Label(stringResource(R.string.ai_sandbox_result_label), size = 12, muted = true, weight = FontWeight.Medium)
                        Label(output, size = 14, lines = 8)
                    }
                }
            }
            sandboxError?.let { err ->
                Label(err, size = 13, muted = true, lines = 4)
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
            SelectableEntry(
                title = stringResource(preset.labelRes()),
                selected = preset == aiPreset,
                note = stringResource(preset.summaryRes()),
            ) {
                speech.aiPreset = preset
                onDone()
            }
        }
    }
}
