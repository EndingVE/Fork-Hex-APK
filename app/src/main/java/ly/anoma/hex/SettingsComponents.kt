package ly.anoma.hex

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ly.anoma.hex.keyboard.KeyStyle
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.keyboard.ThemeOpacity
import ly.anoma.hex.keyboard.ThemePalette
import ly.anoma.hex.keyboard.ThemeSettings

@Composable
internal fun Label(
    text: String,
    modifier: Modifier = Modifier,
    size: Int = 16,
    weight: FontWeight = FontWeight.Normal,
    muted: Boolean = false,
    inverted: Boolean = false,
    lines: Int = 1,
) {
    BasicText(
        text,
        modifier,
        style = TextStyle(
            fontFamily = inter,
            fontWeight = weight,
            fontSize = size.sp,
            lineHeight = (size + 5).sp,
            color = colorResource(if (inverted) R.color.page else if (muted) R.color.quiet else R.color.ink),
        ),
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Deprecated(
    message = "Use modifier parameter instead of mod.",
    replaceWith = ReplaceWith(
        "Label(text, modifier = mod, size = size, weight = weight, muted = muted, inverted = inverted, lines = lines)",
    ),
)
@Suppress("ModifierParameter")
@Composable
internal fun Label(
    text: String,
    size: Int = 16,
    weight: FontWeight = FontWeight.Normal,
    muted: Boolean = false,
    inverted: Boolean = false,
    lines: Int = 1,
    mod: Modifier,
) = Label(
    text = text,
    modifier = mod,
    size = size,
    weight = weight,
    muted = muted,
    inverted = inverted,
    lines = lines,
)

@Composable
internal fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colorResource(R.color.sheet)),
        content = content,
    )
}

@Composable
internal fun Rule() {
    Spacer(Modifier.fillMaxWidth().padding(start = 16.dp).height(1.dp).background(colorResource(R.color.rule)))
}

@Composable
private fun RowScope.RowTitle(title: String, note: String?) {
    Column(Modifier.weight(1f)) {
        Label(title, weight = FontWeight.Medium)
        if (note != null) Label(note, size = 13, muted = true, lines = 6)
    }
}

@Composable
internal fun Entry(
    title: String,
    note: String? = null,
    value: String = "›",
    action: (() -> Unit)? = null,
) {
    val click = if (action != null) Modifier.clickable(role = Role.Button, onClick = action) else Modifier
    Row(
        Modifier.fillMaxWidth().then(click).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RowTitle(title, note)
        if (action != null && value.isNotEmpty()) {
            when {
                value == "›" || value == "↗" -> {
                    Label(
                        text = value,
                        modifier = Modifier.clearAndSetSemantics {},
                        muted = true,
                        size = if (value == "›") 22 else 15,
                    )
                }
                value.endsWith("  ›") -> {
                    val labelPart = value.removeSuffix("  ›")
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Label(labelPart, muted = true, size = 15)
                        Label("›", modifier = Modifier.clearAndSetSemantics {}, muted = true, size = 22)
                    }
                }
                else -> Label(value, muted = true, size = 15)
            }
        }
    }
}

@Composable
internal fun SelectableEntry(
    title: String,
    selected: Boolean,
    note: String? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RowTitle(title, note)
        if (selected) {
            Label("✓", modifier = Modifier.clearAndSetSemantics {}, muted = true, size = 15)
        }
    }
}

@Composable
internal fun Toggle(
    title: String,
    note: String,
    on: Boolean,
    enabled: Boolean = true,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = change)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RowTitle(title, note)
        Box(
            Modifier.size(38.dp, 23.dp)
                .background(colorResource(if (on) R.color.ink else R.color.modifier), RoundedCornerShape(50))
                .padding(3.dp),
            contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Spacer(Modifier.size(17.dp).background(colorResource(if (on) R.color.page else R.color.key), RoundedCornerShape(50)))
        }
    }
}

@Composable
internal fun ActionButton(
    text: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    primary: Boolean = false,
    enabled: Boolean = true,
    height: Dp = 48.dp,
    fontSize: Int = 15,
    horizontalPadding: Dp = 0.dp,
    onClick: () -> Unit,
) {
    val activePrimary = primary && enabled
    val targetHeight = if (height < 48.dp) 48.dp else height
    Box(
        modifier.height(targetHeight).clip(RoundedCornerShape(10.dp))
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

@Composable
internal fun ConfirmButtons(
    confirmLabel: String,
    cancelLabel: String = stringResource(R.string.common_cancel),
    enabled: Boolean = true,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton(cancelLabel, modifier = Modifier.weight(1f), enabled = enabled, onClick = onCancel)
        ActionButton(confirmLabel, modifier = Modifier.weight(1f), primary = true, enabled = enabled, onClick = onConfirm)
    }
}

@Composable
internal fun InputBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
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
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            maxLines = maxLines,
            visualTransformation = visualTransformation,
            textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = fontSize.sp),
            cursorBrush = SolidColor(ink),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { field ->
                Box {
                    if (value.isEmpty()) Label(placeholder, size = fontSize.coerceAtMost(14), muted = true)
                    field()
                }
            },
        )
    }
}

@Composable
internal fun <T> PillSelectorRow(
    options: List<T>,
    selected: T,
    labelOf: @Composable (T) -> String,
    fontSize: Int = 13,
    onSelect: (T) -> Unit,
) {
    val gap = if (options.size >= 5) 6.dp else 8.dp
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        options.forEach { option ->
            val on = option == selected
            Box(
                Modifier.weight(1f)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colorResource(if (on) R.color.ink else R.color.modifier))
                    .selectable(selected = on, role = Role.RadioButton) { onSelect(option) }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Label(
                    text = labelOf(option),
                    size = fontSize,
                    inverted = on,
                    weight = if (on) FontWeight.Medium else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
internal fun ThinLevelSlider(
    fraction: Float,
    accent: Color,
    track: Color,
    ring: Color,
    description: String,
    onTapFraction: (Float) -> Unit,
    onDragStartFraction: (Float) -> Unit,
    onDragFraction: (Float) -> Unit,
    onDragFinish: () -> Unit,
    label: String? = null,
    steps: Int = 0,
) {
    val currentOnTap by rememberUpdatedState(onTapFraction)
    val currentOnDragStart by rememberUpdatedState(onDragStartFraction)
    val currentOnDrag by rememberUpdatedState(onDragFraction)
    val currentOnDragFinish by rememberUpdatedState(onDragFinish)
    val clampedFraction = fraction.coerceIn(0f, 1f)
    Canvas(
        Modifier.fillMaxWidth().height(48.dp)
            .semantics {
                if (label != null) contentDescription = label
                stateDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(clampedFraction, 0f..1f, steps)
                setProgress { target ->
                    currentOnTap(target.coerceIn(0f, 1f))
                    true
                }
            }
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
            },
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

internal object PreviewBitmaps {
    private val cache = LruCache<String, Bitmap>(2)
    fun get(path: String): Bitmap? = synchronized(cache) {
        cache.get(path) ?: BitmapFactory.decodeFile(path)?.also { cache.put(path, it) }
    }
}

private fun resolveMaterialYouPalette(context: Context, darkTheme: Boolean): ThemePalette {
    val fallback = ThemePalette.of(KeyboardTheme.MaterialYou, ThemeOpacity.DEFAULT, false, 0f)!!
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

internal fun resolveBasePalette(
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

internal fun resolvePaletteForTheme(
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

internal fun resolveThemePalette(context: Context, settings: ThemeSettings, darkTheme: Boolean): ThemePalette? {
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
@Composable
internal fun ThemePreview(settings: ThemeSettings, revision: Int, scale: Float = 1f) {
    val context = LocalContext.current
    val darkTheme = isSystemInDarkTheme()
    val palette = remember(revision, darkTheme) { resolveThemePalette(context, settings, darkTheme) }
    val imagePath = remember(revision) { if (settings.theme == KeyboardTheme.Transparent) settings.image else null }
    val picture by produceState<ImageBitmap?>(null, imagePath) {
        val path = imagePath
        value = if (path == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                PreviewBitmaps.get(path)?.asImageBitmap()
            }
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
                    Brush.linearGradient(listOf(Color(0xFF282E3A), Color(0xFF171A21), Color(0xFF222733))),
                ),
            )
        }
        Box(Modifier.matchParentSize().background(background))
        if (blurDp > 0 && palette != null) {
            val frostAlpha = (blurDp / 24f).coerceIn(0f, 1f) * 0.10f
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(listOf(Color.White.copy(alpha = frostAlpha), Color.Transparent)),
                ),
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

@Composable
internal fun PreviewKeyCap(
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
    fontSize: TextUnit,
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
                            .height(2.dp).width(14.dp).clip(RoundedCornerShape(1.dp)).background(accentColor),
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

@Composable
internal fun ChoiceListPage(
    choices: List<Triple<String?, Boolean, () -> Unit>>,
    automaticDetail: String,
    onPicked: () -> Unit,
) {
    val autoLabel = stringResource(R.string.common_automatic)
    Card {
        choices.forEachIndexed { i, (label, chosen, pick) ->
            if (i != 0) Rule()
            SelectableEntry(
                title = label ?: autoLabel,
                note = if (label != null) null else automaticDetail,
                selected = chosen,
                onClick = {
                    pick()
                    onPicked()
                },
            )
        }
    }
}
