package app.clapchat.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.clapchat.app.UploadProgress
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Images for clips: a filmstrip from the server, or a single thumbnail. */
@Stable
class ClipImages {
    val filmstrips = mutableStateMapOf<String, ImageBitmap>()
    val thumbnails = mutableStateMapOf<String, ImageBitmap>()
}

interface TimelineActions {
    fun scrub(us: Long)
    fun scrubStart()
    fun scrubEnd()
    fun select(id: String?)
    fun trim(clipId: String, sourceInUs: Long, sourceOutUs: Long)
    fun moveText(textId: String, startUs: Long, durationUs: Long)
    /** Moves an overlay in time, or (with the end handle) changes its length. */
    fun moveOverlay(overlayId: String, startUs: Long, durationUs: Long)
    fun gestureEnd()
    fun move(from: Int, to: Int)
    fun transitionTap(clipId: String)
}

private sealed interface Hit {
    data class ClipBody(val clip: Clip, val index: Int) : Hit
    data class ClipHandle(val clip: Clip, val left: Boolean) : Hit
    data class TransitionDot(val clip: Clip) : Hit
    data class TextBody(val id: String) : Hit
    data class TextHandle(val id: String) : Hit
    data object Music : Hit
    data object Empty : Hit
}

private data class Reorder(val fromIndex: Int, val clipId: String, val startX: Float, val fingerX: Float, val target: Int)

/**
 * The timeline: a fixed playhead in the middle and the content scrolling under it, as on the phone
 * editors people know. Drawn on one canvas so scrolling and dragging stay at 60 fps.
 */
@Composable
fun Timeline(
    project: Project,
    playheadUs: Long,
    selectedId: String?,
    images: ClipImages,
    uploads: Map<String, UploadProgress>,
    assetStates: Map<String, AssetState>,
    actions: TimelineActions,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer()

    val laneMain = with(density) { 60.dp.toPx() }
    val laneSmall = with(density) { 26.dp.toPx() }
    val gap = with(density) { 6.dp.toPx() }
    val ruler = with(density) { 22.dp.toPx() }
    val handleW = with(density) { 14.dp.toPx() }
    val snapPx = with(density) { 10.dp.toPx() }
    val radius = with(density) { 8.dp.toPx() }
    val square = with(density) { 56.dp.toPx() }
    val totalHeight = ruler + laneMain + gap + (laneSmall + gap) * 4

    /** Zoom: pixels per second of timeline. */
    var pxPerSec by remember { mutableFloatStateOf(with(density) { 72.dp.toPx() }) }
    val pxPerUs = pxPerSec / 1_000_000f

    var reorder by remember { mutableStateOf<Reorder?>(null) }
    val slotX = remember { mutableStateMapOf<String, Animatable<Float, AnimationVector1D>>() }

    val state by rememberUpdatedState(project)
    val playhead by rememberUpdatedState(playheadUs)
    val selected by rememberUpdatedState(selectedId)
    val fling = remember { Animatable(0f) }

    val clips = TimelineOps.clips(project)
    val total = TimelineOps.totalDurationUs(project)

    // During a reorder the clips become squares; each glides to its slot with a spring.
    LaunchedEffect(reorder?.target, reorder != null) {
        val r = reorder ?: return@LaunchedEffect
        val order = clips.map { it.id }.toMutableList().apply { add(r.target, removeAt(r.fromIndex)) }
        order.forEachIndexed { i, id ->
            if (id == r.clipId) return@forEachIndexed
            val anim = slotX.getOrPut(id) { Animatable(i.toFloat()) }
            launch { anim.animateTo(i.toFloat(), Motion.bouncy()) }
        }
    }

    fun xOf(us: Long, width: Float) = width / 2f + (us - playhead) * pxPerUs

    fun hitTest(pos: Offset, width: Float): Hit {
        val p = state
        val mainTop = ruler
        val overlayTop = ruler + laneMain + gap
        val textTop = overlayTop + laneSmall + gap
        val captionTop = textTop + laneSmall + gap
        val musicTop = captionTop + laneSmall + gap
        var t = 0L
        val list = TimelineOps.clips(p)
        when {
            pos.y in mainTop..(mainTop + laneMain) -> {
                list.forEachIndexed { i, c ->
                    val x0 = xOf(t, width); val x1 = xOf(t + c.durationUs, width)
                    // Transition dots sit on the boundary and win over the clips around them.
                    if (i < list.lastIndex && abs(pos.x - x1) < handleW * 0.9f && abs(pos.y - (mainTop + laneMain / 2)) < handleW) return Hit.TransitionDot(c)
                    if (c.id == selected) {
                        if (pos.x in (x0 - handleW)..(x0 + handleW * 0.6f)) return Hit.ClipHandle(c, true)
                        if (pos.x in (x1 - handleW * 0.6f)..(x1 + handleW)) return Hit.ClipHandle(c, false)
                    }
                    if (pos.x in x0..x1) return Hit.ClipBody(c, i)
                    t += c.durationUs
                }
            }
            pos.y in overlayTop..(overlayTop + laneSmall) -> {
                TimelineOps.overlays(p).reversed().forEach { o ->
                    val x0 = xOf(o.startUs, width); val x1 = xOf(o.startUs + o.durationUs, width)
                    if (o.id == selected && pos.x in (x1 - handleW * 0.6f)..(x1 + handleW)) return Hit.TextHandle(o.id)
                    if (pos.x in x0..x1) return Hit.TextBody(o.id)
                }
            }
            pos.y in textTop..(captionTop + laneSmall) -> {
                val lane = if (pos.y < captionTop) TimelineOps.textItems(p) else TimelineOps.captions(p)
                lane.reversed().forEach { tx ->
                    val x0 = xOf(tx.startUs, width); val x1 = xOf(tx.startUs + tx.durationUs, width)
                    if (tx.id == selected && pos.x in (x1 - handleW * 0.6f)..(x1 + handleW)) return Hit.TextHandle(tx.id)
                    if (pos.x in x0..x1) return Hit.TextBody(tx.id)
                }
            }
            pos.y in musicTop..(musicTop + laneSmall) -> if (TimelineOps.music(p) != null) return Hit.Music
        }
        return Hit.Empty
    }

    var lastEdge by remember { mutableStateOf<Long?>(null) }
    fun scrubTo(us: Long) {
        val clamped = us.coerceIn(0, TimelineOps.totalDurationUs(state))
        // A tick when the playhead crosses a clip edge.
        val edges = TimelineOps.edgesUs(state)
        val crossed = edges.firstOrNull { e -> (playhead < e && clamped >= e) || (playhead > e && clamped <= e) }
        if (crossed != null && crossed != lastEdge) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); lastEdge = crossed }
        actions.scrub(clamped)
    }

    Box(modifier.fillMaxWidth().height(with(density) { totalHeight.toDp() })) {
        Canvas(
            Modifier.fillMaxWidth().height(with(density) { totalHeight.toDp() })
                .pointerInput(Unit) {
                    val slop = viewConfiguration.touchSlop
                    val longPress = viewConfiguration.longPressTimeoutMillis
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        scope.launch { fling.stop() }
                        val width = size.width.toFloat()
                        val hit = hitTest(down.position, width)
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        var moved = Offset.Zero
                        var mode = 0 // 0 undecided, 1 scrub, 2 trim, 3 reorder, 4 pinch, 5 move text
                        val startPlayhead = playhead
                        var snapped = false
                        var lastSpan = 0f
                        // Text layers, captions and overlays move the same way: start and length.
                        val laneAtStart = (hit as? Hit.TextBody ?: hit as? Hit.TextHandle)?.let { h ->
                            val id = if (h is Hit.TextBody) h.id else (h as Hit.TextHandle).id
                            TimelineOps.allTexts(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to false }
                                ?: TimelineOps.overlays(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to true }
                        }
                        if (hit is Hit.ClipHandle || (hit is Hit.TextHandle) || (hit is Hit.TextBody && hit.id == selected)) {
                            mode = if (hit is Hit.ClipHandle) 2 else 5
                            down.consume()
                        }
                        val clipAtStart = (hit as? Hit.ClipHandle)?.clip
                        while (true) {
                            val event = if (mode == 0 && hit is Hit.ClipBody) {
                                val remaining = longPress - (currentEvent.changes.first().uptimeMillis - down.uptimeMillis)
                                withTimeoutOrNull(max(1L, remaining)) { awaitPointerEvent() } ?: run {
                                    mode = 3
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val i = hit.index
                                    TimelineOps.clips(state).forEachIndexed { idx, c -> slotX[c.id] = Animatable(idx.toFloat()) }
                                    reorder = Reorder(i, hit.clip.id, down.position.x, down.position.x, i)
                                    actions.select(hit.clip.id)
                                    null
                                } ?: continue
                            } else awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size >= 2 && mode in listOf(0, 1)) { mode = 4; lastSpan = abs(pressed[0].position.x - pressed[1].position.x) }
                            if (mode == 4) {
                                if (pressed.size < 2) break
                                val span = abs(pressed[0].position.x - pressed[1].position.x)
                                if (lastSpan > 0 && span > 0) pxPerSec = (pxPerSec * span / lastSpan).coerceIn(with(density) { 12.dp.toPx() }, with(density) { 600.dp.toPx() })
                                lastSpan = span
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                when (mode) {
                                    0 -> when (hit) {
                                        is Hit.ClipBody -> actions.select(if (selected == hit.clip.id) null else hit.clip.id)
                                        is Hit.TransitionDot -> actions.transitionTap(hit.clip.id)
                                        is Hit.TextBody -> actions.select(hit.id)
                                        is Hit.Music -> actions.select(TimelineOps.music(state)?.id)
                                        else -> actions.select(null)
                                    }
                                    1 -> {
                                        val v = tracker.calculateVelocity().x
                                        actions.scrubEnd()
                                        if (abs(v) > 200f) scope.launch {
                                            fling.snapTo(0f)
                                            val base = playhead
                                            fling.animateDecay(-v, exponentialDecay(1.6f)) {
                                                scrubTo(base + (value / pxPerUs).toLong())
                                            }
                                            actions.gestureEnd()
                                        } else snapToEdge(state, playhead, pxPerUs, snapPx)?.let { e ->
                                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); actions.scrub(e)
                                        }
                                    }
                                    2, 5 -> actions.gestureEnd()
                                    3 -> {
                                        reorder?.let { r -> if (r.target != r.fromIndex) actions.move(r.fromIndex, r.target) }
                                        reorder = null
                                        actions.gestureEnd()
                                    }
                                }
                                break
                            }
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val d = change.positionChange()
                            moved += d
                            when (mode) {
                                0 -> if (abs(moved.x) > slop || abs(moved.y) > slop) {
                                    mode = 1; actions.scrubStart()
                                }
                                1 -> {
                                    scrubTo(startPlayhead - (moved.x / pxPerUs).toLong())
                                    change.consume()
                                }
                                2 -> {
                                    val c = clipAtStart!!
                                    val h = hit as Hit.ClipHandle
                                    val dxUs = (moved.x / pxPerUs).toLong()
                                    val clipStart = TimelineOps.clipStartUs(state, c.id) ?: 0L
                                    if (h.left) {
                                        actions.trim(c.id, c.sourceInUs + (dxUs * c.speed).toLong(), c.sourceOutUs)
                                    } else {
                                        var endUs = TimelineOps.clipStartUs(state, c.id)!! + c.durationUs + dxUs
                                        // The right edge snaps to the playhead.
                                        val near = abs((endUs - playhead) * pxPerUs) < snapPx
                                        if (near) { endUs = playhead; if (!snapped) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                                        snapped = near
                                        val newOut = c.sourceInUs + ((endUs - clipStart) * c.speed).toLong()
                                        actions.trim(c.id, c.sourceInUs, newOut)
                                    }
                                    change.consume()
                                }
                                3 -> {
                                    val r = reorder ?: break
                                    val fx = change.position.x
                                    val target = (r.fromIndex + ((fx - r.startX) / (square + gap)).roundToInt()).coerceIn(0, TimelineOps.clips(state).lastIndex)
                                    if (target != r.target) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                    reorder = r.copy(fingerX = fx, target = target)
                                    change.consume()
                                }
                                5 -> {
                                    val (item, overlay) = laneAtStart ?: break
                                    val (id, start, length) = item
                                    val dxUs = (moved.x / pxPerUs).toLong()
                                    val (ns, nl) = if (hit is Hit.TextHandle) start to max(100_000, length + dxUs) else max(0, start + dxUs) to length
                                    if (overlay) actions.moveOverlay(id, ns, nl) else actions.moveText(id, ns, nl)
                                    change.consume()
                                }
                            }
                        }
                    }
                },
        ) {
            val w = size.width
            drawRuler(w, ruler, pxPerUs, playheadUs, total, measurer)
            val mainTop = ruler
            val r = reorder
            if (r == null) {
                var t = 0L
                clips.forEachIndexed { i, c ->
                    val x0 = xOf(t, w); val x1 = xOf(t + c.durationUs, w)
                    if (x1 > -40 && x0 < w + 40) {
                        drawClip(c, Rect(x0 + 1, mainTop, x1 - 1, mainTop + laneMain), radius, images, project, uploads[c.assetId], assetStates[c.assetId], c.id == selectedId, measurer)
                    }
                    if (i < clips.lastIndex) drawTransitionDot(Offset(x1, mainTop + laneMain / 2), c.transitionOut?.kind, handleW)
                    t += c.durationUs
                }
                // Handles on the selected clip.
                clips.firstOrNull { it.id == selectedId }?.let { c ->
                    val s = TimelineOps.clipStartUs(project, c.id) ?: 0
                    drawHandles(xOf(s, w), xOf(s + c.durationUs, w), mainTop, laneMain, handleW, radius)
                    drawDurationTag(xOf(s, w), mainTop, c.durationUs, c.speed, measurer)
                }
            } else {
                // Reorder: squares in their animated slots; the one being dragged follows the finger.
                val baseX = r.startX - r.fromIndex * (square + gap)
                clips.forEach { c ->
                    if (c.id == r.clipId) return@forEach
                    val slot = slotX[c.id]?.value ?: 0f
                    val x = baseX + slot * (square + gap)
                    drawClip(c, Rect(x, mainTop + (laneMain - square) / 2, x + square, mainTop + (laneMain + square) / 2), radius, images, project, null, null, false, measurer)
                }
                clips.firstOrNull { it.id == r.clipId }?.let { c ->
                    val x = r.fingerX - square / 2
                    withTransform({ scale(1.08f, 1.08f, Offset(x + square / 2, mainTop + laneMain / 2)) }) {
                        drawRoundRect(Color.Black.copy(alpha = 0.4f), Offset(x + 3, mainTop + (laneMain - square) / 2 + 6), Size(square, square), CornerRadius(radius))
                        drawClip(c, Rect(x, mainTop + (laneMain - square) / 2, x + square, mainTop + (laneMain + square) / 2), radius, images, project, null, null, true, measurer)
                    }
                }
            }

            val overlayTop = ruler + laneMain + gap
            TimelineOps.overlays(project).forEach { o ->
                val x0 = xOf(o.startUs, w); val x1 = xOf(o.startUs + o.durationUs, w)
                val name = TimelineOps.asset(project, o.assetId)?.name ?: "Overlay"
                drawLaneItem(Rect(x0, overlayTop, x1, overlayTop + laneSmall), Palette.overlayLane, name, o.id == selectedId, radius, measurer)
                if (o.id == selectedId) drawSmallHandle(x1, overlayTop, laneSmall, handleW)
            }
            val textTop = overlayTop + laneSmall + gap
            val captionTop = textTop + laneSmall + gap
            listOf(TimelineOps.textItems(project) to textTop, TimelineOps.captions(project) to captionTop).forEach { (items, top) ->
                val color = if (top == captionTop) Palette.captionLane else Palette.textLane
                items.forEach { tx ->
                    val x0 = xOf(tx.startUs, w); val x1 = xOf(tx.startUs + tx.durationUs, w)
                    drawLaneItem(Rect(x0, top, x1, top + laneSmall), color, tx.text, tx.id == selectedId, radius, measurer)
                    if (tx.id == selectedId) drawSmallHandle(x1, top, laneSmall, handleW)
                }
            }
            val musicTop = captionTop + laneSmall + gap
            TimelineOps.music(project)?.let { m ->
                val name = TimelineOps.asset(project, m.assetId)?.name ?: "Music"
                val label = if (m.muted) "$name · muted" else "$name · ${(m.volume * 100).roundToInt()}%"
                drawLaneItem(Rect(xOf(m.startUs, w), musicTop, xOf(m.startUs + m.durationUs, w), musicTop + laneSmall), Palette.musicLane, label, m.id == selectedId, radius, measurer)
            }

            // The playhead.
            val px = w / 2
            drawLine(Color.White, Offset(px, ruler - 4), Offset(px, size.height), strokeWidth = 2.dp.toPx())
            drawCircle(Color.White, 4.dp.toPx(), Offset(px, ruler - 4))
        }
    }
}

private fun snapToEdge(p: Project, playhead: Long, pxPerUs: Float, snapPx: Float): Long? =
    TimelineOps.edgesUs(p).firstOrNull { abs((it - playhead) * pxPerUs) < snapPx && it != playhead }

private fun DrawScope.drawRuler(w: Float, h: Float, pxPerUs: Float, playhead: Long, total: Long, measurer: androidx.compose.ui.text.TextMeasurer) {
    // One label every 1, 2, 5, 10… seconds so labels stay ~70 px apart.
    val steps = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300)
    val stepS = steps.firstOrNull { it * 1_000_000 * pxPerUs > 70.dp.toPx() } ?: 600
    val stepUs = stepS * 1_000_000L
    val first = ((playhead - (w / 2 / pxPerUs).toLong()) / stepUs).coerceAtLeast(0)
    var t = first * stepUs
    val style = TextStyle(fontSize = 10.sp, color = Palette.textSecondary, fontFeatureSettings = "tnum")
    while (true) {
        val x = w / 2 + (t - playhead) * pxPerUs
        if (x > w + 20 || t > total + stepUs) break
        if (x > -20) {
            drawLine(Palette.border, Offset(x, h - 6.dp.toPx()), Offset(x, h - 1), strokeWidth = 1.dp.toPx())
            drawLabel(measurer, formatTime(t, withTenths = false), Offset(x + 3.dp.toPx(), 2.dp.toPx()), style)
            val half = x + stepUs / 2 * pxPerUs
            drawCircle(Palette.border, 1.2.dp.toPx(), Offset(half, h - 4.dp.toPx()))
        }
        t += stepUs
    }
}

private fun DrawScope.drawClip(
    c: Clip, r: Rect, radius: Float, images: ClipImages, project: Project,
    upload: UploadProgress?, assetState: AssetState?, selected: Boolean, measurer: androidx.compose.ui.text.TextMeasurer,
) {
    val asset = TimelineOps.asset(project, c.assetId)
    val path = Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(r, CornerRadius(radius))) }
    drawRoundRect(Palette.surfaceRaised, r.topLeft, r.size, CornerRadius(radius))
    clipPath(path) {
        val strip = images.filmstrips[c.assetId]
        val thumb = images.thumbnails[c.assetId]
        val h = r.height
        if (strip != null && asset?.kind == MediaKind.Video && asset.durationUs > 0) {
            val frames = 10
            val fw = strip.width / frames
            val tileW = h * fw / strip.height
            var x = r.left
            val clipW = r.width
            while (x < r.right) {
                val srcUs = c.sourceInUs + ((x - r.left) / clipW * c.sourceDurationUs).toLong()
                val idx = (srcUs * frames / asset.durationUs).toInt().coerceIn(0, frames - 1)
                drawImage(strip, IntOffset(idx * fw, 0), IntSize(fw, strip.height), IntOffset(x.toInt(), r.top.toInt()), IntSize(tileW.toInt() + 1, h.toInt()))
                x += tileW
            }
        } else if (thumb != null) {
            val tileW = h * thumb.width / thumb.height
            var x = r.left
            while (x < r.right) {
                drawImage(thumb, IntOffset.Zero, IntSize(thumb.width, thumb.height), IntOffset(x.toInt(), r.top.toInt()), IntSize(tileW.toInt() + 1, h.toInt()))
                x += tileW
            }
        }
        // Not on the server yet: dim the clip and show real upload progress along its bottom.
        val uploading = upload != null && !upload.done
        if (uploading || assetState == AssetState.Processing || upload?.failed == true || assetState == AssetState.Failed) {
            drawRect(Color.Black.copy(alpha = 0.45f), r.topLeft, r.size)
            val failed = upload?.failed == true || assetState == AssetState.Failed
            val fraction = if (uploading) upload!!.fraction else 1f
            drawRect(if (failed) Palette.danger else Palette.accent, Offset(r.left, r.bottom - 3.dp.toPx()), Size(r.width * fraction, 3.dp.toPx()))
            val label = when {
                failed -> "!"
                uploading -> "${(upload!!.fraction * 100).roundToInt()}%"
                else -> "…"
            }
            if (r.width > 30.dp.toPx()) drawLabel(measurer, label, Offset(r.left + 6.dp.toPx(), r.top + 4.dp.toPx()), TextStyle(fontSize = 11.sp, color = Color.White, fontFeatureSettings = "tnum"))
        }
        if (c.speed != 1.0 && r.width > 40.dp.toPx()) {
            drawLabel(measurer, formatSpeed(c.speed), Offset(r.right - 34.dp.toPx(), r.bottom - 18.dp.toPx()), TextStyle(fontSize = 10.sp, color = Color.White))
        }
        if (c.muted && r.width > 24.dp.toPx()) {
            drawLabel(measurer, "×", Offset(r.left + 6.dp.toPx(), r.bottom - 18.dp.toPx()), TextStyle(fontSize = 12.sp, color = Palette.warning))
        }
    }
    drawRoundRect(if (selected) Color.White else Palette.border, r.topLeft, r.size, CornerRadius(radius), style = Stroke(if (selected) 2.dp.toPx() else 1.dp.toPx()))
}

private fun DrawScope.drawHandles(x0: Float, x1: Float, top: Float, h: Float, hw: Float, radius: Float) {
    for ((x, left) in listOf(x0 to true, x1 to false)) {
        val rx = if (left) x - hw * 0.6f else x - hw * 0.4f
        drawRoundRect(Color.White, Offset(rx, top), Size(hw, h), CornerRadius(radius / 2))
        drawLine(Palette.background, Offset(rx + hw / 2, top + h * 0.35f), Offset(rx + hw / 2, top + h * 0.65f), strokeWidth = 2.dp.toPx())
    }
}

private fun DrawScope.drawSmallHandle(x: Float, top: Float, h: Float, hw: Float) {
    drawRoundRect(Color.White, Offset(x - hw * 0.4f, top), Size(hw * 0.8f, h), CornerRadius(4.dp.toPx()))
}

private fun DrawScope.drawDurationTag(x: Float, top: Float, us: Long, speed: Double, measurer: androidx.compose.ui.text.TextMeasurer) {
    val text = formatTime(us) + if (speed != 1.0) " · ${formatSpeed(speed)}" else ""
    val layout = measurer.measure(text, TextStyle(fontSize = 10.sp, color = Palette.onAccent, fontFeatureSettings = "tnum"))
    val pad = 4.dp.toPx()
    val tl = Offset(x + 2.dp.toPx(), top + 3.dp.toPx())
    drawRoundRect(Palette.accent, tl, Size(layout.size.width + pad * 2, layout.size.height.toFloat()), CornerRadius(4.dp.toPx()))
    drawText(layout, topLeft = tl + Offset(pad, 0f))
}

private fun DrawScope.drawTransitionDot(center: Offset, kind: TransitionKind?, size: Float) {
    val s = size * 0.55f
    val path = Path().apply {
        moveTo(center.x, center.y - s); lineTo(center.x + s, center.y); lineTo(center.x, center.y + s); lineTo(center.x - s, center.y); close()
    }
    drawPath(path, if (kind != null) Palette.accent else Palette.background)
    drawPath(path, if (kind != null) Palette.accent else Palette.textSecondary, style = Stroke(1.5.dp.toPx()))
}

private fun DrawScope.drawLaneItem(r: Rect, color: Color, label: String, selected: Boolean, radius: Float, measurer: androidx.compose.ui.text.TextMeasurer) {
    drawRoundRect(color.copy(alpha = if (selected) 0.5f else 0.28f), r.topLeft, r.size, CornerRadius(radius))
    if (selected) drawRoundRect(Color.White, r.topLeft, r.size, CornerRadius(radius), style = Stroke(2.dp.toPx()))
    if (r.width > 24.dp.toPx()) clipRect(r.left, r.top, r.right, r.bottom) {
        val layout = measurer.measure(label, TextStyle(fontSize = 11.sp, color = Palette.text), maxLines = 1, overflow = TextOverflow.Ellipsis,
            constraints = androidx.compose.ui.unit.Constraints(maxWidth = max(1, (r.width - 12.dp.toPx()).toInt())))
        drawText(layout, topLeft = Offset(r.left + 6.dp.toPx(), r.top + (r.height - layout.size.height) / 2))
    }
}


/** Measures without a width limit, so a label near the edge is clipped by the canvas instead of failing. */
private fun DrawScope.drawLabel(measurer: androidx.compose.ui.text.TextMeasurer, text: String, topLeft: Offset, style: TextStyle) {
    drawText(measurer.measure(text, style, maxLines = 1, softWrap = false), topLeft = topLeft)
}
