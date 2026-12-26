package ly.anoma.hex

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.emoji.EmojiFontStore
import ly.anoma.hex.emoji.EmojiPack
import ly.anoma.hex.emoji.EmojiPreferences
import ly.anoma.hex.emoji.displayLabel
import ly.anoma.hex.emoji.displayLicense
import ly.anoma.hex.emoji.subtitleRes
import ly.anoma.hex.productivity.ClipboardStore
import ly.anoma.hex.productivity.SnippetEntry
import ly.anoma.hex.productivity.SnippetStore
import ly.anoma.hex.sensory.HapticEngine
import ly.anoma.hex.sensory.HapticIntensity
import ly.anoma.hex.sensory.KeyFont
import ly.anoma.hex.sensory.KeyRole
import ly.anoma.hex.sensory.KeySoundEngine
import ly.anoma.hex.sensory.OneHandedMode
import ly.anoma.hex.sensory.SensoryPreferences
import ly.anoma.hex.sensory.SoundProfile
import ly.anoma.hex.typing.TypingPreferences

private const val SAMPLE_EMOJIS = "😀 😂 🥰 😍 🔥 👍 ❤️ 🐶 ☕ 🚀"
private val EMOJI_COLUMN_OPTIONS = listOf(6, 7, 8)
private val EMOJI_SIZE_OPTIONS = listOf(26f, 28f, 31f, 34f)
private val PACK_CATALOG = listOf(
    EmojiPack.System,
    EmojiPack.Tossface,
    EmojiPack.FluentColor,
    EmojiPack.NotoColor,
    EmojiPack.Twemoji,
)
internal val SOUND_VOLUME_OPTIONS = listOf(
    0.25f to "25%",
    0.55f to "55%",
    0.80f to "80%",
    1.0f to "100%",
)

@StringRes
internal fun HapticIntensity.labelRes(): Int = when (this) {
    HapticIntensity.Off -> R.string.sensory_haptic_off
    HapticIntensity.System -> R.string.sensory_haptic_system
    HapticIntensity.Light -> R.string.sensory_haptic_light
    HapticIntensity.Medium -> R.string.sensory_haptic_medium
    HapticIntensity.Strong -> R.string.sensory_haptic_strong
}

@StringRes
internal fun SoundProfile.labelRes(): Int = when (this) {
    SoundProfile.Off -> R.string.sensory_sound_off
    SoundProfile.System -> R.string.sensory_sound_system
    SoundProfile.Thock -> R.string.sensory_sound_thock
    SoundProfile.SoftClick -> R.string.sensory_sound_soft_click
    SoundProfile.Typewriter -> R.string.sensory_sound_typewriter
}

@StringRes
internal fun KeyFont.labelRes(): Int = when (this) {
    KeyFont.Inter -> R.string.sensory_font_inter
    KeyFont.Rounded -> R.string.sensory_font_rounded
    KeyFont.Mono -> R.string.sensory_font_mono
    KeyFont.System -> R.string.sensory_font_system
}

@StringRes
internal fun OneHandedMode.labelRes(): Int = when (this) {
    OneHandedMode.Off -> R.string.sensory_onehanded_off
    OneHandedMode.Left -> R.string.sensory_onehanded_left
    OneHandedMode.Right -> R.string.sensory_onehanded_right
}

internal fun formatEmojiSummary(
    pack: EmojiPack,
    cols: Int,
    sizeSp: Float,
    packLabel: String = pack.label,
): String = "$packLabel · $cols cols · ${sizeSp.toInt()} sp"

internal fun formatSensorySummary(
    haptic: HapticIntensity,
    sound: SoundProfile,
    keyFont: KeyFont,
    numberRow: Boolean,
    oneHanded: OneHandedMode,
    numberRowLabel: String,
    hapticLabel: String = haptic.label,
    soundLabel: String = sound.label,
    keyFontLabel: String = keyFont.label,
    oneHandedLabel: String = oneHanded.label,
): String = buildList {
    add(hapticLabel)
    if (sound != SoundProfile.Off) add(soundLabel)
    add(keyFontLabel)
    if (numberRow) add(numberRowLabel)
    if (oneHanded != OneHandedMode.Off) add(oneHandedLabel)
}.joinToString(" · ")

internal fun nearestEmojiSize(sizeSp: Float): Float =
    EMOJI_SIZE_OPTIONS.minByOrNull { abs(it - sizeSp) } ?: EmojiPreferences.DEFAULT_EMOJI_SIZE_SP

internal fun nearestSoundVolume(volume: Float): Float =
    SOUND_VOLUME_OPTIONS.minByOrNull { abs(it.first - volume) }?.first
        ?: SensoryPreferences.DEFAULT_SOUND_VOLUME

internal fun formatImportSuccessBanner(tables: Set<String>): String =
    if (tables.isEmpty()) "Fuente importada" else "Fuente importada (${tables.joinToString("/")})"

internal fun reconcileHapticToggle(
    enabled: Boolean,
    currentIntensity: HapticIntensity,
): Pair<Boolean, HapticIntensity> =
    if (enabled && currentIntensity == HapticIntensity.Off) true to HapticIntensity.Medium
    else enabled to currentIntensity

internal fun reconcileHapticIntensity(
    intensity: HapticIntensity,
): Pair<Boolean, HapticIntensity> =
    if (intensity == HapticIntensity.Off) false to HapticIntensity.Off
    else true to intensity

@Composable
internal fun SnippetsExpandableCard(context: Context) {
    val snippetStore = remember(context) { SnippetStore.shared(context) }
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<SnippetEntry>>(emptyList()) }
    var triggerDraft by rememberSaveable { mutableStateOf("") }
    var expansionDraft by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(snippetStore) {
        entries = withContext(Dispatchers.IO) { snippetStore.list() }
    }

    val normalizedTrigger = remember(triggerDraft) { SnippetStore.normalizeTrigger(triggerDraft) }
    val canAdd = normalizedTrigger != null && expansionDraft.isNotBlank()

    Card {
        Entry(
            title = stringResource(R.string.flagship_snippets_title),
            note = stringResource(R.string.flagship_snippets_subtitle),
            value = entries.size.toString(),
            action = { open = !open },
        )
        if (open) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 14.dp, top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (entries.isEmpty()) {
                    Label(stringResource(R.string.flagship_snippets_empty), size = 13, muted = true)
                } else {
                    entries.forEach { item ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Label(";${item.trigger}", size = 13, weight = FontWeight.Medium)
                                Label("→ ${item.expansion}", size = 14, muted = true, lines = 2)
                            }
                            Box(
                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button) {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { snippetStore.remove(item.trigger) }
                                            entries = withContext(Dispatchers.IO) { snippetStore.list() }
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Label(
                                    text = stringResource(R.string.flagship_snippets_delete),
                                    size = 13,
                                    weight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
                InputBox(
                    value = triggerDraft,
                    onValueChange = { triggerDraft = it.replace("\n", "").replace("\r", "").take(25) },
                    placeholder = stringResource(R.string.flagship_snippets_trigger_hint),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                if (triggerDraft.isNotBlank()) {
                    Label(
                        text = if (normalizedTrigger != null) {
                            stringResource(R.string.flagship_snippets_trigger_preview, normalizedTrigger)
                        } else {
                            stringResource(R.string.flagship_snippets_trigger_invalid)
                        },
                        size = 12,
                        muted = true,
                    )
                }
                InputBox(
                    value = expansionDraft,
                    onValueChange = { expansionDraft = it.take(500) },
                    placeholder = stringResource(R.string.flagship_snippets_expansion_hint),
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ActionButton(
                        text = stringResource(R.string.flagship_snippets_add),
                        modifier = Modifier,
                        primary = true,
                        enabled = canAdd,
                        height = 48.dp,
                        fontSize = 14,
                        horizontalPadding = 16.dp,
                    ) {
                        val rawTrigger = triggerDraft
                        val rawExpansion = expansionDraft
                        scope.launch {
                            withContext(Dispatchers.IO) { snippetStore.put(rawTrigger, rawExpansion) }
                            entries = withContext(Dispatchers.IO) { snippetStore.list() }
                            triggerDraft = ""
                            expansionDraft = ""
                        }
                    }
                }
                Label(
                    text = stringResource(R.string.flagship_snippets_quick_data_note),
                    size = 12,
                    muted = true,
                    lines = 3,
                )
            }
        }
    }
}

@Composable
internal fun ClipboardExpandableCard(context: Context) {
    val clipboardStore = remember(context) { ClipboardStore.shared(context) }
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var confirmClearPinned by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    DisposableEffect(clipboardStore) {
        val listener = ClipboardStore.Listener { revision++ }
        clipboardStore.addListener(listener)
        onDispose { clipboardStore.removeListener(listener) }
    }

    val pinnedCount = remember(revision) { clipboardStore.pinned().size }
    val recentsCount = remember(revision) { clipboardStore.recents().size }

    Card {
        Entry(
            title = stringResource(R.string.flagship_clipboard_title),
            note = stringResource(R.string.flagship_clipboard_summary, pinnedCount, recentsCount),
            value = pinnedCount.toString(),
            action = {
                open = !open
                if (!open) confirmClearPinned = false
            },
        )
        if (open) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 14.dp, top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label(
                    text = stringResource(R.string.flagship_clipboard_privacy),
                    size = 12,
                    muted = true,
                    lines = 4,
                )
                if (confirmClearPinned) {
                    Label(stringResource(R.string.flagship_clipboard_confirm_pinned_title), weight = FontWeight.Medium)
                    Label(
                        pluralStringResource(R.plurals.flagship_clipboard_confirm_pinned_body, pinnedCount, pinnedCount),
                        size = 13,
                        muted = true,
                        lines = 2,
                    )
                    val clearedLabel = stringResource(R.string.flagship_clipboard_pinned_cleared)
                    ConfirmButtons(
                        confirmLabel = stringResource(R.string.flagship_clipboard_clear_pinned),
                        cancelLabel = stringResource(R.string.flagship_clipboard_cancel),
                        onCancel = { confirmClearPinned = false },
                        onConfirm = {
                            scope.launch {
                                withContext(Dispatchers.IO) { clipboardStore.clearPinned() }
                                confirmClearPinned = false
                                statusMessage = clearedLabel
                                revision++
                            }
                        },
                    )
                } else {
                    val recentsClearedLabel = stringResource(R.string.flagship_clipboard_recents_cleared)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton(
                            text = stringResource(R.string.flagship_clipboard_clear_recents),
                            modifier = Modifier.weight(1f),
                            enabled = recentsCount > 0,
                            height = 48.dp,
                            fontSize = 13,
                        ) {
                            clipboardStore.clearRecents()
                            statusMessage = recentsClearedLabel
                            revision++
                        }
                        ActionButton(
                            text = stringResource(R.string.flagship_clipboard_clear_pinned),
                            modifier = Modifier.weight(1f),
                            enabled = pinnedCount > 0,
                            height = 48.dp,
                            fontSize = 13,
                        ) {
                            statusMessage = null
                            confirmClearPinned = true
                        }
                    }
                }
                statusMessage?.let { msg ->
                    Label(msg, size = 12, muted = true)
                }
            }
        }
    }
}

@Composable
internal fun EmojisPage(
    emojiPrefs: EmojiPreferences,
    selectedPack: EmojiPack,
    gridColumns: Int,
    emojiSizeSp: Float,
    kitchenEnabled: Boolean,
    accentColor: Color,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packStates by EmojiFontStore.states.collectAsState()

    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { EmojiFontStore.refreshStates(context) }
    }

    val resolvedTypeface by produceState<Typeface?>(
        initialValue = null,
        key1 = selectedPack,
        key2 = packStates[selectedPack],
    ) {
        value = if (selectedPack == EmojiPack.System) {
            null
        } else {
            withContext(Dispatchers.IO) { EmojiFontStore.typefaceFor(context, selectedPack) }
        }
    }

    // 1. Live Emoji Preview Card
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Label(
                    stringResource(R.string.flagship_emojis_preview_title),
                    modifier = Modifier.weight(1f),
                    weight = FontWeight.Medium,
                )
                Label(
                    "${selectedPack.displayLabel(context)} · ${emojiSizeSp.toInt()} sp",
                    size = 13,
                    muted = true,
                )
            }
            val previewInk = colorResource(R.color.ink).toArgb()
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colorResource(R.color.keyboard))
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { ctx ->
                        TextView(ctx).apply {
                            text = SAMPLE_EMOJIS
                            gravity = Gravity.CENTER
                            setTextIsSelectable(false)
                            setTextColor(previewInk)
                        }
                    },
                    update = { tv ->
                        tv.setTextColor(previewInk)
                        tv.typeface = resolvedTypeface ?: Typeface.DEFAULT
                        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, emojiSizeSp)
                    },
                )
            }
            if (selectedPack != EmojiPack.System && resolvedTypeface == null) {
                Label(
                    stringResource(R.string.flagship_emojis_preview_fallback),
                    size = 12,
                    muted = true,
                    lines = 2,
                )
            }
        }
    }

    // 2. Emoji Grid Ergonomics Card
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Label(stringResource(R.string.flagship_emojis_ergonomics_title), weight = FontWeight.Medium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Label(stringResource(R.string.flagship_emojis_columns_title), size = 14, weight = FontWeight.Medium)
                Label(stringResource(R.string.flagship_emojis_columns_note), size = 12, muted = true)
                PillSelectorRow(
                    options = EMOJI_COLUMN_OPTIONS,
                    selected = gridColumns,
                    labelOf = { pluralStringResource(R.plurals.flagship_cols_pill, it, it) },
                    onSelect = { emojiPrefs.gridColumns = it },
                )
            }
            Rule()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Label(stringResource(R.string.flagship_emojis_size_title), size = 14, weight = FontWeight.Medium)
                Label(stringResource(R.string.flagship_emojis_size_note), size = 12, muted = true)
                PillSelectorRow(
                    options = EMOJI_SIZE_OPTIONS,
                    selected = nearestEmojiSize(emojiSizeSp),
                    labelOf = { stringResource(R.string.flagship_sp_pill, it.toInt()) },
                    onSelect = { emojiPrefs.emojiSizeSp = it },
                )
            }
        }
        Rule()
        Toggle(
            title = stringResource(R.string.flagship_emojis_kitchen_title),
            note = stringResource(R.string.flagship_emojis_kitchen_note),
            on = kitchenEnabled,
        ) { emojiPrefs.kitchenEnabled = it }
    }

    // 3. Emoji Packs Card
    Card {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp)) {
            Label(stringResource(R.string.flagship_emojis_packs_title), weight = FontWeight.Medium)
            Label(stringResource(R.string.flagship_emojis_packs_note), size = 13, muted = true)
        }
        PACK_CATALOG.forEachIndexed { idx, pack ->
            if (idx != 0) Rule()
            val state = packStates[pack] ?: EmojiFontStore.State.NotInstalled
            val isInstalled = pack == EmojiPack.System || state is EmojiFontStore.State.Installed
            val isSelected = selectedPack == pack

            EmojiPackRow(
                pack = pack,
                state = state,
                isInstalled = isInstalled,
                isSelected = isSelected,
                accentColor = accentColor,
                onSelect = {
                    if (isInstalled) emojiPrefs.selectedPack = pack
                },
                onDownload = { EmojiFontStore.download(context, pack) },
                onCancel = { EmojiFontStore.cancelDownload(pack) },
                onDelete = {
                    scope.launch {
                        withContext(Dispatchers.IO) { EmojiFontStore.delete(context, pack) }
                        if (emojiPrefs.selectedPack == pack) {
                            emojiPrefs.selectedPack = EmojiPack.System
                        }
                    }
                },
            )
        }
    }

    // 4. Import custom .ttf / .otf font Card
    CustomEmojiFontCard(
        context = context,
        emojiPrefs = emojiPrefs,
        selectedPack = selectedPack,
        customState = packStates[EmojiPack.Custom] ?: EmojiFontStore.State.NotInstalled,
        accentColor = accentColor,
    )
}

@Composable
private fun EmojiPackRow(
    pack: EmojiPack,
    state: EmojiFontStore.State,
    isInstalled: Boolean,
    isSelected: Boolean,
    accentColor: Color,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val track = colorResource(R.color.modifier)
    val ink = colorResource(R.color.ink)
    val rowMod = if (isInstalled) {
        Modifier.fillMaxWidth().selectable(selected = isSelected, role = Role.RadioButton, onClick = onSelect)
    } else {
        Modifier.fillMaxWidth()
    }
    Column(
        rowMod.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Label(pack.displayLabel(context), weight = FontWeight.Medium)
                Label(stringResource(pack.subtitleRes()), size = 13, muted = true)
                Label(pack.displayLicense(context), size = 11, muted = true)
            }
            when {
                isInstalled -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (pack != EmojiPack.System) {
                            Box(
                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button, onClick = onDelete)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Label(
                                    text = stringResource(R.string.flagship_emojis_delete),
                                    size = 13,
                                    weight = FontWeight.Medium,
                                )
                            }
                        }
                        if (isSelected) {
                            BasicText(
                                text = "✓",
                                style = TextStyle(
                                    fontFamily = inter,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = accentColor,
                                ),
                            )
                        }
                    }
                }
                state is EmojiFontStore.State.Downloading -> {
                    val percent = (state.progress * 100f).toInt().coerceIn(0, 100)
                    Label("$percent%", size = 13, muted = true)
                }
                else -> {
                    ActionButton(
                        text = stringResource(R.string.flagship_emojis_download),
                        modifier = Modifier,
                        primary = true,
                        height = 48.dp,
                        fontSize = 13,
                        horizontalPadding = 12.dp,
                        onClick = onDownload,
                    )
                }
            }
        }
        if (state is EmojiFontStore.State.Downloading) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(track),
                ) {
                    Box(
                        Modifier.fillMaxHeight()
                            .fillMaxWidth(state.progress.coerceIn(0f, 1f))
                            .background(ink),
                    )
                }
                Box(
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onCancel)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Label(
                        text = stringResource(R.string.flagship_emojis_cancel),
                        size = 13,
                        weight = FontWeight.Medium,
                    )
                }
            }
        } else if (state is EmojiFontStore.State.Failed) {
            Label(state.message, size = 12, muted = true, lines = 3)
        }
    }
}

@Composable
private fun CustomEmojiFontCard(
    context: Context,
    emojiPrefs: EmojiPreferences,
    selectedPack: EmojiPack,
    customState: EmojiFontStore.State,
    accentColor: Color,
) {
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        statusBanner = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { EmojiFontStore.importCustomFont(context, uri) }
            when (result) {
                is EmojiFontStore.ImportResult.Ok -> {
                    emojiPrefs.selectedPack = EmojiPack.Custom
                    statusBanner = if (result.tables.isEmpty()) {
                        context.getString(R.string.flagship_emojis_custom_imported)
                    } else {
                        context.getString(R.string.flagship_emojis_custom_imported_tables, result.tables.joinToString("/"))
                    }
                }
                is EmojiFontStore.ImportResult.Error -> {
                    statusBanner = result.reason
                }
            }
            importing = false
        }
    }

    val customInstalled = customState is EmojiFontStore.State.Installed
    val customSelected = selectedPack == EmojiPack.Custom && customInstalled

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label(stringResource(R.string.flagship_emojis_custom_title), weight = FontWeight.Medium)
                    Label(stringResource(R.string.flagship_emojis_custom_note), size = 13, muted = true, lines = 2)
                }
                if (customSelected) {
                    Spacer(Modifier.width(8.dp))
                    BasicText(
                        text = "✓",
                        style = TextStyle(
                            fontFamily = inter,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = accentColor,
                        ),
                    )
                }
            }

            val banner = statusBanner ?: if (customState is EmojiFontStore.State.Installed) {
                val kb = (customState.sizeBytes / 1024L).coerceAtLeast(1L)
                "${stringResource(R.string.flagship_emojis_custom_installed)} · $kb KB"
            } else {
                null
            }
            if (banner != null) {
                Box(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colorResource(R.color.modifier))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Label(banner, size = 13, lines = 3)
                }
            }

            ActionButton(
                text = stringResource(
                    if (importing) R.string.flagship_emojis_custom_importing
                    else R.string.flagship_emojis_custom_import,
                ),
                primary = true,
                enabled = !importing,
            ) {
                fontPicker.launch(arrayOf("font/ttf", "font/otf", "application/octet-stream", "*/*"))
            }

            if (customInstalled) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = if (customSelected) {
                            "✓ ${stringResource(R.string.flagship_emojis_active)}"
                        } else {
                            stringResource(R.string.flagship_emojis_custom_use)
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !customSelected && !importing,
                        height = 48.dp,
                        fontSize = 13,
                    ) {
                        emojiPrefs.selectedPack = EmojiPack.Custom
                    }
                    ActionButton(
                        text = stringResource(R.string.flagship_emojis_custom_remove),
                        modifier = Modifier.weight(1f),
                        enabled = !importing,
                        height = 48.dp,
                        fontSize = 13,
                    ) {
                        scope.launch {
                            withContext(Dispatchers.IO) { EmojiFontStore.removeCustomFont(context) }
                            if (emojiPrefs.selectedPack == EmojiPack.Custom) {
                                emojiPrefs.selectedPack = EmojiPack.System
                            }
                            statusBanner = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SensoryPage(
    sensoryPrefs: SensoryPreferences,
    typing: TypingPreferences,
    hapticsEnabled: Boolean,
    hapticIntensity: HapticIntensity,
    soundProfile: SoundProfile,
    soundVolume: Float,
    liquidGlassEnabled: Boolean,
    keySpringEnabled: Boolean,
    keyFont: KeyFont,
    numberRowEnabled: Boolean,
    oneHandedMode: OneHandedMode,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val hapticEngine = remember(context) { HapticEngine(context) }
    val soundEngine = remember(context) { KeySoundEngine(context) }

    // Silently initialize SoundPool so the first profile tap plays immediately.
    LaunchedEffect(soundEngine) {
        soundEngine.play(KeyRole.Letter, SoundProfile.Thock, 0f)
    }
    DisposableEffect(soundEngine) {
        onDispose { soundEngine.release() }
    }

    // 1. Advanced haptics Card
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.flagship_sensory_haptics_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.flagship_sensory_haptics_note), size = 13, muted = true)
            }
            PillSelectorRow(
                options = HapticIntensity.entries,
                selected = if (hapticsEnabled) hapticIntensity else HapticIntensity.Off,
                labelOf = { stringResource(it.labelRes()) },
                fontSize = 12,
                onSelect = { intensity ->
                    val (nextEnabled, nextIntensity) = reconcileHapticIntensity(intensity)
                    sensoryPrefs.hapticIntensity = nextIntensity
                    typing.haptics = nextEnabled
                    if (nextEnabled) {
                        hapticEngine.perform(view, KeyRole.Letter, nextIntensity, enabled = true)
                    }
                },
            )
            if (!hapticsEnabled && hapticIntensity != HapticIntensity.Off) {
                Label(
                    stringResource(R.string.keyboard_sensory_haptics_muted_note),
                    size = 12,
                    muted = true,
                    lines = 2,
                )
            }
        }
    }

    // 2. Key sound Card
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column {
                Label(stringResource(R.string.flagship_sensory_sound_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.flagship_sensory_sound_note), size = 13, muted = true)
            }
            PillSelectorRow(
                options = SoundProfile.entries,
                selected = soundProfile,
                labelOf = { stringResource(it.labelRes()) },
                fontSize = 12,
                onSelect = { profile ->
                    sensoryPrefs.soundProfile = profile
                    if (profile != SoundProfile.Off && profile != SoundProfile.System) {
                        soundEngine.play(KeyRole.Letter, profile, soundVolume)
                    }
                },
            )
            if (soundProfile == SoundProfile.System) {
                Rule()
                Label(
                    stringResource(R.string.flagship_sensory_sound_system_note),
                    size = 12,
                    muted = true,
                    lines = 2,
                )
            } else if (soundProfile != SoundProfile.Off) {
                Rule()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Label(stringResource(R.string.flagship_sensory_volume_title), size = 14, weight = FontWeight.Medium)
                    val nearestVol = nearestSoundVolume(soundVolume)
                    PillSelectorRow(
                        options = SOUND_VOLUME_OPTIONS,
                        selected = SOUND_VOLUME_OPTIONS.first { it.first == nearestVol },
                        labelOf = { it.second },
                        onSelect = { (vol, _) ->
                            sensoryPrefs.soundVolume = vol
                            soundEngine.play(KeyRole.Letter, soundProfile, vol)
                        },
                    )
                }
            }
        }
    }

    // 3. Visual effects & Keys Card
    Card {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 4.dp)) {
            Label(stringResource(R.string.flagship_sensory_effects_title), weight = FontWeight.Medium)
        }
        Toggle(
            title = stringResource(R.string.flagship_sensory_liquid_glass_title),
            note = stringResource(R.string.flagship_sensory_liquid_glass_note),
            on = liquidGlassEnabled,
        ) { sensoryPrefs.liquidGlassEnabled = it }
        Rule()
        Toggle(
            title = stringResource(R.string.flagship_sensory_key_spring_title),
            note = stringResource(R.string.flagship_sensory_key_spring_note),
            on = keySpringEnabled,
        ) { sensoryPrefs.keySpringEnabled = it }
        Rule()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.flagship_sensory_key_font_title), size = 14, weight = FontWeight.Medium)
                Label(stringResource(R.string.flagship_sensory_key_font_note), size = 12, muted = true)
            }
            PillSelectorRow(
                options = KeyFont.entries,
                selected = keyFont,
                labelOf = { stringResource(it.labelRes()) },
                onSelect = { sensoryPrefs.keyFont = it },
            )
        }
    }

    // 4. Large-screen ergonomics Card
    Card {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 4.dp)) {
            Label(stringResource(R.string.flagship_sensory_layout_title), weight = FontWeight.Medium)
        }
        Toggle(
            title = stringResource(R.string.flagship_sensory_number_row_title),
            note = stringResource(R.string.flagship_sensory_number_row_note),
            on = numberRowEnabled,
        ) { sensoryPrefs.numberRowEnabled = it }
        Rule()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Label(stringResource(R.string.flagship_sensory_one_handed_title), size = 14, weight = FontWeight.Medium)
                Label(stringResource(R.string.flagship_sensory_one_handed_note), size = 12, muted = true)
            }
            PillSelectorRow(
                options = OneHandedMode.entries,
                selected = oneHandedMode,
                labelOf = { stringResource(it.labelRes()) },
                onSelect = { sensoryPrefs.oneHandedMode = it },
            )
        }
    }
}
