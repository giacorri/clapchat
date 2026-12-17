package app.clapchat.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextSnapTest {
    // A 400 x 700 px frame, a 100 x 40 px text, an 8 px reach.
    private fun snap(x: Double, y: Double, rotation: Double = 0.0) = snapText(x, y, 100.0, 40.0, rotation, 400.0, 700.0, 8.0)

    @Test fun CC_GEST_08_aTextNearTheCentreSnapsOntoIt() {
        val s = snap(0.5 + 6 / 400.0, 0.5 - 5 / 700.0)
        assertEquals(0.5, s.x); assertEquals(0.5, s.y)
        assertEquals(listOf(0.5), s.xs); assertEquals(listOf(0.5), s.ys)
        val free = snap(0.5 + 12 / 400.0, 0.3)
        assertEquals(0.5 + 12 / 400.0, free.x); assertTrue(free.xs.isEmpty() && free.ys.isEmpty())
    }

    @Test fun CC_GEST_08_aTextNearTheSafeEdgeStopsWithItsSideOnTheMargin() {
        // Left side 5 px past the 20 px margin: the centre goes to margin + half the width.
        val s = snap((20 + 50 - 5) / 400.0, 0.3)
        assertEquals((20 + 50) / 400.0, s.x, 1e-9)
        assertEquals(listOf(0.05), s.xs)
        // A quarter turn swaps the sides: the bottom edge now holds 100 px of height.
        val turned = snap(0.4, (700 - 35 - 50 + 4) / 700.0, rotation = 90.0)
        assertEquals((700 - 35 - 50) / 700.0, turned.y, 1e-9)
        assertEquals(listOf(0.95), turned.ys)
    }

    @Test fun CC_GEST_08_theAngleSnapsToQuarterTurnsAndTicksOnlyWhenItArrives() {
        assertEquals(0.0, snap(0.3, 0.3, rotation = 3.0).rotation)
        assertEquals(90.0, snap(0.3, 0.3, rotation = 93.5).rotation)
        assertEquals(-90.0, snap(0.3, 0.3, rotation = 268.0).rotation)
        assertEquals(20.0, snap(0.3, 0.3, rotation = 20.0).rotation)
        val off = snap(0.3, 0.3, rotation = 20.0)
        val on = snap(0.3, 0.3, rotation = 2.0)
        assertTrue(on.newlyHolds(off))
        assertFalse(on.newlyHolds(on), "holding a snap does not tick again")
    }
}
