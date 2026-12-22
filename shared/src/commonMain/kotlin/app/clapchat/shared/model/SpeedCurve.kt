package app.clapchat.shared.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** A media window played at one speed or along a [SpeedCurve]: where source time falls on the timeline, and back. */
interface Retimed {
    val sourceInUs: Long
    val sourceOutUs: Long
    /** One speed for the whole window; not read while [speedCurve] is set. */
    val speed: Double
    val speedCurve: SpeedCurve?

    val sourceDurationUs: Long get() = sourceOutUs - sourceInUs
    val durationUs: Long get() = localAt(sourceOutUs)

    /** The offset from the item's start at which [sourceUs] plays; negative before the window. */
    fun localAt(sourceUs: Long): Long = speedCurve?.let { (it.clockUs(sourceUs.toDouble()) - it.clockUs(sourceInUs.toDouble())).toLong() }
        ?: ((sourceUs - sourceInUs) / speed).toLong()

    /** The source time that plays [localUs] after the item's start; goes on past the window at the speed of its edge. */
    fun sourceAt(localUs: Long): Long = speedCurve?.let { it.sourceUs(it.clockUs(sourceInUs.toDouble()) + localUs).toLong() }
        ?: (sourceInUs + (localUs * speed).toLong())

    fun speedAt(localUs: Long): Double = speedCurve?.speedAt(sourceAt(localUs)) ?: speed

    /** Source time over timeline time: the one number that says how fast the whole item is. */
    val averageSpeed: Double get() = if (speedCurve == null) speed else sourceDurationUs.toDouble() / max(1, durationUs)
}

/** Speed [speed] at source time [atUs]. */
@Serializable
data class SpeedPoint(val atUs: Long, val speed: Double)

/**
 * A speed that changes along a clip. The points sit on the source's own time, so trimming or splitting the clip
 * keeps every moment at its speed; past the first and the last one the speed stays theirs. Between two points it
 * glides, smooth at both ends, evenly in ratio (from 0.5x to 2x it passes 1x half-way).
 *
 * The glide is worked out once as [STEPS] short straight pieces, and those pieces are the curve for everybody: the
 * preview reads them here and the export writes the same ones into its renderer ([nodes]).
 */
@Serializable
data class SpeedCurve(val points: List<SpeedPoint>, val preset: SpeedPreset? = null) {
    init {
        require(points.size >= 2 && points.all { it.speed.isFinite() && it.speed > 0 } && points.zipWithNext().all { (a, b) -> a.atUs <= b.atUs }) {
            "A speed curve needs at least two points in order, with speeds above 0"
        }
    }

    /** Source time and timeline time (both in µs, the latter from the first point) where one straight piece meets the next. */
    class Nodes(val sourceUs: DoubleArray, val clockUs: DoubleArray)

    val nodes: Nodes by lazy {
        val source = ArrayList<Double>(); val clock = ArrayList<Double>()
        source += points.first().atUs.toDouble(); clock += 0.0
        points.zipWithNext().forEach { (a, b) ->
            val span = (b.atUs - a.atUs).toDouble()
            if (span <= 0) return@forEach
            for (k in 1..STEPS) {
                val v = glide(a.speed, b.speed, (k - 0.5) / STEPS)
                source += a.atUs + span * k / STEPS
                clock += clock.last() + span / STEPS / v
            }
        }
        Nodes(source.toDoubleArray(), clock.toDoubleArray())
    }

    /** Timeline time at which [sourceUs] plays, counted from the first point. */
    fun clockUs(sourceUs: Double): Double = map(sourceUs, nodes.sourceUs, nodes.clockUs, 1 / points.first().speed, 1 / points.last().speed)

    fun sourceUs(clockUs: Double): Double = map(clockUs, nodes.clockUs, nodes.sourceUs, points.first().speed, points.last().speed)

    fun speedAt(sourceUs: Long): Double {
        val i = points.indexOfLast { it.atUs <= sourceUs }
        if (i < 0) return points.first().speed
        val b = points.getOrNull(i + 1) ?: return points.last().speed
        val a = points[i]
        return glide(a.speed, b.speed, (sourceUs - a.atUs).toDouble() / max(1, b.atUs - a.atUs))
    }

    private fun map(x: Double, xs: DoubleArray, ys: DoubleArray, before: Double, after: Double): Double {
        if (x <= xs.first()) return ys.first() + (x - xs.first()) * before
        if (x >= xs.last()) return ys.last() + (x - xs.last()) * after
        var lo = 0; var hi = xs.size - 1
        while (hi - lo > 1) { val mid = (lo + hi) / 2; if (xs[mid] <= x) lo = mid else hi = mid }
        return ys[lo] + (ys[hi] - ys[lo]) * (x - xs[lo]) / (xs[hi] - xs[lo])
    }

    /** The curve over [inUs]..[outUs] alone: a point on each edge and those between, as the speed panel shows it. */
    fun windowed(inUs: Long, outUs: Long): SpeedCurve {
        if (points.first().atUs == inUs && points.last().atUs == outUs) return this
        val gap = minGapUs(outUs - inUs)
        val inside = points.filter { it.atUs in (inUs + gap)..(outUs - gap) }
        return copy(points = listOf(SpeedPoint(inUs, speedAt(inUs))) + inside + SpeedPoint(outUs, speedAt(outUs)))
    }

    /** The same shape for media whose window [toInUs]..[toOutUs] shows what [fromInUs]..[fromOutUs] did here. */
    fun moved(fromInUs: Long, fromOutUs: Long, toInUs: Long, toOutUs: Long): SpeedCurve {
        if (fromInUs == toInUs && fromOutUs == toOutUs || fromOutUs <= fromInUs) return this
        val k = (toOutUs - toInUs).toDouble() / (fromOutUs - fromInUs)
        return copy(points = points.map { it.copy(atUs = toInUs + ((it.atUs - fromInUs) * k).toLong()) })
    }

    /** The same shape backwards, for media that plays that window from its end. */
    fun mirrored(fromInUs: Long, fromOutUs: Long, toInUs: Long, toOutUs: Long): SpeedCurve =
        SpeedCurve(points.asReversed().map { it.copy(atUs = fromInUs + fromOutUs - it.atUs) }).moved(fromInUs, fromOutUs, toInUs, toOutUs)

    /** A new point at [atUs], on the curve as it is; null where there is no room for one. */
    fun withPoint(atUs: Long): SpeedCurve? {
        val gap = minGapUs(points.last().atUs - points.first().atUs)
        if (points.size >= Limits.MAX_CURVE_POINTS || atUs <= points.first().atUs || atUs >= points.last().atUs) return null
        if (points.any { abs(it.atUs - atUs) < gap }) return null
        return SpeedCurve((points + SpeedPoint(atUs, speedAt(atUs))).sortedBy { it.atUs })
    }

    /** Without point [index]; the two edges stay. */
    fun withoutPoint(index: Int): SpeedCurve? =
        if (index !in 1 until points.lastIndex) null else SpeedCurve(points.filterIndexed { i, _ -> i != index })

    /** Point [index] at [speed] and, unless it is an edge, at [atUs], never past its neighbours. */
    fun movePoint(index: Int, atUs: Long, speed: Double): SpeedCurve {
        val gap = minGapUs(points.last().atUs - points.first().atUs)
        val at = if (index == 0 || index == points.lastIndex) points[index].atUs
        else atUs.coerceIn(points[index - 1].atUs + gap, max(points[index - 1].atUs + gap, points[index + 1].atUs - gap))
        return SpeedCurve(points.mapIndexed { i, p -> if (i == index) SpeedPoint(at, clamp(speed)) else p })
    }

    /** What a document may hold: speeds in range, points in order, two at least; null when there is no curve in it. */
    fun clamped(): SpeedCurve? {
        val clean = points.distinctBy { it.atUs }.take(Limits.MAX_CURVE_POINTS)
        if (clean.size < 2) return null
        val fixed = clean.map { it.copy(speed = clamp(it.speed)) }
        return if (fixed == points) this else copy(points = fixed)
    }

    companion object {
        /** Straight pieces between two points. */
        const val STEPS = 24

        fun clamp(speed: Double) = speed.coerceIn(Limits.MIN_CURVE_SPEED, Limits.MAX_CURVE_SPEED)

        fun flat(inUs: Long, outUs: Long, speed: Double) = SpeedCurve(listOf(SpeedPoint(inUs, clamp(speed)), SpeedPoint(outUs, clamp(speed))))

        /** Points closer than this could not be told apart by a finger. */
        private fun minGapUs(spanUs: Long) = max(1, min(spanUs / 25, 100_000))

        private fun glide(a: Double, b: Double, f: Double): Double {
            val s = f * f * (3 - 2 * f)
            return exp(ln(a) + (ln(b) - ln(a)) * s)
        }
    }
}

/** Ready-made curves: speed at a fraction of the clip. */
@Serializable
enum class SpeedPreset(vararg shape: Pair<Double, Double>) {
    @SerialName("montage") Montage(0.0 to 0.8, 0.2 to 3.0, 0.42 to 0.5, 0.6 to 0.5, 0.8 to 3.0, 1.0 to 0.8),
    @SerialName("hero") Hero(0.0 to 2.5, 0.3 to 2.5, 0.45 to 0.4, 0.6 to 0.4, 0.75 to 2.0, 1.0 to 2.0),
    @SerialName("bullet") Bullet(0.0 to 4.0, 0.36 to 4.0, 0.46 to 0.25, 0.56 to 0.25, 0.66 to 4.0, 1.0 to 4.0),
    @SerialName("jump") Jump(0.0 to 1.0, 0.38 to 1.0, 0.5 to 5.0, 0.62 to 1.0, 1.0 to 1.0),
    @SerialName("ramp-in") RampIn(0.0 to 4.0, 0.35 to 3.0, 0.6 to 1.0, 1.0 to 1.0),
    @SerialName("ramp-out") RampOut(0.0 to 1.0, 0.4 to 1.0, 0.65 to 3.0, 1.0 to 4.0);

    val shape: List<Pair<Double, Double>> = shape.toList()

    fun curve(inUs: Long, outUs: Long) = SpeedCurve(shape.map { (at, v) -> SpeedPoint(inUs + ((outUs - inUs) * at).toLong(), v) }, this)
}
