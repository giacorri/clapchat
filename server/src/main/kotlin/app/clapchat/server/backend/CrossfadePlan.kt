package app.clapchat.server.backend

import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.Crossfades
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.FadeEffect
import app.clapchat.shared.model.Geometry
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.KeyframeTrack
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import app.clapchat.shared.model.VideoFxLook
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Where each clip goes when some of them dissolve into each other. OpenChatCut's own dissolve draws both clips fitted to
 * the canvas and forgets their crop, zoom and keyframes, so a crossfade is two overlapping clips instead: each stays one
 * uninterrupted item that plays through the window, on two stacked tracks, and the opacity of the upper one does the mix.
 *
 * All times are whole frames of the timeline, so no clip leaves a black frame before the next.
 */
class CrossfadePlan(val items: List<Item>, val upperTracks: Int, val lost: Int) {
    /**
     * One item to place. [layer] 0 is the main track, the others are the tracks right above it. A [backdrop] is the
     * blurred canvas of the clip it copies: OpenChatCut draws one only under clips on the main track.
     */
    data class Item(val piece: VideoFxLook.Piece, val layer: Int, val startFrame: Int, val frames: Int, val backdrop: Boolean = false)

    private class Fade(val window: IntRange, val both: Boolean)

    companion object {
        /** The plan for [p], or null when nothing in it dissolves. [assetFrames] is the length OpenChatCut measured. */
        fun of(p: Project, map: OccMapping, fps: Int, assetFrames: (String) -> Int?): CrossfadePlan? {
            val source = TimelineOps.clips(p)
            if (source.none { it.transitionOut?.kind == TransitionKind.Crossfade }) return null
            fun us(frames: Int): Long = (frames * 1_000_000.0 / fps).roundToLong()
            fun whole(us: Long): Int = (us * fps / 1_000_000.0 + 0.01).toInt()
            val measured = p.copy(assets = p.assets.map { a ->
                if (a.kind == MediaKind.Image) a else assetFrames(a.id)?.takeIf { it > 0 }?.let { a.copy(durationUs = us(it)) } ?: a
            })

            // Each clip on whole frames, starting where the one before ends.
            val starts = mutableListOf<Int>()
            var cursor = 0; var endUs = 0L
            val clips = source.map { c ->
                endUs += c.durationUs
                val image = TimelineOps.asset(p, c.assetId)?.kind == MediaKind.Image
                val from = if (image) 0L else us(map.frames(c.sourceInUs))
                val none = c.copy(sourceInUs = from, sourceOutUs = from)
                val room = if (image) null else Crossfades.room(measured, none)?.second
                val length = max(1, min(map.frames(endUs) - cursor, room?.let(::whole) ?: Int.MAX_VALUE))
                starts += cursor
                cursor += length
                none.copy(sourceOutUs = Crossfades.runOn(none, us(length)))
            }
            fun length(i: Int) = (starts.getOrNull(i + 1) ?: cursor) - starts[i]

            // The frames each clip plays before its start and after its end.
            val lead = IntArray(clips.size); val tail = IntArray(clips.size)
            var lost = 0
            clips.dropLast(1).forEachIndexed { i, out ->
                val t = out.transitionOut?.takeIf { it.kind == TransitionKind.Crossfade } ?: return@forEachIndexed
                // Half of each neighbour at most, or two crossfades in a row could meet inside a short clip.
                val wanted = min(max(1, map.frames(t.durationUs)), min(length(i), length(i + 1)) / 2).toLong()
                val (before, after) = Crossfades.split(wanted, Crossfades.room(measured, clips[i + 1])?.first?.let { whole(it).toLong() },
                    Crossfades.room(measured, out)?.second?.let { whole(it).toLong() })
                if (before + after == 0L) lost++
                tail[i] = after.toInt(); lead[i + 1] = before.toInt()
            }

            // Which clip of each pair lies above: the one that hides the other whole, so that its opacity alone is the mix.
            val fades = arrayOfNulls<Fade>(clips.size)
            val heights = IntArray(clips.size)
            var chain = 0
            fun settle(until: Int) { val low = (chain until until).minOf { heights[it] }; for (k in chain until until) heights[k] -= low; chain = until }
            for (i in 1 until clips.size) {
                val out = clips[i - 1]; val inc = clips[i]
                val kind = out.transitionOut?.kind
                if (lead[i] + tail[i - 1] > 0) {
                    val window = starts[i] - lead[i] until starts[i] + tail[i - 1]
                    fun shows(c: Clip, k: Int) = Shown(p, map, c) { frame -> us(frame - starts[k]) }
                    val a = shows(out, i - 1); val b = shows(inc, i)
                    val up = window.all { b.hides(a, it) }; val down = window.all { a.hides(b, it) }
                    val above = when {
                        up != down -> up
                        // Either will do: a blurred canvas is drawn best on the main track, else back and forth.
                        (out.blurFill > 0) != (inc.blurFill > 0) -> out.blurFill > 0
                        else -> heights[i - 1] <= 0
                    }
                    heights[i] = heights[i - 1] + if (above) 1 else -1
                    fades[i] = Fade(window, both = !up && !down)
                } else if (kind == TransitionKind.Slide || kind == TransitionKind.Zoom) {
                    // These are OpenChatCut's own and join two neighbours on one track.
                    heights[i] = heights[i - 1]
                } else settle(i)
            }
            settle(clips.size)

            val long = clips.mapIndexed { i, c ->
                val total = lead[i] + length(i) + tail[i]
                val into = fades[i]?.takeIf { it.both || heights[i] > heights[i - 1] }?.window
                val away = fades.getOrNull(i + 1)?.takeIf { it.both || heights[i] > heights[i + 1] }?.window
                extended(p, map, c, lead[i], length(i), tail[i], total, into?.count() ?: 0, away?.count() ?: 0, ::us) to us(starts[i] - lead[i])
            }
            // The tracks above the main one, bottom to top; a blurred clip up there brings its canvas along, just under it.
            val blurred = clips.indices.filter { heights[it] > 0 && clips[it].blurFill > 0 }.map { heights[it] }.toSet()
            val layers = (1..heights.max()).flatMap { h -> listOfNotNull((h to true).takeIf { h in blurred }, h to false) }
            fun layer(h: Int, backdrop: Boolean) = if (h == 0) 0 else 1 + layers.indexOf(h to backdrop)

            val heightOf = clips.indices.associate { clips[it].id to heights[it] }
            val items = clips.indices.flatMap { i ->
                val (clip, startUs) = long[i]
                val pieces = VideoFxLook.pieces(p, listOf(clip to startUs))
                val end = starts[i] + length(i) + tail[i]
                pieces.flatMapIndexed { k, piece ->
                    val from = map.frames(piece.startUs)
                    val to = pieces.getOrNull(k + 1)?.let { map.frames(it.startUs) } ?: end
                    val h = heightOf.getValue(clips[i].id)
                    val item = Item(piece, layer(h, false), from, to - from)
                    if (h > 0 && clip.blurFill > 0) listOf(item.copy(piece = backdrop(piece), layer = layer(h, true), backdrop = true), item) else listOf(item)
                }
            }
            return CrossfadePlan(items, layers.size, lost)
        }

        /**
         * [c] with [lead] more frames before it and [tail] after it: its keyframes stay where they were in the footage, its
         * sound still starts and ends at the cuts, and its opacity rises over the first [into] frames and falls over the
         * last [away].
         */
        private fun extended(p: Project, map: OccMapping, c: Clip, lead: Int, length: Int, tail: Int, total: Int, into: Int, away: Int, us: (Int) -> Long): Clip {
            val asset = TimelineOps.asset(p, c.assetId)
            val keys = c.keyframes.filterNot { it.keyframes.isEmpty() }
                .map { t -> t.copy(keyframes = t.keyframes.map { it.copy(atUs = it.atUs + us(lead)) }) }.associateBy { it.property }.toMutableMap()

            if (lead + tail > 0 && asset?.kind == MediaKind.Video) {
                keys.remove(AnimatedProperty.Volume)
                val volume = if (c.muted || !asset.hasAudio) 0.0 else c.volume
                if (volume > 0) {
                    val own = map.volumeKeyframes(c.keyframes, volume, c.effects, us(length)).ifEmpty { listOf(0L to volume) }
                        .map { (at, v) -> Keyframe(at, v, Easing.Linear) }.let { listOf(KeyframeTrack(AnimatedProperty.Volume, it)) }
                    fun at(frame: Int) = TimelineOps.valueAt(own, AnimatedProperty.Volume, us(frame), volume)
                    val sound = sortedMapOf<Long, Double>()
                    if (lead > 0) { sound[0] = 0.0; sound[us(lead - 1)] = 0.0 }
                    sound[us(lead)] = at(0)
                    own.single().keyframes.filter { it.atUs > 0 && it.atUs < us(length - 1) }.forEach { sound[it.atUs + us(lead)] = it.value }
                    sound[us(lead + length - 1)] = at(length - 1)
                    if (tail > 0) sound[us(lead + length)] = 0.0
                    keys[AnimatedProperty.Volume] = KeyframeTrack(AnimatedProperty.Volume, sound.map { (at, v) -> Keyframe(at, v, Easing.Linear) })
                }
            }

            if (into + away > 0) {
                val own = keys[AnimatedProperty.Opacity]
                // The mix at the middle of each frame, so the first and the last frame of the window are both a blend.
                fun mix(frame: Int): Double {
                    val rise = if (frame < into) (frame + 0.5) / into else 1.0
                    val fall = if (frame >= total - away) (total - frame - 0.5) / away else 1.0
                    return rise * fall
                }
                val frames = sortedSetOf(0, total - 1)
                if (into > 0) { frames += into - 1; frames += min(into, total - 1) }
                if (away > 0) { frames += max(0, total - away - 1); frames += total - away }
                // An opacity that moves by itself is followed frame by frame.
                if (own != null) frames += 0 until total
                keys[AnimatedProperty.Opacity] = KeyframeTrack(AnimatedProperty.Opacity, frames.map { f ->
                    Keyframe(us(f), mix(f) * TimelineOps.valueAt(listOfNotNull(own), AnimatedProperty.Opacity, us(f), c.transform.opacity), Easing.Linear)
                })
            }
            val image = asset?.kind == MediaKind.Image
            return c.copy(
                sourceInUs = if (image) 0 else max(0, Crossfades.lead(c, us(lead))),
                sourceOutUs = if (image) (us(total) * c.speed).toLong() else Crossfades.runOn(c, us(tail)),
                keyframes = keys.values.toList(),
                effects = if (AnimatedProperty.Volume in keys) c.effects.filterNot { it is AudioFadeEffect } else c.effects,
            )
        }

        private fun backdrop(piece: VideoFxLook.Piece) = piece.copy(clip = piece.clip.copy(
            id = "${piece.clip.id}~", muted = true, keyframes = piece.clip.keyframes.filter { it.property == AnimatedProperty.Opacity },
        ))
    }

    /** What part of the canvas a clip paints over the frames of a window. */
    private class Shown(p: Project, private val map: OccMapping, private val c: Clip, private val local: (Int) -> Long) {
        private val asset = TimelineOps.asset(p, c.assetId)
        private val solid = asset?.origin?.fix?.backdrop != Backdrop.Clear && c.transform.opacity >= 1.0 &&
            c.keyframes.none { t -> t.property == AnimatedProperty.Opacity && t.keyframes.any { it.value < 1.0 } } &&
            c.effects.none { it is FadeEffect }

        /** True when this clip, opaque, would leave nothing of [other] to see at [frame]. */
        fun hides(other: Shown, frame: Int): Boolean {
            if (!solid) return false
            if (c.blurFill > 0) return true
            val mine = region(frame) ?: return true
            val theirs = if (other.c.blurFill > 0) null else other.region(frame)
            return CANVAS.all { (x, y) -> (theirs != null && !theirs.holds(x, y, -EDGE)) || mine.holds(x, y, EDGE) }
        }

        private fun region(frame: Int): Region? {
            val src = OccMapping.Source(asset?.width ?: 0, asset?.height ?: 0)
            if (src.width <= 0 || src.height <= 0) return null
            val crop = c.crop ?: Crop()
            val g = map.geometry(TimelineOps.transformAt(c.transform, c.keyframes, local(frame)), c.crop, src)
            return Region(g, crop, map.canvas.first, map.canvas.second)
        }
    }

    /** A crop region as drawn: its centre, half sides and angle on the canvas. */
    private class Region(g: Geometry.Placed, crop: Crop, private val w: Double, private val h: Double) {
        private val r = g.rotation * PI / 180
        private val halfW = g.width * crop.width / 2; private val halfH = g.height * crop.height / 2
        private val ox = ((crop.left + crop.right) / 2 - 0.5) * g.width; private val oy = ((crop.top + crop.bottom) / 2 - 0.5) * g.height
        private val cx = g.centerX + ox * cos(r) - oy * sin(r); private val cy = g.centerY + ox * sin(r) + oy * cos(r)

        /** Whether the canvas point ([x], [y]), in fractions, lies inside, give or take [slack] of the canvas. */
        fun holds(x: Double, y: Double, slack: Double): Boolean {
            val dx = x * w - cx; val dy = y * h - cy
            return abs(dx * cos(r) + dy * sin(r)) <= halfW + slack * w && abs(-dx * sin(r) + dy * cos(r)) <= halfH + slack * h
        }
    }
}

private const val EDGE = 0.002
private val CANVAS = (0..GRID).flatMap { x -> (0..GRID).map { y -> x.toDouble() / GRID to y.toDouble() / GRID } }
private const val GRID = 40
