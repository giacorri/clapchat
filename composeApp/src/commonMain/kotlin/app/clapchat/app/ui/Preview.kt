package app.clapchat.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.clapchat.app.PreviewPlayer
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Geometry
import app.clapchat.shared.model.Looks
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Transform
import kotlin.math.roundToInt

/** A preview hint of the transition under the playhead; the real one is rendered by the server. */
data class Fx(val alpha: Float = 1f, val scale: Float = 1f, val shift: Float = 0f)

/**
 * The output frame: the clip under the playhead placed by [Geometry] (crop, rotation, zoom,
 * keyframes) with its colour adjustments, the blurred canvas behind it, overlays and texts on top.
 * When a clip or overlay is selected, dragging moves it and pinching zooms it.
 */
@Composable
fun PreviewStage(
    p: Project,
    playhead: Long,
    selectedId: String?,
    player: PreviewPlayer,
    images: ClipImages,
    fx: Fx,
    onTransform: (itemId: String, localUs: Long, change: (Transform) -> Transform) -> Unit,
    onGestureEnd: () -> Unit,
    onTextMove: (String, Double, Double) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().background(Color.Black)) {
        val density = LocalDensity.current
        val w = with(density) { maxWidth.toPx() }.toDouble()
        val h = with(density) { maxHeight.toPx() }.toDouble()
        val at = TimelineOps.clipAt(p, playhead)
        val clip = at?.first
        val local = at?.second ?: 0L

        // The selected clip or overlay takes drag and pinch; the gesture edits it at the playhead.
        val overlays = TimelineOps.overlays(p).filter { playhead >= it.startUs && playhead < it.startUs + it.durationUs }
        val target: Pair<String, Long>? = when {
            selectedId == null -> null
            clip?.id == selectedId -> selectedId to local
            else -> overlays.firstOrNull { it.id == selectedId }?.let { it.id to playhead - it.startUs }
        }
        val currentTarget by rememberUpdatedState(target)
        val gestures = Modifier.pointerInput(Unit) {
            detectTransformGestures { _, pan, zoom, _ ->
                val (id, localUs) = currentTarget ?: return@detectTransformGestures
                onTransform(id, localUs) { t -> t.copy(x = t.x + pan.x / w, y = t.y + pan.y / h, scale = t.scale * zoom) }
            }
        }.pointerInput(Unit) {
            // detectTransformGestures has no end callback: watch for all fingers lifting.
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent()
                    if (e.changes.all { !it.pressed } && currentTarget != null) onGestureEnd()
                }
            }
        }

        Box(Modifier.fillMaxSize().then(gestures)) {
            if (clip != null) {
                val asset = TimelineOps.asset(p, clip.assetId)
                val t = TimelineOps.transformAt(clip.transform, clip.keyframes, local)
                if (clip.blurFill > 0) {
                    images.thumbnails[clip.assetId]?.let { img ->
                        Image(img, null, Modifier.fillMaxSize().blur((4 + clip.blurFill * 0.3f).dp).graphicsLayer { alpha = 0.85f }, contentScale = ContentScale.Crop)
                    }
                }
                val look = Looks.combined(clip.effects).color
                Placed(asset?.width ?: 0, asset?.height ?: 0, w, h, t, clip.crop, contain = clip.blurFill > 0, fx = fx, selected = clip.id == selectedId) {
                    player.Surface(Modifier.fillMaxSize(), if (look.isNeutral) null else Geometry.colorMatrix(look))
                }
            }
            overlays.forEach { o -> OverlayView(p, o, playhead - o.startUs, images, w, h, o.id == selectedId) }
        }
        TextLayers(p, playhead, selectedId, w, h, onTextMove)
    }
}

/** Places [content] like the export does: [Geometry] gives the picture's centre and drawn size. */
@Composable
private fun Placed(
    srcW: Int, srcH: Int, w: Double, h: Double, t: Transform, crop: app.clapchat.shared.model.Crop?, contain: Boolean,
    fx: Fx = Fx(), selected: Boolean = false, content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val sw = if (srcW > 0) srcW.toDouble() else w
    val sh = if (srcH > 0) srcH.toDouble() else h
    val g = Geometry.place(w, h, sw, sh, t, crop, contain)
    val c = crop ?: app.clapchat.shared.model.Crop()
    // The visible region (the crop) is a box rotated about its own centre, which is where Geometry
    // puts the item; the whole picture sits inside it, offset, and the box clips it.
    val rw = g.width * c.width; val rh = g.height * c.height
    val r = g.rotation * kotlin.math.PI / 180
    val ox = ((c.left + c.right) / 2 - 0.5) * g.width; val oy = ((c.top + c.bottom) / 2 - 0.5) * g.height
    val rcx = g.centerX + ox * kotlin.math.cos(r) - oy * kotlin.math.sin(r)
    val rcy = g.centerY + ox * kotlin.math.sin(r) + oy * kotlin.math.cos(r)
    Box(
        Modifier.fillMaxSize().graphicsLayer {
            alpha = fx.alpha; scaleX = fx.scale; scaleY = fx.scale; translationX = fx.shift * size.width
        },
    ) {
        Box(
            Modifier
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .offset { IntOffset((rcx - rw / 2).roundToInt(), (rcy - rh / 2).roundToInt()) }
                .requiredSize(with(density) { rw.toFloat().toDp() }, with(density) { rh.toFloat().toDp() })
                .graphicsLayer { rotationZ = g.rotation.toFloat(); alpha = g.opacity.toFloat(); clip = true }
                .then(if (selected) Modifier.border(2.dp, Palette.accent) else Modifier),
        ) {
            Box(
                Modifier
                    .wrapContentSize(Alignment.TopStart, unbounded = true)
                    .offset { IntOffset((-c.left * g.width).roundToInt(), (-c.top * g.height).roundToInt()) }
                    .requiredSize(with(density) { g.width.toFloat().toDp() }, with(density) { g.height.toFloat().toDp() }),
            ) { content() }
        }
    }
}

@Composable
private fun OverlayView(p: Project, o: OverlayItem, localUs: Long, images: ClipImages, w: Double, h: Double, selected: Boolean) {
    val asset = TimelineOps.asset(p, o.assetId)
    val t = TimelineOps.transformAt(o.transform, o.keyframes, localUs)
    val img = images.thumbnails[o.assetId]
    Placed(asset?.width ?: img?.width ?: 0, asset?.height ?: img?.height ?: 0, w, h, t, o.crop, contain = true, selected = selected) {
        if (img != null) {
            val look = Looks.combined(o.effects).color
            Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds,
                colorFilter = if (look.isNeutral) null else androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix(Geometry.colorMatrix(look))))
        } else Box(Modifier.fillMaxSize().background(Palette.surfaceRaised))
        if (asset?.kind == MediaKind.Video) Box(Modifier.fillMaxSize()) {
            // Overlays preview as their first frame; the export plays them.
            Box(Modifier.align(Alignment.BottomStart).padding(4.dp).background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp)) {
                Text("PiP", style = Type.caption.copy(color = Color.White))
            }
        }
    }
}

@Composable
private fun TextLayers(p: Project, at: Long, selectedId: String?, w: Double, h: Double, onMove: (String, Double, Double) -> Unit) {
    val density = LocalDensity.current
    TimelineOps.allTexts(p).filter { at >= it.startUs && at < it.startUs + it.durationUs || it.id == selectedId }.forEach { t: TextItem ->
        val tr = TimelineOps.transformAt(t.transform, t.keyframes, at - t.startUs)
        val fontSize = with(density) { (t.style.size * tr.scale * h).toFloat().toDp().toSp() }
        var drag by remember(t.id) { mutableStateOf(Offset.Zero) }
        val visible = at >= t.startUs && at < t.startUs + t.durationUs
        val bg = t.style.background?.let { parseColor(it) }
        Box(Modifier.fillMaxSize()) {
            Text(
                if (t.style.uppercase) t.text.uppercase() else t.text,
                style = Type.body.copy(
                    fontSize = fontSize,
                    fontWeight = if (t.style.bold) FontWeight.Bold else FontWeight.Normal,
                    color = parseColor(t.style.color).copy(alpha = if (visible) tr.opacity.toFloat() else 0.4f),
                    textAlign = TextAlign.Center,
                    // The export draws a soft shadow under text; an outline colour picks its tint.
                    shadow = Shadow(t.style.outline?.let { parseColor(it) } ?: Color.Black.copy(alpha = 0.6f), Offset(0f, 2f), 6f),
                ),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset { IntOffset((tr.x * w + drag.x).roundToInt(), (tr.y * h + drag.y).roundToInt()) }
                    .graphicsLayer { translationX = -size.width / 2; translationY = -size.height / 2; rotationZ = tr.rotation.toFloat() }
                    .then(if (bg != null) Modifier.background(bg) else Modifier)
                    .then(if (t.id == selectedId) Modifier.border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(6.dp)) else Modifier)
                    .pointerInput(t.id, w, h) {
                        detectDragGestures(
                            onDragEnd = {
                                val nx = (t.transform.x + drag.x / w).coerceIn(0.0, 1.0)
                                val ny = (t.transform.y + drag.y / h).coerceIn(0.0, 1.0)
                                drag = Offset.Zero
                                onMove(t.id, nx, ny)
                            },
                        ) { change, amount -> change.consume(); drag += amount }
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}
