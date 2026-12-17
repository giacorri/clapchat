package app.clapchat.shared.model

import kotlin.math.abs

/**
 * The shape of each [Easing] between two keyframes: the CSS timing curves (ease-in = cubic-bezier(0.42, 0, 1, 1),
 * ease-out = (0, 0, 0.58, 1), ease-in-out = (0.42, 0, 0.58, 1)), which is what the export renderer uses, so the
 * preview moves exactly as the exported video.
 */
object KeyframeCurves {
    /** Eased progress for linear progress [t] in 0..1. */
    fun ease(t: Double, easing: Easing): Double {
        val p = t.coerceIn(0.0, 1.0)
        val (x1, y1, x2, y2) = when (easing) {
            Easing.Linear -> return p
            Easing.EaseIn -> listOf(0.42, 0.0, 1.0, 1.0)
            Easing.EaseOut -> listOf(0.0, 0.0, 0.58, 1.0)
            Easing.EaseInOut -> listOf(0.42, 0.0, 0.58, 1.0)
        }
        return bezier(y1, y2, solve(p, x1, x2))
    }

    /** One coordinate of a cubic bezier from 0 to 1 with control values [c1] and [c2]. */
    private fun bezier(c1: Double, c2: Double, s: Double): Double {
        val u = 1 - s
        return 3 * u * u * s * c1 + 3 * u * s * s * c2 + s * s * s
    }

    private fun slope(c1: Double, c2: Double, s: Double): Double {
        val u = 1 - s
        return 3 * u * u * c1 + 6 * u * s * (c2 - c1) + 3 * s * s * (1 - c2)
    }

    /** The curve parameter whose x is [x]: Newton steps, then bisection where the slope is flat. */
    private fun solve(x: Double, x1: Double, x2: Double): Double {
        var s = x
        repeat(8) {
            val err = bezier(x1, x2, s) - x
            if (abs(err) < 1e-7) return s
            val d = slope(x1, x2, s)
            if (abs(d) < 1e-6) return@repeat
            s = (s - err / d).coerceIn(0.0, 1.0)
        }
        var lo = 0.0; var hi = 1.0
        s = x
        repeat(40) {
            val v = bezier(x1, x2, s)
            if (abs(v - x) < 1e-7) return s
            if (v < x) lo = s else hi = s
            s = (lo + hi) / 2
        }
        return s
    }

    /** The easings offered to the user, in the order they are shown. */
    val ALL = listOf(Easing.Linear, Easing.EaseIn, Easing.EaseOut, Easing.EaseInOut)
}
