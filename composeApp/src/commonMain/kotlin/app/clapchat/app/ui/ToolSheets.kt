package app.clapchat.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import app.clapchat.shared.model.Geometry
import app.clapchat.shared.model.Looks
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.CaptionPreset
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.ColorEffect
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.FadeEffect
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.Item
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.ToolKind
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

// TimelineOps.effect is inline and built for a newer JVM target than the Android code.
private inline fun <reified T : app.clapchat.shared.model.Effect> fx(item: Item): T? = item.effects.filterIsInstance<T>().firstOrNull()

private val sliderColors @Composable get() = SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent, inactiveTrackColor = Palette.border)

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, model: EditorModel, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.caption, modifier = Modifier.weight(1f))
        Text(shown, style = Type.caption.copy(fontFeatureSettings = "tnum"))
    }
    Slider(value, onChange, valueRange = range, onValueChangeFinished = { model.endGesture() }, colors = sliderColors)
}

/** One adjustable value: what the chip says, the slider range, and how the value reads. */
private class Param(val label: String, val icon: ImageVector, val value: Float, val range: ClosedFloatingPointRange<Float>, val shown: String, val onChange: (Float) -> Unit)

/** A row of parameters and one slider for the picked one: short enough to keep the preview in view. */
@Composable
private fun ParamPicker(model: EditorModel, params: List<Param>) {
    var picked by remember { mutableStateOf(0) }
    val p = params[picked.coerceIn(0, params.lastIndex)]
    ChipRow { params.forEachIndexed { i, q -> Chip(q.label, i == picked, { picked = i }, icon = q.icon) } }
    Spacer(Modifier.height(4.dp))
    LabeledSlider(p.label, p.value, p.range, p.shown, model, p.onChange)
}

@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

/** Filters, colour adjustments and picture fades of a clip or overlay. */
@Composable
fun AdjustSheet(model: EditorModel, item: Item) {
    val filter = fx<FilterEffect>(item)
    val color = fx<ColorEffect>(item) ?: ColorEffect()
    val fade = fx<FadeEffect>(item) ?: FadeEffect()
    fun set(key: String, e: app.clapchat.shared.model.Effect) = model.edit("$key:${item.id}") { TimelineOps.setEffect(it, item.id, e) }

    val frame = LocalPreviewFrames.current.thumbnail(assetOf(item))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilterTile(frame, null, stringResource(Res.string.adjust_none), filter == null) { model.edit { TimelineOps.removeEffect(it, item.id, FilterEffect::class) } }
        FilterLook.entries.forEach { look ->
            FilterTile(frame, look, look.name, filter?.look == look) { model.edit { TimelineOps.setEffect(it, item.id, FilterEffect(look, filter?.intensity ?: 1.0)) } }
        }
    }
    Spacer(Modifier.height(12.dp))
    ParamPicker(model, listOfNotNull(
        filter?.let { f -> Param(stringResource(Res.string.adjust_intensity), Icons.Intensity, f.intensity.toFloat(), 0f..1f, "${(f.intensity * 100).roundToInt()}%") { set("filter", f.copy(intensity = it.toDouble())) } },
        Param(stringResource(Res.string.adjust_brightness), Icons.Brightness, color.brightness.toFloat(), 0.5f..1.5f, pct(color.brightness - 1)) { set("color", color.copy(brightness = snap1(it))) },
        Param(stringResource(Res.string.adjust_contrast), Icons.Contrast, color.contrast.toFloat(), 0.5f..1.5f, pct(color.contrast - 1)) { set("color", color.copy(contrast = snap1(it))) },
        Param(stringResource(Res.string.adjust_saturation), Icons.Saturation, color.saturation.toFloat(), 0f..2f, pct(color.saturation - 1)) { set("color", color.copy(saturation = snap1(it))) },
        Param(stringResource(Res.string.adjust_temperature), Icons.Temperature, color.temperature.toFloat(), -1f..1f, pct(color.temperature)) { v ->
            set("color", color.copy(temperature = if (kotlin.math.abs(v) < 0.04f) 0.0 else (v * 100).roundToInt() / 100.0))
        },
        Param(stringResource(Res.string.adjust_fade_in), Icons.FadeIn, fade.inUs / 1e6f, 0f..3f, formatTime(fade.inUs)) { set("fade", fade.copy(inUs = (it * 10).roundToInt() * 100_000L)) },
        Param(stringResource(Res.string.adjust_fade_out), Icons.FadeOut, fade.outUs / 1e6f, 0f..3f, formatTime(fade.outUs)) { set("fade", fade.copy(outUs = (it * 10).roundToInt() * 100_000L)) },
    ))
}

private fun assetOf(item: Item): String? = (item as? Clip)?.assetId ?: (item as? OverlayItem)?.assetId

/** A filter shown on the clip's own frame; picked, it gets an accent ring and a check. */
@Composable
private fun FilterTile(frame: ImageBitmap?, look: FilterLook?, label: String, selected: Boolean, onClick: () -> Unit) {
    val ring by animateColorAsState(if (selected) Palette.accent else Color.Transparent, label = "filterRing")
    val matrix = look?.let { ColorFilter.colorMatrix(ColorMatrix(Geometry.colorMatrix(Looks.of(it).color))) }
    PressScale(onClick, Modifier.semantics { this.selected = selected }) { m ->
        Column(m.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(60.dp, 76.dp).border(2.dp, ring, RoundedCornerShape(12.dp)).padding(3.dp).clip(RoundedCornerShape(9.dp)).background(Palette.control)) {
                if (frame != null) Image(frame, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop, colorFilter = matrix)
                else Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color(0xFF7FA7C9), Color(0xFFC9A27F), Color(0xFF4E5B3A)))))
                if (selected) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp).clip(CircleShape).background(Palette.accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Check, null, tint = Palette.onAccent, modifier = Modifier.size(12.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(label, style = Type.caption, color = if (selected) Palette.accent else Palette.textSecondary, maxLines = 1)
        }
    }
}

private fun snap1(v: Float): Double = if (kotlin.math.abs(v - 1f) < 0.03f) 1.0 else (v * 100).roundToInt() / 100.0
private fun pct(d: Double): String = (d * 100).roundToInt().let { if (it > 0) "+$it" else "$it" }

/** Crop with handles on the picture, ratios drawn as shapes, rotation, mirror and the blurred canvas. */
@Composable
fun CropSheet(model: EditorModel, project: Project, item: Item, flipAvailable: Boolean) {
    val crop = when (item) { is Clip -> item.crop; is OverlayItem -> item.crop; else -> null } ?: Crop()
    val rotation = when (item) { is Clip -> item.transform.rotation; is OverlayItem -> item.transform.rotation; else -> 0.0 }
    val asset = TimelineOps.asset(project, assetOf(item) ?: "")
    val frame = LocalPreviewFrames.current.thumbnail(assetOf(item))
    val srcW = asset?.width?.takeIf { it > 0 } ?: frame?.width ?: 16
    val srcH = asset?.height?.takeIf { it > 0 } ?: frame?.height ?: 9
    val srcAspect = srcW.toDouble() / srcH
    // Ratios are what the viewer sees, after rotation; a quarter turn swaps them in source pixels.
    val quarter = ((rotation.roundToInt() % 180) + 180) % 180 == 90
    fun inSource(aspect: Double) = if (quarter) 1 / aspect else aspect
    fun setCrop(key: String?, c: Crop) = model.edit(key?.let { "$it:${item.id}" }) { pr ->
        when (item) {
            is Clip -> TimelineOps.updateClip(pr, item.id) { it.copy(crop = c.takeUnless { it.isFull }) }
            is OverlayItem -> TimelineOps.updateOverlay(pr, item.id) { it.copy(crop = c.takeUnless { it.isFull }) }
            else -> pr
        }
    }
    val ratios = listOf(1.0 to "1:1", 9.0 / 16 to "9:16", 0.8 to "4:5", 16.0 / 9 to "16:9")
    // The picked shape: free until a ratio is tapped, or the ratio the saved crop already has.
    var ratio by remember(item.id) {
        val shown = crop.width * srcW / (crop.height * srcH)
        mutableStateOf(if (crop.isFull) null else ratios.firstOrNull { kotlin.math.abs(inSource(it.first) - shown) < 0.01 }?.first)
    }

    val area = stringResource(Res.string.crop_area)
    val frameUi: @Composable (Modifier) -> Unit = { m ->
        CropFrame(frame, srcW, srcH, rotation, crop, ratio?.let(::inSource), area,
            onChange = { setCrop("crop", it) }, onEnd = { model.endGesture() }, modifier = m)
    }
    // In the editor the frame takes the preview's place; elsewhere it stays in the sheet.
    val slot = LocalCropFrameSlot.current
    if (slot != null) {
        SideEffect { slot.value = frameUi }
        DisposableEffect(slot) { onDispose { slot.value = null } }
    } else frameUi(Modifier.fillMaxWidth().height(220.dp))
    val outW = (crop.width * srcW).roundToInt(); val outH = (crop.height * srcH).roundToInt()
    Text(if (quarter) "$outH × $outW" else "$outW × $outH", style = Type.caption.copy(fontFeatureSettings = "tnum"),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp), textAlign = TextAlign.Center)
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        RatioShape(stringResource(Res.string.crop_original), srcAspect.let { if (quarter) 1 / it else it }, crop.isFull) { ratio = null; setCrop(null, Crop()) }
        RatioShape(stringResource(Res.string.crop_free), null, ratio == null && !crop.isFull) { ratio = null }
        ratios.forEach { (a, label) ->
            RatioShape(label, a, ratio == a) { ratio = a; setCrop(null, centred(srcAspect, inSource(a))) }
        }
    }
    (item as? Clip)?.let { c ->
        Spacer(Modifier.height(4.dp))
        LabeledSlider(stringResource(Res.string.crop_blur_fill), c.blurFill.toFloat(), 0f..100f, "${c.blurFill}", model) { v ->
            model.edit("blur:${c.id}") { pr -> TimelineOps.updateClip(pr, c.id) { it.copy(blurFill = v.roundToInt()) } }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryButton(stringResource(Res.string.crop_rotate), { model.edit { TimelineOps.rotateQuarter(it, item.id) } }, icon = Icons.Rotate)
        if (flipAvailable && item is Clip) {
            SecondaryButton(stringResource(Res.string.crop_flip_h), { model.runTool(ToolRequest(ToolKind.FlipH, clipId = item.id)) }, icon = Icons.Flip)
            SecondaryButton(stringResource(Res.string.crop_flip_v), { model.runTool(ToolRequest(ToolKind.FlipV, clipId = item.id)) }, icon = Icons.FlipV)
        }
    }
}

/** A crop ratio as its own shape; a dashed frame for a free crop. */
@Composable
private fun RatioShape(label: String, aspect: Double?, selected: Boolean, onClick: () -> Unit) {
    val tint by animateColorAsState(if (selected) Palette.accent else Palette.textSecondary, label = "ratio")
    PressScale(onClick, Modifier.semantics { this.selected = selected }) { m ->
        Column(m.width(52.dp).padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.size(36.dp)) {
                val a = (aspect ?: 1.0).toFloat()
                val side = size.minDimension * 0.86f
                val w = if (a >= 1) side else side * a; val h = if (a >= 1) side / a else side
                val tl = Offset((size.width - w) / 2, (size.height - h) / 2)
                val corner = CornerRadius(4.dp.toPx())
                if (selected) drawRoundRect(Palette.accent.copy(alpha = 0.25f), tl, Size(w, h), corner)
                drawRoundRect(tint, tl, Size(w, h), corner, style = Stroke(2.dp.toPx(),
                    pathEffect = if (aspect == null) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null))
            }
            Spacer(Modifier.height(2.dp))
            Text(label, style = Type.caption, color = tint)
        }
    }
}

/** The largest centred region of a picture with [srcAspect] that has [aspect]. */
private fun centred(srcAspect: Double, aspect: Double): Crop =
    if (aspect < srcAspect) { val w = aspect / srcAspect; Crop((1 - w) / 2, 0.0, (1 + w) / 2, 1.0) }
    else { val h = srcAspect / aspect; Crop(0.0, (1 - h) / 2, 1.0, (1 + h) / 2) }


/** Audio fades of a clip, overlay or the music, shown under its volume. */
@Composable
fun AudioFadeControls(model: EditorModel, item: Item) {
    val f = fx<AudioFadeEffect>(item) ?: AudioFadeEffect()
    fun set(e: AudioFadeEffect) = model.edit("afade:${item.id}") { TimelineOps.setEffect(it, item.id, e) }
    Spacer(Modifier.height(8.dp))
    LabeledSlider(stringResource(Res.string.audio_fade_in), f.inUs / 1e6f, 0f..5f, formatTime(f.inUs), model) { set(f.copy(inUs = (it * 10).roundToInt() * 100_000L)) }
    LabeledSlider(stringResource(Res.string.audio_fade_out), f.outUs / 1e6f, 0f..5f, formatTime(f.outUs), model) { set(f.copy(outUs = (it * 10).roundToInt() * 100_000L)) }
}

/** Automatic captions: language and look; with captions in place it restyles them. */
@Composable
fun CaptionsSheet(model: EditorModel, project: Project, onDone: () -> Unit) {
    val existing = TimelineOps.captions(project)
    var preset by remember { mutableStateOf(CaptionPreset.entries.firstOrNull { p -> existing.firstOrNull()?.style == p.style } ?: CaptionPreset.Classic) }
    var language by remember { mutableStateOf<String?>(null) }
    Text(stringResource(Res.string.captions_body), style = Type.body.copy(color = Palette.textSecondary))
    Spacer(Modifier.height(12.dp))
    Text(stringResource(Res.string.captions_style), style = Type.caption)
    Spacer(Modifier.height(6.dp))
    ChipRow {
        CaptionPreset.entries.forEach { p ->
            val icon = when (p) { CaptionPreset.Classic -> Icons.TextOutline; CaptionPreset.Bold -> Icons.Bold; CaptionPreset.Box -> Icons.TextBox; CaptionPreset.Minimal -> Icons.Text }
            Chip(p.name, preset == p, icon = icon, onClick = {
                preset = p
                if (existing.isNotEmpty()) model.edit { TimelineOps.styleCaptions(it, p.style) }
            })
        }
    }
    Spacer(Modifier.height(12.dp))
    Text(stringResource(Res.string.captions_language), style = Type.caption)
    Spacer(Modifier.height(6.dp))
    ChipRow {
        listOf(null to stringResource(Res.string.captions_auto), "it" to "Italiano", "en" to "English", "es" to "Español", "fr" to "Français", "de" to "Deutsch").forEach { (code, label) ->
            Chip(label, language == code, { language = code }, icon = if (code == null) Icons.Globe else null)
        }
    }
    Spacer(Modifier.height(16.dp))
    PrimaryButton(stringResource(if (existing.isEmpty()) Res.string.captions_make else Res.string.captions_redo), {
        model.runTool(ToolRequest(ToolKind.Captions, language = language, captionPreset = preset)); onDone()
    }, Modifier.fillMaxWidth(), icon = Icons.Captions)
}

/** Cuts the quiet parts (and, if asked, filler words) out of every clip. */
@Composable
fun SilencesSheet(model: EditorModel, onDone: () -> Unit) {
    var threshold by remember { mutableStateOf(-35f) }
    var fillers by remember { mutableStateOf(false) }
    Text(stringResource(Res.string.silences_body), style = Type.body.copy(color = Palette.textSecondary))
    Spacer(Modifier.height(12.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(Res.string.silences_threshold), style = Type.caption, modifier = Modifier.weight(1f))
        Text("${threshold.roundToInt()} dB", style = Type.caption.copy(fontFeatureSettings = "tnum"))
    }
    Slider(threshold, { threshold = it }, valueRange = -50f..-20f, colors = sliderColors)
    ToggleRow(stringResource(Res.string.silences_fillers), fillers, { fillers = it }, icon = Icons.Filler)
    Spacer(Modifier.height(16.dp))
    PrimaryButton(stringResource(Res.string.silences_run), {
        model.runTool(ToolRequest(ToolKind.CutSilences, factor = threshold.roundToInt().toDouble(), fillers = fillers)); onDone()
    }, Modifier.fillMaxWidth(), icon = Icons.Silence)
}

/** Smooth slow motion: new frames are made between the real ones on the server's GPU. */
@Composable
fun SlowMotionSheet(model: EditorModel, clip: Clip, onDone: () -> Unit) {
    Text(stringResource(Res.string.slowmo_body), style = Type.body.copy(color = Palette.textSecondary))
    Spacer(Modifier.height(12.dp))
    var factor by remember { mutableStateOf(2.0) }
    ChipRow { listOf(2.0, 4.0).forEach { f -> Chip(formatSpeed(1 / f), factor == f, { factor = f }) } }
    Spacer(Modifier.height(16.dp))
    PrimaryButton(stringResource(Res.string.slowmo_run), { model.runTool(ToolRequest(ToolKind.SlowMotion, clipId = clip.id, factor = factor)); onDone() },
        Modifier.fillMaxWidth(), icon = Icons.SlowMo)
}

/** The export's look: presets for where the video goes. */
@Composable
fun ExportPresets(model: EditorModel, format: AspectFormat, offer4K: Boolean) {
    var picked by remember { mutableStateOf(ExportPreset.entries.firstOrNull { it.request == model.exportRequest } ?: ExportPreset.Social) }
    val selected = if (offer4K || picked != ExportPreset.FourK) picked else ExportPreset.Social
    ChipRow {
        ExportPreset.entries.filter { offer4K || it != ExportPreset.FourK }.forEach { p ->
            val icon = when (p) {
                ExportPreset.Social -> Icons.Vertical; ExportPreset.Smooth -> Icons.Smooth
                ExportPreset.YouTube, ExportPreset.FourK -> Icons.Widescreen
                ExportPreset.Small -> Icons.Smaller; ExportPreset.Messaging -> Icons.PaperPlane
            }
            Chip(p.label, selected == p, { picked = p; model.exportRequest = p.request }, icon = icon)
        }
    }
    if (selected == ExportPreset.FourK) {
        val (width, height) = format.size(selected.request.shortSide)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(Res.string.export_dimensions, width, height), style = Type.caption)
    }
    Spacer(Modifier.height(12.dp))
}
