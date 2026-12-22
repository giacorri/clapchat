package app.clapchat.server.tools

import app.clapchat.shared.api.Caption
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.model.Word
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The pure parts of the tools: no processes, no files, so they are easy to test. */
object ToolMath {
    /** [w] x [h] scaled down (never up) so the longer side is at most [longSide], both even as video encoders need. */
    fun evenFit(w: Int, h: Int, longSide: Int): Pair<Int, Int> {
        val k = minOf(1.0, longSide.toDouble() / maxOf(w, h, 1))
        fun even(v: Double) = maxOf(2, (v / 2).toInt() * 2)
        return even(w * k) to even(h * k)
    }

    /** Silences reported by ffmpeg's silencedetect, as (start, end) seconds; an open one ends at [length]. */
    fun parseSilences(stderr: String, length: Double): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var start: Double? = null
        for (line in stderr.lineSequence()) {
            Regex("silence_start: (-?[0-9.]+)").find(line)?.let { start = it.groupValues[1].toDouble().coerceAtLeast(0.0) }
            Regex("silence_end: (-?[0-9.]+)").find(line)?.let { m ->
                start?.let { out += it to min(m.groupValues[1].toDouble(), length) }
                start = null
            }
        }
        start?.let { out += it to length }
        return out
    }

    /**
     * Turns silences inside a window of [length] seconds into cuts that keep [pad] seconds of air next
     * to speech; a silence touching an edge of the window is cut to that edge. Cuts under [minCut] go.
     */
    fun silenceCuts(silences: List<Pair<Double, Double>>, length: Double, pad: Double = 0.12, minCut: Double = 0.1): List<Pair<Double, Double>> =
        silences.mapNotNull { (s, e) ->
            val a = if (s <= EDGE) 0.0 else s + pad
            val b = if (e >= length - EDGE) length else e - pad
            (a to b).takeIf { b - a >= minCut }
        }

    /** Hesitations to cut, by language; "*" applies to every language. */
    val FILLERS: Map<String, Set<String>> = mapOf(
        "*" to setOf("um", "umm", "uhm", "uh", "uhh", "hmm", "hm", "mm", "mmm", "mhm", "er", "erm", "ehm", "eh", "ehh", "ah"),
        "it" to setOf("em", "emm", "ehmm", "mh", "ehmmm"),
        "en" to setOf("uhmm", "ummm"),
    )

    fun isFiller(word: String, language: String?): Boolean {
        val w = word.lowercase().trim().trim { !it.isLetter() }
        if (w.isEmpty()) return false
        return w in FILLERS.getValue("*") || (language != null && w in (FILLERS[language] ?: emptySet()))
    }

    /** Sorted union of [ranges]: overlapping or touching ranges become one. */
    fun merge(ranges: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        for (r in ranges.filter { it.second > it.first }.sortedBy { it.first }) {
            val last = out.lastOrNull()
            if (last != null && r.first <= last.second + 0.02) out[out.lastIndex] = last.first to max(last.second, r.second) else out += r
        }
        return out
    }

    fun toSource(cuts: List<Pair<Double, Double>>, sourceInUs: Long) =
        cuts.map { (a, b) -> SourceRange(sourceInUs + (a * 1e6).roundToLong(), sourceInUs + (b * 1e6).roundToLong()) }

    /**
     * Words in timeline time grouped into short captions: at most [maxWords] words and [maxUs] long,
     * breaking after punctuation and at pauses longer than [pauseUs]. Caption words are relative to the caption.
     */
    fun captions(words: List<Word>, maxWords: Int = 3, maxUs: Long = 1_600_000, pauseUs: Long = 450_000, minUs: Long = 500_000): List<Caption> {
        val groups = ArrayList<MutableList<Word>>()
        for (w in words.sortedBy { it.startUs }) {
            val g = groups.lastOrNull()
            val breakHere = g == null || g.size >= maxWords || w.endUs - g.first().startUs > maxUs ||
                w.startUs - g.last().endUs > pauseUs || g.last().text.last() in BREAKS
            if (breakHere) groups += mutableListOf(w) else g!! += w
        }
        return groups.mapIndexed { i, g ->
            val start = g.first().startUs
            val nextStart = groups.getOrNull(i + 1)?.first()?.startUs ?: Long.MAX_VALUE
            val end = min(max(g.last().endUs, start + minUs), max(g.last().endUs, nextStart))
            Caption(
                text = g.joinToString(" ") { it.text }.trimEnd(',', '.', ';', ':'),
                startUs = start, endUs = end,
                words = g.map { Word(it.text, it.startUs - start, it.endUs - start) },
            )
        }
    }

    /** How a view can move over a picture that covers the frame: along [axis] ("x", "y", or null when it already fits), [zoom] times the frame long there. */
    data class Room(val axis: String?, val zoom: Double)

    /** A picture less than 1 % longer than the frame counts as fitting: phones round their sizes. */
    fun room(srcW: Double, srcH: Double, outW: Int, outH: Int): Room {
        val cover = max(outW / srcW, outH / srcH)
        val x = srcW * cover / outW
        val y = srcH * cover / outH
        return if (x > 1.01) Room("x", x) else if (y > 1.01) Room("y", y) else Room(null, 1.0)
    }

    /**
     * Keyframes of an item's position along the axis of [zoom] ([Room]) that keep the subject in view the way a calm
     * camera operator would. [samples] are taken every 1/[fps] s of source time, for a clip playing at [speed]; times are
     * item-local timeline times, and the calm is measured there, so a sped-up clip does not swing faster.
     *
     * The view may leave the subject up to [SLACK] of the frame off centre; within that it moves as little and as slowly
     * as it can, so small movements move nothing, and it never goes faster than [MAX_PAN] or past the picture's edge.
     */
    fun reframe(samples: List<TrackSample>, fps: Double, zoom: Double, speed: Double, lengthUs: Long): List<Keyframe> =
        reframe(samples, fps, zoom, lengthUs) { it * speed }

    /** [sourceS]: seconds into the clip's source, where [samples] start, for seconds into the clip on the timeline. */
    fun reframe(samples: List<TrackSample>, fps: Double, zoom: Double, lengthUs: Long, sourceS: (Double) -> Double): List<Keyframe> {
        if (zoom <= 1.0 || samples.isEmpty() || lengthUs <= 0) return emptyList()
        val half = (1 - 1 / zoom) / 2
        val known = fill(samples.map { it.at })
        val n = max(2, ceil(lengthUs / 1e6 / PATH_STEP_S).toInt() + 1)
        val step = lengthUs / 1e6 / (n - 1)
        fun source(i: Int) = (sourceS(i * step) * fps).coerceIn(0.0, samples.lastIndex.toDouble())
        val subject = smooth(DoubleArray(n) { i ->
            val a = source(i).toInt(); val b = min(a + 1, samples.lastIndex); val f = source(i) - a
            known[a] * (1 - f) + known[b] * f
        }, 0.25 / step)
        // Where the subject is past what the view can reach, the view waits at the edge.
        fun reach(at: Double) = at.coerceIn(0.5 - half, 0.5 + half)
        val slack = DoubleArray(n) { i -> if (samples[source(i).roundToInt()].seen) SLACK / zoom else 1.0 }
        val aim = DoubleArray(n) { reach(subject[it]) }
        val from = DoubleArray(n) { reach(subject[it] - slack[it]) }
        val to = DoubleArray(n) { reach(subject[it] + slack[it]) }
        val path = limitPan(smooth(calm(aim, from, to, CALM_S / step), 0.35 / step), MAX_PAN / zoom * step)
        val at = LongArray(n) { i -> if (i == n - 1) lengthUs else (i * step * 1e6).roundToLong() }
        val position = DoubleArray(n) { i -> 0.5 - (path[i] - 0.5) * zoom }
        // A drift nobody would notice is no movement.
        if (position.max() - position.min() < 0.01) return listOf(Keyframe(0, position.average()))
        return thin(position, 0.001).map { Keyframe(at[it], position[it]) }
    }

    /**
     * The path closest to [aim] that also moves the least ([calm] samples is how far a movement spreads), kept between
     * [from] and [to]: min sum (p - aim)^2 + calm^2 * (p' )^2, a convex problem solved by projected over-relaxation.
     */
    private fun calm(aim: DoubleArray, from: DoubleArray, to: DoubleArray, calm: Double): DoubleArray {
        val p = aim.copyOf()
        val w = calm * calm
        val omega = 2 / (1 + 1 / calm.coerceAtLeast(1.0))
        repeat(2000) {
            var moved = 0.0
            for (i in p.indices) {
                var sum = aim[i]; var weight = 1.0
                if (i > 0) { sum += w * p[i - 1]; weight += w }
                if (i < p.lastIndex) { sum += w * p[i + 1]; weight += w }
                val next = (p[i] + omega * (sum / weight - p[i])).coerceIn(from[i], to[i])
                moved = max(moved, abs(next - p[i]))
                p[i] = next
            }
            if (moved < 1e-7) return p
        }
        return p
    }

    /** [p] with steps of at most [most]: half early, half late, so a jump becomes an even pan around its moment. */
    private fun limitPan(p: DoubleArray, most: Double): DoubleArray {
        val late = p.copyOf(); val early = p.copyOf()
        for (i in 1..p.lastIndex) late[i] = p[i].coerceIn(late[i - 1] - most, late[i - 1] + most)
        for (i in p.lastIndex - 1 downTo 0) early[i] = p[i].coerceIn(early[i + 1] - most, early[i + 1] + most)
        return DoubleArray(p.size) { (late[it] + early[it]) / 2 }
    }

    /** The indices of [v] that a line through them follows within [tolerance] (Ramer, Douglas and Peucker). */
    private fun thin(v: DoubleArray, tolerance: Double): List<Int> {
        fun between(a: Int, b: Int): List<Int> {
            val far = (a + 1 until b).maxByOrNull { abs(v[it] - (v[a] + (v[b] - v[a]) * (it - a) / (b - a))) } ?: return emptyList()
            if (abs(v[far] - (v[a] + (v[b] - v[a]) * (far - a) / (b - a))) <= tolerance) return emptyList()
            return between(a, far) + far + between(far, b)
        }
        return listOf(0) + between(0, v.lastIndex) + v.lastIndex
    }

    /** Missing samples take the value interpolated between their neighbours (held at the ends; centre if none). */
    fun fill(samples: List<Double?>): DoubleArray {
        val known = samples.indices.filter { samples[it] != null }
        if (known.isEmpty()) return DoubleArray(samples.size) { 0.5 }
        return DoubleArray(samples.size) { i ->
            samples[i] ?: run {
                val before = known.lastOrNull { it < i }
                val after = known.firstOrNull { it > i }
                when {
                    before == null -> samples[after!!]!!
                    after == null -> samples[before]!!
                    else -> samples[before]!! + (samples[after]!! - samples[before]!!) * (i - before).toDouble() / (after - before)
                }
            }
        }
    }

    /** Gaussian smoothing with [sigma] in samples, edges handled by renormalising the kernel. */
    fun smooth(v: DoubleArray, sigma: Double): DoubleArray {
        if (sigma < 0.5) return v
        val radius = (sigma * 3).toInt()
        val k = DoubleArray(2 * radius + 1) { exp(-((it - radius) * (it - radius)) / (2 * sigma * sigma)) }
        return DoubleArray(v.size) { i ->
            var sum = 0.0; var weight = 0.0
            for (j in -radius..radius) {
                val n = i + j
                if (n in v.indices) { sum += v[n] * k[j + radius]; weight += k[j + radius] }
            }
            sum / weight
        }
    }

    /** "14.2 s" / "0.4 s" */
    fun seconds(us: Long): String = "%.1f s".format(java.util.Locale.ROOT, us / 1e6)

    /** How far from the frame's centre the subject may be before the view follows, in frames. */
    const val SLACK = 0.15
    /** The fastest the view moves, in frames a second. */
    const val MAX_PAN = 0.5
    /** Movements spread over about this long. */
    private const val CALM_S = 1.5
    private const val PATH_STEP_S = 0.125
    private const val EDGE = 0.02
    private val BREAKS = setOf('.', ',', '!', '?', ';', ':', '…')
}
