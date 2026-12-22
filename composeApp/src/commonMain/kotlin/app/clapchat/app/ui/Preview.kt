package app.clapchat.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.em
import app.clapchat.shared.model.TextMetrics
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
import androidx.compose.runtime.key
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
import app.clapchat.app.PreviewPicture
import app.clapchat.app.PreviewPlayer
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Geometry
import app.clapchat.shared.model.Crossfades
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.Looks
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.StickerItem
import app.clapchat.shared.model.StickerMotions
import app.clapchat.shared.model.VideoFxLook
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
import androidx.compose.ui.semantics.clearAndSetSemantics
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

/**
 * The pictures on both sides of each crossfade: the outgoing clip's last one and the incoming clip's first. The player
 * decodes one clip at a time, so while one plays the other is mixed in as a still. The still is the very picture the
 * player shows on the other side of the cut, so where the two change roles nothing moves.
 */
@Stable
class CutStills {
    private data class Key(val assetId: String, val atUs: Long)
    private val pictures = mutableStateMapOf<Key, ImageBitmap>()

    // Half a frame inside the window: the picture nearest to it is the one the player shows, whatever the rounding.
    private fun first(c: Clip) = Key(c.assetId, c.sourceInUs + HALF_FRAME_US)
    private fun last(c: Clip) = Key(c.assetId, (c.sourceOutUs - HALF_FRAME_US).coerceAtLeast(c.sourceInUs))

    fun incoming(w: Crossfades.Window): ImageBitmap? = pictures[first(w.incoming)]
    fun outgoing(w: Crossfades.Window): ImageBitmap? = pictures[last(w.outgoing)]

    /**
     * Reads the pictures of the crossfades of [p] with [read], the ones coming up first, and lets go of those far from
     * the [playhead]. Runs until cancelled.
     */
    suspend fun keepAround(p: Project, playhead: () -> Long, read: suspend (assetId: String, atUs: Long) -> ImageBitmap?) {
        val windows = Crossfades.windows(p)
        fun wanted(): List<Key> {
            val at = playhead()
            val (ahead, behind) = windows.partition { it.endUs >= at }
            return (ahead + behind.asReversed()).take(KEPT).flatMap { listOf(first(it.incoming), last(it.outgoing)) }
        }
        wanted().let { near -> pictures.keys.retainAll { it in near } }
        if (windows.isEmpty()) return
        // A clip being trimmed changes many times a second: only where it rests is worth reading.
        delay(SETTLE_MS)
        val tried = mutableSetOf<Key>()
        fun next(): Key? = wanted().firstOrNull { it !in pictures && it !in tried }
        while (true) {
            val key = next() ?: snapshotFlow { next() }.filterNotNull().first()
            val picture = read(key.assetId, key.atUs)
            if (picture == null) tried += key else {
                val near = wanted()
                pictures.keys.retainAll { it in near }
                if (key in near) pictures[key] = picture
            }
        }
    }

    private companion object {
        /** Crossfades whose two pictures stay in memory, about 3 MB each. */
        const val KEPT = 16
        const val SETTLE_MS = 150L
        const val HALF_FRAME_US = 500_000L / Limits.PROXY_FPS
    }
}

/** A preview hint of the transition under the playhead; the real one is rendered by the server. */
data class Fx(val scale: Float = 1f, val shift: Float = 0f)

/**
 * The output frame: the clip under the playhead placed by [Geometry] (crop, rotation, zoom,
 * keyframes) with its colour adjustments, the blurred canvas behind it, overlays and texts on top.
 * When a clip or overlay is selected, dragging moves it, pinching zooms it and two fingers turn it. A text under the
 * finger is picked and takes drag, pinch and two-finger rotation, snapping to the centre and the safe
 * edges with a tick; a double tap on it asks to edit it.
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
    onTextTransform: (itemId: String, localUs: Long, change: (Transform) -> Transform) -> Unit,
    onSelectText: (String) -> Unit = {},
    onEditText: (String) -> Unit = {},
    stills: CutStills = remember { CutStills() },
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
        val texts = TimelineOps.allTexts(p).filter { playhead >= it.startUs && playhead < it.startUs + it.durationUs || it.id == selectedId }
        val stickers = TimelineOps.stickers(p).filter { playhead >= it.startUs && playhead < it.startUs + it.durationUs || it.id == selectedId }
        // Texts and stickers take the same gestures; stickers are drawn over texts, so they come last.
        val grips = texts.map { Grip(it.id, it.startUs, it.durationUs, it.transform, it.keyframes, null) } +
            stickers.map { Grip(it.id, it.startUs, it.durationUs, it.transform, it.keyframes, it) }
        val currentGrips by rememberUpdatedState(grips)
        val currentProject by rememberUpdatedState(p)
        val currentPlayhead by rememberUpdatedState(playhead)
        val currentSelected by rememberUpdatedState(selectedId)
        val textSizes = remember { mutableStateMapOf<String, IntSize>() }
        var guides by remember { mutableStateOf(Snap.NONE) }
        val haptics = LocalHapticFeedback.current
        val slack = with(density) { 12.dp.toPx() }
        val snapReach = with(density) { 8.dp.toPx() }.toDouble()
        val textTransform by rememberUpdatedState(onTextTransform)
        val clipTransform by rememberUpdatedState(onTransform)
        val gestureEnd by rememberUpdatedState(onGestureEnd)
        val select by rememberUpdatedState(onSelectText)
        val editText by rememberUpdatedState(onEditText)

        // A text's box as measured on screen; a sticker's as the export places its picture.
        fun sizeOf(g: Grip, tr: Transform): IntSize? {
            val st = g.sticker ?: return textSizes[g.id]
            val (sw, sh) = stickerSource(currentProject, st, images)
            val placed = Geometry.place(w, h, sw, sh, tr, null, true)
            return IntSize(placed.width.roundToInt(), placed.height.roundToInt())
        }

        // The top-most text or sticker whose (rotated) box, with some slack for a finger, holds [at].
        fun gripAt(at: Offset): Grip? = currentGrips.lastOrNull { t ->
            val tr = TimelineOps.transformAt(t.transform, t.keyframes, currentPlayhead - t.startUs)
            val size = sizeOf(t, tr) ?: return@lastOrNull false
            val r = -tr.rotation * PI / 180
            val dx = at.x - tr.x * w; val dy = at.y - tr.y * h
            val lx = dx * cos(r) - dy * sin(r); val ly = dx * sin(r) + dy * cos(r)
            abs(lx) <= size.width / 2.0 + slack && abs(ly) <= size.height / 2.0 + slack
        }

        val gestures = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // The text or sticker under the finger, else the selected one: a small one can be pinched from around it.
                val hit = gripAt(down.position)
                val text = hit ?: currentGrips.firstOrNull { it.id == currentSelected && currentPlayhead in it.startUs until it.startUs + it.durationUs }
                if (hit != null) select(hit.id)
                val clipTarget = if (text == null) currentTarget else null
                if (text == null && clipTarget == null) return@awaitEachGesture
                val localUs = text?.let { currentPlayhead - it.startUs }
                val start = text?.let { TimelineOps.transformAt(it.transform, it.keyframes, localUs!!) }
                var pan = Offset.Zero; var zoom = 1f; var turn = 0f
                var moving = false
                var turning = false
                // What the text already sits on does not tick again when the drag starts.
                var held = if (text != null && start != null) {
                    val size = sizeOf(text, start) ?: IntSize.Zero
                    snapText(start.x, start.y, size.width.toDouble(), size.height.toDouble(), start.rotation, w, h, snapReach)
                } else Snap.NONE
                do {
                    val e = awaitPointerEvent()
                    if (e.changes.any { it.isConsumed }) break
                    val dz = e.calculateZoom(); val dr = e.calculateRotation(); val dp = e.calculatePan()
                    if (!moving) {
                        pan += dp; zoom *= dz; turn += dr
                        val centroid = e.calculateCentroidSize(useCurrent = false)
                        moving = abs(1 - zoom) * centroid > viewConfiguration.touchSlop ||
                            abs(turn * PI.toFloat() * centroid / 180f) > viewConfiguration.touchSlop ||
                            pan.getDistance() > viewConfiguration.touchSlop
                        if (!moving) continue
                        if (text == null) clipTarget?.let { (id, at) -> clipTransform(id, at) { t -> t.copy(x = t.x + pan.x / w, y = t.y + pan.y / h, scale = t.scale * zoom) } }
                    } else {
                        pan += dp; zoom *= dz; turn += dr
                        // A picture turns only once the fingers clearly twist, so a pinch does not tilt it by accident.
                        val spin = when {
                            turning -> dr
                            abs(turn) > CLIP_TURN_THRESHOLD -> { turning = true; turn }
                            else -> 0f
                        }
                        if (text == null) clipTarget?.let { (id, at) -> clipTransform(id, at) { t -> t.copy(x = t.x + dp.x / w, y = t.y + dp.y / h, scale = t.scale * dz, rotation = t.rotation + spin) } }
                    }
                    if (text != null && start != null) {
                        val size = sizeOf(text, start) ?: IntSize.Zero
                        val scale = (start.scale * zoom).coerceIn(if (text.sticker != null) 0.05 else 0.2, 5.0)
                        // The box grows with the pinch; its size on screen was measured at the start scale.
                        val k = scale / start.scale
                        val snap = snapText(start.x + pan.x / w, start.y + pan.y / h, size.width * k, size.height * k,
                            start.rotation + turn, w, h, snapReach)
                        if (snap.newlyHolds(held)) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        held = snap; guides = snap
                        textTransform(text.id, localUs!!) { t -> t.copy(x = snap.x, y = snap.y, scale = scale, rotation = snap.rotation) }
                    }
                    e.changes.forEach { if (it.positionChanged()) it.consume() }
                } while (e.changes.any { it.pressed })
                guides = Snap.NONE
                if (moving) gestureEnd()
            }
        }.pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { at -> gripAt(at)?.takeIf { it.sticker == null }?.let { editText(it.id) } })
        }

        Box(Modifier.fillMaxSize().testTag(TestTags.PREVIEW).then(gestures)) {
            val placed = pictureOnScreen(p, player.picture, playhead)
            if (placed != null) {
                MainPicture(p, placed, playhead, images, w, h, fx, selected = placed.clip.id == selectedId) { colours -> player.Surface(Modifier.fillMaxSize(), colours) }
                crossfadeOver(p, placed.clip.id, playhead, stills)?.let { (other, still, share) ->
                    // The other clip's whole frame, black bars and blurred canvas included, over the one that plays.
                    Box(Modifier.fillMaxSize().testTag(TestTags.CROSSFADE).graphicsLayer { alpha = share; compositingStrategy = CompositingStrategy.Offscreen }.background(Color.Black)) {
                        MainPicture(p, other, playhead, images, w, h) { colours ->
                            Image(still, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, colorFilter = colours?.let { ColorFilter.colorMatrix(ColorMatrix(it)) })
                        }
                    }
                }
            }
            // An overlay about to come is already there, unseen, so its first picture is ready when it does.
            TimelineOps.overlays(p).filter { playhead >= it.startUs - OVERLAY_AHEAD_US && playhead < it.startUs + it.durationUs }.forEach { o ->
                key(o.id) { OverlayView(p, o, playhead - o.startUs, player, images, w, h, o.id == selectedId) }
            }
            // A flash whitens the picture and its overlays, under texts and stickers, as in the export.
            val flash = VideoFxLook.flashAt(p, playhead).toFloat()
            if (flash > 0f) Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = flash)))
            TextLayers(p, texts, playhead, selectedId, w, h) { id, size -> textSizes[id] = size }
            stickers.forEach { st -> StickerView(p, st, playhead, images, w, h, st.id == selectedId) }
            SnapGuides(guides, w, h)
        }
    }
}

/** The clip whose picture the preview shows, the file it came from and the time in the clip to place it at. */
internal data class OnScreen(val clip: Clip, val asset: AssetRef?, val localUs: Long)

/**
 * What the player's [picture] is and where the playhead falls in its clip, held at the clip's nearer end while the
 * playhead is already elsewhere. Before the first picture, the clip under the playhead.
 */
internal fun onScreen(p: Project, picture: PreviewPicture?, playhead: Long): OnScreen? {
    val shown = picture?.let { pic -> TimelineOps.clips(p).firstOrNull { it.id == pic.clipId } }
        ?: return TimelineOps.clipAt(p, playhead)?.let { (clip, local) -> OnScreen(clip, TimelineOps.asset(p, clip.assetId), local) }
    val start = TimelineOps.clipStartUs(p, shown.id) ?: 0L
    val asset = TimelineOps.asset(p, picture.assetId) ?: TimelineOps.asset(p, shown.assetId)
    return OnScreen(shown, asset, (playhead - start).coerceIn(0, shown.durationUs))
}

/** [onScreen], still placing the picture of a clip just deleted as it was until the next clip's picture arrives. */
@Composable
private fun pictureOnScreen(p: Project, picture: PreviewPicture?, playhead: Long): OnScreen? {
    val last = remember { arrayOfNulls<OnScreen>(1) }
    val clips = TimelineOps.clips(p)
    if (clips.isEmpty()) return null
    val deleted = picture != null && clips.none { it.id == picture.clipId }
    val held = last[0]?.takeIf { deleted && it.clip.id == picture?.clipId }
    return held ?: onScreen(p, picture, playhead).also { last[0] = it }
}

/** The clip to mix over the playing one at [playhead], its still and how much of it shows; null outside a crossfade. */
private fun crossfadeOver(p: Project, playing: String, playhead: Long, stills: CutStills): Triple<OnScreen, ImageBitmap, Float>? {
    val w = Crossfades.at(p, playhead) ?: return null
    // By the picture on the surface, not by the playhead: it changes a little before or after the cut.
    val (clip, still, share) = when (playing) {
        w.outgoing.id -> Triple(w.incoming, stills.incoming(w), w.mix(playhead))
        w.incoming.id -> Triple(w.outgoing, stills.outgoing(w), 1 - w.mix(playhead))
        else -> return null
    }
    val local = if (clip.id == w.incoming.id) playhead - w.cutUs else clip.durationUs + playhead - w.cutUs
    return Triple(OnScreen(clip, TimelineOps.asset(p, clip.assetId), local.coerceIn(0, clip.durationUs)), still ?: return null, share.toFloat())
}

/** A clip of the main track with its blurred canvas, place, colours and effects; [content] draws its picture with a 4x5 colour matrix. */
@Composable
private fun MainPicture(
    p: Project, shown: OnScreen, playhead: Long, images: ClipImages, w: Double, h: Double,
    fx: Fx = Fx(), selected: Boolean = false, content: @Composable (FloatArray?) -> Unit,
) {
    val (clip, asset, local) = shown
    // A zoom pulse scales the picture as the export's sampled keyframes do.
    val t = TimelineOps.transformAt(clip.transform, clip.keyframes, local).let { it.copy(scale = it.scale * VideoFxLook.zoomAt(p, playhead)) }
    if (clip.blurFill > 0) {
        images.thumbnails[asset?.id ?: clip.assetId]?.let { img ->
            Image(img, null, Modifier.fillMaxSize().blur((4 + clip.blurFill * 0.3f).dp).graphicsLayer { alpha = 0.85f }, contentScale = ContentScale.Crop)
        }
    }
    val look = Looks.combined(clip.effects).color
    val shaders = fxFrame(p, playhead, asset?.width ?: 0, asset?.height ?: 0, contain = clip.blurFill > 0)
    Placed(asset?.width ?: 0, asset?.height ?: 0, w, h, t, clip.crop, contain = clip.blurFill > 0, fx = fx, selected = selected) {
        Box(Modifier.fillMaxSize().videoFx(shaders)) { content(if (look.isNeutral) null else Geometry.colorMatrix(look)) }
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
            scaleX = fx.scale; scaleY = fx.scale; translationX = fx.shift * size.width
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

/** A text or a sticker as the preview's gestures see it; [sticker] is null for a text. */
private class Grip(val id: String, val startUs: Long, val durationUs: Long, val transform: Transform, val keyframes: List<app.clapchat.shared.model.KeyframeTrack>, val sticker: StickerItem?) {
    val endUs get() = startUs + durationUs
}

/** A sticker's picture size: the asset's, else the loaded image's. */
private fun stickerSource(p: Project, st: StickerItem, images: ClipImages): Pair<Double, Double> {
    val a = TimelineOps.asset(p, st.assetId)
    val img = images.thumbnails[st.assetId]
    val sw = a?.width?.takeIf { it > 0 } ?: img?.width ?: 1
    val sh = a?.height?.takeIf { it > 0 } ?: img?.height ?: 1
    return sw.toDouble() to sh.toDouble()
}

/** A sticker placed like the export's picture, with its in and out motion; seen faintly when selected outside its time. */
@Composable
private fun StickerView(p: Project, st: StickerItem, at: Long, images: ClipImages, w: Double, h: Double, selected: Boolean) {
    val (sw, sh) = stickerSource(p, st, images)
    val visible = at >= st.startUs && at < st.startUs + st.durationUs
    val t = if (visible) StickerMotions.at(st, at - st.startUs) else TimelineOps.transformAt(st.transform, st.keyframes, (at - st.startUs).coerceIn(0, st.durationUs)).let { it.copy(opacity = it.opacity * 0.4) }
    val img = images.thumbnails[st.assetId]
    Placed(sw.roundToInt(), sh.roundToInt(), w, h, t, null, contain = true, selected = selected) {
        if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        else Box(Modifier.fillMaxSize().background(Palette.surfaceRaised.copy(alpha = 0.5f), RoundedCornerShape(8.dp)))
    }
}

/**
 * The shader effects at [at] over the main clip: where the export's staging canvas holds the picture (fitted to the
 * canvas, before the clip's own transform) and the clock of the piece the export cuts there, on whole frames.
 */
private fun fxFrame(p: Project, at: Long, srcW: Int, srcH: Int, contain: Boolean): FxFrame? {
    val passes = VideoFxLook.active(p, at).flatMap { VideoFxLook.passes(it.kind, it.intensity) }
    if (passes.isEmpty() || srcW <= 0 || srcH <= 0) return null
    val (cw, ch) = fxCanvas(p.format)
    val k = if (contain) min(cw / srcW, ch / srcH) else kotlin.math.max(cw / srcW, ch / srcH)
    val pw = srcW * k; val ph = srcH * k
    val frames = VideoFxLook.timeUs(p, at) * FX_FPS / 1_000_000
    return FxFrame(passes, frames.toFloat() / FX_FPS, cw, ch, (cw - pw) / 2, (ch - ph) / 2, pw, ph)
}

private const val FX_FPS = 30
private const val OVERLAY_AHEAD_US = 1_000_000L

@Composable
private fun OverlayView(p: Project, o: OverlayItem, localUs: Long, player: PreviewPlayer, images: ClipImages, w: Double, h: Double, selected: Boolean) {
    val asset = TimelineOps.asset(p, o.assetId)
    val coming = localUs < 0
    val img = images.thumbnails[o.assetId]
    val video = asset?.kind == MediaKind.Video
    if (coming && !video) return
    // Barely there rather than gone: a view that is not drawn at all gets no surface.
    val t = TimelineOps.transformAt(o.transform, o.keyframes, localUs.coerceAtLeast(0)).let { if (coming) it.copy(opacity = 0.004) else it }
    val look = Looks.combined(o.effects).color
    val colours = if (look.isNeutral) null else Geometry.colorMatrix(look)
    val plays = video && player.layerShows(o.id)
    Placed(asset?.width ?: img?.width ?: 0, asset?.height ?: img?.height ?: 0, w, h, t, o.crop, contain = true, selected = selected) {
        if (video) player.Layer(o.id, Modifier.fillMaxSize(), colours)
        if (plays) return@Placed
        // Until its video is there, a still of its first frame.
        if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, colorFilter = colours?.let { ColorFilter.colorMatrix(ColorMatrix(it)) })
        else Box(Modifier.fillMaxSize().background(Palette.surfaceRaised))
        if (video) Box(Modifier.fillMaxSize()) {
            Box(Modifier.align(Alignment.BottomStart).padding(4.dp).background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp)) {
                Text("PiP", style = Type.caption.copy(color = Color.White))
            }
        }
    }
}

/**
 * Texts drawn the way the export draws them (see [TextMetrics]): the font, a stroke for the outline,
 * the soft shadow, the box with its padding and corners, the wrap width and the line height.
 */
@Composable
private fun TextLayers(p: Project, texts: List<TextItem>, at: Long, selectedId: String?, w: Double, h: Double, onSize: (String, IntSize) -> Unit) {
    val density = LocalDensity.current
    texts.forEach { t: TextItem ->
        val tr = TimelineOps.transformAt(t.transform, t.keyframes, at - t.startUs)
        val px = t.style.size * tr.scale * h
        fun dp(v: Double) = with(density) { v.toFloat().toDp() }
        val visible = at >= t.startUs && at < t.startUs + t.durationUs
        val words = if (t.style.uppercase) t.text.uppercase() else t.text
        val maxWidth = w * TextMetrics.wrapWidth(p.format, t.style.background != null)
        Box(Modifier.fillMaxSize()) {
            StyledText(
                words, t.style, px, selected = t.id == selectedId,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset { IntOffset((tr.x * w).roundToInt(), (tr.y * h).roundToInt()) }
                    .graphicsLayer {
                        translationX = -size.width / 2f; translationY = -size.height / 2f; rotationZ = tr.rotation.toFloat()
                        alpha = if (visible) tr.opacity.toFloat() else 0.4f
                    }
                    .widthIn(max = dp(maxWidth))
                    .onSizeChanged { onSize(t.id, it) },
            )
        }
    }
}

/** Lines across the frame where a dragged text has snapped. */
@Composable
private fun SnapGuides(snap: Snap, w: Double, h: Double) {
    if (snap.xs.isEmpty() && snap.ys.isEmpty()) return
    Canvas(Modifier.fillMaxSize()) {
        val line = Palette.accent.copy(alpha = 0.9f); val width = 1.dp.toPx()
        snap.xs.forEach { x -> drawLine(line, Offset((x * w).toFloat(), 0f), Offset((x * w).toFloat(), size.height), width) }
        snap.ys.forEach { y -> drawLine(line, Offset(0f, (y * h).toFloat()), Offset(size.width, (y * h).toFloat()), width) }
    }
}

/**
 * Where a dragged text lands: its centre, as fractions of the frame, and its angle in degrees, with the
 * guide lines it snapped to ([xs], [ys] as fractions; [straight] when the angle snapped).
 */
internal data class Snap(val x: Double, val y: Double, val rotation: Double, val xs: List<Double>, val ys: List<Double>, val straight: Boolean) {
    /** True when this snap holds a line or angle that [before] did not: the moment for a tick. */
    fun newlyHolds(before: Snap): Boolean = xs.any { it !in before.xs } || ys.any { it !in before.ys } || (straight && !before.straight)

    companion object {
        val NONE = Snap(0.0, 0.0, 0.0, emptyList(), emptyList(), false)
        /** Safe margin from the frame's edges, as a share of each side. */
        const val MARGIN = 0.05
        /** Degrees within which the angle snaps to a quarter turn. */
        const val ANGLE = 4.0
    }
}

/**
 * Snaps a text centred at ([x], [y]) (fractions of a [w] x [h] frame), [bw] x [bh] pixels before its
 * [rotation], to the frame's centre lines and to the safe margins, each within [reach] pixels; the
 * angle snaps to the nearest quarter turn within [Snap.ANGLE] degrees.
 */
internal fun snapText(x: Double, y: Double, bw: Double, bh: Double, rotation: Double, w: Double, h: Double, reach: Double): Snap {
    val turns = rotation / 90
    val nearest = kotlin.math.round(turns) * 90
    val straight = abs(rotation - nearest) <= Snap.ANGLE
    val angle = TimelineOps.normalDegrees(if (straight) nearest else rotation)
    // The rotated box's extent on screen.
    val r = angle * PI / 180
    val ew = abs(bw * cos(r)) + abs(bh * sin(r)); val eh = abs(bw * sin(r)) + abs(bh * cos(r))

    fun axis(c: Double, size: Double, extent: Double): Pair<Double, Double?> {
        val px = c * size; val half = extent / 2; val m = Snap.MARGIN * size
        // Centre, then the near and far margins: the closest within reach wins.
        val options = listOf(size / 2 to size / 2, m + half to m, size - m - half to size - m)
        val best = options.minBy { abs(it.first - px) }
        return if (abs(best.first - px) <= reach) best.first / size to best.second / size else c to null
    }
    val (sx, gx) = axis(x, w, ew)
    val (sy, gy) = axis(y, h, eh)
    return Snap(sx.coerceIn(0.0, 1.0), sy.coerceIn(0.0, 1.0), angle, listOfNotNull(gx), listOfNotNull(gy), straight)
}

internal enum class Grab { None, Move, L, T, R, B, TL, TR, BL, BR }

internal const val MIN_CROP = 0.08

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

/** Degrees of twist before two fingers on a picture start turning it. */
private const val CLIP_TURN_THRESHOLD = 10f
