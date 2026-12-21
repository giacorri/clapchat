package app.clapchat.server.tools

import app.clapchat.shared.api.Caption
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.model.Word
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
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

    /**
     * Horizontal keyframes that keep a subject at source fraction u (one per sample, [samples] taken
     * every 1/[fps] s of source time, null when nothing was found) centred in an output of
     * [outW]x[outH] showing a [srcW]x[srcH] source with "cover" fit. Times are item-local timeline
     * times for a clip playing at [speed]. Returns no keyframes when the source already fits.
     */
    fun reframe(samples: List<Double?>, fps: Double, srcW: Int, srcH: Int, outW: Int, outH: Int, speed: Double,
                lengthUs: Long, stepUs: Long = 500_000, smoothS: Double = 0.6): List<Keyframe> {
        val r = srcW * max(outW.toDouble() / srcW, outH.toDouble() / srcH) / outW
        if (r <= 1.0001 || samples.isEmpty()) return emptyList()
        val u = smooth(fill(samples), smoothS * fps)
        val limit = (r - 1) / 2
        fun uAt(sourceS: Double): Double {
            val i = sourceS * fps
            val a = i.toInt().coerceIn(0, u.lastIndex)
            val b = (a + 1).coerceAtMost(u.lastIndex)
            val f = (i - a).coerceIn(0.0, 1.0)
            return u[a] * (1 - f) + u[b] * f
        }
        val out = ArrayList<Keyframe>()
        var t = 0L
        while (true) {
            val at = min(t, lengthUs)
            val x = 0.5 - (uAt(at / 1e6 * speed) - 0.5) * r
            out += Keyframe(at, 0.5 + (x - 0.5).coerceIn(-limit, limit))
            if (at >= lengthUs) break
            t += stepUs
        }
        // Keyframes that change nothing visible only clutter the timeline.
        return out.filterIndexed { i, k -> i == 0 || i == out.lastIndex || abs(k.value - out[i - 1].value) > 1e-4 || abs(k.value - out[i + 1].value) > 1e-4 }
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

    private const val EDGE = 0.02
    private val BREAKS = setOf('.', ',', '!', '?', ';', ':', '…')
}
