package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.*
import app.clapchat.app.generated.Res
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.SpeedCurve
import app.clapchat.shared.model.SpeedPreset
import app.clapchat.shared.model.TimelineOps
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** One speed for the clip, or a curve along it. Looking at the other tab changes nothing. */
@Composable
fun SpeedPanel(model: EditorModel, project: Project, c: Clip, playheadUs: Long, onSeek: (Long) -> Unit) {
    var curveTab by remember(c.id) { mutableStateOf(c.speedCurve != null) }
    val asset = TimelineOps.asset(project, c.assetId)
    val video = asset?.kind == MediaKind.Video
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (video) {
            Chip(stringResource(Res.string.speed_normal), !curveTab, { curveTab = false }, icon = Icons.Speed, keepIcon = true)
            Chip(stringResource(Res.string.speed_curve), curveTab, { curveTab = true }, icon = Icons.EaseInOut, keepIcon = true)
        }
        Spacer(Modifier.weight(1f))
        // The length before and after: what a speed is for.
        if (c.averageSpeed != 1.0) Text(formatTime(c.sourceDurationUs) + "  →", style = Type.timecode.copy(color = Palette.textSecondary))
        Text(formatTime(c.durationUs), style = Type.timecode)
    }
    Spacer(Modifier.height(12.dp))
    AnimatedContent(curveTab && video, transitionSpec = { fadeIn(tween(Motion.MEDIUM)) togetherWith fadeOut(tween(Motion.SHORT)) }, label = "speedTab") { curve ->
        Column(Modifier.fillMaxWidth()) {
            if (curve) CurveControls(model, project, c, playheadUs, onSeek, hasSound = asset?.hasAudio == true) else ConstantControls(model, c)
        }
    }
}

@Composable
private fun ConstantControls(model: EditorModel, c: Clip) {
    val haptics = LocalHapticFeedback.current
    // A log scale: 1x sits in the middle, 0.25x and 4x at the ends; it snaps to 0.5x, 1x and 2x.
    var lastSnap by remember { mutableStateOf<Int?>(null) }
    Text(formatSpeed(c.averageSpeed), style = Type.title.copy(fontFeatureSettings = "tnum"))
    Slider(
        value = (ln(c.averageSpeed) / ln(2.0)).toFloat().coerceIn(-2f, 2f), valueRange = -2f..2f,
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
            Chip(formatSpeed(s), c.speedCurve == null && c.speed == s, { model.edit { TimelineOps.setSpeed(it, c.id, s) } })
        }
    }
}

private val PRESET_NAMES: Map<SpeedPreset, StringResource> = mapOf(
    SpeedPreset.Montage to Res.string.curve_montage, SpeedPreset.Hero to Res.string.curve_hero, SpeedPreset.Bullet to Res.string.curve_bullet,
    SpeedPreset.Jump to Res.string.curve_jump, SpeedPreset.RampIn to Res.string.curve_ramp_in, SpeedPreset.RampOut to Res.string.curve_ramp_out,
)

@Composable
private fun CurveControls(model: EditorModel, project: Project, c: Clip, playheadUs: Long, onSeek: (Long) -> Unit, hasSound: Boolean) {
    val curve = c.speedCurve?.windowed(c.sourceInUs, c.sourceOutUs)
    val startUs = TimelineOps.clipStartUs(project, c.id) ?: 0
    val atUs = c.sourceAt((playheadUs - startUs).coerceIn(0, c.durationUs))
    var picked by remember(c.id) { mutableIntStateOf(-1) }
    fun set(next: SpeedCurve?, key: String? = null) = model.edit(key) { TimelineOps.setSpeedCurve(it, c.id, next) }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // One's own: the curve as it was last shaped, or a flat line to start from.
        CurveTile(curve?.takeIf { it.preset == null } ?: remember { SpeedCurve.flat(0, 1_000, 1.0) }, stringResource(Res.string.curve_custom), curve != null && curve.preset == null) {
            picked = -1
            set(curve?.copy(preset = null) ?: SpeedCurve.flat(c.sourceInUs, c.sourceOutUs, c.speed))
        }
        SpeedPreset.entries.forEach { p ->
            CurveTile(remember(p) { p.curve(0, 1_000) }, stringResource(PRESET_NAMES.getValue(p)), curve?.preset == p) {
                picked = -1
                set(p.curve(c.sourceInUs, c.sourceOutUs))
            }
        }
    }
    if (curve == null) return
    Spacer(Modifier.height(12.dp))
    CurveGraph(
        curve, c, atUs, picked.takeIf { it in curve.points.indices } ?: -1,
        onPick = { picked = it; if (it >= 0) onSeek(startUs + c.localAt(curve.points[it].atUs).coerceIn(0, maxOf(0, c.durationUs - 1))) },
        onSeekSource = { onSeek(startUs + c.localAt(it).coerceIn(0, maxOf(0, c.durationUs - 1))) },
        onMove = { i, at, speed -> set(curve.movePoint(i, at, speed), "curve:${c.id}:$i") },
        onEnd = { model.endGesture() },
    )
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        val withNew = curve.withPoint(atUs)
        ToolButton(Icons.Plus, stringResource(Res.string.curve_add_point), {
            if (withNew != null) { set(withNew); picked = withNew.points.indexOfFirst { it.atUs == atUs } }
        }, enabled = withNew != null)
        val without = curve.withoutPoint(picked)
        ToolButton(Icons.Delete, stringResource(Res.string.curve_remove_point), { if (without != null) { set(without); picked = -1 } }, enabled = without != null)
        ToolButton(Icons.Replay, stringResource(Res.string.curve_reset), { picked = -1; set(null) })
        if (hasSound) ToolButton(if (c.muted) Icons.Mute else Icons.Volume, stringResource(if (c.muted) Res.string.curve_sound_off else Res.string.curve_sound_on),
            { model.edit { TimelineOps.setMuted(it, c.id, !c.muted) } }, active = !c.muted)
    }
}

/** A curve shown as the line it draws; picked, it fills with the accent and carries a check. */
@Composable
private fun CurveTile(curve: SpeedCurve, label: String, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) Palette.accent else Palette.control, label = "speedTile")
    val fg by animateColorAsState(if (selected) Palette.onAccent else Palette.text, label = "speedTileFg")
    PressScale(onClick, Modifier.semantics { this.selected = selected }) { m ->
        Column(m.width(72.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(72.dp, 48.dp).clip(RoundedCornerShape(12.dp)).background(bg), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(52.dp, 28.dp)) {
                    drawLine(fg.copy(alpha = 0.3f), Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx())
                    drawPath(speedPath(curve, size), fg, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                if (selected) Icon(Icons.Check, null, tint = fg, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(12.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(label, style = Type.caption, color = if (selected) Palette.accent else Palette.textSecondary, maxLines = 1)
        }
    }
}

/** As far above 1x as below it, so 1x stays in the middle. */
private val LOG_MAX = maxOf(ln(Limits.MAX_CURVE_SPEED), -ln(Limits.MIN_CURVE_SPEED))

/** Height of [speed] in a graph [h] tall: 1x in the middle, the fastest at the top. */
private fun yOf(speed: Double, h: Float): Float = (h / 2 * (1 - ln(speed) / LOG_MAX)).toFloat()
private fun speedOf(y: Float, h: Float): Double = kotlin.math.exp((1 - 2 * y / h) * LOG_MAX)

/** The line of [curve] over a [size] that spans its points. */
internal fun speedPath(curve: SpeedCurve, size: Size): Path {
    val path = Path()
    val from = curve.points.first().atUs; val span = (curve.points.last().atUs - from).coerceAtLeast(1)
    curve.points.zipWithNext().forEachIndexed { i, (a, b) ->
        val n = if (a.speed == b.speed) 1 else 16
        if (i == 0) path.moveTo(0f, yOf(a.speed, size.height))
        for (k in 1..n) {
            val at = a.atUs + (b.atUs - a.atUs) * k / n
            path.lineTo((at - from).toFloat() / span * size.width, yOf(if (k == n) b.speed else curve.speedAt(at), size.height))
        }
    }
    return path
}

/** The curve over the clip's source: points to drag, the playhead across it, a tap to go there. */
@Composable
private fun CurveGraph(
    curve: SpeedCurve, c: Clip, atUs: Long, picked: Int,
    onPick: (Int) -> Unit, onSeekSource: (Long) -> Unit, onMove: (Int, Long, Double) -> Unit, onEnd: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer(cacheSize = 32)
    val now by rememberUpdatedState(curve)
    val pick by rememberUpdatedState(onPick); val seek by rememberUpdatedState(onSeekSource)
    val move by rememberUpdatedState(onMove); val end by rememberUpdatedState(onEnd)
    val pickedNow by rememberUpdatedState(picked)
    // A preset draws itself in; a point being dragged is followed at once.
    val drawn = remember { Animatable(1f) }
    LaunchedEffect(curve.preset) { if (curve.preset != null) { drawn.snapTo(0f); drawn.animateTo(1f, tween(Motion.LONG)) } }
    val label = stringResource(Res.string.curve_graph, formatSpeed(curve.speedAt(atUs)))
    Canvas(
        Modifier.fillMaxWidth().height(132.dp).testTag(TestTags.SPEED_GRAPH).semantics { contentDescription = label }
            .clip(RoundedCornerShape(12.dp)).background(Palette.surface)
            .pointerInput(c.id, c.sourceInUs, c.sourceOutUs) {
                val inset = GRAPH_INSET.dp.toPx(); val reach = 28.dp.toPx()
                val w = size.width - 2 * inset; val h = size.height - 2 * inset
                val span = (c.sourceOutUs - c.sourceInUs).coerceAtLeast(1)
                fun x(us: Long) = inset + (us - c.sourceInUs).toFloat() / span * w
                fun us(x: Float) = c.sourceInUs + ((x - inset) / w * span).toLong().coerceIn(0, span)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val near = now.points.indices.minBy { (Offset(x(now.points[it].atUs), inset + yOf(now.points[it].speed, h)) - down.position).getDistance() }
                    val at = Offset(x(now.points[near].atUs), inset + yOf(now.points[near].speed, h))
                    down.consume()
                    val slop = viewConfiguration.touchSlop
                    if ((at - down.position).getDistance() > reach) {
                        // Away from the points a finger moves the playhead.
                        seek(us(down.position.x))
                        while (true) {
                            val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            seek(us(ch.position.x)); ch.consume()
                        }
                        return@awaitEachGesture
                    }
                    // Taken where it is, so it does not jump under the finger.
                    val grip = at - down.position
                    var moved = false; var snapped = now.points[near].speed == 1.0
                    if (pickedNow != near) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                    pick(near)
                    while (true) {
                        val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        if (!moved && (ch.position - down.position).getDistance() < slop) continue
                        moved = true
                        val to = ch.position + grip
                        val raw = speedOf((to.y - inset).coerceIn(0f, h), h)
                        val snap = abs(yOf(raw, h) - h / 2) < 5.dp.toPx()
                        if (snap && !snapped) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        snapped = snap
                        move(near, us(to.x), if (snap) 1.0 else SpeedCurve.clamp((raw * 100).roundToInt() / 100.0))
                        ch.consume()
                    }
                    if (moved) { end(); pick(near) }
                }
            },
    ) {
        val inset = GRAPH_INSET.dp.toPx()
        val area = Size(size.width - 2 * inset, size.height - 2 * inset)
        val span = (c.sourceOutUs - c.sourceInUs).coerceAtLeast(1)
        fun x(us: Long) = inset + (us - c.sourceInUs).toFloat() / span * area.width
        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
        for (v in listOf(Limits.MAX_CURVE_SPEED, 1.0, Limits.MIN_CURVE_SPEED)) {
            val y = inset + yOf(v, area.height)
            drawLine(Palette.border, Offset(inset, y), Offset(size.width - inset, y), 1.dp.toPx(), pathEffect = if (v == 1.0) null else dash)
            // On the right: the playhead and its speed usually start on the left.
            val scale = measurer.measure(formatSpeed(v), TextStyle(fontSize = 9.sp, color = Palette.textSecondary))
            drawText(scale, topLeft = Offset(size.width - inset - scale.size.width - 12.dp.toPx(), if (v < 1) y - 13.dp.toPx() else y + 1.dp.toPx()))
        }
        val line = speedPath(curve, area)
        translate(inset, inset) {
            val fill = Path().apply { addPath(line); lineTo(area.width, area.height); lineTo(0f, area.height); close() }
            clipRect(-inset, -inset, -inset + size.width * drawn.value, size.height) {
                drawPath(fill, Brush.verticalGradient(listOf(Palette.accent.copy(alpha = 0.28f), Color.Transparent), 0f, area.height))
                drawPath(line, Palette.accent, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        val px = x(atUs)
        drawLine(Palette.text, Offset(px, 0f), Offset(px, size.height), 1.5.dp.toPx())
        curve.points.forEachIndexed { i, p ->
            val centre = Offset(x(p.atUs), inset + yOf(p.speed, area.height))
            drawCircle(Palette.surface, (if (i == picked) 10.dp else 8.dp).toPx(), centre)
            drawCircle(if (i == picked) Palette.accent else Palette.text, (if (i == picked) 8.dp else 6.dp).toPx(), centre)
        }
        // The speed of the picked point, else of the instant under the playhead, beside it and always inside.
        val at = curve.points.getOrNull(picked)
        val tag = measurer.measure(formatSpeed(at?.speed ?: curve.speedAt(atUs)), TextStyle(fontSize = 11.sp, color = Palette.onAccent, fontFeatureSettings = "tnum"))
        val pad = 5.dp.toPx()
        val tagSize = Size(tag.size.width + pad * 2, tag.size.height + 4.dp.toPx())
        val cx = at?.let { x(it.atUs) } ?: px; val cy = inset + yOf(at?.speed ?: curve.speedAt(atUs), area.height)
        val above = cy - tagSize.height - 14.dp.toPx()
        val tl = Offset((cx - tagSize.width / 2).coerceIn(2f, size.width - tagSize.width - 2f), if (above >= 2f) above else cy + 14.dp.toPx())
        drawRoundRect(Palette.accent, tl, tagSize, CornerRadius(6.dp.toPx()))
        drawText(tag, topLeft = tl + Offset(pad, 2.dp.toPx()))
    }
}

private const val GRAPH_INSET = 14
