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
import androidx.compose.ui.platform.testTag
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The frames the preview has loaded, shared with the tool sheets (filter thumbnails, the crop
 * picture) so they show the clip itself instead of fetching it again.
 */
@Stable
class PreviewFrames {
    var images by mutableStateOf<ClipImages?>(null)
    fun thumbnail(assetId: String?): ImageBitmap? = assetId?.let { images?.thumbnails?.get(it) }
}

val LocalPreviewFrames = staticCompositionLocalOf { PreviewFrames() }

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
    val frames = LocalPreviewFrames.current
    DisposableEffect(images) {
        frames.images = images
        onDispose { if (frames.images === images) frames.images = null }
    }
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

        Box(Modifier.fillMaxSize().testTag(TestTags.PREVIEW).then(gestures)) {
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

internal enum class Grab { None, Move, L, T, R, B, TL, TR, BL, BR }

private const val MIN_CROP = 0.08

/**
 * The crop drawn on the picture: drag a corner or a side to cut, drag inside to move the frame.
 * [crop] is in source coordinates (before [rotation], as [Geometry] applies it); [lockAspect] is the
 * width / height in source pixels a corner keeps, or null for a free crop.
 */
@Composable
fun CropFrame(
    image: ImageBitmap?, srcW: Int, srcH: Int, rotation: Double, crop: app.clapchat.shared.model.Crop, lockAspect: Double?,
    contentDescription: String, onChange: (app.clapchat.shared.model.Crop) -> Unit, onEnd: () -> Unit, modifier: Modifier = Modifier,
) {
    val sw = if (srcW > 0) srcW.toDouble() else 16.0
    val sh = if (srcH > 0) srcH.toDouble() else 9.0
    val current by rememberUpdatedState(crop)
    val lock by rememberUpdatedState(lockAspect)
    val change by rememberUpdatedState(onChange)
    val end by rememberUpdatedState(onEnd)
    val r = rotation * PI / 180
    val handleRadius = with(LocalDensity.current) { 24.dp.toPx() }

    // Picture size on screen: the rotated picture fits the box with a margin for the handles.
    fun scaleFor(width: Float, height: Float): Double {
        val bw = abs(sw * cos(r)) + abs(sh * sin(r)); val bh = abs(sw * sin(r)) + abs(sh * cos(r))
        return min((width - 2 * handleRadius) / bw, (height - 2 * handleRadius) / bh)
    }
    // A screen vector in the picture's own axes, in fractions of its width and height.
    fun toSource(dx: Float, dy: Float, k: Double): Pair<Double, Double> {
        val x = dx * cos(-r) - dy * sin(-r); val y = dx * sin(-r) + dy * cos(-r)
        return x / (sw * k) to y / (sh * k)
    }

    Canvas(
        modifier.semantics { this.contentDescription = contentDescription }.pointerInput(sw, sh, rotation) {
            var grab = Grab.None
            var k = 1.0
            detectDragGestures(
                onDragStart = { at ->
                    k = scaleFor(size.width.toFloat(), size.height.toFloat())
                    val (u0, v0) = toSource(at.x - size.width / 2f, at.y - size.height / 2f, k)
                    val u = u0 + 0.5; val v = v0 + 0.5
                    val c = current
                    val tx = handleRadius / (sw * k); val ty = handleRadius / (sh * k)
                    val inY = v > c.top - ty && v < c.bottom + ty; val inX = u > c.left - tx && u < c.right + tx
                    val l = inY && abs(u - c.left) < tx; val rr = inY && abs(u - c.right) < tx
                    val t = inX && abs(v - c.top) < ty; val b = inX && abs(v - c.bottom) < ty
                    grab = when {
                        l && t -> Grab.TL; rr && t -> Grab.TR; l && b -> Grab.BL; rr && b -> Grab.BR
                        lock != null -> if (u in c.left..c.right && v in c.top..c.bottom) Grab.Move else Grab.None
                        l -> Grab.L; rr -> Grab.R; t -> Grab.T; b -> Grab.B
                        u in c.left..c.right && v in c.top..c.bottom -> Grab.Move
                        else -> Grab.None
                    }
                },
                onDragEnd = { if (grab != Grab.None) end(); grab = Grab.None },
                onDragCancel = { if (grab != Grab.None) end(); grab = Grab.None },
            ) { ch, amount ->
                if (grab == Grab.None) return@detectDragGestures
                ch.consume()
                val (du, dv) = toSource(amount.x, amount.y, k)
                change(dragCrop(current, grab, du, dv, lock, sw / sh))
            }
        },
    ) {
        val k = scaleFor(size.width, size.height)
        val pw = (sw * k).toFloat(); val ph = (sh * k).toFloat()
        val origin = Offset(size.width / 2 - pw / 2, size.height / 2 - ph / 2)
        withTransform({ rotate(rotation.toFloat(), center); translate(origin.x, origin.y) }) {
            if (image != null) drawImage(image, dstSize = IntSize(pw.roundToInt(), ph.roundToInt()))
            else drawRect(Palette.surface, size = Size(pw, ph))
            val l = (crop.left * pw).toFloat(); val t = (crop.top * ph).toFloat()
            val rr = (crop.right * pw).toFloat(); val b = (crop.bottom * ph).toFloat()
            val shade = Color.Black.copy(alpha = 0.6f)
            drawRect(shade, Offset.Zero, Size(pw, t))
            drawRect(shade, Offset(0f, b), Size(pw, ph - b))
            drawRect(shade, Offset(0f, t), Size(l, b - t))
            drawRect(shade, Offset(rr, t), Size(pw - rr, b - t))
            val line = Color.White.copy(alpha = 0.35f); val thin = 1.dp.toPx()
            for (i in 1..2) {
                drawLine(line, Offset(l + (rr - l) * i / 3, t), Offset(l + (rr - l) * i / 3, b), thin)
                drawLine(line, Offset(l, t + (b - t) * i / 3), Offset(rr, t + (b - t) * i / 3), thin)
            }
            drawRect(Color.White, Offset(l, t), Size(rr - l, b - t), style = Stroke(1.5.dp.toPx()))
            val arm = min(18.dp.toPx(), min(rr - l, b - t) / 3); val w = 3.dp.toPx()
            fun corner(x: Float, y: Float, sx: Float, sy: Float) {
                drawLine(Color.White, Offset(x, y), Offset(x + sx * arm, y), w, StrokeCap.Round)
                drawLine(Color.White, Offset(x, y), Offset(x, y + sy * arm), w, StrokeCap.Round)
            }
            corner(l, t, 1f, 1f); corner(rr, t, -1f, 1f); corner(l, b, 1f, -1f); corner(rr, b, -1f, -1f)
            if (lockAspect == null) {
                val mx = (l + rr) / 2; val my = (t + b) / 2; val half = arm / 2
                drawLine(Color.White, Offset(mx - half, t), Offset(mx + half, t), w, StrokeCap.Round)
                drawLine(Color.White, Offset(mx - half, b), Offset(mx + half, b), w, StrokeCap.Round)
                drawLine(Color.White, Offset(l, my - half), Offset(l, my + half), w, StrokeCap.Round)
                drawLine(Color.White, Offset(rr, my - half), Offset(rr, my + half), w, StrokeCap.Round)
            }
        }
    }
}

/**
 * [c] after dragging [grab] by ([du], [dv]) fractions of the picture. With [lock] (width / height in
 * source pixels, [srcAspect] the picture's own) a corner keeps that shape, anchored at the opposite one.
 */
internal fun dragCrop(c: app.clapchat.shared.model.Crop, grab: Grab, du: Double, dv: Double, lock: Double?, srcAspect: Double): app.clapchat.shared.model.Crop {
    if (grab == Grab.Move) {
        val x = du.coerceIn(-c.left, 1 - c.right); val y = dv.coerceIn(-c.top, 1 - c.bottom)
        return c.copy(left = c.left + x, right = c.right + x, top = c.top + y, bottom = c.bottom + y)
    }
    val west = grab == Grab.L || grab == Grab.TL || grab == Grab.BL
    val east = grab == Grab.R || grab == Grab.TR || grab == Grab.BR
    val north = grab == Grab.T || grab == Grab.TL || grab == Grab.TR
    val south = grab == Grab.B || grab == Grab.BL || grab == Grab.BR
    if (lock == null || !(west || east) || !(north || south)) {
        var (l, t, r, b) = listOf(c.left, c.top, c.right, c.bottom)
        if (west) l = (l + du).coerceIn(0.0, r - MIN_CROP)
        if (east) r = (r + du).coerceIn(l + MIN_CROP, 1.0)
        if (north) t = (t + dv).coerceIn(0.0, b - MIN_CROP)
        if (south) b = (b + dv).coerceIn(t + MIN_CROP, 1.0)
        return app.clapchat.shared.model.Crop(l, t, r, b)
    }
    // Height in picture fractions for a width w: (w * W) / (h * H) = lock.
    val hFor = { w: Double -> w * srcAspect / lock }
    val ax = if (west) c.right else c.left; val ay = if (north) c.bottom else c.top
    val roomX = if (west) ax else 1 - ax; val roomY = if (north) ay else 1 - ay
    val wanted = c.width + if (west) -du else du
    var w = wanted.coerceIn(MIN_CROP, roomX)
    if (hFor(w) > roomY) w = roomY * lock / srcAspect
    val h = hFor(w)
    val l = if (west) ax - w else ax; val t = if (north) ay - h else ay
    return app.clapchat.shared.model.Crop(l, t, l + w, t + h)
}
