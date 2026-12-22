package app.clapchat.shared.model

import kotlin.math.max
import kotlin.math.min

/**
 * The stretch of the timeline each crossfade really takes, the one rule the preview, the timeline and the export share.
 *
 * Both clips play through the whole window: the outgoing one runs on past its end and the incoming one starts before
 * its start, on footage the cut hides. The window sits centred on the cut; where one side has too little hidden footage
 * it moves to the other, and it gets shorter when both sides together have less than its length.
 */
object Crossfades {
    /** [outgoing] turns into [incoming] from [startUs] to [endUs]; the cut the timeline shows is at [cutUs]. */
    data class Window(val outgoing: Clip, val incoming: Clip, val startUs: Long, val cutUs: Long, val endUs: Long) {
        /** How much of the incoming clip shows at [atUs]: 0 before the window, 1 after it. */
        fun mix(atUs: Long): Double = ((atUs - startUs).toDouble() / (endUs - startUs)).coerceIn(0.0, 1.0)
    }

    fun windows(p: Project): List<Window> {
        val clips = TimelineOps.clips(p)
        var cut = 0L
        return clips.zipWithNext().mapNotNull { (out, inc) ->
            cut += out.durationUs
            val t = out.transitionOut?.takeIf { it.kind == TransitionKind.Crossfade } ?: return@mapNotNull null
            val (before, after) = split(t.durationUs, room(p, inc)?.first, room(p, out)?.second)
            if (before + after <= 0) null else Window(out, inc, cut - before, cut, cut + after)
        }
    }

    fun at(p: Project, atUs: Long): Window? = windows(p).firstOrNull { atUs >= it.startUs && atUs < it.endUs }

    /**
     * How much of a crossfade of [length] goes before the cut and how much after it, when the incoming clip can start
     * [before] earlier and the outgoing one run on for [after] (null: as long as needed). In any unit of time.
     */
    fun split(length: Long, before: Long?, after: Long?): Pair<Long, Long> {
        val canBefore = max(0, before ?: length); val canAfter = max(0, after ?: length)
        val late = min(length - length / 2, canAfter)
        val early = min(length - late, canBefore)
        return early to min(length - early, canAfter)
    }

    /**
     * Timeline time [c] could still play before its start and after its end; null for a still picture, which has no end.
     * With [runOn] and [lead], the only place that turns footage outside a clip's window into timeline time.
     */
    fun room(p: Project, c: Clip): Pair<Long, Long>? {
        val a = TimelineOps.asset(p, c.assetId) ?: return 0L to 0L
        if (a.kind == MediaKind.Image) return null
        return (c.sourceInUs / c.speedBefore).toLong() to (max(0, a.durationUs - c.sourceOutUs) / c.speedAfter).toLong()
    }

    /** The source time [us] of timeline time before the clip's start. */
    fun lead(c: Clip, us: Long): Long = c.sourceInUs - (us * c.speedBefore).toLong()

    /** The source time [us] of timeline time after the clip's end. */
    fun runOn(c: Clip, us: Long): Long = c.sourceOutUs + (us * c.speedAfter).toLong()

    /** Past its ends a clip goes on at the speed it has there. */
    private val Clip.speedBefore get() = speedCurve?.speedAt(sourceInUs) ?: speed
    private val Clip.speedAfter get() = speedCurve?.speedAt(sourceOutUs) ?: speed
}
