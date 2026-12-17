package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.KeyframeTrack
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The visual item whose keyframes the diamond controls act on, seen from the playhead: where it sits on the
 * timeline, its keyframes, and the item-local time under the playhead.
 */
data class KeyframeTarget(val itemId: String, val startUs: Long, val lengthUs: Long, val keyframes: List<KeyframeTrack>, val localUs: Long) {
    val inside: Boolean get() = localUs in 0..lengthUs
    /** The diamond under the playhead, if any. */
    val current: Long? get() = if (inside) TimelineOps.keyframeNear(keyframes, localUs) else null
    val prev: Long? get() = TimelineOps.neighbourKeyframe(keyframes, localUs, forward = false)
    val next: Long? get() = TimelineOps.neighbourKeyframe(keyframes, localUs, forward = true)
    val count: Int get() = TimelineOps.keyframeTimes(keyframes).size

    /**
     * The timeline time that shows the diamond at item-local [atUs]. A diamond on the item's very end is shown
     * a frame before it, where the item is still on screen (the end instant belongs to whatever follows).
     */
    fun timelineUs(atUs: Long): Long = startUs + atUs.coerceAtMost(lengthUs - END_GUARD_US).coerceAtLeast(0)

    companion object {
        /** A little more than a frame at 30 fps, and well inside [TimelineOps.KEYFRAME_SNAP_US]. */
        const val END_GUARD_US = 40_000L
    }
}

/** The keyframe target for the selected item at [playheadUs]; null when nothing visual is selected. */
fun keyframeTarget(p: Project, selectedId: String?, playheadUs: Long): KeyframeTarget? {
    val id = selectedId ?: return null
    val (_, keys) = TimelineOps.look(TimelineOps.item(p, id)) ?: return null
    val (start, length) = TimelineOps.span(p, id) ?: return null
    return KeyframeTarget(id, start, length, keys, playheadUs - start)
}

/**
 * The diamond within reach whenever a visual item is selected: jump to the keyframe before, add or remove the
 * one under the playhead (filled when there is one), jump to the next.
 */
@Composable
fun KeyframeControls(target: KeyframeTarget, model: EditorModel, onSeek: (Long) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        val prev = target.prev
        val next = target.next
        IconButton(Icons.KeyframePrev, stringResource(Res.string.keyframe_prev), { prev?.let { onSeek(target.timelineUs(it)) } }, enabled = prev != null,
            tint = if (prev != null) Palette.text else Palette.textSecondary.copy(alpha = 0.4f), size = 20.dp)
        val on = target.current != null
        val label = stringResource(if (on) Res.string.keyframe_remove else Res.string.keyframe_add)
        PressScale({ model.toggleKeyframe(target.itemId, target.current ?: target.localUs) }, enabled = target.inside) { m ->
            val bg by animateColorAsState(if (on) Palette.accent.copy(alpha = 0.2f) else Palette.surfaceRaised, label = "diamondBg")
            Box(m.size(44.dp).clip(CircleShape).background(bg).semantics { contentDescription = label; selected = on }, contentAlignment = Alignment.Center) {
                AnimatedContent(on, transitionSpec = { scaleIn(initialScale = 0.6f, animationSpec = Motion.bouncy()) + fadeIn() togetherWith fadeOut() }, label = "diamond") { filled ->
                    Icon(if (filled) Icons.KeyframeOn else Icons.Keyframe, null, modifier = Modifier.size(22.dp),
                        tint = when { filled -> Palette.accent; target.inside -> Palette.text; else -> Palette.textSecondary.copy(alpha = 0.4f) })
                }
            }
        }
        IconButton(Icons.KeyframeNext, stringResource(Res.string.keyframe_next), { next?.let { onSeek(target.timelineUs(it)) } }, enabled = next != null,
            tint = if (next != null) Palette.text else Palette.textSecondary.copy(alpha = 0.4f), size = 20.dp)
    }
}

private val CURVES: List<Triple<Easing, StringResource, ImageVector>> = listOf(
    Triple(Easing.Linear, Res.string.keyframe_linear, Icons.EaseLinear),
    Triple(Easing.EaseIn, Res.string.keyframe_ease_in, Icons.EaseIn),
    Triple(Easing.EaseOut, Res.string.keyframe_ease_out, Icons.EaseOut),
    Triple(Easing.EaseInOut, Res.string.keyframe_ease_in_out, Icons.EaseInOut),
)

/**
 * The keyframe panel: the diamond and its neighbours, the curve that leaves the diamond under the playhead
 * (each drawn as the path it gives), copy and paste of a look, a slow zoom in one tap, and clear all.
 */
@Composable
fun KeyframePanel(model: EditorModel, target: KeyframeTarget, onSeek: (Long) -> Unit) {
    val copied by model.copiedKeyframe.collectAsState()
    val remembered by model.keyframeEasing.collectAsState()
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            KeyframeControls(target, model, onSeek)
            Spacer(Modifier.width(12.dp))
            Text(
                when {
                    !target.inside -> stringResource(Res.string.keyframe_outside)
                    target.count == 0 -> stringResource(Res.string.keyframe_empty)
                    target.count == 1 -> stringResource(Res.string.keyframe_count_one)
                    else -> stringResource(Res.string.keyframe_count, target.count)
                },
                style = Type.caption, modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(14.dp))
        val current = target.current
        val picked = current?.let { TimelineOps.easingAt(target.keyframes, it) } ?: remembered
        Text(stringResource(if (current != null) Res.string.keyframe_curve else Res.string.keyframe_curve_new), style = Type.caption)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            CURVES.forEach { (easing, label, icon) ->
                CurveTile(icon, stringResource(label), picked == easing) {
                    model.setKeyframeEasing(target.itemId, current, easing)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            ToolButton(Icons.SlowZoom, stringResource(Res.string.keyframe_slow_zoom), { model.slowZoom(target.itemId) })
            ToolButton(Icons.Duplicate, stringResource(Res.string.keyframe_copy), { model.copyKeyframe(target.itemId, target.current ?: target.localUs) }, enabled = target.inside)
            ToolButton(Icons.Paste, stringResource(Res.string.keyframe_paste), { model.pasteKeyframe(target.itemId, target.localUs) }, enabled = copied != null && target.inside)
            ToolButton(Icons.Delete, stringResource(Res.string.keyframe_clear), { model.clearKeyframes(target.itemId) }, enabled = target.count > 0)
        }
    }
}

/** A curve shown as the path it gives; picked it fills with the accent and carries a check. */
@Composable
private fun CurveTile(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) Palette.accent else Palette.control, label = "curve")
    val fg by animateColorAsState(if (selected) Palette.onAccent else Palette.text, label = "curveFg")
    PressScale(onClick, Modifier.semantics { this.selected = selected }) { m ->
        Column(m.width(76.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp, 52.dp).clip(RoundedCornerShape(12.dp)).background(bg), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = fg, modifier = Modifier.size(34.dp))
                if (selected) Icon(Icons.Check, null, tint = fg, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(12.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(label, style = Type.caption, color = if (selected) Palette.accent else Palette.textSecondary, maxLines = 1)
        }
    }
}
