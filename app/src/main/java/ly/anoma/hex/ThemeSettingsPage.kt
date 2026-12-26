package ly.anoma.hex

import android.content.Context
import android.os.SystemClock
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import ly.anoma.hex.sensory.KeyFont
import ly.anoma.hex.sensory.KeyFontResolver
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.keyboard.FlatChrome
import ly.anoma.hex.keyboard.HexColor
import ly.anoma.hex.keyboard.KeyStyle
import ly.anoma.hex.keyboard.KeyboardTheme
import ly.anoma.hex.keyboard.ThemeImage
import ly.anoma.hex.keyboard.ThemeOpacity
import ly.anoma.hex.keyboard.ThemePalette
import ly.anoma.hex.keyboard.ThemeSettings
import ly.anoma.hex.keyboard.contrast
import ly.anoma.hex.typing.TypingPreferences

@Composable
internal fun ThemePage(
    context: Context,
    typing: TypingPreferences,
    themeChoice: KeyboardTheme,
    themeOpacity: Int,
    themeImage: String?,
    highContrast: Boolean,
    blurRadiusDp: Int,
    darkSystemTheme: Boolean,
    themeRevision: Int,
    keyFont: KeyFont = KeyFont.Inter,
    numberRowEnabled: Boolean = false,
    pictureFailed: Boolean,
    onPictureFailedChange: (Boolean) -> Unit,
    picker: ActivityResultLauncher<PickVisualMediaRequest>,
) {
    val scope = rememberCoroutineScope()
    ThemePagePreview(
        settings = typing.theme,
        revision = themeRevision,
        keyFont = keyFont,
        numberRowEnabled = numberRowEnabled,
    )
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
                stringResource(KeyboardTheme.Classic.titleRes()),
                stringResource(R.string.theme_classic_note),
                value = "",
            )
        }
    }
    if (themeChoice == KeyboardTheme.Transparent) {
        Card {
            Entry(
                stringResource(R.string.theme_bg_image_title),
                stringResource(if (themeImage != null) R.string.theme_bg_image_set else R.string.theme_bg_image_empty),
                stringResource(R.string.common_choose),
                { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            )
            if (themeImage != null) {
                Rule()
                Entry(
                    stringResource(R.string.theme_bg_image_remove),
                    value = "",
                    action = {
                        scope.launch {
                            withContext(Dispatchers.IO) { ThemeImage.remove(context, typing.theme) }
                            onPictureFailedChange(false)
                        }
                    },
                )
            }
        }
        if (pictureFailed) Label(stringResource(R.string.theme_bg_image_failed), muted = true, size = 14)
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column {
                    Label(stringResource(R.string.theme_layer_opacity_title), weight = FontWeight.Medium)
                    Label(stringResource(R.string.theme_layer_opacity_detail), size = 13, muted = true)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeOpacity.LEVELS.forEach { level ->
                        val on = level == themeOpacity
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                                .background(colorResource(if (on) R.color.ink else R.color.modifier))
                                .selectable(selected = on, role = Role.RadioButton) { typing.theme.opacity = level },
                            contentAlignment = Alignment.Center,
                        ) { Label("$level %", size = 14, inverted = on) }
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
                        Label(stringResource(R.string.theme_key_style_title), weight = FontWeight.Medium)
                        Label(
                            if (customKeyStyle == null) {
                                stringResource(
                                    R.string.theme_key_style_default,
                                    stringResource(defaultKeyStyle.labelRes()),
                                )
                            } else {
                                stringResource(
                                    R.string.theme_key_style_custom,
                                    stringResource(customKeyStyle.labelRes()),
                                )
                            },
                            size = 13,
                            muted = true,
                        )
                    }
                    if (customKeyStyle != null) {
                        Box(
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(role = Role.Button) { typing.theme.setKeyStyle(themeChoice, null) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                stringResource(R.string.common_reset),
                                size = 13,
                                weight = FontWeight.Medium,
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    KeyStyle.entries.forEach { option ->
                        val on = option == effectiveKeyStyle
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                                .background(colorResource(if (on) R.color.ink else R.color.modifier))
                                .selectable(selected = on, role = Role.RadioButton) {
                                    typing.theme.setKeyStyle(
                                        themeChoice,
                                        if (option == defaultKeyStyle) null else option,
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                stringResource(option.labelRes()),
                                size = 13,
                                inverted = on,
                                weight = if (on) FontWeight.Medium else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
        if (themeChoice == KeyboardTheme.FrostedGlass || themeChoice == KeyboardTheme.Transparent) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column {
                        Label(stringResource(R.string.theme_blur_title), weight = FontWeight.Medium)
                        Label(stringResource(R.string.theme_blur_detail), size = 13, muted = true)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemeSettings.BLUR_LEVELS.forEach { level ->
                            val on = level == blurRadiusDp
                            Box(
                                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                                    .background(colorResource(if (on) R.color.ink else R.color.modifier))
                                    .selectable(selected = on, role = Role.RadioButton) {
                                        typing.theme.blurRadiusDp = level
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Label(
                                    "$level dp",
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
            Toggle(
                stringResource(R.string.theme_high_contrast_title),
                stringResource(R.string.theme_high_contrast_detail),
                highContrast,
            ) {
                typing.theme.highContrast = it
            }
        }
        ThemeColorCard(typing.theme, themeChoice, themeOpacity, themeImage != null, highContrast, themeRevision, darkSystemTheme)
        if (effectiveKeyStyle == KeyStyle.FlatMinimal) {
            Label(stringResource(R.string.theme_flat_keys_note), muted = true, size = 13, lines = 3)
        }
    }
}

@Composable
private fun ThemeCarouselCard(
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
    val picture by produceState<ImageBitmap?>(null, choice, imagePath) {
        val path = if (choice == KeyboardTheme.Transparent) imagePath else null
        value = if (path == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                PreviewBitmaps.get(path)?.asImageBitmap()
            }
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
                        Brush.verticalGradient(listOf(Color.White.copy(alpha = frostAlpha), Color.Transparent)),
                    ),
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
                                                .background(if (isAccentKey) accentColor else glyphColor.copy(alpha = 0.72f)),
                                        )
                                    }
                                }
                                KeyStyle.SoftKeycap, KeyStyle.Pill -> {
                                    val shape = if (keyStyle == KeyStyle.Pill) RoundedCornerShape(50) else RoundedCornerShape(3.dp)
                                    Box(
                                        Modifier.weight(1f).height(14.dp).clip(shape)
                                            .background(if (isAccentKey) accentColor.copy(alpha = 0.35f) else keyFill),
                                    )
                                }
                                KeyStyle.OutlinedGlass -> {
                                    val shape = RoundedCornerShape(3.dp)
                                    Box(
                                        Modifier.weight(1f).height(14.dp).clip(shape)
                                            .background(keyFill)
                                            .border(0.75.dp, if (isAccentKey) accentColor else glassBorder, shape),
                                    )
                                }
                            }
                        }
                    }
                }
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .width(34.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(accentColor),
                )
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 9.dp).padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Label(stringResource(choice.titleRes()), size = 12, weight = FontWeight.Medium, lines = 1)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Label(
                    if (choice == KeyboardTheme.Classic) {
                        stringResource(R.string.theme_classic_card_subtitle)
                    } else {
                        stringResource(keyStyle.labelRes())
                    },
                    modifier = Modifier.weight(1f),
                    size = 11,
                    muted = true,
                    lines = 1,
                )
                if (selected) {
                    Image(
                        painterResource(R.drawable.ic_check),
                        stringResource(R.string.common_selected),
                        Modifier.size(14.dp),
                        colorFilter = ColorFilter.tint(colorResource(R.color.ink)),
                    )
                }
            }
        }
    }
}

private enum class ColorTarget(@StringRes val labelRes: Int) {
    Glyph(R.string.theme_color_target_glyph),
    Accent(R.string.theme_color_target_accent),
}

private val SWATCHES = listOf(
    0xFFFFFFFF.toInt() to R.string.theme_swatch_white,
    0xFF8A8A8A.toInt() to R.string.theme_swatch_gray,
    0xFF5A5A5A.toInt() to R.string.theme_swatch_charcoal,
    0xFF000000.toInt() to R.string.theme_swatch_black,
    0xFFE5322D.toInt() to R.string.theme_swatch_red,
    0xFFFF9500.toInt() to R.string.theme_swatch_orange,
    0xFF34C759.toInt() to R.string.theme_swatch_green,
    0xFF38BDF8.toInt() to R.string.theme_swatch_sky,
    0xFFA78BFA.toInt() to R.string.theme_swatch_lavender,
    0xFFF472B6.toInt() to R.string.theme_swatch_pink,
)

/** Per-theme custom colour card: target tabs, 2D saturation/value box, hue slider, #RRGGBB input, swatches, live row preview and WCAG warning. */
@Composable
private fun ThemeColorCard(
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
                Label(stringResource(R.string.theme_custom_colors_title), weight = FontWeight.Medium)
                Label(stringResource(R.string.theme_custom_colors_detail, stringResource(theme.titleRes())), size = 13, muted = true)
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
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                            .background(colorResource(if (selected) R.color.ink else R.color.modifier))
                            .selectable(selected = selected, role = Role.RadioButton) { target = option }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier.size(16.dp).clip(CircleShape).background(Color(swatch))
                                .border(1.dp, colorResource(if (selected) R.color.page else R.color.rule), CircleShape),
                        )
                        Column(Modifier.weight(1f)) {
                            Label(stringResource(option.labelRes), size = 13, weight = FontWeight.Medium, inverted = selected)
                        }
                    }
                }
            }

            // 2D Saturation / Value box
            val hueColor = remember(hsv[0]) { Color(HexColor.fromHsv(hsv[0], 1f, 1f)) }
            val svDesc = stringResource(R.string.theme_sv_picker_desc)
            val svState = stringResource(
                R.string.theme_sv_picker_state,
                (hsv[1] * 100f).toInt(),
                (hsv[2] * 100f).toInt(),
                HexColor.format(liveColorInt),
            )
            Canvas(
                Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(12.dp))
                    .semantics {
                        contentDescription = svDesc
                        stateDescription = svState
                    }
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
                    },
            ) {
                drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                val px = (hsv[1].coerceIn(0f, 1f)) * size.width
                val py = (1f - hsv[2].coerceIn(0f, 1f)) * size.height
                drawCircle(Color.Black.copy(alpha = 0.45f), 9.dp.toPx(), Offset(px, py), style = Stroke(2.5.dp.toPx()))
                drawCircle(Color.White, 8.dp.toPx(), Offset(px, py), style = Stroke(2.dp.toPx()))
            }

            // Hue slider (48dp touch target, 22dp drawn track)
            val hueColors = remember {
                listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)
            }
            val hueDesc = stringResource(R.string.theme_hue_slider_desc)
            val hueDeg = hsv[0].toInt()
            val hueState = pluralStringResource(R.plurals.theme_hue_slider_state, hueDeg, hueDeg)
            Box(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        contentDescription = hueDesc
                        stateDescription = hueState
                        progressBarRangeInfo = ProgressBarRangeInfo(hsv[0].coerceIn(0f, 360f), 0f..360f)
                        setProgress { targetHue ->
                            val h = targetHue.coerceIn(0f, 360f)
                            isDragging = false
                            hsv = floatArrayOf(h, hsv[1], hsv[2])
                            applyColor(HexColor.fromHsv(h, hsv[1], hsv[2]), updateHsv = false)
                            true
                        }
                    }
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
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(11.dp))) {
                    drawRect(Brush.horizontalGradient(hueColors))
                    val hx = (hsv[0].coerceIn(0f, 360f) / 360f) * size.width
                    drawCircle(Color.White, 9.dp.toPx(), Offset(hx, size.height / 2f), style = Stroke(2.5.dp.toPx()))
                }
            }

            // #RRGGBB field + current swatch
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(track).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.size(24.dp).clip(CircleShape).background(Color(liveColorInt))
                        .border(1.dp, colorResource(R.color.rule), CircleShape),
                )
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
                    modifier = Modifier.weight(1f),
                )
                Label(
                    stringResource(
                        if ((target == ColorTarget.Glyph && customGlyph == null) || (target == ColorTarget.Accent && customAccent == null)) {
                            R.string.common_default
                        } else {
                            R.string.common_custom
                        },
                    ),
                    size = 12,
                    muted = true,
                )
            }

            // Suggested swatches (2 rows of 5 for >= 48dp touch targets)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SWATCHES.chunked(5).forEach { rowSwatches ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        rowSwatches.forEach { (swatch, nameRes) ->
                            val selected = (swatch and 0x00FFFFFF) == (liveColorInt and 0x00FFFFFF)
                            val swatchDesc = stringResource(
                                R.string.theme_swatch_desc,
                                stringResource(nameRes),
                                HexColor.format(swatch),
                            )
                            Box(
                                Modifier.weight(1f).heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .selectable(selected = selected, role = Role.RadioButton) {
                                        applyColor(swatch, updateHsv = true)
                                    }
                                    .semantics { contentDescription = swatchDesc },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier.size(30.dp).clip(CircleShape).background(Color(swatch))
                                        .border(
                                            if (selected) 2.dp else 1.dp,
                                            if (selected) ink else colorResource(R.color.rule),
                                            CircleShape,
                                        ),
                                )
                            }
                        }
                    }
                }
            }

            // Live single-row keyboard preview with an active key
            val rowBg = Color(if (theme == KeyboardTheme.Transparent && !hasImage) 0xFF1C1C1E.toInt() else livePalette.background or 0xFF000000.toInt())
            val rowKeyFill = Color(livePalette.keyFill ?: if (livePalette.lightGlyphs) 0x22FFFFFF else 0x14000000)
            val rowPressedFill = Color(livePalette.keyPressed ?: if (livePalette.lightGlyphs) 0x3DFFFFFF else 0x26000000)
            val rowGlassBorder = Color(livePalette.panelEdge)
            Box(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(10.dp)).background(rowBg).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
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
                Label(
                    stringResource(
                        R.string.theme_low_contrast_warning,
                        String.format(Locale.getDefault(), "%.1f", contrastRatio),
                    ),
                    size = 13,
                    muted = true,
                    lines = 2,
                )
            }

            ActionButton(stringResource(R.string.theme_reset_colors), enabled = hasCustom) { settings.resetColors(theme) }
        }
    }
}

@Composable
internal fun ThemePagePreview(
    settings: ThemeSettings,
    revision: Int,
    keyFont: KeyFont,
    numberRowEnabled: Boolean,
    scale: Float = 1f,
) {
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
    val previewFont = remember(context, keyFont) {
        when (keyFont) {
            KeyFont.Inter -> inter
            KeyFont.Mono -> FontFamily.Monospace
            KeyFont.System -> FontFamily.Default
            KeyFont.Rounded -> runCatching {
                FontFamily(KeyFontResolver.typeface(context, keyFont))
            }.getOrDefault(FontFamily.Default)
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

    val previewHeight = ((if (numberRowEnabled) 152 else 116) * scale).dp
    val keyHeight = (36 * scale).dp
    val numberKeyHeight = (28 * scale).dp
    val rows = remember(numberRowEnabled) {
        buildList {
            if (numberRowEnabled) add("1 2 3 4 5 6 7 8 9 0" to true)
            add("Q W E R T Y U" to false)
            add("A S D F G H J" to false)
        }
    }

    Box(Modifier.fillMaxWidth().height(previewHeight).clip(RoundedCornerShape(14.dp)).background(Color(0xFF101216))) {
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
            val baseFontSize = (18 * Math.sqrt(scale.toDouble())).sp
            val numberFontSize = (13 * Math.sqrt(scale.toDouble())).sp
            for ((row, isNumberRow) in rows) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (isNumberRow) 4.dp else 6.dp),
                ) {
                    for (key in row.split(' ')) {
                        val pressed = !isNumberRow && key == "H"
                        ThemePreviewKeyCap(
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
                            fontFamily = previewFont,
                            fontSize = if (isNumberRow) numberFontSize else baseFontSize,
                            modifier = Modifier.weight(1f).height(if (isNumberRow) numberKeyHeight else keyHeight),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemePreviewKeyCap(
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
    fontFamily: FontFamily,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    when (keyStyle) {
        KeyStyle.FlatMinimal -> {
            Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                BasicText(label, style = TextStyle(fontFamily = fontFamily, fontSize = fontSize, color = if (pressed) activeColor else restColor))
                Spacer(Modifier.height(2.dp).width(14.dp).background(if (pressed) accentColor else Color.Transparent))
            }
        }
        KeyStyle.SoftKeycap, KeyStyle.Pill -> {
            val shape = if (keyStyle == KeyStyle.Pill) RoundedCornerShape(50) else RoundedCornerShape(8.dp)
            Box(
                modifier.clip(shape).background(if (pressed) pressedFill else keyFill),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(label, style = TextStyle(fontFamily = fontFamily, fontSize = fontSize, color = if (pressed) activeColor else restColor))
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
                BasicText(label, style = TextStyle(fontFamily = fontFamily, fontSize = fontSize, color = if (pressed) activeColor else restColor))
            }
        }
    }
}
