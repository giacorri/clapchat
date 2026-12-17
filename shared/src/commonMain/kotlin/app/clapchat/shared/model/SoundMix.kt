package app.clapchat.shared.model

import kotlin.math.max
import kotlin.math.min

/**
 * How loud each sound is at each moment, read by both renderers: the phone's preview samples [gainAt] as it
 * plays, the export sends [duckCurve] as volume keyframes and the fades as the backend's own fades. Both
 * shapes are straight lines between points, so the two agree everywhere.
 */
object SoundMix {

    /** The stretches of timeline where a voice-over plays, merged when they come closer than two ramps. */
    fun voiceSpans(p: Project): List<LongRange> {
        val spans = TimelineOps.sounds(p).filter { it.role == AudioRole.Voice && !it.muted && it.volume > 0 }
            .map { it.startUs to it.startUs + it.durationUs }.sortedBy { it.first }
        val merged = mutableListOf<Pair<Long, Long>>()
        for ((s, e) in spans) {
            val last = merged.lastOrNull()
            if (last != null && s - last.second <= 2 * Limits.DUCK_RAMP_US) merged[merged.lastIndex] = last.first to max(last.second, e)
            else merged += s to e
        }
        return merged.map { it.first..it.second }
    }

    /**
     * The sound's volume over its own time (0 = its start) with the steps down under voices, as points joined by
     * straight lines; empty when the level never changes, so a plain sound is sent as a plain volume.
     */
    fun duckCurve(p: Project, a: AudioItem): List<Pair<Long, Double>> {
        if (!a.duckUnderVoice || a.role == AudioRole.Voice) return emptyList()
        val start = a.startUs; val end = a.startUs + a.durationUs
        val spans = voiceSpans(p).filter { it.first < end + Limits.DUCK_RAMP_US && it.last > start - Limits.DUCK_RAMP_US }
        if (spans.isEmpty()) return emptyList()
        val low = a.volume * Limits.DUCK_LEVEL
        val points = mutableListOf<Pair<Long, Double>>()
        for (s in spans) {
            points += s.first - Limits.DUCK_RAMP_US to a.volume
            points += s.first to low
            points += s.last to low
            points += s.last + Limits.DUCK_RAMP_US to a.volume
        }
        val local = points.map { (t, v) -> t - start to v }
        // Cut to the sound's own length, with the level the line has at each end.
        val len = a.durationUs
        val inside = local.filter { it.first in 0..len }.toMutableList()
        if (inside.firstOrNull()?.first != 0L) inside.add(0, 0L to levelOn(local, 0, a.volume))
        if (inside.last().first != len) inside += len to levelOn(local, len, a.volume)
        return inside.distinctBy { it.first }
    }

    /** Gain at [localUs] into the sound: volume, steps under voices and fades in and out, as the export plays it. */
    fun gainAt(p: Project, a: AudioItem, localUs: Long): Double = gainAt(a, duckCurve(p, a), localUs)

    /** [gainAt] with the sound's [duckCurve] worked out once, for a player that asks many times a second. */
    fun gainAt(a: AudioItem, curve: List<Pair<Long, Double>>, localUs: Long): Double {
        if (a.muted) return 0.0
        val level = if (curve.isEmpty()) a.volume else levelOn(curve, localUs, a.volume)
        return level * fadeFactor(a, localUs)
    }

    /** The same shape as the backend's fade: the lower of the two ramps, never past 0..1. */
    fun fadeFactor(a: AudioItem, localUs: Long): Double {
        val f = a.effects.filterIsInstance<AudioFadeEffect>().firstOrNull() ?: return 1.0
        var k = 1.0
        if (f.inUs > 0) k = min(k, localUs.toDouble() / f.inUs)
        if (f.outUs > 0) k = min(k, (a.durationUs - localUs).toDouble() / f.outUs)
        return k.coerceIn(0.0, 1.0)
    }

    private fun levelOn(points: List<Pair<Long, Double>>, t: Long, otherwise: Double): Double {
        if (points.isEmpty()) return otherwise
        if (t <= points.first().first) return points.first().second
        if (t >= points.last().first) return points.last().second
        val i = points.indexOfFirst { it.first > t }
        val (t0, v0) = points[i - 1]; val (t1, v1) = points[i]
        return if (t1 == t0) v1 else v0 + (v1 - v0) * (t - t0).toDouble() / (t1 - t0)
    }
}
