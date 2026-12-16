package app.clapchat.app.ui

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.api.ToolRequest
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
private fun SheetTitle(text: String) = Text(text, style = Type.heading, modifier = Modifier.padding(bottom = 14.dp))

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, model: EditorModel, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.caption, modifier = Modifier.weight(1f))
        Text(shown, style = Type.caption.copy(fontFeatureSettings = "tnum"))
    }
    Slider(value, onChange, valueRange = range, onValueChangeFinished = { model.endGesture() }, colors = sliderColors)
}

/** One adjustable value: what the chip says, the slider range, and how the value reads. */
private class Param(val label: String, val value: Float, val range: ClosedFloatingPointRange<Float>, val shown: String, val onChange: (Float) -> Unit)

/** A row of parameters and one slider for the picked one: short enough to keep the preview in view. */
@Composable
private fun ParamPicker(model: EditorModel, params: List<Param>) {
    var picked by remember { mutableStateOf(0) }
    val p = params[picked.coerceIn(0, params.lastIndex)]
    ChipRow { params.forEachIndexed { i, q -> Chip(q.label, i == picked, { picked = i }) } }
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

    SheetTitle(stringResource(Res.string.adjust_title))
    Text(stringResource(Res.string.adjust_filter), style = Type.caption)
    Spacer(Modifier.height(6.dp))
    ChipRow {
        Chip(stringResource(Res.string.adjust_none), filter == null, { model.edit { TimelineOps.removeEffect(it, item.id, FilterEffect::class) } })
        FilterLook.entries.forEach { look ->
            Chip(look.name, filter?.look == look, { model.edit { TimelineOps.setEffect(it, item.id, FilterEffect(look, filter?.intensity ?: 1.0)) } })
        }
    }
    Spacer(Modifier.height(4.dp))
    ParamPicker(model, listOfNotNull(
        filter?.let { f -> Param(stringResource(Res.string.adjust_intensity), f.intensity.toFloat(), 0f..1f, "${(f.intensity * 100).roundToInt()}%") { set("filter", f.copy(intensity = it.toDouble())) } },
        Param(stringResource(Res.string.adjust_brightness), color.brightness.toFloat(), 0.5f..1.5f, pct(color.brightness - 1)) { set("color", color.copy(brightness = snap1(it))) },
        Param(stringResource(Res.string.adjust_contrast), color.contrast.toFloat(), 0.5f..1.5f, pct(color.contrast - 1)) { set("color", color.copy(contrast = snap1(it))) },
        Param(stringResource(Res.string.adjust_saturation), color.saturation.toFloat(), 0f..2f, pct(color.saturation - 1)) { set("color", color.copy(saturation = snap1(it))) },
        Param(stringResource(Res.string.adjust_temperature), color.temperature.toFloat(), -1f..1f, pct(color.temperature)) { v ->
            set("color", color.copy(temperature = if (kotlin.math.abs(v) < 0.04f) 0.0 else (v * 100).roundToInt() / 100.0))
        },
        Param(stringResource(Res.string.adjust_fade_in), fade.inUs / 1e6f, 0f..3f, formatTime(fade.inUs)) { set("fade", fade.copy(inUs = (it * 10).roundToInt() * 100_000L)) },
        Param(stringResource(Res.string.adjust_fade_out), fade.outUs / 1e6f, 0f..3f, formatTime(fade.outUs)) { set("fade", fade.copy(outUs = (it * 10).roundToInt() * 100_000L)) },
    ))
}

private fun snap1(v: Float): Double = if (kotlin.math.abs(v - 1f) < 0.03f) 1.0 else (v * 100).roundToInt() / 100.0
private fun pct(d: Double): String = (d * 100).roundToInt().let { if (it > 0) "+$it" else "$it" }

/** Crop, rotation, mirror and the blurred canvas behind a clip that does not fill the frame. */
@Composable
fun CropSheet(model: EditorModel, project: Project, item: Item, flipAvailable: Boolean) {
    val crop = when (item) { is Clip -> item.crop; is OverlayItem -> item.crop; else -> null } ?: Crop()
    val asset = TimelineOps.asset(project, (item as? Clip)?.assetId ?: (item as? OverlayItem)?.assetId ?: "")
    val srcAspect = if (asset != null && asset.width > 0 && asset.height > 0) asset.width.toDouble() / asset.height else 16.0 / 9
    fun setCrop(key: String?, c: Crop) = model.edit(key?.let { "$it:${item.id}" }) { pr ->
        when (item) {
            is Clip -> TimelineOps.updateClip(pr, item.id) { it.copy(crop = c.takeUnless { it.isFull }) }
            is OverlayItem -> TimelineOps.updateOverlay(pr, item.id) { it.copy(crop = c.takeUnless { it.isFull }) }
            else -> pr
        }
    }

    SheetTitle(stringResource(Res.string.crop_title))
    ChipRow {
        Chip(stringResource(Res.string.crop_original), crop.isFull, { setCrop(null, Crop()) })
        listOf("1:1" to 1.0, "9:16" to 9.0 / 16, "4:5" to 0.8, "16:9" to 16.0 / 9).forEach { (label, aspect) ->
            val c = centred(srcAspect, aspect)
            Chip(label, !crop.isFull && near(crop, c), { setCrop(null, c) })
        }
    }
    Spacer(Modifier.height(4.dp))
    ParamPicker(model, listOfNotNull(
        Param(stringResource(Res.string.crop_left), crop.left.toFloat(), 0f..0.45f, pctOf(crop.left)) { setCrop("crop", crop.copy(left = it.toDouble())) },
        Param(stringResource(Res.string.crop_right), (1 - crop.right).toFloat(), 0f..0.45f, pctOf(1 - crop.right)) { setCrop("crop", crop.copy(right = 1 - it.toDouble())) },
        Param(stringResource(Res.string.crop_top), crop.top.toFloat(), 0f..0.45f, pctOf(crop.top)) { setCrop("crop", crop.copy(top = it.toDouble())) },
        Param(stringResource(Res.string.crop_bottom), (1 - crop.bottom).toFloat(), 0f..0.45f, pctOf(1 - crop.bottom)) { setCrop("crop", crop.copy(bottom = 1 - it.toDouble())) },
        (item as? Clip)?.let { c ->
            Param(stringResource(Res.string.crop_blur_fill), c.blurFill.toFloat(), 0f..100f, "${c.blurFill}") { v ->
                model.edit("blur:${c.id}") { pr -> TimelineOps.updateClip(pr, c.id) { it.copy(blurFill = v.roundToInt()) } }
            }
        },
    ))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryButton(stringResource(Res.string.crop_rotate), { model.edit { TimelineOps.rotateQuarter(it, item.id) } }, icon = Icons.Rotate)
        if (flipAvailable && item is Clip) {
            SecondaryButton(stringResource(Res.string.crop_flip_h), { model.runTool(ToolRequest(ToolKind.FlipH, clipId = item.id)) }, icon = Icons.Flip)
            SecondaryButton(stringResource(Res.string.crop_flip_v), { model.runTool(ToolRequest(ToolKind.FlipV, clipId = item.id)) })
        }
    }
}

/** The largest centred region of a picture with [srcAspect] that has [aspect]. */
private fun centred(srcAspect: Double, aspect: Double): Crop =
    if (aspect < srcAspect) { val w = aspect / srcAspect; Crop((1 - w) / 2, 0.0, (1 + w) / 2, 1.0) }
    else { val h = srcAspect / aspect; Crop(0.0, (1 - h) / 2, 1.0, (1 + h) / 2) }

private fun near(a: Crop, b: Crop) = listOf(a.left - b.left, a.top - b.top, a.right - b.right, a.bottom - b.bottom).all { kotlin.math.abs(it) < 0.005 }
private fun pctOf(d: Double) = "${(d * 100).roundToInt()}%"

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
    SheetTitle(stringResource(Res.string.captions_title))
    Text(stringResource(Res.string.captions_body), style = Type.body.copy(color = Palette.textSecondary))
    Spacer(Modifier.height(12.dp))
    Text(stringResource(Res.string.captions_style), style = Type.caption)
    Spacer(Modifier.height(6.dp))
    ChipRow {
        CaptionPreset.entries.forEach { p ->
            Chip(p.name, preset == p, {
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
            Chip(label, language == code, { language = code })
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
    SheetTitle(stringResource(Res.string.silences_title))
    Text(stringResource(Res.string.silences_body), style = Type.body.copy(color = Palette.textSecondary))
    Spacer(Modifier.height(12.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(Res.string.silences_threshold), style = Type.caption, modifier = Modifier.weight(1f))
        Text("${threshold.roundToInt()} dB", style = Type.caption.copy(fontFeatureSettings = "tnum"))
    }
    Slider(threshold, { threshold = it }, valueRange = -50f..-20f, colors = sliderColors)
    Chip(stringResource(Res.string.silences_fillers), fillers, { fillers = !fillers })
    Spacer(Modifier.height(16.dp))
    PrimaryButton(stringResource(Res.string.silences_run), {
        model.runTool(ToolRequest(ToolKind.CutSilences, factor = threshold.roundToInt().toDouble(), fillers = fillers)); onDone()
    }, Modifier.fillMaxWidth(), icon = Icons.Silence)
}

/** Smooth slow motion: new frames are made between the real ones on the server's GPU. */
@Composable
fun SlowMotionSheet(model: EditorModel, clip: Clip, onDone: () -> Unit) {
    SheetTitle(stringResource(Res.string.slowmo_title))
    Text(stringResource(Res.string.slowmo_body), style = Type.body.copy(color = Palette.textSecondary))
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(2.0, 4.0).forEach { f ->
            PrimaryButton("${formatSpeed(1 / f)}", { model.runTool(ToolRequest(ToolKind.SlowMotion, clipId = clip.id, factor = f)); onDone() }, Modifier.weight(1f))
        }
    }
}

/** Text style: outline, box, capitals, bold; captions show their presets too. */
@Composable
fun TextStyleControls(model: EditorModel, t: TextItem) {
    val s = t.style
    fun set(change: (app.clapchat.shared.model.TextStyle) -> app.clapchat.shared.model.TextStyle) =
        model.edit { pr -> TimelineOps.updateText(pr, t.id) { it.copy(style = change(it.style)) } }
    Spacer(Modifier.height(10.dp))
    ChipRow {
        Chip(stringResource(Res.string.text_bold), s.bold, { set { it.copy(bold = !it.bold) } })
        Chip(stringResource(Res.string.text_outline), s.outline != null, { set { it.copy(outline = if (it.outline == null) "#000000" else null) } })
        Chip(stringResource(Res.string.text_box), s.background != null, { set { it.copy(background = if (it.background == null) "#000000B3" else null) } })
        Chip("AA", s.uppercase, { set { it.copy(uppercase = !it.uppercase) } })
    }
}

/** The export's look: presets for where the video goes. */
@Composable
fun ExportPresets(model: EditorModel) {
    var picked by remember { mutableStateOf(ExportPreset.entries.firstOrNull { it.request == model.exportRequest } ?: ExportPreset.Social) }
    ChipRow {
        ExportPreset.entries.forEach { p ->
            Chip(p.label, picked == p, { picked = p; model.exportRequest = p.request })
        }
    }
    Spacer(Modifier.height(12.dp))
}
