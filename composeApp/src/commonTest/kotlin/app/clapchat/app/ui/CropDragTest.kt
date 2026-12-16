package app.clapchat.app.ui

import app.clapchat.shared.model.Crop
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CropDragTest {
    private fun near(a: Double, b: Double) = assertTrue(abs(a - b) < 1e-9, "$a != $b")

    @Test
    fun CC_CANVAS_03_freeSideMovesOnlyThatSide() {
        val c = dragCrop(Crop(), Grab.L, 0.2, 0.3, lock = null, srcAspect = 16.0 / 9)
        assertEquals(Crop(0.2, 0.0, 1.0, 1.0), c)
    }

    @Test
    fun CC_CANVAS_03_sideStopsAtTheMinimumSize() {
        val c = dragCrop(Crop(0.4, 0.0, 0.6, 1.0), Grab.R, -0.5, 0.0, lock = null, srcAspect = 1.0)
        near(c.right - c.left, 0.08)
    }

    @Test
    fun CC_CANVAS_03_moveStaysInsideThePicture() {
        val c = dragCrop(Crop(0.1, 0.1, 0.5, 0.5), Grab.Move, -0.3, 0.9, lock = null, srcAspect = 1.0)
        assertEquals(Crop(0.0, 0.6, 0.4, 1.0), c)
    }

    @Test
    fun CC_CANVAS_03_lockedCornerKeepsTheRatioInPixels() {
        // A 1920x1080 picture cropped square: width and height in pixels stay equal.
        val start = Crop(0.2, 0.1, 0.2 + 0.5625 * 0.8, 0.9)
        val c = dragCrop(start, Grab.BR, -0.1, 0.0, lock = 1.0, srcAspect = 16.0 / 9)
        near(c.width * 1920, c.height * 1080)
        near(c.left, 0.2); near(c.top, 0.1)
    }

    @Test
    fun CC_CANVAS_03_lockedCornerShrinksToFitInsteadOfLeaving() {
        val start = Crop(0.0, 0.0, 0.5625, 1.0)
        val c = dragCrop(start, Grab.BR, 0.3, 0.3, lock = 1.0, srcAspect = 16.0 / 9)
        near(c.bottom, 1.0)
        near(c.width * 1920, c.height * 1080)
    }
}
