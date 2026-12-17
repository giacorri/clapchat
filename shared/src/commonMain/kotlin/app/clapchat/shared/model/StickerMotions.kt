package app.clapchat.shared.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * How a sticker arrives and leaves, as keyframes on top of its own: the preview animates the sticker with
 * [keyframes] and the export sends the same keyframes, so both move alike. The motion is sampled every
 * [SAMPLE_US] with straight lines between, which the export renderer draws exactly.
 */
object StickerMotions {
    /** Longest an entrance or an exit takes; a short sticker shares its length between the two. */
    const val LENGTH_US = 400_000L
    const val SAMPLE_US = 1_000_000L / 30

    /** The motions offered, in the order they are shown. */
    val ALL = listOf(StickerMotion.None, StickerMotion.Pop, StickerMotion.Fade, StickerMotion.Slide)

    /** How far a sliding sticker travels, as a fraction of the frame's width. */
    const val SLIDE = 0.3

    fun inLength(s: StickerItem): Long = if (s.motionIn == StickerMotion.None) 0 else min(LENGTH_US, s.durationUs / 2)
    fun outLength(s: StickerItem): Long = if (s.motionOut == StickerMotion.None) 0 else min(LENGTH_US, s.durationUs / 2)

    /** The sticker's keyframes with its entrance and exit worked in; its own keyframes when it has neither. */
    fun keyframes(s: StickerItem): List<KeyframeTrack> {
        val lin = inLength(s); val lout = outLength(s)
        if (lin == 0L && lout == 0L) return s.keyframes
        val d = s.durationUs
        val times = mutableSetOf<Long>()
        fun samples(from: Long, to: Long): List<Long> {
            val n = max(1, ((to - from).toDouble() / SAMPLE_US).roundToInt())
            return (0..n).map { from + (to - from) * it / n }
        }
        if (lin > 0) times += samples(0, lin)
        if (lout > 0) times += samples(d - lout, d)
        // A curved stretch of the sticker's own keyframes that a motion cuts into is drawn as straight lines between
        // samples too, so it keeps its shape.
        val curved = s.keyframes.flatMap { t -> t.keyframes.zipWithNext().filter { (a, b) -> a.easing != Easing.Linear && times.any { it > a.atUs && it < b.atUs } } }
            .map { (a, b) -> a.atUs to b.atUs }
        curved.forEach { (a, b) -> times += samples(a, b) }
        TimelineOps.keyframeTimes(s.keyframes).filter { it in 0..d }.forEach { times += it }
        // The look before and after the motion holds at the item's edges.
        times += 0L; times += d
        fun straight(at: Long) = (lin > 0 && at < lin) || (lout > 0 && at >= d - lout && at < d) || curved.any { (a, b) -> at >= a && at < b }
        val keys = times.filter { it in 0..d }.sorted().map { at -> at to at(s, at) }
        return TimelineOps.KEYED.map { prop ->
            KeyframeTrack(prop, keys.map { (at, t) ->
                val easing = if (straight(at)) Easing.Linear
                else TimelineOps.easingAt(s.keyframes, at) ?: TimelineOps.keyframeTimes(s.keyframes).lastOrNull { it <= at }?.let { TimelineOps.easingAt(s.keyframes, it) } ?: Easing.Linear
                Keyframe(at, value(t, prop), easing)
            })
        }
    }

    /** The sticker's look at item-local [atUs]: its own keyframes, then the entrance or exit. */
    fun at(s: StickerItem, atUs: Long): Transform {
        val base = TimelineOps.transformAt(s.transform, s.keyframes, atUs)
        val lin = inLength(s); val lout = outLength(s)
        var t = base
        if (lin > 0 && atUs < lin) t = apply(t, s.motionIn, (atUs.toDouble() / lin).coerceIn(0.0, 1.0), entering = true)
        if (lout > 0 && atUs > s.durationUs - lout) t = apply(t, s.motionOut, ((s.durationUs - atUs).toDouble() / lout).coerceIn(0.0, 1.0), entering = false)
        return t
    }

    /** [t] at progress [u] of a motion: 0 = gone, 1 = fully there. An exit plays an entrance backwards. */
    private fun apply(t: Transform, m: StickerMotion, u: Double, entering: Boolean): Transform = when (m) {
        StickerMotion.None -> t
        StickerMotion.Fade -> t.copy(opacity = t.opacity * smooth(u))
        // Grows past its size and settles back, fading in over the first third.
        StickerMotion.Pop -> t.copy(scale = t.scale * (0.3 + 0.7 * backOut(u)), opacity = t.opacity * min(1.0, u * 3))
        // Comes in from the left and leaves to the right.
        StickerMotion.Slide -> {
            val off = SLIDE * (1 - cubicOut(u))
            t.copy(x = t.x + if (entering) -off else off, opacity = t.opacity * min(1.0, u * 2))
        }
    }

    private fun value(t: Transform, p: AnimatedProperty) = when (p) {
        AnimatedProperty.X -> t.x; AnimatedProperty.Y -> t.y; AnimatedProperty.Scale -> t.scale
        AnimatedProperty.Rotation -> t.rotation; AnimatedProperty.Opacity -> t.opacity; AnimatedProperty.Volume -> 1.0
    }

    private fun smooth(u: Double) = u * u * (3 - 2 * u)
    private fun cubicOut(u: Double) = 1 - (1 - u).pow(3)
    private fun backOut(u: Double): Double {
        val c1 = 1.70158; val c3 = c1 + 1
        return 1 + c3 * (u - 1).pow(3) + c1 * (u - 1).pow(2)
    }
}
