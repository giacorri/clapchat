package app.clapchat.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.platform.testTag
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
    fun addMusic()
}

private sealed interface Hit {
    data class ClipBody(val clip: Clip, val index: Int) : Hit
    data class ClipHandle(val clip: Clip, val left: Boolean) : Hit
    data class TransitionDot(val clip: Clip) : Hit
    data class TextBody(val id: String) : Hit
    data class TextHandle(val id: String) : Hit
    data object Music : Hit
    data object AddMusic : Hit
    data object Empty : Hit
}

/** The secondary lanes, shown only when they hold something; "add music" stands in for an empty music lane. */
private enum class Lane { Overlay, Text, Caption, Music, AddMusic }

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
    addMusicLabel: String,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer()

    val laneMain = with(density) { 60.dp.toPx() }
    // A secondary lane is drawn 34 dp tall but owns a 48 dp band, the minimum touch target.
    val laneSmall = with(density) { 34.dp.toPx() }
    val lanePitch = with(density) { 48.dp.toPx() }
    val gap = with(density) { 6.dp.toPx() }
    val ruler = with(density) { 22.dp.toPx() }
    val handleW = with(density) { 14.dp.toPx() }
    /** Half of a 48 dp touch target. */
    val touch = with(density) { 24.dp.toPx() }
    val dotSize = with(density) { 20.dp.toPx() }
    val snapPx = with(density) { 10.dp.toPx() }
    val radius = with(density) { 8.dp.toPx() }
    val square = with(density) { 56.dp.toPx() }
    val addMusicLeft = with(density) { 12.dp.toPx() }
    val musicIcon = rememberVectorPainter(Icons.Music)
    val transitionIcon = rememberVectorPainter(Icons.Transition)
    val addMusicLayout = remember(addMusicLabel) { measurer.measure(addMusicLabel, TextStyle(fontSize = 12.sp, color = Palette.textSecondary), maxLines = 1) }
    val addMusicWidth = addMusicLayout.size.width + with(density) { 44.dp.toPx() }

    val lanes = buildList {
        if (TimelineOps.overlays(project).isNotEmpty()) add(Lane.Overlay)
        if (TimelineOps.textItems(project).isNotEmpty()) add(Lane.Text)
        if (TimelineOps.captions(project).isNotEmpty()) add(Lane.Caption)
        add(if (TimelineOps.music(project) != null) Lane.Music else Lane.AddMusic)
    }
    val lanesTop = ruler + laneMain + gap
    fun laneTop(lane: Lane) = lanesTop + lanes.indexOf(lane) * lanePitch
    val totalHeight = lanesTop + lanes.size * lanePitch
    val animatedHeight by animateFloatAsState(totalHeight, Motion.snappy(), label = "timelineHeight")
    val laneList by rememberUpdatedState(lanes)

    /** Zoom: pixels per second of timeline. */
    var pxPerSec by remember { mutableFloatStateOf(with(density) { 72.dp.toPx() }) }
    // A state, not a plain value: the gesture handler below is created once and must see every zoom.
    val pxPerUs by remember { derivedStateOf { pxPerSec / 1_000_000f } }

    var reorder by remember { mutableStateOf<Reorder?>(null) }
    val slotX = remember { mutableStateMapOf<String, Animatable<Float, AnimationVector1D>>() }

    val state by rememberUpdatedState(project)
    val playhead by rememberUpdatedState(playheadUs)
    val selected by rememberUpdatedState(selectedId)
    val fling = remember { Animatable(0f) }
    // The platform's own fling curve, so the timeline glides like any native list.
    val flingDecay = rememberSplineBasedDecay<Float>()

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

    /**
     * Where the transition mark between clip [i] and the next is drawn: on the cut, or pushed off it when a
     * clip beside it is selected, so the trim handle and the mark each keep a whole 48 dp target.
     */
    fun dotX(boundaryX: Float, leftSelected: Boolean, rightSelected: Boolean) = when {
        leftSelected -> boundaryX + touch + handleW * 0.3f
        rightSelected -> boundaryX - touch - handleW * 0.3f
        else -> boundaryX
    }

    fun hitTest(pos: Offset, width: Float): Hit {
        val p = state
        val list = TimelineOps.clips(p)
        if (pos.y < ruler + laneMain + gap / 2) {
            if (pos.y < ruler / 2) return Hit.Empty
            // 1. trim handles of the selected clip, 48 dp each, the nearer edge when the clip is narrow
            var t = 0L
            list.forEach { c ->
                val x0 = xOf(t, width); val x1 = xOf(t + c.durationUs, width)
                if (c.id == selected) {
                    val nearLeft = abs(pos.x - x0) <= abs(pos.x - x1)
                    if (nearLeft && pos.x in (x0 - touch / 3)..(x0 + touch * 5 / 3)) return Hit.ClipHandle(c, true)
                    if (!nearLeft && pos.x in (x1 - touch * 5 / 3)..(x1 + touch / 3)) return Hit.ClipHandle(c, false)
                }
                t += c.durationUs
            }
            // 2. transition marks, drawn over the clips and touched before them
            t = 0L
            list.forEachIndexed { i, c ->
                t += c.durationUs
                if (i < list.lastIndex) {
                    val cx = dotX(xOf(t, width), c.id == selected, list[i + 1].id == selected)
                    if (abs(pos.x - cx) < touch && abs(pos.y - (ruler + laneMain / 2)) < touch) return Hit.TransitionDot(c)
                }
            }
            // 3. clip bodies
            t = 0L
            list.forEachIndexed { i, c ->
                val x0 = xOf(t, width); val x1 = xOf(t + c.durationUs, width)
                if (pos.x in x0..x1) return Hit.ClipBody(c, i)
                t += c.durationUs
            }
            return Hit.Empty
        }
        val lane = laneList.getOrNull(((pos.y - lanesTop) / lanePitch).toInt().coerceAtLeast(0)) ?: return Hit.Empty
        fun lengthItems(items: List<Triple<String, Long, Long>>): Hit {
            items.reversed().forEach { (id, start, length) ->
                val x0 = xOf(start, width); val x1 = xOf(start + length, width)
                if (id == selected && abs(pos.x - x1) < touch) return Hit.TextHandle(id)
                if (pos.x in x0..x1) return Hit.TextBody(id)
            }
            return Hit.Empty
        }
        return when (lane) {
            Lane.Overlay -> lengthItems(TimelineOps.overlays(p).map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Text -> lengthItems(TimelineOps.textItems(p).map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Caption -> lengthItems(TimelineOps.captions(p).map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Music -> TimelineOps.music(p)?.let { m -> if (pos.x in xOf(m.startUs, width)..xOf(m.startUs + m.durationUs, width)) Hit.Music else null } ?: Hit.Empty
            Lane.AddMusic -> if (pos.x in (addMusicLeft - touch / 3)..(addMusicLeft + addMusicWidth + touch / 3)) Hit.AddMusic else Hit.Empty
        }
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

    Box(modifier.fillMaxWidth().height(with(density) { animatedHeight.toDp() })) {
        Canvas(
            Modifier.fillMaxWidth().height(with(density) { animatedHeight.toDp() }).testTag(TestTags.TIMELINE)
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
                                        is Hit.AddMusic -> actions.addMusic()
                                        else -> actions.select(null)
                                    }
                                    1 -> {
                                        // The lift counts as a sample: a finger held still before lifting must not fling.
                                        tracker.addPosition(change.uptimeMillis, change.position)
                                        val v = tracker.calculateVelocity().x
                                        actions.scrubEnd()
                                        if (abs(v) > 50f) scope.launch {
                                            fling.snapTo(0f)
                                            val base = playhead
                                            fling.animateDecay(-v, flingDecay) {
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
                    t += c.durationUs
                }
                // Handles on the selected clip.
                clips.firstOrNull { it.id == selectedId }?.let { c ->
                    val s = TimelineOps.clipStartUs(project, c.id) ?: 0
                    drawHandles(xOf(s, w), xOf(s + c.durationUs, w), mainTop, laneMain, handleW, radius)
                    drawDurationTag(xOf(s, w) + handleW, mainTop, c.durationUs, c.speed, measurer)
                }
                // Transition marks last, so no clip covers half of one.
                t = 0L
                clips.forEachIndexed { i, c ->
                    t += c.durationUs
                    if (i < clips.lastIndex) {
                        val cx = dotX(xOf(t, w), c.id == selectedId, clips[i + 1].id == selectedId)
                        if (cx > -dotSize && cx < w + dotSize) drawTransitionDot(Offset(cx, mainTop + laneMain / 2), c.transitionOut?.kind, dotSize, transitionIcon)
                    }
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

            val inset = (lanePitch - laneSmall) / 2
            lanes.forEach { lane ->
                val top = laneTop(lane) + inset
                when (lane) {
                    Lane.Overlay -> TimelineOps.overlays(project).forEach { o ->
                        val x0 = xOf(o.startUs, w); val x1 = xOf(o.startUs + o.durationUs, w)
                        val name = TimelineOps.asset(project, o.assetId)?.name ?: "Overlay"
                        drawLaneItem(Rect(x0, top, x1, top + laneSmall), Palette.overlayLane, name, o.id == selectedId, radius, measurer)
                        if (o.id == selectedId) drawSmallHandle(x1, top, laneSmall, handleW)
                    }
                    Lane.Text, Lane.Caption -> {
                        val items = if (lane == Lane.Text) TimelineOps.textItems(project) else TimelineOps.captions(project)
                        val color = if (lane == Lane.Caption) Palette.captionLane else Palette.textLane
                        items.forEach { tx ->
                            val x0 = xOf(tx.startUs, w); val x1 = xOf(tx.startUs + tx.durationUs, w)
                            drawLaneItem(Rect(x0, top, x1, top + laneSmall), color, tx.text, tx.id == selectedId, radius, measurer)
                            if (tx.id == selectedId) drawSmallHandle(x1, top, laneSmall, handleW)
                        }
                    }
                    Lane.Music -> TimelineOps.music(project)?.let { m ->
                        val name = TimelineOps.asset(project, m.assetId)?.name ?: "Music"
                        val label = if (m.muted) "$name · muted" else "$name · ${(m.volume * 100).roundToInt()}%"
                        drawLaneItem(Rect(xOf(m.startUs, w), top, xOf(m.startUs + m.durationUs, w), top + laneSmall), Palette.musicLane, label, m.id == selectedId, radius, measurer)
                    }
                    Lane.AddMusic -> {
                        // Stays put while the timeline scrolls: it is a button, not a place in time.
                        val r = Rect(addMusicLeft, top, addMusicLeft + addMusicWidth, top + laneSmall)
                        drawRoundRect(Palette.surfaceRaised, r.topLeft, r.size, CornerRadius(laneSmall / 2))
                        val icon = 16.dp.toPx()
                        translate(r.left + 12.dp.toPx(), r.top + (laneSmall - icon) / 2) {
                            with(musicIcon) { draw(Size(icon, icon), colorFilter = ColorFilter.tint(Palette.textSecondary)) }
                        }
                        drawText(addMusicLayout, topLeft = Offset(r.left + 34.dp.toPx(), r.top + (laneSmall - addMusicLayout.size.height) / 2))
                    }
                }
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
        val rx = if (left) x else x - hw
        drawRoundRect(Color.White, Offset(rx, top), Size(hw, h), CornerRadius(radius / 2))
        drawLine(Palette.background, Offset(rx + hw / 2, top + h * 0.35f), Offset(rx + hw / 2, top + h * 0.65f), strokeWidth = 2.dp.toPx())
    }
}

private fun DrawScope.drawSmallHandle(x: Float, top: Float, h: Float, hw: Float) {
    drawRoundRect(Color.White, Offset(x - hw * 0.8f, top), Size(hw * 0.8f, h), CornerRadius(4.dp.toPx()))
}

private fun DrawScope.drawDurationTag(x: Float, top: Float, us: Long, speed: Double, measurer: androidx.compose.ui.text.TextMeasurer) {
    val text = formatTime(us) + if (speed != 1.0) " · ${formatSpeed(speed)}" else ""
    val layout = measurer.measure(text, TextStyle(fontSize = 10.sp, color = Palette.onAccent, fontFeatureSettings = "tnum"))
    val pad = 4.dp.toPx()
    val tl = Offset(x + 2.dp.toPx(), top + 3.dp.toPx())
    drawRoundRect(Palette.accent, tl, Size(layout.size.width + pad * 2, layout.size.height.toFloat()), CornerRadius(4.dp.toPx()))
    drawText(layout, topLeft = tl + Offset(pad, 0f))
}

/** A small white square on the cut with the Transition icon inside; filled with the accent when the cut has a transition. */
private fun DrawScope.drawTransitionDot(center: Offset, kind: TransitionKind?, size: Float, icon: androidx.compose.ui.graphics.painter.Painter) {
    val on = kind != null && kind != TransitionKind.Cut
    val half = size / 2
    drawRoundRect(Color.Black.copy(alpha = 0.35f), Offset(center.x - half, center.y - half + 1.dp.toPx()), Size(size, size), CornerRadius(5.dp.toPx()))
    drawRoundRect(if (on) Palette.accent else Color.White, Offset(center.x - half, center.y - half), Size(size, size), CornerRadius(5.dp.toPx()))
    val i = size * 0.7f
    translate(center.x - i / 2, center.y - i / 2) {
        with(icon) { draw(Size(i, i), colorFilter = ColorFilter.tint(Palette.background)) }
    }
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
