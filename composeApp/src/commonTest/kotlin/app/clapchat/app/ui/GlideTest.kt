package app.clapchat.app.ui

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GlideTest {
    /** How far Android's spline decay carries [speed] (dp/s), in dp: `AndroidFlingSpline` with its default friction. */
    private fun distance(speed: Float): Double {
        val rate = ln(0.78) / ln(0.9)
        val physical = 9.80665 * 39.37 * 160 * 0.84
        val friction = 0.015
        val l = ln(0.35 * speed / (friction * physical))
        return friction * physical * exp(rate / (rate - 1) * l)
    }

    /** Flicks at [speed] dp/s needed to cross [dp], each touching the timeline while it still glides at 40 % of its launch. */
    private fun flicks(dp: Double, speed: Float, launch: (Float, Float) -> Float): Int {
        var gone = 0.0
        var moving = 0f
        var n = 0
        while (gone < dp) {
            val v = launch(speed, moving)
            // What the glide has covered when it is down to 40 % of its speed: all but what it would still cover.
            gone += distance(v) - distance(v * 0.4f)
            moving = v * 0.4f
            n++
        }
        return n
    }

    @Test fun CC_GEST_07_aCalmReleaseGlidesAsItWasLetGo() {
        val glide = Glide()
        listOf(60f, 300f, 790f, -790f).forEach { assertEquals(it, glide.launch(it, 0f)) }
        // Even over a timeline still moving fast: slowing down is how one lands on a frame.
        assertEquals(400f, glide.launch(400f, 9_000f))
    }

    @Test fun CC_GEST_07_harderAndRepeatedFlicksGoFurther() {
        val glide = Glide()
        val once = glide.launch(3_000f, 0f)
        assertTrue(once > 3_000f)
        assertTrue(Glide().launch(4_000f, 0f) / 4_000f > once / 3_000f, "harder flick, more push")
        val twice = glide.launch(3_000f, once * 0.4f)
        val thrice = glide.launch(3_000f, twice * 0.4f)
        assertTrue(twice > once * 1.4f && thrice > twice * 1.2f, "$once $twice $thrice")
        assertTrue(generateSequence(once) { glide.launch(3_000f, it) }.take(30).last() <= Glide.MAX_SPEED)
    }

    @Test fun CC_GEST_07_turningBackStartsAfresh() {
        val glide = Glide()
        repeat(4) { glide.launch(3_000f, 5_000f) }
        assertEquals(-Glide().launch(3_000f, 0f), glide.launch(-3_000f, 5_000f))
    }

    @Test fun CC_GEST_07_aTenMinuteProjectTakesAFewFlicks() {
        val tenMinutes = 600 * 72.0 // at the zoom the editor opens with
        val before = flicks(tenMinutes, 3_000f) { v, _ -> v }
        val glide = Glide()
        val now = flicks(tenMinutes, 3_000f, glide::launch)
        println("flicks to cross ten minutes: $before before, $now now")
        assertTrue(now <= 5 && now * 4 <= before, "$before before, $now now")
    }
}
