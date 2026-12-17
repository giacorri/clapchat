package app.clapchat.app.ui

import org.jetbrains.compose.resources.stringResource
import app.clapchat.app.generated.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** A button that shrinks a little while pressed: the touch feels physical. */
@Composable
fun PressScale(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable (Modifier) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.92f else 1f, Motion.bouncy(), label = "press")
    content(
        modifier.scale(scale).alpha(if (enabled) 1f else 0.38f)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
    )
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    PressScale(onClick, modifier, enabled) { m ->
        Row(
            m.clip(RoundedCornerShape(14.dp)).background(Palette.accent).padding(horizontal = 18.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
        ) {
            icon?.let { Icon(it, null, tint = Palette.onAccent, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
            Text(text, style = Type.label, color = Palette.onAccent)
        }
    }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, color: Color = Palette.text) {
    PressScale(onClick, modifier, enabled) { m ->
        Row(
            m.clip(RoundedCornerShape(14.dp)).background(Palette.surfaceRaised).border(1.dp, Palette.border, RoundedCornerShape(14.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
        ) {
            icon?.let { Icon(it, null, tint = color, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
            Text(text, style = Type.label, color = color)
        }
    }
}

@Composable
fun IconButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, tint: Color = Palette.text, size: Dp = 22.dp) {
    PressScale(onClick, modifier, enabled) { m ->
        Box(m.size(44.dp).clip(CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(size))
        }
    }
}

/** A tool in the editor's bar: icon above a short verb. */
@Composable
fun ToolButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, active: Boolean = false) {
    PressScale(onClick, modifier, enabled) { m ->
        // At least 64 dp, wider for a two-word label so it is never cut.
        Column(m.widthIn(min = 64.dp).padding(horizontal = 4.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val bg by androidx.compose.animation.animateColorAsState(if (active) Palette.accent.copy(alpha = 0.18f) else Color.Transparent, label = "tool")
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(bg), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = if (active) Palette.accent else Palette.text, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(label, style = Type.caption, color = if (active) Palette.accent else Palette.textSecondary, textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

/**
 * A choice. Unpicked it is a visible button ([Palette.control]); picked it fills with the accent and
 * shows a check, so the state never rests on colour alone. Its [icon] gives way to the check while picked,
 * unless [keepIcon] (an icon that itself tells the state, like a struck speaker).
 */
@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, keepIcon: Boolean = false) {
    val bg by androidx.compose.animation.animateColorAsState(if (selected) Palette.accent else Palette.control, label = "chip")
    val fg by androidx.compose.animation.animateColorAsState(if (selected) Palette.onAccent else Palette.text, label = "chipText")
    PressScale(onClick, modifier.semantics { this.selected = selected }) { m ->
        Row(
            m.heightIn(min = 40.dp).clip(RoundedCornerShape(12.dp)).background(bg).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val shown = if (selected && !keepIcon) Icons.Check else icon
            AnimatedVisibility(shown != null, enter = fadeIn() + expandHorizontally(), exit = fadeOut() + shrinkHorizontally()) {
                Row {
                    Crossfade(shown ?: Icons.Check, animationSpec = tween(Motion.SHORT), label = "chipIcon") { i ->
                        Icon(i, null, tint = fg, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                }
            }
            Text(text, style = Type.label, color = fg, maxLines = 1)
        }
    }
}

/** An on/off option: a real switch with a check in its thumb, the whole row is the target. */
@Composable
fun ToggleRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
            .toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { Icon(it, null, tint = Palette.textSecondary, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(12.dp)) }
        Text(text, style = Type.body, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(
            checked, onCheckedChange = null,
            thumbContent = { if (checked) Icon(Icons.Check, null, Modifier.size(SwitchDefaults.IconSize)) },
            colors = SwitchDefaults.colors(
                checkedThumbColor = Palette.onAccent, checkedIconColor = Palette.accent, checkedTrackColor = Palette.accent,
                checkedBorderColor = Palette.accent,
                uncheckedThumbColor = Palette.textSecondary, uncheckedTrackColor = Palette.control, uncheckedBorderColor = Palette.textSecondary,
            ),
        )
    }
}

/** A shimmering placeholder used instead of spinners while content loads. */
@Composable
fun Skeleton(modifier: Modifier, shape: RoundedCornerShape = RoundedCornerShape(14.dp)) {
    val t = rememberInfiniteTransition(label = "skeleton")
    val x by t.animateFloat(-1f, 2f, infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart), label = "shimmer")
    Box(modifier.clip(shape).background(Palette.surface)) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            drawRect(Brush.linearGradient(
                listOf(Color.Transparent, Palette.surfaceRaised, Color.Transparent),
                start = Offset(w * x - w * 0.5f, 0f), end = Offset(w * x, size.height),
            ))
        }
    }
}

/** A ring that shows real progress; it glides between updates instead of jumping. */
@Composable
fun ProgressRing(progress: Float, modifier: Modifier = Modifier, stroke: Dp = 6.dp, color: Color = Palette.accent) {
    val p by animateFloatAsState(progress.coerceIn(0f, 1f), tween(Motion.LONG * 2), label = "ring")
    Canvas(modifier) {
        val s = stroke.toPx()
        drawArc(Palette.border, 0f, 360f, false, style = Stroke(s))
        drawArc(color, -90f, 360f * p, false, style = Stroke(s, cap = StrokeCap.Round))
    }
}

/** A check mark that draws itself once, for "done". */
@Composable
fun DrawnCheck(modifier: Modifier = Modifier, color: Color = Palette.success) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, tween(420)) }
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val path = Path().apply { moveTo(w * 0.2f, h * 0.52f); lineTo(w * 0.42f, h * 0.72f); lineTo(w * 0.8f, h * 0.3f) }
        val measure = PathMeasure().apply { setPath(path, false) }
        val part = Path()
        measure.getSegment(0f, measure.length * progress.value, part, true)
        drawCircle(color.copy(alpha = 0.16f))
        drawPath(part, color, style = Stroke(w * 0.08f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** An icon before a short label, for text buttons and links. */
@Composable
fun IconLabel(icon: ImageVector, text: String, color: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = Type.label, color = color)
    }
}

/** A plain-words banner for errors and notices. */
@Composable
fun Banner(
    text: String, modifier: Modifier = Modifier, color: Color = Palette.warning, icon: ImageVector = Icons.Warning,
    action: String? = null, iconTint: Color = color, actionIcon: ImageVector? = null, onAction: () -> Unit = {},
) {
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.14f)).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = iconTint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, style = Type.caption.copy(color = Palette.text), modifier = Modifier.weight(1f))
        if (action != null) {
            Spacer(Modifier.width(8.dp))
            Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onAction).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                actionIcon?.let { Icon(it, null, tint = Palette.accent, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)) }
                Text(action, style = Type.label, color = Palette.accent)
            }
        }
    }
}

fun formatTime(us: Long, withTenths: Boolean = true): String {
    val totalTenths = (us / 100_000).coerceAtLeast(0)
    val s = totalTenths / 10
    val m = s / 60
    val base = "${m}:${(s % 60).toString().padStart(2, '0')}"
    return if (withTenths) "$base.${totalTenths % 10}" else base
}

fun formatSpeed(s: Double): String {
    val r = (s * 100).toInt() / 100.0
    val str = if (r == r.toInt().toDouble()) r.toInt().toString() else r.toString().trimEnd('0')
    return "${str}x"
}

/** A small dot and a word for where the server is reached from: home network, remote, or offline. */
@Composable
fun ConnectionDot(reach: app.clapchat.shared.api.Reach, modifier: Modifier = Modifier) {
    val (color, label) = when (reach) {
        app.clapchat.shared.api.Reach.Home -> Palette.success to stringResource(Res.string.reach_home)
        app.clapchat.shared.api.Reach.Remote -> Palette.accent to stringResource(Res.string.reach_remote)
        app.clapchat.shared.api.Reach.Offline -> Palette.warning to stringResource(Res.string.reach_offline)
    }
    val animated by androidx.compose.animation.animateColorAsState(color, label = "reach")
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(animated))
        Spacer(Modifier.width(6.dp))
        Text(label, style = Type.caption.copy(color = animated))
    }
}
