package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import kotlin.math.max
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.ExportUi
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Transition
import app.clapchat.shared.model.TransitionKind
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Where the crop tool puts its frame: the editor draws it over the preview instead of inside the panel. */
val LocalCropFrameSlot = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.MutableState<(@Composable (Modifier) -> Unit)?>?> { null }

/** Tools that change the picture open as a panel in the timeline's place: the preview stays live and undimmed. */
fun Sheet.isPanel() = this != Sheet.None && this != Sheet.Export && this != Sheet.Chat

/** A tool panel under the preview, with ✕ (put back what the panel changed) and ✓ (keep it). */
@Composable
fun ToolPanel(
    sheet: Sheet, onCancel: () -> Unit, onDone: () -> Unit, app: AppModel, model: EditorModel, project: Project,
    clip: Clip?, overlay: app.clapchat.shared.model.OverlayItem?, text: TextItem?, flipAvailable: Boolean, transitionClip: Clip?,
    modifier: Modifier = Modifier,
) {
    val title = when (sheet) {
        Sheet.Speed -> Res.string.speed_title
        Sheet.Volume -> Res.string.volume_title
        Sheet.Music -> Res.string.music_title
        Sheet.Text -> Res.string.text_title
        Sheet.Transition -> Res.string.transition_panel_title
        Sheet.Format -> Res.string.format_title
        Sheet.Adjust -> Res.string.adjust_title
        Sheet.Crop -> Res.string.crop_title
        Sheet.Captions -> Res.string.captions_title
        Sheet.Silences -> Res.string.silences_title
        Sheet.SlowMotion -> Res.string.slowmo_title
        else -> null
    }
    Column(modifier.fillMaxWidth().testTag(TestTags.PANEL).clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)).background(Palette.surfaceRaised)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            PanelIcon(Icons.Close, stringResource(Res.string.panel_cancel), onCancel, filled = false)
            Text(title?.let { stringResource(it) } ?: "", style = Type.heading, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(1f))
            PanelIcon(Icons.Check, stringResource(Res.string.panel_done), onDone, filled = true)
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            when (sheet) {
                Sheet.Speed -> clip?.let { SpeedSheet(model, it) }
                Sheet.Volume -> (clip ?: overlay)?.let { item ->
                    val (volume, muted) = if (item is Clip) item.volume to item.muted else (item as app.clapchat.shared.model.OverlayItem).let { it.volume to it.muted }
                    VolumeSheet(volume, muted,
                        onVolume = { v -> model.edit("volume:${item.id}") { TimelineOps.setVolume(it, item.id, v) } },
                        onMute = { m -> model.edit { TimelineOps.setMuted(it, item.id, m) } })
                    AudioFadeControls(model, item)
                }
                Sheet.Music -> {
                    val m = TimelineOps.music(project)
                    if (m == null) Text(stringResource(Res.string.music_none), style = Type.caption)
                    else VolumeSheet(m.volume, m.muted,
                        onVolume = { v -> model.edit("volume:${m.id}") { TimelineOps.setVolume(it, m.id, v) } },
                        onMute = { mute -> model.edit { TimelineOps.setMuted(it, m.id, mute) } })
                    if (m != null) AudioFadeControls(model, m)
                }
                Sheet.Text -> text?.let { TextSheet(model, it) }
                Sheet.Transition -> transitionClip?.let { TransitionSheet(model, it) }
                Sheet.Format -> FormatSheet(project.format) { f -> model.edit { TimelineOps.setFormat(it, f) } }
                Sheet.Adjust -> (clip ?: overlay)?.let { AdjustSheet(model, it) }
                Sheet.Crop -> (clip ?: overlay)?.let { CropSheet(model, project, it, flipAvailable) }
                Sheet.Captions -> CaptionsSheet(model, project, onDone)
                Sheet.Silences -> SilencesSheet(model, onDone)
                Sheet.SlowMotion -> clip?.let { SlowMotionSheet(model, it, onDone) }
                Sheet.None, Sheet.Export, Sheet.Chat -> Unit
            }
        }
    }
}

/** 48 dp to touch; ✓ is the one filled action of the panel. */
@Composable
private fun PanelIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit, filled: Boolean) {
    PressScale(onClick) { m ->
        Box(m.size(48.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(if (filled) Palette.accent else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, description, tint = if (filled) Palette.onAccent else Palette.text, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Export and the agent stay modal: they are about the whole project, not the picture being edited. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorModalSheets(sheet: Sheet, onDismiss: () -> Unit, app: AppModel, model: EditorModel, export: ExportUi) {
    if (sheet != Sheet.Export && sheet != Sheet.Chat) return
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = Palette.surfaceRaised, scrimColor = Palette.background.copy(alpha = 0.5f)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            if (sheet == Sheet.Export) ExportSheet(app, model, export) else ChatSheet(app)
        }
    }
}

@Composable
private fun Title(text: String) {
    Text(text, style = Type.heading, modifier = Modifier.padding(bottom = 14.dp))
}

@Composable
private fun SpeedSheet(model: EditorModel, c: Clip) {
    val haptics = LocalHapticFeedback.current
    // A log scale: 1x sits in the middle, 0.25x and 4x at the ends; it snaps to 0.5x, 1x and 2x.
    var lastSnap by remember { mutableStateOf<Int?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(formatSpeed(c.speed), style = Type.title.copy(fontFeatureSettings = "tnum"), modifier = Modifier.width(80.dp))
        Text("${formatTime(c.durationUs)}", style = Type.timecode.copy(color = Palette.textSecondary))
    }
    val pos = (ln(c.speed) / ln(2.0)).toFloat()
    Slider(
        value = pos, valueRange = -2f..2f,
        onValueChange = { v ->
            val snap = v.roundToInt()
            val snapped = if (abs(v - snap) < 0.08f && snap in -1..1) snap.toFloat() else v
            if (snapped == snap.toFloat() && lastSnap != snap) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); lastSnap = snap }
            if (snapped != snap.toFloat()) lastSnap = null
            val s = (2.0.pow(snapped.toDouble()) * 100).roundToInt() / 100.0
            model.edit("speed:${c.id}") { TimelineOps.setSpeed(it, c.id, s) }
        },
        onValueChangeFinished = { model.endGesture() },
        colors = sliderColors(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf(0.25, 0.5, 1.0, 2.0, 4.0).forEach { s ->
            Chip(formatSpeed(s), c.speed == s, { model.edit { TimelineOps.setSpeed(it, c.id, s) } })
        }
    }
}

@Composable
private fun VolumeSheet(volume: Double, muted: Boolean, onVolume: (Double) -> Unit, onMute: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("${(volume * 100).roundToInt()}%", style = Type.title.copy(fontFeatureSettings = "tnum"), modifier = Modifier.weight(1f))
        Chip(stringResource(if (muted) Res.string.unmute else Res.string.mute), muted, { onMute(!muted) }, icon = if (muted) Icons.Mute else Icons.Volume)
    }
    var snappedAt100 by remember { mutableStateOf(false) }
    Slider(
        value = volume.toFloat(), valueRange = 0f..Limits.MAX_VOLUME.toFloat(),
        onValueChange = { v ->
            val near = abs(v - 1f) < 0.04f
            if (near && !snappedAt100) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
            snappedAt100 = near
            onVolume(if (near) 1.0 else (v * 100).roundToInt() / 100.0)
        },
        colors = sliderColors(),
    )
}

@Composable
private fun TextSheet(model: EditorModel, t: TextItem) {
    Field(t.text, { v -> model.edit("text:${t.id}") { pr -> TimelineOps.updateText(pr, t.id) { it.copy(text = v) } } },
        stringResource(Res.string.text_hint), "", KeyboardType.Text)
    Spacer(Modifier.height(12.dp))
    Text(stringResource(Res.string.text_size), style = Type.caption)
    Slider(
        value = t.style.size.toFloat(), valueRange = 0.02f..0.15f,
        onValueChange = { v -> model.edit("text-size:${t.id}") { pr -> TimelineOps.updateText(pr, t.id) { it.copy(style = it.style.copy(size = v.toDouble())) } } },
        onValueChangeFinished = { model.endGesture() },
        colors = sliderColors(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf("#FFFFFF", "#FFE082", "#4FC3F7", "#FF8A80", "#000000").forEach { hex ->
            val selected = t.style.color.equals(hex, true)
            PressScale({ model.edit { pr -> TimelineOps.updateText(pr, t.id) { it.copy(style = it.style.copy(color = hex)) } } }) { m ->
                val scale by animateFloatAsState(if (selected) 1.15f else 1f, Motion.bouncy(), label = "swatch")
                Box(m.size((30 * scale).dp).clip(RoundedCornerShape(50)).background(parseColor(hex))
                    .border(2.dp, if (selected) Palette.accent else Palette.border, RoundedCornerShape(50)))
            }
        }
    }
    TextStyleControls(model, t)
    Spacer(Modifier.height(10.dp))
    Text(stringResource(Res.string.text_drag_hint), style = Type.caption)
}

@Composable
private fun TransitionSheet(model: EditorModel, c: Clip) {
    val current = c.transitionOut?.kind ?: TransitionKind.Cut
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            TransitionKind.Cut to Res.string.transition_cut, TransitionKind.Crossfade to Res.string.transition_crossfade,
            TransitionKind.Slide to Res.string.transition_slide, TransitionKind.Zoom to Res.string.transition_zoom,
        ).forEach { (k, label) ->
            Chip(stringResource(label), current == k, {
                model.edit { TimelineOps.setTransition(it, c.id, k, c.transitionOut?.durationUs ?: Transition.DEFAULT_DURATION_US) }
            })
        }
    }
    val tr = c.transitionOut
    if (tr != null) {
        Spacer(Modifier.height(14.dp))
        Row { Text(stringResource(Res.string.transition_length), style = Type.caption, modifier = Modifier.weight(1f)); Text(formatTime(tr.durationUs), style = Type.timecode) }
        Slider(
            value = tr.durationUs / 1e6f, valueRange = 0.1f..2f,
            onValueChange = { v -> model.edit("tr:${c.id}") { TimelineOps.setTransition(it, c.id, tr.kind, (v * 1e6).toLong()) } },
            onValueChangeFinished = { model.endGesture() },
            colors = sliderColors(),
        )
    }
}

@Composable
private fun FormatSheet(current: AspectFormat, onPick: (AspectFormat) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        listOf(AspectFormat.Portrait to Res.string.format_portrait, AspectFormat.Landscape to Res.string.format_landscape, AspectFormat.Square to Res.string.format_square)
            .forEach { (f, label) ->
                val selected = f == current
                PressScale({ onPick(f) }) { m ->
                    Column(m.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        val w by animateFloatAsState(if (f.ratioWidth >= f.ratioHeight) 64f else 64f * f.ratioWidth / f.ratioHeight, Motion.bouncy(), label = "fw")
                        val h by animateFloatAsState(if (f.ratioHeight >= f.ratioWidth) 64f else 64f * f.ratioHeight / f.ratioWidth, Motion.bouncy(), label = "fh")
                        Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(w.dp, h.dp).clip(RoundedCornerShape(8.dp)).background(if (selected) Palette.accent.copy(alpha = 0.25f) else Palette.surface)
                                .border(2.dp, if (selected) Palette.accent else Palette.border, RoundedCornerShape(8.dp)))
                        }
                        Text(f.label, style = Type.label, color = if (selected) Palette.accent else Palette.text)
                        Text(stringResource(label), style = Type.caption)
                    }
                }
            }
    }
}

/** Share of the one export ring given to rendering on the server; saving to the gallery fills the rest. */
private const val RENDER_SHARE = 0.85f

/** One number for the whole export, so the ring runs once from empty to full. Null when no export is running. */
private fun exportFraction(e: ExportUi): Float? = when (e) {
    is ExportUi.Waiting -> 0f
    is ExportUi.Server -> e.job.progress.toFloat().coerceIn(0f, 1f) * RENDER_SHARE
    is ExportUi.Downloading -> RENDER_SHARE + (1f - RENDER_SHARE) * e.fraction.coerceIn(0f, 1f)
    else -> null
}

@Composable
private fun ExportSheet(app: AppModel, model: EditorModel, export: ExportUi) {
    Title(stringResource(Res.string.export_title))
    // Waiting, rendering and saving share one key: the ring stays the same ring across the phases.
    AnimatedContent(export, contentKey = { if (exportFraction(it) != null) "running" else it::class }, transitionSpec = { (fadeIn() + scaleIn(initialScale = 0.96f)) togetherWith fadeOut() }, label = "export") { e ->
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            when (e) {
                ExportUi.Idle -> {
                    Text(stringResource(Res.string.export_body_server), style = Type.body.copy(color = Palette.textSecondary))
                    Spacer(Modifier.height(16.dp))
                    ExportPresets(model)
                    PrimaryButton(stringResource(Res.string.export_start), model::startExport, Modifier.fillMaxWidth(), icon = Icons.Export)
                }
                is ExportUi.Waiting, is ExportUi.Server, is ExportUi.Downloading -> {
                    // The server may report a smaller number after a retry: the ring never goes back.
                    var shown by remember { mutableFloatStateOf(0f) }
                    shown = max(shown, exportFraction(e) ?: 0f)
                    val (message, eta) = when (e) {
                        is ExportUi.Waiting -> e.message to null
                        is ExportUi.Server -> e.job.message to e.job.etaSeconds?.takeIf { it > 0 && e.job.state == ExportState.Rendering }
                            ?.let { stringResource(Res.string.export_eta, formatTime(it * 1_000_000, withTenths = false)) }
                        else -> stringResource(Res.string.export_downloading) to null
                    }
                    Progress(shown, showPercent = e !is ExportUi.Waiting, message, eta)
                    Spacer(Modifier.height(16.dp))
                    SecondaryButton(stringResource(Res.string.export_cancel), model::cancelExport, Modifier.fillMaxWidth(), icon = Icons.Close)
                }
                is ExportUi.Saved -> {
                    DrawnCheck(Modifier.size(72.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(Res.string.export_saved), style = Type.heading)
                    e.warnings.forEach { Banner(it, Modifier.padding(top = 8.dp).fillMaxWidth()) }
                    Spacer(Modifier.height(16.dp))
                    PrimaryButton(stringResource(Res.string.export_open), { app.platform.openVideo(e.uri) }, Modifier.fillMaxWidth(), icon = Icons.Play)
                }
                is ExportUi.Failed -> {
                    Banner(e.message, Modifier.fillMaxWidth(), color = Palette.danger)
                    Spacer(Modifier.height(16.dp))
                    PrimaryButton(stringResource(Res.string.retry), { model.dismissExport(); model.startExport() }, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun Progress(fraction: Float, showPercent: Boolean, message: String, eta: String?) {
    Box(Modifier.size(120.dp), contentAlignment = Alignment.Center) {
        ProgressRing(fraction, Modifier.size(120.dp))
        if (showPercent) {
            val pct by animateFloatAsState(fraction * 100, label = "pct")
            Text("${pct.roundToInt()}%", style = Type.title.copy(fontFeatureSettings = "tnum"))
        }
    }
    Spacer(Modifier.height(14.dp))
    Text(message, style = Type.body, textAlign = TextAlign.Center)
    eta?.let { Text(it, style = Type.caption) }
}

@Composable
private fun ChatSheet(app: AppModel) {
    val settings by app.settings.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(Palette.accent.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Chat, null, tint = Palette.accent, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(stringResource(Res.string.chat_title), style = Type.heading)
    }
    Spacer(Modifier.height(12.dp))
    Text(stringResource(Res.string.chat_body), style = Type.body)
    Spacer(Modifier.height(12.dp))
    Text(stringResource(Res.string.chat_now), style = Type.caption)
    Spacer(Modifier.height(6.dp))
    Text("${settings.url}/mcp", style = Type.timecode, modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Palette.surface).padding(8.dp))
    Spacer(Modifier.height(16.dp))
    // The chat input has its place already; it is switched on in 0.2.
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Palette.surface).border(1.dp, Palette.border, RoundedCornerShape(22.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(Res.string.chat_placeholder), style = Type.body.copy(color = Palette.textSecondary), modifier = Modifier.weight(1f))
    }
}

@Composable
private fun sliderColors() = SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent, inactiveTrackColor = Palette.border)
