package app.clapchat.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.em
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.style.TextAlign
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TextColors
import app.clapchat.shared.model.TextFonts
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TextPreset
import app.clapchat.shared.model.TextStyle
import app.clapchat.shared.model.TimelineOps
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** The tab and colour part last used, so the panel opens where the user left it. */
private object TextPanelMemory {
    var tab by mutableStateOf(TextTab.Styles)
    var part by mutableStateOf(TextColors.Part.Fill)
}

private enum class TextTab(val label: StringResource, val icon: ImageVector) {
    Styles(Res.string.text_tab_styles, Icons.Styles), Font(Res.string.text_tab_font, Icons.Font), Colour(Res.string.text_tab_colour, Icons.Colour)
}

/**
 * The text panel: the words, then ready-made styles, fonts shown in their own face, and colours for
 * the letters, the outline and the box. Every change shows at once on the preview; ✕ puts it all back.
 */
@Composable
fun TextPanel(model: EditorModel, project: Project, t: TextItem) {
    fun set(key: String?, change: (TextStyle) -> TextStyle) =
        model.edit(key?.let { "$it:${t.id}" }) { pr -> TimelineOps.updateText(pr, t.id) { it.copy(style = change(it.style)) } }

    Field(t.text, { v -> model.edit("text:${t.id}") { pr -> TimelineOps.updateText(pr, t.id) { it.copy(text = v) } } },
        stringResource(Res.string.text_hint), "", KeyboardType.Text)
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextTab.entries.forEach { tab -> Chip(stringResource(tab.label), TextPanelMemory.tab == tab, { TextPanelMemory.tab = tab }, icon = tab.icon) }
    }
    Spacer(Modifier.height(12.dp))
    when (TextPanelMemory.tab) {
        TextTab.Styles -> PresetRow(t.style) { preset -> set(null) { preset.applyTo(it) } }
        TextTab.Font -> {
            FontGrid(t.style.fontFamily) { family -> set(null) { it.copy(fontFamily = family) } }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(stringResource(Res.string.text_bold), t.style.bold, { set(null) { it.copy(bold = !it.bold) } }, icon = Icons.Bold)
                Chip(stringResource(Res.string.text_caps), t.style.uppercase, { set(null) { it.copy(uppercase = !it.uppercase) } }, icon = Icons.Caps)
            }
            Spacer(Modifier.height(6.dp))
            Text(stringResource(Res.string.text_size), style = Type.caption)
            Slider(
                value = t.style.size.toFloat(), valueRange = 0.02f..0.15f,
                onValueChange = { v -> set("text-size") { it.copy(size = v.toDouble()) } },
                onValueChangeFinished = { model.endGesture() },
                colors = SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent, inactiveTrackColor = Palette.border),
            )
        }
        TextTab.Colour -> ColourControls(model, project, t, ::set)
    }
    Spacer(Modifier.height(10.dp))
    Text(stringResource(Res.string.text_gesture_hint), style = Type.caption)
}

private val PresetTileBackground = Brush.linearGradient(listOf(Color(0xFF5E7186), Color(0xFF26303D)))

private fun TextPreset.label(): StringResource = when (this) {
    TextPreset.Classic -> Res.string.text_preset_classic
    TextPreset.Poster -> Res.string.text_preset_poster
    TextPreset.Label -> Res.string.text_preset_label
    TextPreset.Comic -> Res.string.text_preset_comic
    TextPreset.Note -> Res.string.text_preset_note
    TextPreset.Elegant -> Res.string.text_preset_elegant
    TextPreset.Sign -> Res.string.text_preset_sign
    TextPreset.Soft -> Res.string.text_preset_soft
    TextPreset.Typewriter -> Res.string.text_preset_typewriter
    TextPreset.Retro -> Res.string.text_preset_retro
}

/** Each style is shown as its own name drawn in that style, on a mid-tone tile so light and dark both read. */
@Composable
private fun PresetRow(current: TextStyle, onPick: (TextPreset) -> Unit) {
    val picked = TextPreset.of(current)
    val px = with(LocalDensity.current) { 17.dp.toPx() }.toDouble()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextPreset.entries.forEach { preset ->
            val selected = preset == picked
            val name = stringResource(preset.label())
            PressScale({ onPick(preset) }, Modifier.semantics { this.selected = selected; contentDescription = name }) { m ->
                Box(
                    m.size(width = 104.dp, height = 64.dp).clip(RoundedCornerShape(12.dp)).background(PresetTileBackground)
                        .border(if (selected) 2.dp else 1.dp, if (selected) Palette.accent else Palette.border, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    StyledText(if (preset.style.uppercase) name.uppercase() else name, preset.style, px, maxLines = 1)
                    if (selected) SelectedMark(Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
            }
        }
    }
}

/** A small accent disc with a check: a picked option never relies on colour alone. */
@Composable
private fun SelectedMark(modifier: Modifier = Modifier) {
    Box(modifier.size(18.dp).clip(CircleShape).background(Palette.accent), contentAlignment = Alignment.Center) {
        Icon(Icons.Check, null, tint = Palette.onAccent, modifier = Modifier.size(12.dp))
    }
}

/** Every font as its own name in its own face, three to a row, grouped by kind. */
@Composable
private fun FontGrid(current: String?, onPick: (String) -> Unit) {
    val picked = TextFonts.resolve(current).family
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextFonts.all.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { font ->
                    val selected = font.family == picked
                    PressScale({ onPick(font.family) }, Modifier.weight(1f).semantics { this.selected = selected }) { m ->
                        Box(
                            m.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(12.dp))
                                .background(if (selected) Palette.accent else Palette.control).padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            // A one-word name shrinks to one line rather than break inside the word.
                            BasicText(
                                font.family, maxLines = if (' ' in font.family) 2 else 1, overflow = TextOverflow.Ellipsis,
                                autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 14.sp),
                                style = Type.body.copy(fontFamily = textFontFamily(font.family), lineHeight = 1.15.em,
                                    textAlign = TextAlign.Center, color = if (selected) Palette.onAccent else Palette.text),
                            )
                            if (selected) SelectedMark(Modifier.align(Alignment.TopEnd).padding(top = 3.dp).size(14.dp))
                        }
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * Colours for the letters, the outline or the box: no colour (outline and box), the project's recent
 * colours, the palette, and a free picker. Each pick keeps the text readable ([TextColors.pick]).
 */
@Composable
private fun ColourControls(model: EditorModel, project: Project, t: TextItem, set: (String?, (TextStyle) -> TextStyle) -> Unit) {
    val part = TextPanelMemory.part
    val current: String? = when (part) {
        TextColors.Part.Fill -> t.style.color
        TextColors.Part.Outline -> t.style.outline
        TextColors.Part.Box -> t.style.background
    }?.let { TextColors.opaque(it).uppercase() }
    var custom by remember { mutableStateOf(false) }
    fun pick(hex: String, key: String? = null) = set(key) { TextColors.pick(it, part, hex) }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            Triple(TextColors.Part.Fill, Res.string.text_part_fill, Icons.TextFill), Triple(TextColors.Part.Outline, Res.string.text_outline, Icons.TextOutline),
            Triple(TextColors.Part.Box, Res.string.text_box, Icons.TextBox),
        ).forEach { (p, label, icon) -> Chip(stringResource(label), part == p, { TextPanelMemory.part = p }, icon = icon) }
    }
    Spacer(Modifier.height(12.dp))
    val recent = TextColors.recent(project)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (part != TextColors.Part.Fill) NoColourSwatch(current == null) {
            set(null) { if (part == TextColors.Part.Outline) it.copy(outline = null) else it.copy(background = null) }
        }
        RainbowSwatch(custom, stringResource(Res.string.text_colour_custom)) { custom = !custom }
        if (recent.isNotEmpty()) {
            Text(stringResource(Res.string.text_colour_recent), style = Type.caption, modifier = Modifier.padding(start = 4.dp))
            recent.forEach { hex -> Swatch(hex, hex == current) { pick(hex) } }
        }
    }
    Spacer(Modifier.height(10.dp))
    if (custom) {
        ColourPicker(current ?: "#FFFFFF", onChange = { pick(it, "text-colour-${part.name}") }, onEnd = { model.endGesture() })
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextColors.palette.chunked(5).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    row.forEach { hex -> Swatch(hex, hex == current) { pick(hex) } }
                }
            }
        }
    }
    val box = t.style.background
    if (part == TextColors.Part.Box && box != null) {
        val alpha = if (box.length == 9) box.substring(7).toInt(16) / 255f else 1f
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.text_box_opacity), style = Type.caption, modifier = Modifier.weight(1f))
            Text("${(alpha * 100).roundToInt()} %", style = Type.caption.copy(fontFeatureSettings = "tnum"))
        }
        Slider(
            value = alpha, valueRange = 0.2f..1f,
            onValueChange = { a ->
                val hex = (a * 255).roundToInt().coerceIn(0, 255).toString(16).padStart(2, '0').uppercase()
                set("text-box-alpha") { s -> s.copy(background = s.background?.let { TextColors.opaque(it) + hex }) }
            },
            onValueChangeFinished = { model.endGesture() },
            colors = SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent, inactiveTrackColor = Palette.border),
        )
    }
}

@Composable
private fun Swatch(hex: String, selected: Boolean, onClick: () -> Unit) {
    val c = parseColor(hex)
    PressScale(onClick, Modifier.semantics { this.selected = selected; contentDescription = hex }) { m ->
        Box(m.size(44.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(c)
                    .border(if (selected) 3.dp else 1.dp, if (selected) Palette.accent else Palette.border, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Icon(Icons.Check, null, tint = parseColor(TextColors.against(hex)), modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** "No colour": a struck-through circle, for turning the outline or the box off. */
@Composable
private fun NoColourSwatch(selected: Boolean, onClick: () -> Unit) {
    val label = stringResource(Res.string.text_colour_none)
    PressScale(onClick, Modifier.semantics { this.selected = selected; contentDescription = label }) { m ->
        Box(m.size(44.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(36.dp)) {
                drawCircle(Palette.control)
                drawCircle(if (selected) Palette.accent else Palette.border, style = Stroke((if (selected) 3 else 1).dp.toPx()))
                val d = size.width * 0.3f
                drawLine(Palette.danger, Offset(center.x - d, center.y + d), Offset(center.x + d, center.y - d), 2.dp.toPx())
            }
        }
    }
}

private val Rainbow = listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)

@Composable
private fun RainbowSwatch(open: Boolean, label: String, onClick: () -> Unit) {
    PressScale(onClick, Modifier.semantics { this.selected = open; contentDescription = label }) { m ->
        Box(m.size(44.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(Brush.sweepGradient(Rainbow))
                    .border(if (open) 3.dp else 1.dp, if (open) Palette.accent else Palette.border, CircleShape),
            )
        }
    }
}

/**
 * A free colour picker: a square for shade (left to right) and brightness (bottom to top) of the
 * hue picked on the bar under it. Changes are live; lifting the finger ends one undo step.
 */
@Composable
private fun ColourPicker(hex: String, onChange: (String) -> Unit, onEnd: () -> Unit) {
    var hsv by remember { mutableStateOf(TextColors.toHsv(hex)) }
    val change by rememberUpdatedState(onChange)
    val end by rememberUpdatedState(onEnd)
    fun emit(next: TextColors.Hsv) { hsv = next; change(TextColors.fromHsv(next)) }
    val shade = stringResource(Res.string.text_colour_shade)
    val hueLabel = stringResource(Res.string.text_colour_hue)

    Box(Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(12.dp)).semantics { contentDescription = shade }.pointerInput(Unit) {
        fun at(o: Offset) = emit(hsv.copy(s = (o.x / size.width).toDouble().coerceIn(0.0, 1.0), v = (1 - o.y / size.height).toDouble().coerceIn(0.0, 1.0)))
        detectTapGestures { at(it); end() }
    }.pointerInput(Unit) {
        fun at(o: Offset) = emit(hsv.copy(s = (o.x / size.width).toDouble().coerceIn(0.0, 1.0), v = (1 - o.y / size.height).toDouble().coerceIn(0.0, 1.0)))
        detectDragGestures(onDragStart = { at(it) }, onDragEnd = { end() }, onDragCancel = { end() }) { ch, _ -> ch.consume(); at(ch.position) }
    }) {
        val pure = parseColor(TextColors.fromHsv(TextColors.Hsv(hsv.h, 1.0, 1.0)))
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.horizontalGradient(listOf(Color.White, pure)))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
            val x = (hsv.s * size.width).toFloat(); val y = ((1 - hsv.v) * size.height).toFloat()
            drawCircle(Color.White, 10.dp.toPx(), Offset(x, y), style = Stroke(3.dp.toPx()))
            drawCircle(Color.Black.copy(alpha = 0.4f), 12.dp.toPx(), Offset(x, y), style = Stroke(1.dp.toPx()))
        }
    }
    Spacer(Modifier.height(10.dp))
    Box(Modifier.fillMaxWidth().height(32.dp).clip(RoundedCornerShape(16.dp)).semantics { contentDescription = hueLabel }.pointerInput(Unit) {
        fun at(o: Offset) = emit(hsv.copy(h = (o.x / size.width * 360).toDouble().coerceIn(0.0, 359.9)))
        detectTapGestures { at(it); end() }
    }.pointerInput(Unit) {
        fun at(o: Offset) = emit(hsv.copy(h = (o.x / size.width * 360).toDouble().coerceIn(0.0, 359.9)))
        detectDragGestures(onDragStart = { at(it) }, onDragEnd = { end() }, onDragCancel = { end() }) { ch, _ -> ch.consume(); at(ch.position) }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.horizontalGradient(Rainbow))
            val x = (hsv.h / 360 * size.width).toFloat()
            drawCircle(Color.White, size.height / 2 - 3.dp.toPx(), Offset(x, size.height / 2), style = Stroke(3.dp.toPx()))
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(parseColor(TextColors.fromHsv(hsv))).border(1.dp, Palette.border, CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(TextColors.fromHsv(hsv), style = Type.caption.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.SemiBold))
    }
}
