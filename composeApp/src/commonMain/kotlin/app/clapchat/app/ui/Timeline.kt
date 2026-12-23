package app.clapchat.app.ui

import app.clapchat.app.Still
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.VideoFxLook

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import kotlin.math.ceil
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.Paint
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.RoundRect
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
import androidx.compose.ui.unit.IntRect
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
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import app.clapchat.shared.api.Waveform
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Retimed
import kotlin.math.roundToInt

/** Images for clips: a filmstrip from the server, or a single thumbnail. */
@Stable
class ClipImages {
    val filmstrips = mutableStateMapOf<String, ImageBitmap>()
    val thumbnails = mutableStateMapOf<String, ImageBitmap>()
    /** Each file's sound level, [app.clapchat.shared.api.Waveform.PER_SECOND] bytes a second, by asset id. */
    val waveforms = mutableStateMapOf<String, ByteArray>()

    /** The picture of [asset] nearest to [sourceUs] among those the timeline already shows. */
    fun still(asset: AssetRef, sourceUs: Long): Still? {
        val strip = filmstrips[asset.id].takeIf { asset.kind == MediaKind.Video && asset.durationUs > 0 }
            ?: return thumbnails[asset.id]?.let { Still(it, IntRect(0, 0, it.width, it.height)) }
        val w = strip.width / Limits.FILMSTRIP_FRAMES
        return Still(strip, IntRect(IntOffset(stripFrame(asset, sourceUs) * w, 0), IntSize(w, strip.height)))
    }
}

private fun stripFrame(asset: AssetRef, sourceUs: Long) =
    (sourceUs * Limits.FILMSTRIP_FRAMES / asset.durationUs).toInt().coerceIn(0, Limits.FILMSTRIP_FRAMES - 1)

/** A voice-over take being recorded: where it started and its levels so far, one per 1/[app.clapchat.shared.api.Waveform.PER_SECOND] s. */
class LiveTake(val startUs: Long, val levels: List<Float>)

interface TimelineActions {
    fun scrub(us: Long)
    fun scrubStart()
    fun scrubEnd()
    fun select(id: String?)
    fun trim(clipId: String, sourceInUs: Long, sourceOutUs: Long)
    fun moveText(textId: String, startUs: Long, durationUs: Long)
    /** Moves an overlay in time, or (with the end handle) changes its length. */
    fun moveOverlay(overlayId: String, startUs: Long, durationUs: Long)
    /** Moves a sound (voice-over, sound taken out of a clip) in time, or (with the end handle) changes its length. */
    fun moveSound(soundId: String, startUs: Long, durationUs: Long)
    /** Moves a sticker or a video effect in time, or (with the end handle) changes its length. */
    fun moveLayer(itemId: String, startUs: Long, durationUs: Long) {}
    /**
     * The finger lifted off a dragged sound: onto row [row] (the number of rows opens a new one at the bottom), or
     * with null where it is, where a sound it now overlaps sends it to a row with room.
     */
    fun dropSound(soundId: String, row: Int?) {}
    fun gestureEnd()
    fun move(from: Int, to: Int)
    fun transitionTap(clipId: String)
    fun addMusic()
    /** A tap on a keyframe diamond: the playhead goes to it. */
    fun keyframeTap(us: Long)
    /** A long press on a diamond: the playhead goes to it and its panel opens. */
    fun keyframeHold(us: Long)
}

private sealed interface Hit {
    data class ClipBody(val clip: Clip, val index: Int) : Hit
    data class ClipHandle(val clip: Clip, val left: Boolean) : Hit
    data class TransitionDot(val clip: Clip) : Hit
    data class Diamond(val us: Long) : Hit
    data class TextBody(val id: String) : Hit
    data class TextHandle(val id: String) : Hit
    data object Music : Hit
    data object AddMusic : Hit
    data object Empty : Hit
}

/** A keyframe diamond of the selected item where it is drawn, the timeline time it shows, and whether the playhead is on it. */
private data class DiamondMark(val x: Float, val y: Float, val us: Long, val on: Boolean)

/** The transition marks' icons: each kind drawn as what it does, the generic mark on a plain cut. */
private class TransitionIcons(val generic: Painter, val crossfade: Painter, val slide: Painter, val zoom: Painter) {
    fun of(kind: TransitionKind?): Painter = when (kind) {
        TransitionKind.Crossfade -> crossfade
        TransitionKind.Slide -> slide
        TransitionKind.Zoom -> zoom
        TransitionKind.Cut, null -> generic
    }
}

/**
 * The secondary lanes, shown only when they hold something; "add music" stands in for an empty music lane. Sounds
 * take as many rows as they need to never overlap ([TimelineOps.soundRows]), one more while a take that fits none is recorded;
 * overlays do the same ([TimelineOps.overlayRows]).
 */
private sealed interface Lane {
    data object Effect : Lane
    data class Overlay(val row: Int) : Lane
    data object Text : Lane
    data object Caption : Lane
    data object Sticker : Lane
    data class Sound(val row: Int) : Lane
    data object Music : Lane
    data object AddMusic : Lane
}

/** What a dragged lane item is, so its move goes to the right edit. */
private enum class LaneKind { Text, Overlay, Sound, Layer }

/** A sound being dragged: it follows the finger up and down; [row] is where it lands when the finger lifts. */
private data class SoundDrag(val id: String, val top: Float, val fromRow: Int, val row: Int)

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
    /** An agent's edits being replayed: drawn instead of [project] while it runs (docs/AGENT-VISUALS.md §3). */
    replay: AgentReplayState? = null,
    /** A voice-over take being recorded: it grows on a row of its own up to the playhead. */
    liveTake: LiveTake? = null,
    /** A server tool at work on one clip or overlay: its real progress runs along that item's bottom. */
    working: app.clapchat.app.ToolUi? = null,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    // Ruler times and every lane's label are measured each frame: a cache for all of them keeps that a lookup.
    val measurer = rememberTextMeasurer(cacheSize = 48)
    val waves = remember { WavePaths() }
    val soundLabels = remember(measurer) { SoundLabels(measurer) }
    val liveWave = remember { LiveWave() }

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
    val soundIcons = SoundIcons(musicIcon, rememberVectorPainter(Icons.VoiceOver), rememberVectorPainter(Icons.ExtractAudio), rememberVectorPainter(Icons.SoundEffect),
        rememberVectorPainter(Icons.Mute))
    val transitionIcons = TransitionIcons(
        rememberVectorPainter(Icons.Transition), rememberVectorPainter(Icons.Crossfade), rememberVectorPainter(Icons.Slide), rememberVectorPainter(Icons.Zoom),
    )
    val diamondHalf = with(density) { 6.dp.toPx() }
    val fxIcons = VideoFx.entries.associateWith { rememberVectorPainter(fxIcon(it)) }
    val addMusicLayout = remember(addMusicLabel) { measurer.measure(addMusicLabel, TextStyle(fontSize = 12.sp, color = Palette.textSecondary), maxLines = 1) }
    val addMusicWidth = addMusicLayout.size.width + with(density) { 44.dp.toPx() }

    val replayBefore = replay?.before
    val replayPlan = replay?.plan
    // During a replay a lane stays while either side has it, so one that appears opens before its items arrive.
    // A take being recorded grows in the row it will land in, so no lane comes and goes when it stops.
    val liveRow = liveTake?.let { t ->
        val end = max(t.startUs + 1, playheadUs)
        val rows = TimelineOps.soundRows(project)
        rows.indexOfFirst { row -> row.none { it.startUs < end && t.startUs < it.startUs + it.durationUs } }.let { if (it < 0) rows.size else it }
    }
    val lanes = lanesOf(listOfNotNull(project, replayPlan?.let { replayBefore }), liveRow)
    val lanesTop = ruler + laneMain + gap
    fun laneTop(lane: Lane) = lanesTop + lanes.indexOf(lane) * lanePitch
    // A selected sound opens an empty slot under the rows, where dropping it starts a row of its own. It opens on
    // selection, never mid-drag, so the timeline does not move under the finger.
    val newRowSlot = replayPlan == null && selectedId != null && TimelineOps.sounds(project).any { it.id == selectedId }
    val totalHeight = lanesTop + (lanes.size + if (newRowSlot) 1 else 0) * lanePitch
    val animatedHeight by animateFloatAsState(totalHeight, Motion.snappy(), label = "timelineHeight")
    // Touches always land on the project itself: a replay is skipped before the hit test.
    val laneList by rememberUpdatedState(lanesOf(listOf(project), liveRow))
    val soundRows = TimelineOps.soundRows(project)
    val overlayRows = TimelineOps.overlayRows(project)
    val rowsNow by rememberUpdatedState(soundRows)

    // A sound that arrives (a take just recorded, a clip's sound taken out) grows in from its start; one that
    // changes row glides there. Sounds already in the project when the timeline opens are simply there.
    // Bumped when a dragged sound is dropped, so it glides from the finger to its row even when the row stays the same.
    var dropped by remember { mutableStateOf(0) }
    val soundY = remember { mutableStateMapOf<String, Animatable<Float, AnimationVector1D>>() }
    val soundIn = remember { mutableStateMapOf<String, Animatable<Float, AnimationVector1D>>() }
    val seenSounds = remember { TimelineOps.sounds(project).map { it.id }.toMutableSet() }
    val rowOf = soundRows.flatMapIndexed { i, r -> r.map { it.id to i } }.toMap()
    LaunchedEffect(rowOf, lanes, dropped) {
        rowOf.forEach { (id, row) ->
            val target = laneTop(Lane.Sound(row))
            val y = soundY.getOrPut(id) { Animatable(target) }
            if (y.targetValue != target || y.value != target) launch { y.animateTo(target, Motion.snappy()) }
            if (seenSounds.add(id)) {
                val grow = Animatable(0f).also { soundIn[id] = it }
                launch { grow.animateTo(1f, tween(Motion.LONG * 2, easing = FastOutSlowInEasing)); soundIn.remove(id) }
            }
        }
        soundY.keys.retainAll(rowOf.keys)
    }

    val minZoomPx = with(density) { MIN_ZOOM_DP.dp.toPx() }
    /** Zoom: pixels per second of timeline. */
    var pxPerSec by remember { mutableFloatStateOf(with(density) { 72.dp.toPx() }) }
    // A state, not a plain value: the gesture handler below is created once and must see every zoom.
    val pxPerUs by remember { derivedStateOf { pxPerSec / 1_000_000f } }

    var reorder by remember { mutableStateOf<Reorder?>(null) }
    var soundDrag by remember { mutableStateOf<SoundDrag?>(null) }
    val slotX = remember { mutableStateMapOf<String, Animatable<Float, AnimationVector1D>>() }

    val state by rememberUpdatedState(project)
    val playhead by rememberUpdatedState(playheadUs)
    val selected by rememberUpdatedState(selectedId)
    val fling = remember { Animatable(0f) }
    // The platform's own fling curve, so the timeline glides like any native list.
    val flingDecay = rememberSplineBasedDecay<Float>()
    val glide = remember { Glide() }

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

    /**
     * The diamonds of the selected item: on the bottom of its tile on the main track, or across the middle of
     * its lane. They stay inside its trim handles, where a finger can reach each one.
     */
    fun diamonds(p: Project, width: Float): List<DiamondMark> {
        val target = keyframeTarget(p, selected, playhead) ?: return emptyList()
        val times = TimelineOps.keyframeTimes(target.keyframes)
        if (times.isEmpty()) return emptyList()
        val x0 = xOf(target.startUs, width); val x1 = xOf(target.startUs + target.lengthUs, width)
        val onMain = TimelineOps.clips(p).any { it.id == target.itemId }
        val (y, lo, hi) = if (onMain) {
            Triple(ruler + laneMain - diamondHalf - 5 * density.density, x0 + handleW + diamondHalf + 2 * density.density, x1 - handleW - diamondHalf - 2 * density.density)
        } else {
            val item = TimelineOps.item(p, target.itemId)
            val lane = when {
                item is app.clapchat.shared.model.OverlayItem -> Lane.Overlay(TimelineOps.overlayRows(p).indexOfFirst { row -> row.any { it.id == item.id } })
                item is app.clapchat.shared.model.StickerItem -> Lane.Sticker
                TimelineOps.captions(p).any { it.id == target.itemId } -> Lane.Caption
                else -> Lane.Text
            }
            val top = laneTop(lane) + (lanePitch - laneSmall) / 2
            Triple(top + laneSmall / 2, x0 + diamondHalf + 3 * density.density, x1 - handleW * 0.8f - diamondHalf - 2 * density.density)
        }
        val current = target.current
        return times.map { at ->
            val x = xOf(target.startUs + at, width)
            DiamondMark(if (hi > lo) x.coerceIn(lo, hi) else (x0 + x1) / 2, y, target.timelineUs(at), at == current)
        }
    }

    /** The sound row under [y]: below the last row is a new row, above the first is the first. */
    fun soundRowAt(y: Float): Int {
        val rows = rowsNow.size
        val idx = ((y - lanesTop) / lanePitch).toInt()
        val soundLanes = laneList.withIndex().filter { it.value is Lane.Sound }
        if (soundLanes.isEmpty()) return 0
        return when {
            y < lanesTop || idx < soundLanes.first().index -> 0
            idx > soundLanes.last().index -> rows
            else -> (laneList[idx] as? Lane.Sound)?.row ?: rows
        }
    }

    /** A sound's start pulled onto a clip edge, the playhead or another sound's edge when its start or end comes near. */
    fun snapSound(id: String, start: Long, length: Long): Long? {
        val p = state
        val edges = TimelineOps.edgesUs(p) + playhead + TimelineOps.sounds(p).filter { it.id != id }.flatMap { listOf(it.startUs, it.startUs + it.durationUs) }
        val best = edges.flatMap { e -> listOf(e - start, e - (start + length)) }.minByOrNull { abs(it) } ?: return null
        return if (abs(best * pxPerUs) < snapPx) max(0, start + best) else null
    }

    fun hitTest(pos: Offset, width: Float): Hit {
        val p = state
        // 0. the selected item's diamonds, over its handles and its body
        diamonds(p, width).filter { abs(it.y - pos.y) < touch * 0.75f && abs(it.x - pos.x) < touch }.minByOrNull { abs(it.x - pos.x) }?.let { return Hit.Diamond(it.us) }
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
                // A short item (a pop is a few pixels wide) keeps most of itself for moving: the end handle reaches in
                // only a third of the way, and the body is at least a finger wide.
                if (id == selected && pos.x in (x1 - min(touch, (x1 - x0) / 3))..(x1 + touch)) return Hit.TextHandle(id)
                val grow = max(0f, touch - (x1 - x0)) / 2
                if (pos.x in (x0 - grow)..(x1 + grow)) return Hit.TextBody(id)
            }
            return Hit.Empty
        }
        return when (lane) {
            is Lane.Overlay -> lengthItems(TimelineOps.overlayRows(p).getOrNull(lane.row).orEmpty().map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Text -> lengthItems(TimelineOps.textItems(p).map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Caption -> lengthItems(TimelineOps.captions(p).map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Sticker -> lengthItems(TimelineOps.stickers(p).map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Effect -> lengthItems(TimelineOps.fxItems(p).map { Triple(it.id, it.startUs, it.durationUs) })
            is Lane.Sound -> lengthItems(rowsNow.getOrNull(lane.row).orEmpty().map { Triple(it.id, it.startUs, it.durationUs) })
            Lane.Music -> TimelineOps.music(p)?.let { m -> if (pos.x in xOf(m.startUs, width)..xOf(m.startUs + m.durationUs, width)) Hit.Music else null } ?: Hit.Empty
            Lane.AddMusic -> if (pos.x in (addMusicLeft - touch / 3)..(addMusicLeft + addMusicWidth + touch / 3)) Hit.AddMusic else Hit.Empty
        }
    }

    /** Stays put while the timeline scrolls: it is a button, not a place in time. */
    fun DrawScope.drawAddMusic(top: Float) {
        val r = Rect(addMusicLeft, top, addMusicLeft + addMusicWidth, top + laneSmall)
        drawRoundRect(Palette.surfaceRaised, r.topLeft, r.size, CornerRadius(laneSmall / 2))
        val icon = 16.dp.toPx()
        translate(r.left + 12.dp.toPx(), r.top + (laneSmall - icon) / 2) {
            with(musicIcon) { draw(Size(icon, icon), colorFilter = ColorFilter.tint(Palette.textSecondary)) }
        }
        drawText(addMusicLayout, topLeft = Offset(r.left + 34.dp.toPx(), r.top + (laneSmall - addMusicLayout.size.height) / 2))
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
                .semantics { this[TimelineShows] = if (replayPlan != null) emptyList() else clips.map { it.id } }
                .pointerInput(Unit) {
                    val slop = viewConfiguration.touchSlop
                    val longPress = viewConfiguration.longPressTimeoutMillis
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        replay?.skip()
                        // The speed the timeline still has under the finger, in dp a second along the video.
                        val moving = if (fling.isRunning) fling.velocity / this@pointerInput.density else 0f
                        scope.launch { fling.stop() }
                        val width = size.width.toFloat()
                        val hit = hitTest(down.position, width)
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        var moved = Offset.Zero
                        var mode = 0 // 0 undecided, 1 scrub, 2 trim, 3 reorder, 4 pinch, 5 move text, 6 diamond held
                        val startPlayhead = playhead
                        var snapped = false
                        var lastSpan = 0f
                        // Text layers, captions, overlays and sounds move the same way: start and length.
                        val laneAtStart = (hit as? Hit.TextBody ?: hit as? Hit.TextHandle)?.let { h ->
                            val id = if (h is Hit.TextBody) h.id else (h as Hit.TextHandle).id
                            TimelineOps.allTexts(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to LaneKind.Text }
                                ?: TimelineOps.overlays(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to LaneKind.Overlay }
                                ?: TimelineOps.sounds(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to LaneKind.Sound }
                                ?: TimelineOps.stickers(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to LaneKind.Layer }
                                ?: TimelineOps.fxItems(state).firstOrNull { it.id == id }?.let { Triple(it.id, it.startUs, it.durationUs) to LaneKind.Layer }
                        }
                        if (hit is Hit.ClipHandle || (hit is Hit.TextHandle) || (hit is Hit.TextBody && hit.id == selected)) {
                            mode = if (hit is Hit.ClipHandle) 2 else 5
                            down.consume()
                        }
                        val clipAtStart = (hit as? Hit.ClipHandle)?.clip
                        while (true) {
                            val event = if (mode == 0 && (hit is Hit.ClipBody || hit is Hit.Diamond)) {
                                val remaining = longPress - (currentEvent.changes.first().uptimeMillis - down.uptimeMillis)
                                withTimeoutOrNull(max(1L, remaining)) { awaitPointerEvent() } ?: run {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    if (hit is Hit.Diamond) {
                                        mode = 6
                                        actions.keyframeHold(hit.us)
                                        return@run null
                                    }
                                    mode = 3
                                    val i = (hit as Hit.ClipBody).index
                                    TimelineOps.clips(state).forEachIndexed { idx, c -> slotX[c.id] = Animatable(idx.toFloat()) }
                                    reorder = Reorder(i, hit.clip.id, down.position.x, down.position.x, i)
                                    actions.select(hit.clip.id)
                                    null
                                } ?: continue
                            } else awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size >= 2 && mode in listOf(0, 1)) {
                                if (mode == 1) actions.scrubEnd()
                                mode = 4
                                lastSpan = abs(pressed[0].position.x - pressed[1].position.x)
                            }
                            if (mode == 4) {
                                if (pressed.size < 2) break
                                val span = abs(pressed[0].position.x - pressed[1].position.x)
                                if (lastSpan > 0 && span > 0) pxPerSec = (pxPerSec * span / lastSpan).coerceIn(minZoomPx, with(density) { 600.dp.toPx() })
                                lastSpan = span
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                when (mode) {
                                    // A touch on a gliding timeline only stops it.
                                    0 -> if (moving != 0f) Unit else when (hit) {
                                        is Hit.ClipBody -> actions.select(if (selected == hit.clip.id) null else hit.clip.id)
                                        is Hit.TransitionDot -> actions.transitionTap(hit.clip.id)
                                        is Hit.Diamond -> actions.keyframeTap(hit.us)
                                        is Hit.TextBody -> actions.select(hit.id)
                                        is Hit.Music -> actions.select(TimelineOps.music(state)?.id)
                                        is Hit.AddMusic -> actions.addMusic()
                                        else -> actions.select(null)
                                    }
                                    1 -> {
                                        // The lift counts as a sample: a finger held still before lifting must not fling.
                                        tracker.addPosition(change.uptimeMillis, change.position)
                                        val v = tracker.calculateVelocity().x
                                        if (abs(v) > 50f) scope.launch {
                                            try {
                                                fling.snapTo(0f)
                                                val base = playhead
                                                val end = TimelineOps.totalDurationUs(state)
                                                fling.animateDecay(glide.launch(-v / this@pointerInput.density, moving) * this@pointerInput.density, flingDecay) {
                                                    val at = base + (value / pxPerUs).toLong()
                                                    scrubTo(at)
                                                    // Nothing left to glide over: the picture must not wait for the rest of the curve.
                                                    if (at <= 0 || at >= end) scope.launch { fling.stop() }
                                                }
                                            } finally {
                                                // Also when a finger stops it: the next touch starts its own scrub.
                                                actions.scrubEnd()
                                            }
                                            actions.gestureEnd()
                                        } else {
                                            actions.scrubEnd()
                                            snapToEdge(state, playhead, pxPerUs, snapPx)?.let { e ->
                                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); actions.scrub(e)
                                            }
                                        }
                                    }
                                    2 -> actions.gestureEnd()
                                    5 -> {
                                        soundDrag?.let { d ->
                                            scope.launch { soundY[d.id]?.snapTo(d.top.coerceIn(lanesTop, size.height - lanePitch)) }
                                            actions.dropSound(d.id, d.row.takeIf { it != d.fromRow })
                                            dropped++
                                        }
                                        soundDrag = null
                                        actions.gestureEnd()
                                    }
                                    6 -> Unit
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
                                6 -> change.consume()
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
                                        actions.trim(c.id, c.sourceAt(dxUs), c.sourceOutUs)
                                    } else {
                                        var endUs = TimelineOps.clipStartUs(state, c.id)!! + c.durationUs + dxUs
                                        // The right edge snaps to the playhead.
                                        val near = abs((endUs - playhead) * pxPerUs) < snapPx
                                        if (near) { endUs = playhead; if (!snapped) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                                        snapped = near
                                        val newOut = c.sourceAt(endUs - clipStart)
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
                                    val (item, kind) = laneAtStart ?: break
                                    val (id, start, length) = item
                                    val dxUs = (moved.x / pxPerUs).toLong()
                                    var (ns, nl) = if (hit is Hit.TextHandle) start to max(100_000, length + dxUs) else max(0, start + dxUs) to length
                                    if (kind == LaneKind.Sound && hit is Hit.TextBody) {
                                        // A sound moves in time and between rows; its edges catch on clip edges, the playhead and other sounds.
                                        val snap = snapSound(id, ns, nl)
                                        if (snap != null) { ns = snap; if (!snapped) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                                        snapped = snap != null
                                        val fromRow = rowsNow.indexOfFirst { r -> r.any { it.id == id } }
                                        val laneY = soundY[id]?.value ?: (lanesTop + lanePitch * fromRow)
                                        val row = soundRowAt(change.position.y)
                                        val prev = soundDrag
                                        if (prev != null && prev.row != row) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                        soundDrag = SoundDrag(id, laneY + moved.y, prev?.fromRow ?: fromRow, row)
                                    }
                                    when (kind) {
                                        LaneKind.Overlay -> actions.moveOverlay(id, ns, nl)
                                        LaneKind.Sound -> actions.moveSound(id, ns, nl)
                                        LaneKind.Text -> actions.moveText(id, ns, nl)
                                        LaneKind.Layer -> actions.moveLayer(id, ns, nl)
                                    }
                                    change.consume()
                                }
                            }
                        }
                    }
                },
        ) {
            val w = size.width
            replay?.viewport = ReplayView(playheadUs, (w / pxPerUs).toLong(), (w / (minZoomPx / 1_000_000f)).toLong())
            if (replayPlan != null && replay != null) {
                drawReplay(replayPlan, replay.time.floatValue, replay.marks, ReplayDims(ruler, laneMain, laneSmall, lanePitch, gap, radius, dotSize, addMusicLeft),
                    lanes, images, replayBefore ?: project, project, uploads, assetStates, measurer, transitionIcons) { drawAddMusic(it) }
                return@Canvas
            }
            drawRuler(w, ruler, pxPerUs, playheadUs, total, measurer)
            val mainTop = ruler
            val r = reorder
            if (r == null) {
                var t = 0L
                clips.forEachIndexed { i, c ->
                    val x0 = xOf(t, w); val x1 = xOf(t + c.durationUs, w)
                    if (x1 > -40 && x0 < w + 40) {
                        val heard = !c.muted && TimelineOps.asset(project, c.assetId)?.hasAudio == true
                        val wave = if (heard) waves.of("clip:${c.id}", c, images.waveforms[c.assetId], pxPerUs, CLIP_WAVE_DP.dp.toPx(), this, inset = 2f) else null
                        drawClip(c, Rect(x0 + 1, mainTop, x1 - 1, mainTop + laneMain), radius, images, project, uploads[c.assetId], assetStates[c.assetId], c.id == selectedId, measurer, wave, number = (i + 1).takeIf { c.id != selectedId })
                        if (working?.itemId == c.id) drawWorking(Rect(x0 + 1, mainTop, x1 - 1, mainTop + laneMain), working.progress, radius)
                    }
                    t += c.durationUs
                }
                // Each transition over the stretch it really takes: both ends fade into each other across the cut.
                t = 0L
                clips.forEachIndexed { i, c ->
                    t += c.durationUs
                    val tr = c.transitionOut
                    if (i < clips.lastIndex && tr != null && tr.kind != TransitionKind.Cut) {
                        val half = minOf(tr.durationUs / 2, c.durationUs, clips[i + 1].durationUs)
                        val zx0 = xOf(t - half, w); val zx1 = xOf(t + half, w)
                        if (zx1 > -40 && zx0 < w + 40) drawTransitionZone(zx0, xOf(t, w), zx1, mainTop, laneMain)
                    }
                }
                // Handles on the selected clip.
                clips.firstOrNull { it.id == selectedId }?.let { c ->
                    val s = TimelineOps.clipStartUs(project, c.id) ?: 0
                    drawHandles(xOf(s, w), xOf(s + c.durationUs, w), mainTop, laneMain, handleW, radius)
                    drawDurationTag(xOf(s, w) + handleW, mainTop, clips.indexOf(c) + 1, c.durationUs, c.speed, measurer)
                }
                // Transition marks last, so no clip covers half of one.
                t = 0L
                clips.forEachIndexed { i, c ->
                    t += c.durationUs
                    if (i < clips.lastIndex) {
                        val cx = dotX(xOf(t, w), c.id == selectedId, clips[i + 1].id == selectedId)
                        val kind = c.transitionOut?.kind
                        if (cx > -dotSize && cx < w + dotSize) drawTransitionDot(Offset(cx, mainTop + laneMain / 2), kind, dotSize, transitionIcons.of(kind))
                    }
                }
                // Replay off: what the agent changed keeps an accent border for a moment (§2.4), so nothing changes without a trace.
                val lit = replay?.highlight.orEmpty()
                if (lit.isNotEmpty()) {
                    val a = (1f - replay!!.highlightTime.floatValue / ReplayBudget.HIGHLIGHT_MS).coerceIn(0f, 1f)
                    t = 0L
                    clips.forEach { c ->
                        if (c.id in lit) drawRoundRect(Palette.accent.copy(alpha = a), Offset(xOf(t, w), mainTop), Size(c.durationUs * pxPerUs, laneMain), CornerRadius(radius), style = Stroke(2.dp.toPx()))
                        t += c.durationUs
                    }
                }
            } else {
                // Reorder: squares in their animated slots; the one being dragged follows the finger.
                val baseX = r.startX - r.fromIndex * (square + gap)
                clips.forEachIndexed { i, c ->
                    if (c.id == r.clipId) return@forEachIndexed
                    val slot = slotX[c.id]?.value ?: 0f
                    val x = baseX + slot * (square + gap)
                    drawClip(c, Rect(x, mainTop + (laneMain - square) / 2, x + square, mainTop + (laneMain + square) / 2), radius, images, project, null, null, false, measurer, number = i + 1)
                }
                clips.firstOrNull { it.id == r.clipId }?.let { c ->
                    val x = r.fingerX - square / 2
                    withTransform({ scale(1.08f, 1.08f, Offset(x + square / 2, mainTop + laneMain / 2)) }) {
                        drawRoundRect(Color.Black.copy(alpha = 0.4f), Offset(x + 3, mainTop + (laneMain - square) / 2 + 6), Size(square, square), CornerRadius(radius))
                        drawClip(c, Rect(x, mainTop + (laneMain - square) / 2, x + square, mainTop + (laneMain + square) / 2), radius, images, project, null, null, true, measurer, number = r.fromIndex + 1)
                    }
                }
            }

            val inset = (lanePitch - laneSmall) / 2
            lanes.forEach { lane ->
                val top = laneTop(lane) + inset
                when (lane) {
                    is Lane.Overlay -> overlayRows.getOrNull(lane.row)?.forEach { o ->
                        val x0 = xOf(o.startUs, w); val x1 = xOf(o.startUs + o.durationUs, w)
                        val name = TimelineOps.asset(project, o.assetId)?.name ?: "Overlay"
                        drawLaneItem(Rect(x0, top, x1, top + laneSmall), Palette.overlayLane, name, o.id == selectedId, radius, measurer)
                        if (working?.itemId == o.id) drawWorking(Rect(x0, top, x1, top + laneSmall), working.progress, radius)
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
                    is Lane.Sound -> {
                        if (lane.row == liveRow) liveTake?.let { take -> drawLiveTake(take, liveWave.of(take, pxPerUs, laneSmall, this), xOf(take.startUs, w), w / 2, top, laneSmall, radius, soundIcons) }
                        soundRows.getOrNull(lane.row)?.forEach { s ->
                        if (s.id == soundDrag?.id) return@forEach
                        val y = (soundY[s.id]?.value ?: (laneTop(lane))) + inset
                        val grow = soundIn[s.id]?.value ?: 1f
                        val x0 = xOf(s.startUs, w); val x1 = xOf(s.startUs + s.durationUs, w)
                        if (x1 < -40 || x0 > w + 40) return@forEach
                        drawSound(Rect(x0, y, x0 + (x1 - x0) * grow, y + laneSmall), s, soundName(project, s), s.id == selectedId, waves.of(s, images.waveforms[s.assetId], pxPerUs, laneSmall, this), radius, soundIcons, soundLabels, alpha = 0.3f + 0.7f * grow)
                        if (s.id == selectedId && grow >= 1f) drawSmallHandle(x1, y, laneSmall, handleW)
                        }
                    }
                    Lane.Music -> TimelineOps.music(project)?.let { m ->
                        drawSound(Rect(xOf(m.startUs, w), top, xOf(m.startUs + m.durationUs, w), top + laneSmall), m, soundName(project, m), m.id == selectedId, waves.of(m, images.waveforms[m.assetId], pxPerUs, laneSmall, this), radius, soundIcons, soundLabels)
                    }
                    Lane.AddMusic -> drawAddMusic(top)
                    Lane.Sticker -> TimelineOps.stickers(project).forEach { st ->
                        val x0 = xOf(st.startUs, w); val x1 = xOf(st.startUs + st.durationUs, w)
                        if (x1 < -40 || x0 > w + 40) return@forEach
                        val r = Rect(x0, top, x1, top + laneSmall)
                        drawLaneItem(r, Palette.stickerLane, st.name.ifBlank { "Sticker" }, st.id == selectedId, radius, measurer,
                            lead = images.thumbnails[st.assetId]?.let { img -> { box -> drawSticker(img, box) } })
                        if (st.id == selectedId) drawSmallHandle(x1, top, laneSmall, handleW)
                    }
                    Lane.Effect -> TimelineOps.fxItems(project).forEach { f ->
                        val x0 = xOf(f.startUs, w); val x1 = xOf(f.startUs + f.durationUs, w)
                        if (x1 < -40 || x0 > w + 40) return@forEach
                        drawLaneItem(Rect(x0, top, x1, top + laneSmall), Palette.videoFxLane, VideoFxLook.label(f.kind), f.id == selectedId, radius, measurer,
                            lead = { box -> with(fxIcons.getValue(f.kind)) { translate(box.left, box.top) { draw(box.size, colorFilter = ColorFilter.tint(Palette.text)) } } })
                        if (f.id == selectedId) drawSmallHandle(x1, top, laneSmall, handleW)
                    }
                }
            }

            // A sound being dragged rides over the lanes, lifted, with an outline where it will land.
            soundDrag?.let { d ->
                val s = TimelineOps.sounds(project).firstOrNull { it.id == d.id } ?: return@let
                val x0 = xOf(s.startUs, w); val x1 = xOf(s.startUs + s.durationUs, w)
                if (d.row != d.fromRow) {
                    val soundLanes = lanes.filterIsInstance<Lane.Sound>()
                    val landTop = if (d.row < soundLanes.size) laneTop(Lane.Sound(d.row)) else (soundLanes.lastOrNull()?.let { laneTop(it) + lanePitch } ?: lanesTop)
                    val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
                    val taken = TimelineOps.soundRows(project).getOrNull(d.row).orEmpty()
                        .any { it.id != s.id && it.startUs < s.startUs + s.durationUs && s.startUs < it.startUs + it.durationUs }
                    // Where the row is taken at that time, the sound opens a row of its own above it: a line between rows.
                    if (taken) drawLine(Palette.accent, Offset(x0, landTop + inset / 2), Offset(x1, landTop + inset / 2), 2.dp.toPx(), pathEffect = dash, cap = StrokeCap.Round)
                    else drawRoundRect(Palette.accent, Offset(x0, landTop + inset), Size(x1 - x0, laneSmall), CornerRadius(radius), style = Stroke(1.5.dp.toPx(), pathEffect = dash))
                }
                val y = d.top.coerceIn(lanesTop, size.height - lanePitch) + inset
                drawRoundRect(Color.Black.copy(alpha = 0.35f), Offset(x0 + 2.dp.toPx(), y + 4.dp.toPx()), Size(x1 - x0, laneSmall), CornerRadius(radius))
                withTransform({ scale(1.03f, 1.03f, Offset((x0 + x1) / 2, y + laneSmall / 2)) }) {
                    drawSound(Rect(x0, y, x1, y + laneSmall), s, soundName(project, s), true, waves.of(s, images.waveforms[s.assetId], pxPerUs, laneSmall, this), radius, soundIcons, soundLabels)
                }
            }

            // The selected item's keyframes, over everything but the playhead.
            if (r == null) diamonds(project, w).forEach { d -> if (d.x > -diamondHalf && d.x < w + diamondHalf) drawDiamond(Offset(d.x, d.y), diamondHalf, d.on) }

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
    /** The clip's sound as bars, [CLIP_WAVE_DP] tall, drawn along its bottom; null when it has none or is muted. */
    wave: WaveBars? = null,
    /** Its place in the sequence, from 1, so a clip can be named in words; null draws none. */
    number: Int? = null,
) {
    val asset = TimelineOps.asset(project, c.assetId)
    val path = Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(r, CornerRadius(radius))) }
    drawRoundRect(Palette.surfaceRaised, r.topLeft, r.size, CornerRadius(radius))
    clipPath(path) {
        val strip = images.filmstrips[c.assetId]
        val thumb = images.thumbnails[c.assetId]
        val h = r.height
        if (strip != null && asset?.kind == MediaKind.Video && asset.durationUs > 0) {
            val fw = strip.width / Limits.FILMSTRIP_FRAMES
            val tileW = h * fw / strip.height
            var x = r.left
            val clipW = r.width
            while (x < r.right) {
                val srcUs = if (c.speedCurve == null) c.sourceInUs + ((x - r.left) / clipW * c.sourceDurationUs).toLong() else c.sourceAt(((x - r.left) / clipW * c.durationUs).toLong())
                drawImage(strip, IntOffset(stripFrame(asset, srcUs) * fw, 0), IntSize(fw, strip.height), IntOffset(x.toInt(), r.top.toInt()), IntSize(tileW.toInt() + 1, h.toInt()))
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
        // The clip's own sound along its bottom, on a shade so the bars read over any picture.
        if (wave != null) {
            val wh = CLIP_WAVE_DP.dp.toPx()
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f)), startY = r.bottom - wh * 1.6f, endY = r.bottom),
                Offset(r.left, r.bottom - wh * 1.6f), Size(r.width, wh * 1.6f))
            translate(r.left, r.bottom - wh) { drawBars(wave, Color.White.copy(alpha = 0.85f)) }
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
        else if (number != null) drawClipNumber(r, number, measurer)
        val curve = c.speedCurve
        if (curve != null && r.width > 40.dp.toPx()) {
            // The curve itself, small, where one speed would say its number.
            val mark = Size(26.dp.toPx(), 12.dp.toPx())
            val tl = Offset(r.right - mark.width - 8.dp.toPx(), r.bottom - mark.height - 5.dp.toPx())
            drawRoundRect(Color.Black.copy(alpha = 0.5f), tl - Offset(4.dp.toPx(), 2.dp.toPx()), Size(mark.width + 8.dp.toPx(), mark.height + 4.dp.toPx()), CornerRadius(4.dp.toPx()))
            translate(tl.x, tl.y) { drawPath(CurveMarks.of(c, mark), Color.White, style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)) }
        }
        if (c.speed != 1.0 && curve == null && r.width > 40.dp.toPx()) {
            drawLabel(measurer, formatSpeed(c.speed), Offset(r.right - 34.dp.toPx(), r.bottom - 18.dp.toPx()), TextStyle(fontSize = 10.sp, color = Color.White))
        }
        if (c.muted && r.width > 24.dp.toPx()) {
            drawLabel(measurer, "×", Offset(r.left + 6.dp.toPx(), r.bottom - 18.dp.toPx()), TextStyle(fontSize = 12.sp, color = Palette.warning))
        }
    }
    drawRoundRect(if (selected) Color.White else Palette.border, r.topLeft, r.size, CornerRadius(radius), style = Stroke(if (selected) 2.dp.toPx() else 1.dp.toPx()))
}

/** The item stays fully usable: only a thin bar of real progress along its bottom, over a faint shade. */
private fun DrawScope.drawWorking(r: Rect, progress: Double, radius: Float) {
    clipPath(Path().apply { addRoundRect(RoundRect(r, CornerRadius(radius))) }) {
        val h = 3.dp.toPx()
        drawRect(Color.Black.copy(alpha = 0.35f), Offset(r.left, r.bottom - h), Size(r.width, h))
        drawRect(Palette.accent, Offset(r.left, r.bottom - h), Size(r.width * progress.toFloat().coerceIn(0.03f, 1f), h))
    }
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

/** Left out on a clip too narrow to hold it: a cut-off number would name another clip. */
private fun DrawScope.drawClipNumber(r: Rect, number: Int, measurer: androidx.compose.ui.text.TextMeasurer) {
    val layout = measurer.measure("$number", TextStyle(fontSize = 10.sp, color = Color.White, fontFeatureSettings = "tnum"))
    val pad = 4.dp.toPx(); val inset = 3.dp.toPx()
    val size = Size(layout.size.width + pad * 2, layout.size.height.toFloat())
    if (size.width + inset * 2 > r.width) return
    val tl = Offset(r.left + inset, r.top + inset)
    drawRoundRect(Color.Black.copy(alpha = 0.55f), tl, size, CornerRadius(4.dp.toPx()))
    drawText(layout, topLeft = tl + Offset(pad, 0f))
}

private fun DrawScope.drawDurationTag(x: Float, top: Float, number: Int, us: Long, speed: Double, measurer: androidx.compose.ui.text.TextMeasurer) {
    val text = "$number · " + formatTime(us) + if (speed != 1.0) " · ${formatSpeed(speed)}" else ""
    val layout = measurer.measure(text, TextStyle(fontSize = 10.sp, color = Palette.onAccent, fontFeatureSettings = "tnum"))
    val pad = 4.dp.toPx()
    val tl = Offset(x + 2.dp.toPx(), top + 3.dp.toPx())
    drawRoundRect(Palette.accent, tl, Size(layout.size.width + pad * 2, layout.size.height.toFloat()), CornerRadius(4.dp.toPx()))
    drawText(layout, topLeft = tl + Offset(pad, 0f))
}

/**
 * The stretch a transition takes, [x0] to [x1] across the cut at [cut]: the outgoing clip darkens into the cut
 * and the incoming one out of it, and two accent lines cross over the overlap.
 */
private fun DrawScope.drawTransitionZone(x0: Float, cut: Float, x1: Float, top: Float, h: Float) {
    if (x1 - x0 < 2f) return
    val shade = Color.Black.copy(alpha = 0.5f)
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, shade), startX = x0, endX = cut), Offset(x0, top), Size(cut - x0, h))
    drawRect(Brush.horizontalGradient(listOf(shade, Color.Transparent), startX = cut, endX = x1), Offset(cut, top), Size(x1 - cut, h))
    drawRect(Palette.accent.copy(alpha = 0.14f), Offset(x0, top), Size(x1 - x0, h))
    if (x1 - x0 < 8.dp.toPx()) return
    val inset = 4.dp.toPx()
    val stroke = 1.5.dp.toPx()
    val line = Palette.accent.copy(alpha = 0.9f)
    drawLine(line, Offset(x0, top + inset), Offset(x1, top + h - inset), strokeWidth = stroke)
    drawLine(line, Offset(x0, top + h - inset), Offset(x1, top + inset), strokeWidth = stroke)
    // Brackets at the edges, so the length reads even where the clips are dark.
    val tick = 5.dp.toPx()
    listOf(x0 to 1f, x1 to -1f).forEach { (x, dir) ->
        drawLine(line, Offset(x, top + inset), Offset(x, top + h - inset), strokeWidth = stroke)
        drawLine(line, Offset(x, top + inset), Offset(x + dir * tick, top + inset), strokeWidth = stroke)
        drawLine(line, Offset(x, top + h - inset), Offset(x + dir * tick, top + h - inset), strokeWidth = stroke)
    }
}

/** A keyframe diamond: filled with the accent under the playhead, hollow elsewhere. */
private fun DrawScope.drawDiamond(c: Offset, half: Float, on: Boolean) {
    val h = if (on) half * 1.2f else half
    val path = Path().apply { moveTo(c.x, c.y - h); lineTo(c.x + h, c.y); lineTo(c.x, c.y + h); lineTo(c.x - h, c.y); close() }
    translate(0f, 1.dp.toPx()) { drawPath(path, Color.Black.copy(alpha = 0.4f)) }
    drawPath(path, if (on) Palette.accent else Palette.background.copy(alpha = 0.75f))
    drawPath(path, if (on) Color.White else Color.White.copy(alpha = 0.9f), style = Stroke(1.5.dp.toPx()))
}

/** A small square on the cut with the icon of its transition inside, accent-filled when there is one; the generic mark on a plain cut. */
private fun DrawScope.drawTransitionDot(center: Offset, kind: TransitionKind?, size: Float, icon: androidx.compose.ui.graphics.painter.Painter, scale: Float = 1f) {
    if (scale != 1f) { if (scale > 0.01f) withTransform({ scale(scale, scale, center) }) { drawTransitionDot(center, kind, size, icon) }; return }
    val on = kind != null && kind != TransitionKind.Cut
    val half = size / 2
    drawRoundRect(Color.Black.copy(alpha = 0.35f), Offset(center.x - half, center.y - half + 1.dp.toPx()), Size(size, size), CornerRadius(5.dp.toPx()))
    drawRoundRect(if (on) Palette.accent else Color.White, Offset(center.x - half, center.y - half), Size(size, size), CornerRadius(5.dp.toPx()))
    val i = size * 0.7f
    translate(center.x - i / 2, center.y - i / 2) {
        with(icon) { draw(Size(i, i), colorFilter = ColorFilter.tint(Palette.background)) }
    }
}

/** A lane item: its tint, its name, and an optional [lead] drawn in a square at its start (a sticker, an effect's icon). */
private fun DrawScope.drawLaneItem(
    r: Rect, color: Color, label: String, selected: Boolean, radius: Float, measurer: androidx.compose.ui.text.TextMeasurer, alpha: Float = 1f,
    lead: (DrawScope.(Rect) -> Unit)? = null,
) {
    drawRoundRect(color.copy(alpha = (if (selected) 0.5f else 0.28f) * alpha), r.topLeft, r.size, CornerRadius(radius))
    if (selected) drawRoundRect(Color.White, r.topLeft, r.size, CornerRadius(radius), style = Stroke(2.dp.toPx()))
    if (r.width > 24.dp.toPx()) clipRect(r.left, r.top, r.right, r.bottom) {
        var left = r.left + 6.dp.toPx()
        if (lead != null) {
            val s = 18.dp.toPx()
            lead(Rect(left, r.top + (r.height - s) / 2, left + s, r.top + (r.height + s) / 2))
            left += s + 4.dp.toPx()
        }
        val layout = measurer.measure(label, TextStyle(fontSize = 11.sp, color = Palette.text.copy(alpha = alpha)), maxLines = 1, overflow = TextOverflow.Ellipsis,
            constraints = androidx.compose.ui.unit.Constraints(maxWidth = max(1, (r.right - left - 6.dp.toPx()).toInt())))
        drawText(layout, topLeft = Offset(left, r.top + (r.height - layout.size.height) / 2))
    }
}

/** A sticker fitted in [box], keeping its shape. */
private fun DrawScope.drawSticker(img: ImageBitmap, box: Rect) {
    val k = min(box.width / img.width, box.height / img.height)
    val w = (img.width * k).roundToInt(); val h = (img.height * k).roundToInt()
    drawImage(img, dstOffset = IntOffset((box.center.x - w / 2f).roundToInt(), (box.center.y - h / 2f).roundToInt()), dstSize = IntSize(w, h))
}


/** Measures without a width limit, so a label near the edge is clipped by the canvas instead of failing. */
private fun DrawScope.drawLabel(measurer: androidx.compose.ui.text.TextMeasurer, text: String, topLeft: Offset, style: TextStyle) {
    drawText(measurer.measure(text, style, maxLines = 1, softWrap = false), topLeft = topLeft)
}

private const val MIN_ZOOM_DP = 12f
/** Height of the strip of sound along the bottom of a clip on the main track. */
private const val CLIP_WAVE_DP = 16

/** The clip ids the timeline draws from the project, for tests; empty while a replay draws instead. */
val TimelineShows = SemanticsPropertyKey<List<String>>("TimelineShows")

private fun lanesOf(projects: List<Project>, liveRow: Int? = null): List<Lane> = buildList {
    if (projects.any { TimelineOps.fxItems(it).isNotEmpty() }) add(Lane.Effect)
    repeat(projects.maxOf { TimelineOps.overlayRows(it).size }) { add(Lane.Overlay(it)) }
    if (projects.any { TimelineOps.textItems(it).isNotEmpty() }) add(Lane.Text)
    if (projects.any { TimelineOps.stickers(it).isNotEmpty() }) add(Lane.Sticker)
    if (projects.any { TimelineOps.captions(it).isNotEmpty() }) add(Lane.Caption)
    repeat(max(projects.maxOf { TimelineOps.soundRows(it).size }, (liveRow ?: -1) + 1)) { add(Lane.Sound(it)) }
    // "Add music" stands in until there is music, on its old lane or on a sound row.
    if (projects.any { TimelineOps.music(it) != null }) add(Lane.Music)
    else if (projects.none { p -> TimelineOps.sounds(p).any { it.role == AudioRole.Music } }) add(Lane.AddMusic)
}

/** Each kind of sound has its colour and its icon, on the timeline and in its tools. */
private class SoundIcons(val music: Painter, val voice: Painter, val extracted: Painter, val effect: Painter, val muted: Painter) {
    fun of(role: AudioRole): Painter = when (role) {
        AudioRole.Music -> music
        AudioRole.Voice -> voice
        AudioRole.Extracted -> extracted
        AudioRole.Effect -> effect
    }
}

fun soundColor(role: AudioRole): Color = when (role) {
    AudioRole.Music -> Palette.musicLane
    AudioRole.Voice -> Palette.voiceLane
    AudioRole.Extracted -> Palette.soundLane
    AudioRole.Effect -> Palette.effectLane
}

/** A sound's name on its lane: its file's name without the extension, or what it is; a clip's sound says which clip. */
private fun soundName(p: Project, s: AudioItem): String {
    val file = TimelineOps.asset(p, s.assetId)?.name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
    return when (s.role) {
        AudioRole.Extracted -> file ?: "Clip sound"
        AudioRole.Music -> file ?: "Music"
        AudioRole.Voice -> file ?: "Voice-over"
        AudioRole.Effect -> file ?: "Sound effect"
    }
}

/**
 * Each sound's waveform as bars made once per sound, zoom and lane height and drawn in one call as plain lines.
 * A bar at a time kept the phone from 60 fps while playing, and so did one path of rounded bars, which the phone
 * fills again every frame (about 6 ms with four rows of sound). Bars sit on the source's own time, so they stay put
 * when the sound is trimmed or moved. Clips on the main track use the same bars for the strip of sound along
 * their bottom.
 */
private class WavePaths {
    private class Entry(val key: List<Any>, val bars: WaveBars)
    private val cache = HashMap<String, Entry>()

    fun of(s: AudioItem, levels: ByteArray?, pxPerUs: Float, height: Float, density: androidx.compose.ui.unit.Density): WaveBars? =
        of(s.id, s, levels, pxPerUs, height, density)

    /** Bars for the timeline [item] takes, [height] tall around its middle; they crowd where it plays fast. */
    fun of(id: String, item: Retimed, levels: ByteArray?, pxPerUs: Float, height: Float, density: androidx.compose.ui.unit.Density, inset: Float = 8f): WaveBars? {
        if (levels == null || levels.isEmpty()) return null
        val lengthUs = item.durationUs
        val key = listOf(levels, item.sourceInUs, item.speed, item.speedCurve ?: 0, lengthUs, pxPerUs, height)
        cache[id]?.takeIf { it.key == key }?.let { return it.bars }
        val step = with(density) { 3.dp.toPx() }
        val barW = with(density) { 1.6.dp.toPx() }
        val half = (height - with(density) { inset.dp.toPx() }) / 2
        val minH = with(density) { 1.dp.toPx() }
        val count = ceil(lengthUs * pxPerUs / step).toInt().coerceAtLeast(0)
        val points = FloatArray(count * 4)
        for (n in 0 until count) {
            val x = n * step
            val sourceUs = item.sourceAt((x / pxPerUs).toLong())
            val i = (sourceUs * Waveform.PER_SECOND / 1_000_000).toInt().coerceIn(0, levels.size - 1)
            val h = max(minH, (levels[i].toInt() and 0xFF) / 255f * half)
            points[n * 4] = x + barW / 2; points[n * 4 + 1] = height / 2 - h
            points[n * 4 + 2] = x + barW / 2; points[n * 4 + 3] = height / 2 + h
        }
        return WaveBars(points, barW).also { cache[id] = Entry(key, it) }
    }
}

/** The small drawing of each clip's speed curve, made again only when the curve, the trim or the size changes. */
private object CurveMarks {
    private val made = HashMap<String, Pair<List<Any?>, Path>>()
    fun of(c: Clip, size: Size): Path {
        val key = listOf(c.speedCurve, c.sourceInUs, c.sourceOutUs, size)
        made[c.id]?.takeIf { it.first == key }?.let { return it.second }
        if (made.size > 200) made.clear()
        return speedPath(c.speedCurve!!.windowed(c.sourceInUs, c.sourceOutUs), size).also { made[c.id] = key to it }
    }
}

/** A waveform ready to draw: x, top, x, bottom for each bar, and how wide a bar is. */
private class WaveBars(val points: FloatArray, val width: Float)

private val barPaint = Paint().apply { style = PaintingStyle.Stroke; strokeCap = StrokeCap.Butt }

private fun DrawScope.drawBars(bars: WaveBars, color: Color) {
    barPaint.color = color
    barPaint.strokeWidth = bars.width
    drawContext.canvas.drawRawPoints(PointMode.Lines, bars.points, barPaint)
}

/** A sound on its lane: the colour of its kind, its waveform when the server has drawn it, and its label on top. */
private fun DrawScope.drawSound(
    r: Rect, s: AudioItem, name: String, selected: Boolean, wave: WaveBars?, radius: Float,
    icons: SoundIcons, labels: SoundLabels, alpha: Float = 1f,
) {
    val color = soundColor(s.role)
    drawRoundRect(color.copy(alpha = (if (selected) 0.42f else 0.24f) * alpha), r.topLeft, r.size, CornerRadius(radius))
    if (r.width < 2f) return
    clipRect(max(r.left, 0f), r.top, min(r.right, size.width), r.bottom) {
        if (wave != null) translate(r.left, r.top) { drawBars(wave, color.copy(alpha = 0.7f * alpha)) }
    }
    drawSoundLabel(r, s, name, icons, labels, alpha)
    if (selected) drawRoundRect(Color.White, r.topLeft, r.size, CornerRadius(radius), style = Stroke(2.dp.toPx()))
}

/**
 * The label of a sound: its kind's icon, its name and its level in a solid pill, so the waveform never runs under
 * the words. It keeps to the left edge of the screen while the sound scrolls past, and to the sound's own right end;
 * where the sound is too short the name fades out at the pill's end, then only the icon is left.
 */
/** Sound names and levels laid out once, not again every frame while the timeline plays. */
private class SoundLabels(private val measurer: androidx.compose.ui.text.TextMeasurer) {
    private val nameStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
    private val levelStyle = TextStyle(fontSize = 11.sp, color = Palette.textSecondary, fontFeatureSettings = "tnum")
    private val names = HashMap<String, androidx.compose.ui.text.TextLayoutResult>()
    private val levels = HashMap<Int, androidx.compose.ui.text.TextLayoutResult>()

    fun name(text: String) = names.getOrPut(text) { measurer.measure(text, nameStyle, maxLines = 1, softWrap = false) }
    fun level(percent: Int) = levels.getOrPut(percent) { measurer.measure("$percent%", levelStyle, maxLines = 1, softWrap = false) }
}

private fun DrawScope.drawSoundLabel(r: Rect, s: AudioItem, name: String, icons: SoundIcons, labels: SoundLabels, alpha: Float) {
    val pad = 4.dp.toPx()
    val h = r.height - 2 * pad
    val icon = 14.dp.toPx()
    val visibleLeft = max(r.left, 0f)
    val visibleRight = min(r.right, size.width)
    val room = visibleRight - visibleLeft - 2 * pad
    val iconOnly = icon + 2 * 6.dp.toPx()
    if (room < iconOnly) return
    val nameLayout = labels.name(name)
    val levelLayout = if (s.muted) null else labels.level((s.volume * 100).roundToInt())
    val gap = 6.dp.toPx()
    val levelW = levelLayout?.size?.width?.toFloat() ?: icon
    val full = 6.dp.toPx() + icon + gap + nameLayout.size.width + gap + levelW + 8.dp.toPx()
    val w = min(full, room)
    // Sticks to the screen's left edge, but never past the sound's right end.
    val left = min(visibleLeft + pad, visibleRight - pad - w).coerceAtLeast(r.left + pad)
    val top = r.top + pad
    val bg = lerp(Palette.background, soundColor(s.role), 0.22f).copy(alpha = alpha)
    drawRoundRect(bg, Offset(left, top), Size(w, h), CornerRadius(h / 2))
    translate(left + 6.dp.toPx(), top + (h - icon) / 2) {
        with(icons.of(s.role)) { draw(Size(icon, icon), alpha = alpha, colorFilter = ColorFilter.tint(soundColor(s.role))) }
    }
    if (w < iconOnly + 12.dp.toPx()) return
    val textLeft = left + 6.dp.toPx() + icon + gap
    val levelLeft = left + w - 8.dp.toPx() - levelW
    val showLevel = w >= full
    val nameRight = if (showLevel) levelLeft - gap else left + w - 6.dp.toPx()
    clipRect(textLeft, top, nameRight, top + h) {
        drawText(nameLayout, topLeft = Offset(textLeft, top + (h - nameLayout.size.height) / 2), alpha = alpha)
    }
    if (!showLevel && nameLayout.size.width > nameRight - textLeft) {
        val fade = min(14.dp.toPx(), nameRight - textLeft)
        drawRect(Brush.horizontalGradient(listOf(bg.copy(alpha = 0f), bg), startX = nameRight - fade, endX = nameRight), Offset(nameRight - fade, top), Size(fade, h))
    }
    if (showLevel) {
        if (levelLayout != null) drawText(levelLayout, topLeft = Offset(levelLeft, top + (h - levelLayout.size.height) / 2), alpha = alpha)
        else translate(levelLeft, top + (h - icon) / 2) { with(icons.muted) { draw(Size(icon, icon), alpha = alpha, colorFilter = ColorFilter.tint(Palette.warning)) } }
    }
}

/**
 * The bars of a take being recorded, added to one path as its levels arrive instead of redrawn bar by bar each
 * frame. Bars sit where their sound was heard, so they scroll with the timeline and never slide under the head.
 */
private class LiveWave {
    private var key: List<Any>? = null
    private val path = Path()
    private var next = 0f

    fun of(take: LiveTake, pxPerUs: Float, height: Float, density: androidx.compose.ui.unit.Density): Path {
        val k = listOf(take.startUs, pxPerUs, height)
        if (k != key) { path.reset(); next = 0f; key = k }
        val step = with(density) { 3.dp.toPx() }
        val barW = with(density) { 1.6.dp.toPx() }
        val half = (height - with(density) { 8.dp.toPx() }) / 2
        val minH = with(density) { 1.dp.toPx() }
        val usPerLevel = 1_000_000f / Waveform.PER_SECOND
        val heard = take.levels.size * usPerLevel * pxPerUs
        while (next + step <= heard) {
            val v = take.levels.getOrNull((next / pxPerUs / usPerLevel).toInt()) ?: 0f
            val h = max(minH, v * half)
            path.addRoundRect(androidx.compose.ui.geometry.RoundRect(next, height / 2 - h, next + barW, height / 2 + h, barW / 2, barW / 2))
            next += step
        }
        return path
    }
}

/** The take being recorded: from where it started to the playhead, its live levels as bars, a red dot at the head. */
private fun DrawScope.drawLiveTake(take: LiveTake, wave: Path, x0: Float, head: Float, top: Float, h: Float, radius: Float, icons: SoundIcons) {
    val r = Rect(min(x0, head), top, head, top + h)
    val color = Palette.voiceLane
    drawRoundRect(color.copy(alpha = 0.3f), r.topLeft, r.size, CornerRadius(radius))
    clipRect(max(r.left, 0f), r.top, r.right, r.bottom) {
        translate(x0, top) { drawPath(wave, color) }
        val icon = 14.dp.toPx()
        if (r.width > icon + 12.dp.toPx()) translate(max(r.left, 0f) + 6.dp.toPx(), top + (h - icon) / 2) {
            with(icons.voice) { draw(Size(icon, icon), colorFilter = ColorFilter.tint(Color.White)) }
        }
    }
    drawCircle(Palette.danger, 4.dp.toPx(), Offset(head, r.center.y))
}

private class ReplayDims(val ruler: Float, val laneMain: Float, val laneSmall: Float, val lanePitch: Float, val gap: Float, val radius: Float, val dot: Float, val addMusicLeft: Float)

/**
 * One frame of an agent replay (docs/AGENT-VISUALS.md §3): the main track in duration space, what left it
 * closing in place, moved tiles flying above it, the lanes' items tweening, all in the replay's own view so
 * the playhead and the preview stay where they are.
 */
private fun DrawScope.drawReplay(
    plan: ReplayPlan, t: Float, marks: Map<String, List<ReplayMark>>, d: ReplayDims, lanes: List<Lane>, images: ClipImages, old: Project, new: Project,
    uploads: Map<String, UploadProgress>, assetStates: Map<String, AssetState>, measurer: androidx.compose.ui.text.TextMeasurer,
    transitionIcons: TransitionIcons, drawAddMusic: DrawScope.(Float) -> Unit,
) {
    val w = size.width
    val center = plan.centerAt(t)
    val k = w / max(1L, plan.spanAt(t)).toFloat()
    fun x(us: Long) = w / 2f + (us - center) * k
    drawRuler(w, d.ruler, k, center, plan.totalAt(t), measurer)
    val top = d.ruler
    val h = d.laneMain
    val stroke = 2.dp.toPx()

    val n = plan.slots.size
    val starts = LongArray(n)
    val widths = LongArray(n)
    var acc = 0L
    for (i in 0 until n) { starts[i] = acc; widths[i] = plan.slots[i].widthAt(t); acc += widths[i] }
    val index = HashMap<String, Int>(n * 2)
    plan.slots.forEachIndexed { i, s -> index[s.key] = i }

    fun flash(list: List<ReplayMark>): Float = list.maxOfOrNull { m -> if (t < m.startMs || t > m.startMs + m.motionMs) 0f else 1f - m.progress(t) } ?: 0f

    for (i in 0 until n) {
        val s = plan.slots[i]
        var x0 = x(starts[i]); var x1 = x(starts[i] + widths[i])
        if (x1 < -40 || x0 > w + 40 || x1 - x0 < 0.5f) continue
        val own = marks[s.clip.id].orEmpty()
        when (s.role) {
            SlotRole.Sliver -> {
                // The removed source shows as a danger-tinted sliver of the old clip, then shrinks to nothing.
                drawClip(s.clip, Rect(x0, top, x1, top + h), 0f, images, old, null, null, false, measurer)
                drawRect(Palette.danger.copy(alpha = 0.35f * (s.progress(t) / 0.2f).coerceIn(0f, 1f)), Offset(x0, top), Size(x1 - x0, h))
            }
            SlotRole.Leaving -> {
                if (s.key.startsWith("from:")) continue // a moved tile flies; its old slot closes empty
                val p = s.progress(t)
                drawClip(s.clip, Rect(x0 + 1, top, x1 - 1, top + h), d.radius, images, old, null, null, false, measurer)
                drawRoundRect(Palette.danger.copy(alpha = 0.35f * (if (t >= s.startMs) 1f else 0f)), Offset(x0 + 1, top), Size(max(0f, x1 - x0 - 2), h), CornerRadius(d.radius))
                drawRoundRect(Palette.background.copy(alpha = p), Offset(x0, top), Size(x1 - x0, h), CornerRadius(d.radius))
            }
            SlotRole.Clip -> {
                if (own.any { it.motif == ReplayMotif.Move }) continue // drawn in flight below
                var dy = 0f
                for (m in own) {
                    val p = m.progress(t)
                    val c = m.change
                    if (m.motif == ReplayMotif.Freeze && c is app.clapchat.shared.model.Change.FreezeInserted && c.clipId == s.clip.id) dy = -8.dp.toPx() * (1f - ReplayEasing.bouncy(p))
                    if (m.motif == ReplayMotif.Split && c is app.clapchat.shared.model.Change.Split && c.rightId == s.clip.id && p > 0.3f) {
                        val q = (p - 0.3f) / 0.7f
                        val part = 4.dp.toPx() * kotlin.math.sin(PI.toFloat() * q)
                        x0 += part; x1 += part
                    }
                }
                val r = Rect(x0 + 1, top + dy, x1 - 1, top + h + dy)
                if (own.any { it.motif == ReplayMotif.Duplicate } && t >= (own.firstOrNull { it.motif == ReplayMotif.Duplicate }?.startMs ?: 0))
                    drawRoundRect(Color.Black.copy(alpha = 0.35f), Offset(r.left + 3, r.top + 5), r.size, CornerRadius(d.radius))
                drawClip(s.clip, r, d.radius, images, new, uploads[s.clip.assetId], assetStates[s.clip.assetId], false, measurer)
                drawMarks(s.clip, own, t, r, k, d.radius)
                val f = flash(own)
                if (f > 0f) drawRoundRect(Palette.accent.copy(alpha = f), r.topLeft, r.size, CornerRadius(d.radius), style = Stroke(stroke))
            }
        }
    }

    // Transition marks on the cuts of the new track: a changed one pops in (0 → 1.15 → 1).
    var prev = -1
    for (i in 0 until n) {
        val s = plan.slots[i]
        if (s.role != SlotRole.Clip || widths[i] <= 0) continue
        if (prev >= 0) {
            val left = plan.slots[prev]
            val cx = x(starts[i])
            if (cx > -d.dot && cx < w + d.dot) {
                val m = marks[left.clip.id]?.firstOrNull { it.motif == ReplayMotif.Transition }
                val change = m?.change as? app.clapchat.shared.model.Change.TransitionSet
                val (kind, scale) = when {
                    change == null -> left.clip.transitionOut?.kind to 1f
                    t < m.startMs -> change.from?.kind to 1f
                    else -> change.to?.kind to ReplayEasing.bouncy(m.progress(t))
                }
                drawTransitionDot(Offset(cx, top + h / 2), kind, d.dot, transitionIcons.of(kind), scale)
            }
        }
        prev = i
    }

    // Moves: the tile lifts out of its old slot and flies above the track to the new one, as the user's reorder.
    for (i in 0 until n) {
        val s = plan.slots[i]
        if (s.role != SlotRole.Clip) continue
        val m = marks[s.clip.id]?.firstOrNull { it.motif == ReplayMotif.Move } ?: continue
        val from = index["from:${s.clip.id}"] ?: continue
        val p = m.progress(t)
        val q = ReplayEasing.bouncy(p)
        val xFrom = x(starts[from]); val xTo = x(starts[i])
        val xf = xFrom + (xTo - xFrom) * q
        val width = s.clip.durationUs * k
        val lift = kotlin.math.sin(PI.toFloat() * p)
        val r = Rect(xf + 1, top - 10.dp.toPx() * lift, xf + width - 1, top + h - 10.dp.toPx() * lift)
        withTransform({ scale(1f + 0.08f * lift, 1f + 0.08f * lift, r.center) }) {
            if (lift > 0f) drawRoundRect(Color.Black.copy(alpha = 0.4f * lift), Offset(r.left + 3, r.top + 6), r.size, CornerRadius(d.radius))
            drawClip(s.clip, r, d.radius, images, new, null, null, false, measurer)
            val f = flash(listOf(m))
            if (f > 0f) drawRoundRect(Palette.accent.copy(alpha = f), r.topLeft, r.size, CornerRadius(d.radius), style = Stroke(stroke))
        }
    }

    // Lanes: items tween their start and end; one that arrives grows from its start, one that leaves fades.
    val lanesTop = d.ruler + d.laneMain + d.gap
    val inset = (d.lanePitch - d.laneSmall) / 2
    fun laneY(l: Lane) = lanesTop + lanes.indexOf(l) * d.lanePitch + inset
    if (Lane.AddMusic in lanes) drawAddMusic(laneY(Lane.AddMusic))
    val overlayRow = listOf(old, new).flatMap { p -> TimelineOps.overlayRows(p).flatMapIndexed { i, row -> row.map { it.id to i } } }.toMap()
    for (ls in plan.lanes) {
        val lane = when (ls.lane) {
            ReplayLane.Overlay -> Lane.Overlay(overlayRow[ls.id] ?: 0); ReplayLane.Text -> Lane.Text; ReplayLane.Caption -> Lane.Caption; ReplayLane.Music -> Lane.Music
            ReplayLane.Sound -> Lane.Sound(0); ReplayLane.Sticker -> Lane.Sticker; ReplayLane.Effect -> Lane.Effect
        }
        if (lane !in lanes) continue
        val q = ReplayEasing.geometry(ls.progress(t))
        val a = ls.fromStart + ((ls.toStart - ls.fromStart) * q).toLong()
        val b = ls.fromEnd + ((ls.toEnd - ls.fromEnd) * q).toLong()
        val x0 = x(a); val x1 = x(b)
        if (x1 < -40 || x0 > w + 40 || x1 - x0 < 0.5f) continue
        val y = laneY(lane)
        val alpha = when { ls.entering -> (0.3f + q).coerceAtMost(1f); ls.leaving -> 1f - q; else -> 1f }
        val color = when (lane) {
            is Lane.Overlay -> Palette.overlayLane; Lane.Caption -> Palette.captionLane; Lane.Music -> Palette.musicLane; is Lane.Sound -> Palette.voiceLane
            Lane.Sticker -> Palette.stickerLane; Lane.Effect -> Palette.videoFxLane; else -> Palette.textLane
        }
        val r = Rect(x0, y, x1, y + d.laneSmall)
        drawLaneItem(r, color, if (q < 0.5f) ls.oldLabel else ls.label, false, d.radius, measurer, alpha)
        if (ls.touched && t >= ls.startMs && t <= ls.startMs + ls.motionMs) {
            drawRoundRect((if (ls.leaving) Palette.danger else Palette.accent).copy(alpha = 1f - ls.progress(t)), r.topLeft, r.size, CornerRadius(d.radius), style = Stroke(stroke))
        }
    }

    // Changes beyond the screen's edges, counted on a pill that pulses once (§3.4).
    plan.camera?.let { c ->
        if (t >= plan.cameraMs && t <= plan.totalMs) {
            val pulse = 1f + 0.12f * kotlin.math.sin(PI.toFloat() * ((t - plan.cameraMs) / Motion.LONG).coerceIn(0f, 1f))
            if (c.leftCount > 0) drawEdgePill("\u2039 ${c.leftCount}", Offset(10.dp.toPx(), top + h / 2), false, pulse, measurer)
            if (c.rightCount > 0) drawEdgePill("${c.rightCount} \u203a", Offset(w - 10.dp.toPx(), top + h / 2), true, pulse, measurer)
        }
    }

    // The ghost agent: enters, glides to the item on an arc, presses as its beat starts, then fades (§3.3).
    plan.ghost?.let { g ->
        val beat = plan.beats[g.beat]
        val rel = t - g.startMs
        val pressEnd = beat.startMs + 90 + Motion.SHORT
        if (rel >= 0 && t <= pressEnd) {
            val target = index[g.itemId]?.let { i -> Offset(x(starts[i] + widths[i] / 2), top + h / 2) }
                ?: plan.lanes.firstOrNull { it.id == g.itemId }?.let { ls -> Offset(x(ls.toStart), lanesTop + d.lanePitch / 2) }
            if (target != null) {
                val travel = ((rel) / ReplayBudget.GHOST_MS).coerceIn(0f, 1f)
                val e = if (travel < 0.5f) 2 * travel * travel else 1 - (-2 * travel + 2).let { it * it } / 2
                val from = Offset(w / 2f, top)
                val pos = Offset(from.x + (target.x - from.x) * e, from.y + (target.y - from.y) * e - 20.dp.toPx() * kotlin.math.sin(PI.toFloat() * e))
                val enter = 0.6f + 0.4f * (rel / 120f).coerceIn(0f, 1f)
                val press = if (t >= beat.startMs) 0.85f + 0.15f * ((t - beat.startMs) / 90f).coerceIn(0f, 1f) else 1f
                val fade = if (t > beat.startMs + 90) 1f - (t - beat.startMs - 90) / Motion.SHORT else 1f
                val radius = 10.dp.toPx() * enter * press
                drawCircle(Palette.accent.copy(alpha = 0.18f * fade), radius * 1.6f, pos)
                drawCircle(Palette.accent.copy(alpha = 0.3f * fade), radius, pos)
                drawCircle(Palette.accent.copy(alpha = fade), radius, pos, style = Stroke(2.dp.toPx()))
            }
        }
    }

    // The playhead rides with its picture while the track reshapes.
    val px = x(plan.playheadAt(t))
    drawLine(Color.White, Offset(px, d.ruler - 4), Offset(px, size.height), strokeWidth = 2.dp.toPx())
    drawCircle(Color.White, 4.dp.toPx(), Offset(px, d.ruler - 4))
}

/** The per-kind marks on a tile (§3.2) that are not its width: speed chevrons, level bar, wipes, keyframe diamonds. */
private fun DrawScope.drawMarks(clip: Clip, marks: List<ReplayMark>, t: Float, r: Rect, k: Float, radius: Float) {
    for (m in marks) {
        if (t < m.startMs) continue
        val p = m.progress(t)
        when (m.motif) {
            ReplayMotif.Split -> {
                val c = m.change as? app.clapchat.shared.model.Change.Split ?: continue
                if (c.rightId != clip.id) continue
                // The blade: a 2 dp accent line drawn top to bottom at the joint in the first 30 %.
                val line = (p / 0.3f).coerceIn(0f, 1f)
                val fade = if (p > 0.3f) 1f - (p - 0.3f) / 0.7f else 1f
                drawLine(Palette.accent.copy(alpha = fade), Offset(r.left - 2.dp.toPx(), r.top), Offset(r.left - 2.dp.toPx(), r.top + r.height * line), strokeWidth = 2.dp.toPx())
            }
            ReplayMotif.Insert, ReplayMotif.Duplicate, ReplayMotif.Freeze -> {
                // The filmstrip fades in over the last 40 % as the slot opens.
                val a = 1f - ((p - 0.6f) / 0.4f).coerceIn(0f, 1f)
                if (a > 0f) drawRoundRect(Palette.surfaceRaised.copy(alpha = a), r.topLeft, r.size, CornerRadius(radius))
            }
            ReplayMotif.Speed, ReplayMotif.Media -> if (p < 1f) {
                // Chevrons sweep across the tile: rightward for faster, leftward for a reverse.
                val c = m.change
                val faster = c is app.clapchat.shared.model.Change.SpeedChanged && c.to > c.from
                val back = c is app.clapchat.shared.model.Change.MediaReplaced && c.tool == app.clapchat.shared.model.ToolKind.Reverse
                val step = 14.dp.toPx()
                val shift = (if (back) -1 else 1) * p * step * 3
                clipRect(r.left, r.top, r.right, r.bottom) {
                    var x = r.left - step + (shift % step + step) % step
                    val cy = r.center.y; val s = 5.dp.toPx() * (if (faster || back) 1f else 1.6f)
                    while (x < r.right + step) {
                        val dir = if (back) -1 else 1
                        drawLine(Color.White.copy(alpha = 0.55f * (1f - p)), Offset(x, cy - s), Offset(x + dir * s * 0.6f, cy), strokeWidth = 2.dp.toPx())
                        drawLine(Color.White.copy(alpha = 0.55f * (1f - p)), Offset(x + dir * s * 0.6f, cy), Offset(x, cy + s), strokeWidth = 2.dp.toPx())
                        x += step
                    }
                }
            }
            ReplayMotif.Volume -> {
                // A level bar rises or falls along the tile's bottom from the old level to the new.
                val c = m.change
                val (a, b) = when (c) {
                    is app.clapchat.shared.model.Change.VolumeChanged -> c.from to c.to
                    is app.clapchat.shared.model.Change.Muted -> (if (c.on) 1.0 else 0.0) to (if (c.on) 0.0 else 1.0)
                    else -> 1.0 to 1.0
                }
                val q = ReplayEasing.geometry(((t - m.startMs) / Motion.MEDIUM).coerceIn(0f, 1f))
                val level = ((a + (b - a) * q) / 2.0).toFloat().coerceIn(0f, 1f)
                val y = r.bottom - 4.dp.toPx() - (r.height - 8.dp.toPx()) * level
                if (p < 1f) drawLine(Palette.accent, Offset(r.left + 4.dp.toPx(), y), Offset(r.right - 4.dp.toPx(), y), strokeWidth = 3.dp.toPx())
            }
            ReplayMotif.Look -> if (p < 1f) {
                // A wipe: the accent line crosses the frames left to right, the new look behind it.
                val x = r.left + r.width * p
                drawRect(Palette.accent.copy(alpha = 0.12f), r.topLeft, Size(x - r.left, r.height))
                drawLine(Palette.accent, Offset(x, r.top), Offset(x, r.bottom), strokeWidth = 2.dp.toPx())
            }
            ReplayMotif.Keyframes, ReplayMotif.Mark -> {
                // Keyframe diamonds pop onto the tile at their times, in a wave.
                val times = clip.keyframes.flatMap { tr -> tr.keyframes.map { it.atUs } }.distinct().sorted()
                val half = 3.dp.toPx()
                times.forEachIndexed { i, at ->
                    val s = ReplayEasing.bouncy(((t - m.startMs - i * ReplayBudget.WAVE_STEP_MS) / m.motionMs).coerceIn(0f, 1f))
                    val cx = r.left + at * k
                    if (s > 0f && cx in r.left..r.right) {
                        val path = Path().apply { moveTo(cx, r.top + 8.dp.toPx() - half * s); lineTo(cx + half * s, r.top + 8.dp.toPx()); lineTo(cx, r.top + 8.dp.toPx() + half * s); lineTo(cx - half * s, r.top + 8.dp.toPx()); close() }
                        drawPath(path, Palette.accent)
                    }
                }
            }
            else -> {}
        }
    }
}

private fun DrawScope.drawEdgePill(text: String, anchor: Offset, right: Boolean, scale: Float, measurer: androidx.compose.ui.text.TextMeasurer) {
    val layout = measurer.measure(text, TextStyle(fontSize = 11.sp, color = Palette.onAccent, fontFeatureSettings = "tnum"))
    val pad = 8.dp.toPx()
    val wPill = layout.size.width + pad * 2
    val hPill = layout.size.height + 6.dp.toPx()
    val left = if (right) anchor.x - wPill else anchor.x
    val tl = Offset(left, anchor.y - hPill / 2)
    withTransform({ scale(scale, scale, Offset(left + wPill / 2, anchor.y)) }) {
        drawRoundRect(Palette.accent, tl, Size(wPill, hPill), CornerRadius(hPill / 2))
        drawText(layout, topLeft = tl + Offset(pad, 3.dp.toPx()))
    }
}
