package app.clapchat.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.Geometry
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.VideoFxLook
import org.jetbrains.compose.resources.stringResource
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

/** Picking what Stabilize holds still: [box] is on the clip's own picture, null while nothing is being picked. */
class SubjectPicker(val box: Crop?, private val onStart: () -> Unit, private val onStop: () -> Unit, private val onConfirm: (Crop) -> Unit) {
    fun start() { if (box == null) onStart() }
    fun stop() { if (box != null) onStop() }
    fun confirm() { box?.let(onConfirm) }
}

/** Where the frame shows the clip's own picture, in pixels of a [w] x [h] frame, [local] into the clip. */
private fun placed(p: Project, clip: Clip, playhead: Long, local: Long, w: Double, h: Double): Geometry.Placed {
    val asset = PictureFixes.source(p, clip.id)?.asset
    val t = TimelineOps.transformAt(clip.transform, clip.keyframes, local).let { it.copy(scale = it.scale * VideoFxLook.zoomAt(p, playhead)) }
    return Geometry.place(w, h, asset?.width?.takeIf { it > 0 }?.toDouble() ?: w, asset?.height?.takeIf { it > 0 }?.toDouble() ?: h, t, clip.crop, contain = clip.blurFill > 0)
}

/** ([x], [y]) pixels from the picture's centre on the frame, as fractions of the picture along its own sides. */
private fun Geometry.Placed.fractions(x: Double, y: Double): Pair<Double, Double> {
    val r = -rotation * PI / 180
    return (x * cos(r) - y * sin(r)) / width to (x * sin(r) + y * cos(r)) / height
}

/** The box offered first: a square in the middle of the frame, [START_SHARE] of its shorter side, whatever part of the picture is there. */
internal fun startBox(p: Project, clip: Clip, playhead: Long): Crop {
    val w = p.format.ratioWidth * 100.0; val h = p.format.ratioHeight * 100.0
    val local = TimelineOps.clipAt(p, playhead)?.takeIf { it.first.id == clip.id }?.second ?: 0
    val g = placed(p, clip, playhead, local, w, h)
    val side = min(w, h) * START_SHARE
    val bw = (side / g.width).coerceIn(MIN_CROP, 1.0); val bh = (side / g.height).coerceIn(MIN_CROP, 1.0)
    val (u, v) = g.fractions(w / 2 - g.centerX, h / 2 - g.centerY)
    return centredOn(Crop(0.0, 0.0, bw, bh), u + 0.5, v + 0.5)
}

private const val START_SHARE = 0.4

/** The moment of the clip's own source under [playhead], null when the clip is not there. */
internal fun subjectTimeUs(p: Project, clipId: String, playhead: Long): Long? {
    val (clip, local) = TimelineOps.clipAt(p, playhead)?.takeIf { it.first.id == clipId } ?: return null
    val source = PictureFixes.source(p, clipId) ?: return null
    return (source.inUs + (local * clip.speed).roundToLong()).coerceIn(source.inUs, source.outUs)
}

/**
 * The box over the preview: a tap puts it around the finger, a drag moves it, a corner resizes it. It lies on the clip
 * wherever the preview shows it (zoomed, turned, cropped), and [onChange] gets it in fractions of the whole picture.
 */
@Composable
fun SubjectFrame(p: Project, playhead: Long, box: Crop, onChange: (Crop) -> Unit, modifier: Modifier = Modifier) {
    val at = TimelineOps.clipAt(p, playhead) ?: return
    val clip: Clip = at.first
    fun place(w: Double, h: Double) = placed(p, clip, playhead, at.second, w, h)

    val current by rememberUpdatedState(box)
    val change by rememberUpdatedState(onChange)
    val placeNow by rememberUpdatedState(::place)
    val label = stringResource(Res.string.subject_box)
    Canvas(
        modifier.testTag(TestTags.SUBJECT).semantics { contentDescription = label }.pointerInput(Unit) {
            val reach = 28.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val g = placeNow(size.width.toDouble(), size.height.toDouble())
                val (u, v) = g.fractions(down.position.x - g.centerX, down.position.y - g.centerY).let { it.first + 0.5 to it.second + 0.5 }
                val grab = grabSubject(current, u, v, g.width, g.height, reach.toDouble())
                // Kept here, not read back: several moves can arrive before the next recomposition.
                var now = current
                var moved = Offset.Zero
                var dragging = false
                while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (!c.pressed) break
                    var step = c.position - c.previousPosition
                    c.consume()
                    moved += step
                    if (!dragging) {
                        if (moved.getDistance() <= viewConfiguration.touchSlop) continue
                        dragging = true
                        // The way to the slop counts too, so the corner stays under the finger.
                        step = moved
                        // A drag that starts away from the box brings it under the finger first.
                        if (grab == Grab.None) now = centredOn(now, u, v)
                    }
                    val (du, dv) = g.fractions(step.x.toDouble(), step.y.toDouble())
                    now = dragCrop(now, if (grab == Grab.None) Grab.Move else grab, du, dv, null, 1.0)
                    change(now)
                }
                if (!dragging) change(centredOn(now, u, v))
            }
        },
    ) {
        val g = place(size.width.toDouble(), size.height.toDouble())
        val pw = g.width.toFloat(); val ph = g.height.toFloat()
        withTransform({
            translate((g.centerX - g.width / 2).toFloat(), (g.centerY - g.height / 2).toFloat())
            rotate(g.rotation.toFloat(), Offset(pw / 2, ph / 2))
        }) {
            val l = (box.left * pw).toFloat(); val t = (box.top * ph).toFloat()
            val rr = (box.right * pw).toFloat(); val b = (box.bottom * ph).toFloat()
            clipRect(l, t, rr, b, ClipOp.Difference) { drawRect(Color.Black.copy(alpha = 0.45f), size = Size(pw, ph)) }
            drawRect(Color.White.copy(alpha = 0.6f), Offset(l, t), Size(rr - l, b - t), style = Stroke(1.dp.toPx()))
            val arm = min(16.dp.toPx(), min(rr - l, b - t) / 3); val stroke = 3.dp.toPx()
            fun corner(x: Float, y: Float, sx: Float, sy: Float) {
                drawLine(Palette.accent, Offset(x, y), Offset(x + sx * arm, y), stroke, StrokeCap.Round)
                drawLine(Palette.accent, Offset(x, y), Offset(x, y + sy * arm), stroke, StrokeCap.Round)
            }
            corner(l, t, 1f, 1f); corner(rr, t, -1f, 1f); corner(l, b, 1f, -1f); corner(rr, b, -1f, -1f)
        }
    }
}

/** What a finger at ([u], [v]) holds: the nearest corner within [reach] pixels, the box itself, or nothing. */
internal fun grabSubject(c: Crop, u: Double, v: Double, width: Double, height: Double, reach: Double): Grab {
    val (corner, distance) = listOf(Grab.TL to (c.left to c.top), Grab.TR to (c.right to c.top), Grab.BL to (c.left to c.bottom), Grab.BR to (c.right to c.bottom))
        .map { (g, at) -> g to hypot((u - at.first) * width, (v - at.second) * height) }.minBy { it.second }
    val inside = u in c.left..c.right && v in c.top..c.bottom
    // In a small box the corners leave its middle free to move it.
    val limit = if (inside) min(reach, min(c.width * width, c.height * height) / 3) else reach
    return when { distance <= limit -> corner; inside -> Grab.Move; else -> Grab.None }
}

/** [c] at the same size around ([u], [v]), kept within the picture. */
internal fun centredOn(c: Crop, u: Double, v: Double): Crop {
    val left = (u - c.width / 2).coerceIn(0.0, 1 - c.width); val top = (v - c.height / 2).coerceIn(0.0, 1 - c.height)
    return Crop(left, top, left + c.width, top + c.height)
}
