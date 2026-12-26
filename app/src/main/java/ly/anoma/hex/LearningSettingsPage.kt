package ly.anoma.hex

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import ly.anoma.hex.speech.ConsolidationErrorCode
import ly.anoma.hex.speech.ConsolidationSkipReason
import ly.anoma.hex.speech.ConsolidationStatus
import ly.anoma.hex.speech.EditorContextSanitizer
import ly.anoma.hex.speech.LearningConsolidator
import ly.anoma.hex.speech.OpenCodeGoRewriter
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.typing.TypingPreferences

private enum class LearningTab { Aliases, Typing, History }
private enum class LearningAddMode { Word, Alias }
private const val MAX_BACKUP_READ_CHARS = 2_000_000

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
    var addMode by rememberSaveable { mutableStateOf(LearningAddMode.Word) }
    var selectedLang by rememberSaveable {
        mutableStateOf(if (speech.spoken.code == "en") "en" else "es")
    }
    var wordDraft by rememberSaveable { mutableStateOf("") }
    var aliasFromDraft by rememberSaveable { mutableStateOf("") }
    var aliasToDraft by rememberSaveable { mutableStateOf("") }
    var addStatus by remember { mutableStateOf<String?>(null) }
    var wordQuery by rememberSaveable { mutableStateOf("") }
    var showAllWords by remember(selectedLang, wordQuery) { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }
    var backupStatus by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var clearedNotice by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        backupStatus = context.getString(R.string.learning_backup_working)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = learned.exportBackupJson()
                    val bytes = json.toByteArray(Charsets.UTF_8)
                    val out = context.contentResolver.openOutputStream(uri)
                        ?: error(context.getString(R.string.learning_backup_err_open_dest))
                    out.use { it.write(bytes) }
                    ((bytes.size + 1023) / 1024).coerceAtLeast(1)
                }
            }
            backupStatus = result.fold(
                onSuccess = { kb -> context.getString(R.string.learning_backup_export_ok, kb) },
                onFailure = { err ->
                    context.getString(
                        R.string.learning_backup_export_failed,
                        err.message ?: context.getString(R.string.learning_backup_err_unknown),
                    )
                },
            )
            backupBusy = false
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        backupStatus = context.getString(R.string.learning_backup_working)
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error(context.getString(R.string.learning_backup_err_open_source))
                    val raw = input.bufferedReader(Charsets.UTF_8).use { reader ->
                        val sb = StringBuilder()
                        val buf = CharArray(4096)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            if (sb.length + n > MAX_BACKUP_READ_CHARS) {
                                return@runCatching LearnedModel.BackupImportResult(
                                    ok = false,
                                    error = context.getString(R.string.learning_backup_file_too_large),
                                )
                            }
                            sb.append(buf, 0, n)
                        }
                        sb.toString()
                    }
                    val res = learned.importBackupJson(raw)
                    if (res.ok && res.importedCount > 0) learned.flushAsync()
                    res
                }.getOrElse { err ->
                    LearnedModel.BackupImportResult(
                        ok = false,
                        error = err.message ?: context.getString(R.string.learning_backup_err_unknown),
                    )
                }
            }
            if (outcome.ok) {
                learningRevision++
                backupStatus = context.resources.getQuantityString(
                    R.plurals.learning_backup_import_ok,
                    outcome.importedCount,
                    outcome.importedCount,
                )
            } else {
                backupStatus = context.getString(
                    R.string.learning_backup_import_failed,
                    outcome.error ?: context.getString(R.string.learning_backup_err_unknown),
                )
            }
            backupBusy = false
        }
    }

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
    val personalTerms = remember(learningRevision, selectedLang) {
        learned.topPersonalTerms(selectedLang, limit = 200)
    }
    val filteredTerms = remember(personalTerms, wordQuery) {
        val q = LearnedModel.fold(wordQuery.trim())
        if (q.isEmpty()) personalTerms else personalTerms.filter { LearnedModel.fold(it).contains(q) }
    }
    val aliasTargetsLower = remember(aliases) {
        aliases.map { it.to.lowercase() }.toSet()
    }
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
                            context.resources.getQuantityString(
                                R.plurals.learning_consolidated,
                                status.rulesApplied,
                                status.rulesApplied,
                            )
                        }
                        is ConsolidationStatus.Skipped -> when (status.code) {
                            ConsolidationSkipReason.AlreadyRunning ->
                                context.getString(R.string.learning_skip_already_running)
                            ConsolidationSkipReason.NoPendingCorrections ->
                                context.getString(R.string.learning_skip_no_pending)
                            ConsolidationSkipReason.ThresholdNotReached ->
                                context.getString(R.string.learning_skip_threshold)
                            ConsolidationSkipReason.NoSamples ->
                                context.getString(R.string.learning_skip_no_samples)
                            ConsolidationSkipReason.NoSamplesFitInPrompt ->
                                context.getString(R.string.learning_skip_prompt_full)
                            null -> status.reason
                        }
                        is ConsolidationStatus.Error -> when (status.code) {
                            ConsolidationErrorCode.MalformedOrEmptyOutput ->
                                context.getString(R.string.learning_err_malformed_output)
                            ConsolidationErrorCode.RemoteError ->
                                status.fallbackReason?.let { context.getString(it.errorLabelRes()) }
                                    ?: status.message.ifBlank { context.getString(R.string.learning_err_unknown) }
                        }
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
                    Box(
                        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) {
                                styleFlush.dirty = false
                                styleDraft = ""
                                learned.setStyleProfile("")
                                learned.flushAsync()
                                learningRevision++
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Label(
                            stringResource(R.string.common_clear),
                            size = 13,
                            weight = FontWeight.Medium,
                        )
                    }
                }
            }
            InputBox(
                value = styleDraft,
                onValueChange = { input ->
                    styleFlush.dirty = true
                    styleDraft = input.take(320)
                },
                placeholder = stringResource(R.string.learning_style_hint),
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.learning_add_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.learning_add_detail), size = 13, muted = true)
            }
            PillSelectorRow(
                options = LearningAddMode.entries,
                selected = addMode,
                labelOf = { mode ->
                    stringResource(
                        if (mode == LearningAddMode.Word) R.string.learning_add_mode_word
                        else R.string.learning_add_mode_alias,
                    )
                },
                onSelect = {
                    addMode = it
                    addStatus = null
                },
            )
            when (addMode) {
                LearningAddMode.Word -> {
                    PillSelectorRow(
                        options = listOf("es", "en"),
                        selected = selectedLang,
                        labelOf = { code ->
                            stringResource(
                                if (code == "es") R.string.learning_add_lang_es else R.string.learning_add_lang_en,
                            )
                        },
                        onSelect = { selectedLang = it },
                    )
                    InputBox(
                        value = wordDraft,
                        onValueChange = { wordDraft = it.replace("\n", "").replace("\r", "").take(32) },
                        placeholder = stringResource(R.string.learning_add_word_hint),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    ActionButton(
                        text = stringResource(R.string.common_add),
                        primary = true,
                        enabled = wordDraft.isNotBlank(),
                    ) {
                        val clean = wordDraft.trim()
                        if (LearnedModel.isBlockedToken(clean) || EditorContextSanitizer.containsSensitive(clean)) {
                            addStatus = context.getString(R.string.learning_add_word_invalid)
                        } else {
                            learned.recordWord(selectedLang, clean, weight = 2, clearDemotion = true)
                            learned.flushAsync()
                            learningRevision++
                            wordDraft = ""
                            addStatus = context.getString(R.string.learning_add_word_saved, clean)
                        }
                    }
                }
                LearningAddMode.Alias -> {
                    InputBox(
                        value = aliasFromDraft,
                        onValueChange = { aliasFromDraft = it.replace("\n", "").replace("\r", "").take(64) },
                        placeholder = stringResource(R.string.learning_add_alias_from_hint),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    InputBox(
                        value = aliasToDraft,
                        onValueChange = { aliasToDraft = it.replace("\n", "").replace("\r", "").take(64) },
                        placeholder = stringResource(R.string.learning_add_alias_to_hint),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    ActionButton(
                        text = stringResource(R.string.common_add),
                        primary = true,
                        enabled = aliasFromDraft.isNotBlank() && aliasToDraft.isNotBlank(),
                    ) {
                        val from = aliasFromDraft.trim()
                        val to = aliasToDraft.trim()
                        val saved = learned.recordAsrAlias(from, to)
                        if (saved) {
                            learned.flushAsync()
                            learningRevision++
                            aliasFromDraft = ""
                            aliasToDraft = ""
                            addStatus = context.getString(R.string.learning_add_alias_saved, from, to)
                        } else {
                            addStatus = context.getString(R.string.learning_add_alias_invalid)
                        }
                    }
                }
            }
            addStatus?.let { msg ->
                Label(msg, size = 12, muted = true, lines = 3)
            }
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.learning_words_title, personalTerms.size), weight = FontWeight.Medium)
                Label(stringResource(R.string.learning_words_detail), size = 13, muted = true)
            }
            PillSelectorRow(
                options = listOf("es", "en"),
                selected = selectedLang,
                labelOf = { code ->
                    stringResource(
                        if (code == "es") R.string.learning_add_lang_es else R.string.learning_add_lang_en,
                    )
                },
                onSelect = { selectedLang = it },
            )
            InputBox(
                value = wordQuery,
                onValueChange = { wordQuery = it.replace("\n", "").replace("\r", "").take(64) },
                placeholder = stringResource(R.string.learning_words_search_hint),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            val wordLimit = if (showAllWords) filteredTerms.size else 40
            if (personalTerms.isEmpty()) {
                Label(stringResource(R.string.learning_words_empty), size = 13, muted = true)
            } else if (filteredTerms.isEmpty()) {
                Label(stringResource(R.string.learning_words_no_matches), size = 13, muted = true)
            } else {
                val aliasBadge = stringResource(R.string.learning_words_badge_alias)
                val wordBadge = stringResource(R.string.learning_words_badge_word)
                val forgetLabel = stringResource(R.string.learning_forget)
                filteredTerms.take(wordLimit).forEachIndexed { idx, term ->
                    if (idx != 0) Rule()
                    val isAlias = term.lowercase() in aliasTargetsLower
                    LearningRuleRow(
                        title = term,
                        meta = if (isAlias) aliasBadge else wordBadge,
                        actionLabel = forgetLabel,
                    ) {
                        val matchingAliases = aliases.filter { it.to.equals(term, ignoreCase = true) }
                        for (alias in matchingAliases) {
                            learned.removeAsrAlias(alias.from)
                        }
                        if (term.none(Char::isWhitespace)) {
                            learned.demoteWord(selectedLang, term, penalty = 10)
                        }
                        learned.flushAsync()
                        learningRevision++
                    }
                }
                if (filteredTerms.size > 40) {
                    ActionButton(
                        text = if (showAllWords) {
                            stringResource(R.string.learning_show_less)
                        } else {
                            stringResource(R.string.learning_show_all, filteredTerms.size)
                        },
                        height = 48.dp,
                        fontSize = 14,
                    ) { showAllWords = !showAllWords }
                }
            }
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.learning_backup_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.learning_backup_detail), size = 13, muted = true)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(
                    text = stringResource(
                        if (backupBusy) R.string.learning_backup_working else R.string.learning_backup_export,
                    ),
                    modifier = Modifier.weight(1f),
                    primary = true,
                    enabled = !backupBusy,
                ) {
                    exportLauncher.launch("hex-learning-backup.json")
                }
                ActionButton(
                    text = stringResource(
                        if (backupBusy) R.string.learning_backup_working else R.string.learning_backup_import,
                    ),
                    modifier = Modifier.weight(1f),
                    enabled = !backupBusy,
                ) {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }
            }
            backupStatus?.let { msg ->
                Label(msg, size = 13, muted = true, lines = 3)
            }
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
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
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
                        height = 48.dp,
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
private fun LearningRuleRow(
    title: String,
    meta: String,
    actionLabel: String = stringResource(R.string.common_delete),
    onDelete: () -> Unit,
) {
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
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onDelete)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Label(actionLabel, size = 13, weight = FontWeight.Medium)
        }
    }
}
