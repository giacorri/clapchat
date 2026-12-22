package app.clapchat.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.clapchat.app.EditorModel
import app.clapchat.app.ToolUi
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.ServerInfo
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.Keep
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.ToolKind
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Stabilize: levels drawn as the way the picture moves at them. Picking one starts the server's work at once; the
 * picked tile fills with a ring while it works and the editor stays free, then the clip plays its steadied file.
 * With [picker], Subject opens a box on the preview first and the work starts once the box is confirmed.
 */
@Composable
fun StabilizePanel(model: EditorModel, project: Project, itemId: String, picker: SubjectPicker?, onCompare: (Boolean) -> Unit) {
    val state by model.state.collectAsState()
    val fix = PictureFixes.fixOf(project, itemId)
    val work = state.tool?.takeIf { it.itemId == itemId && it.kind in PictureFixes.TOOLS }
    val pending = work?.fix?.stabilize?.takeIf { work.kind == ToolKind.Stabilize }
    val picking = picker?.box != null
    Text(stringResource(if (picking) Res.string.subject_body else Res.string.stabilize_body), style = Type.caption, minLines = 2)
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        listOfNotNull(
            Triple(StabilizeLevel.Off, Icons.ShakeHard, Res.string.stabilize_off),
            Triple(StabilizeLevel.Light, Icons.ShakeLight, Res.string.stabilize_light),
            Triple(StabilizeLevel.Medium, Icons.ShakeSoft, Res.string.stabilize_medium),
            Triple(StabilizeLevel.Strong, Icons.ShakeNone, Res.string.stabilize_strong),
            Triple(StabilizeLevel.Subject, Icons.HoldSubject, Res.string.stabilize_subject).takeIf { picker != null },
        ).forEach { (level, icon, label) ->
            val chosen = if (picking) StabilizeLevel.Subject else pending ?: fix.stabilize
            FixTile(icon, stringResource(label), selected = chosen == level, progress = work?.progress?.takeIf { pending == level }, width = 60.dp) {
                if (level == StabilizeLevel.Subject) { picker?.start(); return@FixTile }
                picker?.stop()
                model.picture(itemId, ToolKind.Stabilize, fix.copy(stabilize = level))
            }
        }
    }
    if (picking) {
        Spacer(Modifier.height(16.dp))
        PrimaryButton(stringResource(Res.string.subject_hold), { picker?.confirm() }, Modifier.fillMaxWidth(), icon = Icons.HoldSubject)
    } else FixFooter(model, work, enabled = !fix.isNone, onCompare)
}

/**
 * Remove background: what to keep, the person or what stands still, then what goes behind it, each choice drawn with
 * what is kept in front of it; a colour opens its swatches. Same progress and compare as [StabilizePanel]; a stabilization on the clip is kept.
 */
@Composable
fun RemoveBackgroundPanel(model: EditorModel, project: Project, itemId: String, server: ServerInfo?, onCompare: (Boolean) -> Unit) {
    val state by model.state.collectAsState()
    val fix = PictureFixes.fixOf(project, itemId)
    val work = state.tool?.takeIf { it.itemId == itemId && it.kind in PictureFixes.TOOLS }
    val pendingFix = work?.fix?.takeIf { work.kind == ToolKind.RemoveBackground }
    val shown = pendingFix ?: fix
    // Each kind of cut-out needs its own part of the server; with one alone there is nothing to choose.
    val both = server?.keepsStill == true
    val keep = if (shown.backdrop != Backdrop.Original) shown.keep else if (both) model.lastKeep else Keep.Person
    val still = keep == Keep.Still
    Text(stringResource(if (still) Res.string.remove_bg_still_body else Res.string.remove_bg_body), style = Type.caption, minLines = if (both) 2 else 1)
    Spacer(Modifier.height(12.dp))
    if (both) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(Triple(Keep.Person, Icons.KeepPerson, Res.string.remove_bg_keep_person), Triple(Keep.Still, Icons.KeepStill, Res.string.remove_bg_keep_still)).forEach { (k, icon, label) ->
                Chip(stringResource(label), selected = keep == k, icon = icon, onClick = {
                    model.lastKeep = k
                    if (shown.backdrop != Backdrop.Original) model.picture(itemId, ToolKind.RemoveBackground, shown.copy(keep = k))
                })
            }
        }
        Spacer(Modifier.height(14.dp))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        val swatch = hexColor(shown.color ?: model.lastBackdropColor)
        listOf(
            Triple(Backdrop.Original, Res.string.remove_bg_off, null),
            Triple(Backdrop.Clear, Res.string.remove_bg_clear, @Composable { m: Modifier -> BackdropLook(m, still) { checker() } }),
            Triple(Backdrop.Blur, Res.string.remove_bg_blur, @Composable { m: Modifier -> BackdropLook(m, still) { blurLook() } }),
            Triple(Backdrop.Color, Res.string.remove_bg_color, @Composable { m: Modifier -> BackdropLook(m, still, front = onColor(swatch)) { drawRect(swatch) } }),
        ).forEach { (backdrop, label, look) ->
            FixTile(Icons.BackdropOriginal, stringResource(label), selected = shown.backdrop == backdrop, progress = work?.progress?.takeIf { pendingFix?.backdrop == backdrop }, look = look) {
                model.picture(itemId, ToolKind.RemoveBackground, fix.copy(backdrop = backdrop, keep = keep, color = if (backdrop == Backdrop.Color) model.lastBackdropColor else null))
            }
        }
    }
    AnimatedVisibility(shown.backdrop == Backdrop.Color, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        Row(Modifier.fillMaxWidth().padding(top = 14.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PictureFixes.COLORS.forEach { hex ->
                val picked = shown.color.equals(hex, ignoreCase = true)
                Box(
                    Modifier.size(40.dp).semantics { selected = picked; role = Role.RadioButton }.testTag("backdrop-$hex")
                        .clip(CircleShape).border(if (picked) 3.dp else 1.dp, if (picked) Palette.accent else Palette.border, CircleShape)
                        .padding(5.dp).clip(CircleShape).background(hexColor(hex))
                        .pointerInput(hex) { detectTapGestures { model.lastBackdropColor = hex; model.picture(itemId, ToolKind.RemoveBackground, fix.copy(backdrop = Backdrop.Color, keep = keep, color = hex)) } },
                    contentAlignment = Alignment.Center,
                ) {
                    if (picked) Icon(Icons.Check, null, tint = onColor(hexColor(hex)), modifier = Modifier.size(16.dp))
                }
            }
        }
    }
    FixFooter(model, work, enabled = !fix.isNone, onCompare)
}

/** The server at work (message, real progress, Stop) or, once fixed, the button to hold for the original. */
@Composable
private fun FixFooter(model: EditorModel, work: ToolUi?, enabled: Boolean, onCompare: (Boolean) -> Unit) {
    Spacer(Modifier.height(16.dp))
    if (work != null) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${work.message} · ${(work.progress * 100).roundToInt()}%", style = Type.caption.copy(fontFeatureSettings = "tnum"), maxLines = 1)
                val shown by animateFloatAsState(work.progress.toFloat().coerceIn(0.02f, 1f), tween(900), label = "fixProgress")
                Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(4.dp).clip(CircleShape).background(Palette.border)) {
                    Box(Modifier.fillMaxWidth(shown).height(4.dp).clip(CircleShape).background(Palette.accent))
                }
            }
            Spacer(Modifier.width(12.dp))
            SecondaryButton(stringResource(Res.string.fix_stop), { model.cancelTool() }, icon = Icons.Close)
        }
    } else {
        CompareButton(enabled, onCompare)
    }
}

/** Held down, the preview plays the clip's own file; let go, the fixed one again. */
@Composable
private fun CompareButton(enabled: Boolean, onCompare: (Boolean) -> Unit) {
    var held by remember { mutableStateOf(false) }
    val bg by animateColorAsState(if (held) Palette.accent else Palette.control, label = "compare")
    val fg = if (held) Palette.onAccent else if (enabled) Palette.text else Palette.textSecondary
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TestTags.COMPARE).clip(RoundedCornerShape(14.dp)).background(bg)
            .pointerInput(enabled) {
                if (enabled) detectTapGestures(onPress = {
                    held = true; onCompare(true)
                    try { tryAwaitRelease() } finally { held = false; onCompare(false) }
                })
            }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Compare, null, tint = fg, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(if (held) Res.string.fix_original else Res.string.fix_compare), style = Type.label, color = fg)
    }
}

/** A choice drawn big: its picture in a rounded tile, the word under it; a ring around the picture while the server works on it. */
@Composable
private fun FixTile(icon: ImageVector, label: String, selected: Boolean, progress: Double?, look: (@Composable (Modifier) -> Unit)? = null, width: Dp = 76.dp, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) Palette.accent else Palette.control, label = "tile")
    val fg = if (selected) Palette.onAccent else Palette.text
    PressScale(onClick, Modifier.semantics { this.selected = selected }) { m ->
        Column(m.width(width), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(60.dp), contentAlignment = Alignment.Center) {
                if (look != null) {
                    // The backdrop itself, the person in front; picked, it takes the accent's frame.
                    val ring = if (selected) Palette.accent else Palette.border
                    look(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).border(if (selected) 3.dp else 1.dp, ring, RoundedCornerShape(16.dp)))
                } else {
                    Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(bg), contentAlignment = Alignment.Center) {
                        Icon(icon, null, tint = fg, modifier = Modifier.size(28.dp))
                    }
                }
                if (progress != null) {
                    val shown by animateFloatAsState(progress.toFloat().coerceIn(0.03f, 1f), tween(900), label = "ring")
                    CircularProgressIndicator(progress = { shown }, modifier = Modifier.size(60.dp), color = Palette.text, trackColor = Color.Transparent, strokeWidth = 3.dp)
                } else if (selected) {
                    Box(Modifier.align(Alignment.TopEnd).size(20.dp).clip(CircleShape).background(Palette.text), contentAlignment = Alignment.Center) {
                        Icon(Icons.Check, null, tint = Palette.background, modifier = Modifier.size(13.dp))
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(label, style = Type.caption, color = if (selected) Palette.text else Palette.textSecondary, textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

/** A backdrop drawn as it will look, with the person, or something that stands [still], in front of it. */
@Composable
private fun BackdropLook(modifier: Modifier, still: Boolean, front: Color = Color.White, backdrop: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit) {
    Box(modifier, contentAlignment = Alignment.BottomCenter) {
        androidx.compose.foundation.Canvas(Modifier.matchParentSize()) { backdrop() }
        Icon(if (still) Icons.StillThing else Icons.Person, null, tint = front, modifier = Modifier.size(if (still) 56.dp else 46.dp))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.checker() {
    val cell = size.width / 6
    drawRect(Color(0xFF6B7385))
    for (i in 0 until 6) for (j in 0 until 6) if ((i + j) % 2 == 0)
        drawRect(Color(0xFF454D5E), androidx.compose.ui.geometry.Offset(i * cell, j * cell), androidx.compose.ui.geometry.Size(cell, cell))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.blurLook() {
    drawRect(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF7FB3D5), Color(0xFFB9A3C9), Color(0xFFE5B98A))))
    drawCircle(Color.White.copy(alpha = 0.35f), size.width * 0.22f, androidx.compose.ui.geometry.Offset(size.width * 0.2f, size.height * 0.25f))
    drawCircle(Color(0xFF3E7C59).copy(alpha = 0.35f), size.width * 0.3f, androidx.compose.ui.geometry.Offset(size.width * 0.9f, size.height * 0.35f))
}

/** Dark on a light colour, white on a dark one. */
private fun onColor(c: Color): Color = if (c.luminance() > 0.5f) Palette.background else Color.White

private fun hexColor(hex: String): Color = Color(0xFF000000 or hex.removePrefix("#").toLong(16))
