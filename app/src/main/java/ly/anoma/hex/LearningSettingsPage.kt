package ly.anoma.hex

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.speech.ConsolidationStatus
import ly.anoma.hex.speech.LearningConsolidator
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingPreferences

private enum class LearningTab { Aliases, Typing, History }

@Composable
internal fun LearningPage(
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
    val consolidatingText = stringResource(R.string.learning_consolidating)

    Card {
        Toggle(
            stringResource(R.string.keyboard_learn_from_typing),
            stringResource(R.string.learning_toggle_detail),
            learnFromTyping,
        ) { typing.learnFromTyping = it }
        Rule()
        Toggle(
            stringResource(R.string.learning_consolidation_title),
            stringResource(
                if (hasAiKey) R.string.learning_consolidation_detail_ready
                else R.string.learning_consolidation_detail_missing_key,
            ),
            aiConsolidation && hasAiKey,
            enabled = hasAiKey,
        ) { speech.aiConsolidation = it }
        Rule()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(
                text = stringResource(if (consolidating) R.string.learning_consolidating else R.string.learning_consolidate_now),
                primary = true,
                enabled = !consolidating && hasAiKey,
            ) {
                flushStyleDraft()
                consolidating = true
                consolidationStatus = consolidatingText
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
                            if (status.rulesApplied == 1) {
                                context.getString(R.string.learning_consolidated_one)
                            } else {
                                context.getString(R.string.learning_consolidated_other, status.rulesApplied)
                            }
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
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Label(stringResource(R.string.learning_style_title), weight = FontWeight.Medium)
                    Label(stringResource(R.string.learning_style_detail), size = 13, muted = true)
                }
                if (styleDraft.isNotEmpty()) {
                    Label(
                        stringResource(R.string.common_clear),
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
                placeholder = stringResource(R.string.learning_style_hint),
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
                        LearningTab.Aliases -> stringResource(R.string.learning_tab_aliases, aliases.size)
                        LearningTab.Typing -> stringResource(R.string.learning_tab_typing, typingPairs.size)
                        LearningTab.History -> stringResource(R.string.learning_tab_history, history.size)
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
                val emptyText = stringResource(
                    when (selectedTab) {
                        LearningTab.Aliases -> R.string.learning_empty_aliases
                        LearningTab.Typing -> R.string.learning_empty_typing
                        LearningTab.History -> R.string.learning_empty_history
                    },
                )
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
                        text = if (showAll) {
                            stringResource(R.string.learning_show_less)
                        } else {
                            stringResource(R.string.learning_show_all, totalCount)
                        },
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
                stringResource(R.string.learning_clear_all_title),
                stringResource(
                    if (clearedNotice) R.string.learning_clear_all_cleared else R.string.learning_clear_all_detail,
                ),
                if (clearedNotice) "✓" else "",
                action = {
                    confirmClear = true
                    clearedNotice = false
                },
            )
        } else {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Label(stringResource(R.string.learning_clear_confirm_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.learning_clear_confirm_body), size = 13, muted = true, lines = 3)
                ConfirmButtons(
                    confirmLabel = stringResource(if (clearing) R.string.learning_clearing else R.string.common_clear),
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

@Composable
private fun LearningRuleRow(title: String, meta: String, onDelete: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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
            Label(stringResource(R.string.common_delete), size = 13, weight = FontWeight.Medium)
        }
    }
}
